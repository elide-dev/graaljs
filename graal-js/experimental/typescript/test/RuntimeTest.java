package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static java.lang.foreign.ValueLayout.*;

import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

/** Verify actual compiled guest execution and process-wide native allocation on a virtual thread. */
public final class RuntimeTest {
    private static void owned(MethodHandle contains, MemorySegment address) throws Throwable {
        if ((int) contains.invokeExact(address) != 1) {
            throw new AssertionError("Allocation outside the host mimalloc instance");
        }
    }

    private static void allocator() {
        try (var arena = Arena.ofConfined()) {
            var lookup = SymbolLookup.libraryLookup(Path.of(System.getProperty("ts.allocator")), arena);
            var contains = Linker.nativeLinker().downcallHandle(lookup.findOrThrow("ts_allocator_contains"), FunctionDescriptor.of(JAVA_INT, ADDRESS));
            String text = "import {unused} from './absent'; export const x: number = 42;";
            OxcParse.read(text, 1, (scope, bytes, code, view) -> {
                owned(contains, code);
                owned(contains, view);
                owned(contains, view.get(ADDRESS, OxcView_root_OFFSET));
                owned(contains, OxcView_facts(view, scope));
                owned(contains, OxcView_unused(view, scope));
                var regions = OxcView_regions(view, scope);
                owned(contains, regions);
                for (long offset = 0; offset < regions.byteSize(); offset += OxcRegion_LAYOUT.byteSize()) {
                    owned(contains, regions.get(ADDRESS, offset + OxcRegion_base_OFFSET));
                }
                return null;
            });
        }
    }

    private static Context.Builder compiler(boolean bci, boolean hints, String function, ByteArrayOutputStream log) {
        return Context.newBuilder("ts", "js").allowExperimentalOptions(true).logHandler(log)
                        .option("js.bci", Boolean.toString(bci)).option("ts.type-hints", Boolean.toString(hints)).option("engine.Compilation", "true")
                        .option("engine.MultiTier", "false").option("engine.SingleTierCompilationThreshold", "100")
                        .option("engine.CompileOnly", function).option("engine.BackgroundCompilation", "false")
                        .option("engine.CompilationFailureAction", "Throw").option("engine.TraceCompilation", "true");
    }

    private static long compilations(ByteArrayOutputStream log, String function) {
        return log.toString(StandardCharsets.UTF_8).lines().filter(line -> line.contains("opt done") && line.contains(function) && line.contains("Tier 2")).count();
    }

    // Isolate the annotation from Truffle's own argument and return speculation. Both the
    // string and the guest object use object slots and the identity function has no operations
    // that could specialize on the value. Only the selected guard should force a recompile.
    private static void guardRetirement(boolean bci, boolean hints, String definition) {
        var log = new ByteArrayOutputStream();
        try (var context = compiler(bci, hints, "probeTs", log)
                        .option("engine.ArgumentTypeSpeculation", "false").option("engine.ReturnTypeSpeculation", "false").build()) {
            var source = Source.newBuilder("ts", "function probeTs" + definition + " probeTs", "probe.ts").mimeType("application/typescript").buildLiteral();
            var identity = context.eval(source);
            var object = context.eval("js", "({})");
            for (int i = 0; i < 2_000; i++) {
                if (!identity.execute("a").asString().equals("a")) {
                    throw new AssertionError("Unexpected identity result");
                }
            }
            if (compilations(log, "probeTs") == 0) {
                throw new AssertionError("Uncompiled guard probe " + definition + "\n" + log);
            }
            log.reset();
            for (int i = 0; i < 2_000; i++) {
                if (!identity.execute(object).equals(object) || !identity.execute("b").asString().equals("b")) {
                    throw new AssertionError("Guard changed identity");
                }
            }
            if (compilations(log, "probeTs") != (hints ? 1 : 0)) {
                throw new AssertionError("Unexpected recompilation after mismatch in " + definition + ", bci=" + bci + ", hints=" + hints + "\n" + log);
            }
        }
    }

    private static void compile(boolean bci, boolean hints) {
        var log = new ByteArrayOutputStream();
        try (var context = compiler(bci, hints, "addTs", log).build()) {
            var source = Source.newBuilder("ts", """
                            let calls = 0;
                            function count(value) { calls++; return value; }
                            function addTs(n: number, label: string, on: boolean, delta: bigint): number {
                                const result: number = count(on && label.length === 1 && delta === 1n ? n + 1 : n);
                                return result;
                            }
                            addTs
                            """, "jit.ts").mimeType("application/typescript").buildLiteral();
            var add = context.eval(source);
            var one = context.eval("js", "1n");
            for (int i = 0; i < 2_000; i++) {
                if (add.execute(i, "x", true, one).asInt() != i + 1) {
                    throw new AssertionError("Unexpected compiled result");
                }
            }
            if (compilations(log, "addTs") == 0) {
                throw new AssertionError("No optimized guest compilation\n" + log);
            }
            // Exercise the first miss after compilation, then let the same call target warm up again.
            var label = context.eval("js", "({length: 1})");
            if (!add.execute("a", "x", true, one).asString().equals("a1") ||
                            add.execute(41, label, 1, one).asInt() != 42 || add.execute(41, "x", true, 1).asInt() != 41 ||
                            !add.execute().isNull()) {
                throw new AssertionError("Unsound specialization");
            }
            for (int i = 0; i < 2_000; i++) {
                if (add.execute(41, "x", true, one).asInt() != 42 || !add.execute("x", "x", true, one).asString().equals("x1")) {
                    throw new AssertionError("Lost generic argument behavior after a miss");
                }
            }
            if (context.eval("js", "calls").asInt() != 2_000 + 4 + 2 * 2_000) {
                throw new AssertionError("A guard skipped or replayed a side effect");
            }
        }
        guardRetirement(bci, hints, "(x: string) { return x; }");
        guardRetirement(bci, hints, "(x: string = 'default') { return x; }");
        guardRetirement(bci, hints, "(x) { const value: string = x; return value; }");
        guardRetirement(bci, hints, "(x): string { return x; }");
        System.out.println("PASS Oxc guest Tier 2 compilation, guard retirement, virtual thread and shared mimalloc, js.bci=" + bci + ", ts.type-hints=" + hints);
    }

    public static void main(String[] args) throws Exception {
        var task = new FutureTask<Void>(() -> {
            if (!Thread.currentThread().isVirtual()) {
                throw new AssertionError("Expected a virtual thread");
            }
            allocator();
            for (boolean bci : new boolean[]{false, true}) {
                compile(bci, false);
                compile(bci, true);
            }
            return null;
        });
        Thread.startVirtualThread(task);
        task.get();
    }
}
