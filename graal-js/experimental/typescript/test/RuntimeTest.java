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

    private static void compile(boolean bci) {
        var log = new ByteArrayOutputStream();
        try (var context = Context.newBuilder("ts", "js").allowExperimentalOptions(true).logHandler(log)
                        .option("js.bci", Boolean.toString(bci)).option("engine.Compilation", "true")
                        .option("engine.MultiTier", "false").option("engine.SingleTierCompilationThreshold", "100")
                        .option("engine.CompileOnly", "addTs").option("engine.BackgroundCompilation", "false")
                        .option("engine.CompilationFailureAction", "Throw").option("engine.TraceCompilation", "true").build()) {
            var source = Source.newBuilder("ts", "function addTs(n: number) { return n + 1; } addTs", "jit.ts").mimeType("application/typescript").buildLiteral();
            var add = context.eval(source);
            for (int i = 0; i < 2_000; i++) {
                if (add.execute(i).asInt() != i + 1) {
                    throw new AssertionError("Unexpected compiled result");
                }
            }
            // Static annotations must never replace runtime guards, even after compilation.
            if (!add.execute("a").asString().equals("a1")) {
                throw new AssertionError("Unsound specialization");
            }
        }
        String trace = log.toString(StandardCharsets.UTF_8);
        if (trace.lines().noneMatch(line -> line.contains("opt done") && line.contains("addTs") && line.contains("Tier 2"))) {
            throw new AssertionError("No optimized guest compilation\n" + trace);
        }
        System.out.println("PASS Oxc guest Tier 2 compilation, virtual thread and shared mimalloc, js.bci=" + bci);
    }

    public static void main(String[] args) throws Exception {
        var task = new FutureTask<Void>(() -> {
            if (!Thread.currentThread().isVirtual()) {
                throw new AssertionError("Expected a virtual thread");
            }
            allocator();
            compile(false);
            compile(true);
            return null;
        });
        Thread.startVirtualThread(task);
        task.get();
    }
}
