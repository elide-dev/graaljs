package com.oracle.truffle.js.typescript.guest;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.truffle.js.typescript.TypeScript;

/** Full language smoke. Include Truffle and exercise the Myna C imports on a virtual thread. */
public final class OxcGuest {
    private OxcGuest() {
    }

    public static void main(String[] args) throws Exception {
        var task = new FutureTask<Void>(() -> {
            Thread thread = Thread.currentThread();
            if (!thread.isVirtual() || !thread.getClass().getName().equals("java.lang.VirtualThread")) {
                throw new AssertionError("Continuation-backed virtual threads required");
            }
            if (args.length == 0) {
                if (ManagementFactory.getGarbageCollectorMXBeans().stream().noneMatch(gc -> gc.getName().startsWith("Shenandoah"))) {
                    throw new AssertionError("Shenandoah required");
                }
                verify(false);
                verify(true);
            } else {
                for (String path : args) {
                    run(path);
                }
            }
            return null;
        });
        Thread.startVirtualThread(task);
        task.get();
    }

    private static Context.Builder context() {
        return Context.newBuilder("ts", "js").allowExperimentalOptions(true)
                        .option("engine.WarnVirtualThreadSupport", "false").option("engine.Compilation", "true");
    }

    private static void run(String path) throws Exception {
        boolean js = path.endsWith(".mjs");
        if (!js && !path.endsWith(".ts") && !path.endsWith(".tsx") && !path.endsWith(".mts")) {
            throw new IllegalArgumentException("Expected a .ts, .tsx, .mts or .mjs module");
        }
        var source = Source.newBuilder(js ? "js" : "ts", new File(path))
                        .mimeType(js ? "application/javascript+module" : "application/typescript+module").build();
        try (var guest = context().allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build()) {
            guest.eval(source);
        }
    }

    private static void verify(boolean bci) throws Exception {
        var trace = new ByteArrayOutputStream();
        // Compile the guest separately. Optimizing the Value.execute adapter can inline
        // this small function before it registers enough calls to compile by itself.
        try (var guest = context().option("js.bci", Boolean.toString(bci)).option("ts.type-hints", "true").logHandler(trace)
                        .option("engine.CompileOnly", "addTs").option("engine.MultiTier", "false")
                        .option("engine.TraceCompilation", "true").option("engine.BackgroundCompilation", "false")
                        .option("engine.SingleTierCompilationThreshold", "100").option("engine.CompilationFailureAction", "Throw").build()) {
            var source = Source.newBuilder("ts", "function addTs(n: number = 41): number { const sum: number = n + 1; return sum; } addTs", "jit.ts")
                            .mimeType("application/typescript").buildLiteral();
            var function = guest.eval(source);
            if (TypeScript.declarations("export const answer: number;").isEmpty()) {
                throw new AssertionError("Missing declaration facts");
            }
            // Parsing a component requires neither filesystem access nor a linked JSX runtime.
            guest.parse(Source.newBuilder("ts", "export const View = () => <p>π&amp;42</p>;", "view.tsx").buildLiteral());
            var features = Source.newBuilder("ts", """
                            function tag(_value: unknown, context: ClassDecoratorContext) {
                                context.metadata.increment = 1;
                            }
                            @tag class Base {}
                            @tag class Derived extends Base {}
                            if (Object.getPrototypeOf(Derived[Symbol.metadata]) !== Base[Symbol.metadata]) throw new Error("metadata");
                            enum Size { Small = 1, Large }
                            namespace Library {
                                export let n = 1, result = n + 39;
                                export class Box { constructor(public value: number) {} }
                            }
                            const {value} = new Library.Box(Library.result);
                            function* values() { yield value; yield Size.Large; }
                            function read() { return (() => eval("arguments[0]"))(); }
                            read([...values()].reduce((a, b) => a + b, 0))
                            """, "coverage.ts").mimeType("application/typescript").buildLiteral();
            if (guest.eval(features).asInt() != 42) {
                throw new AssertionError("Incorrect TypeScript declaration or generator result");
            }
            // Reuse the same contextual arena across a suspension and all
            // projections before invoking code from the first lease again.
            Thread.sleep(1);
            for (String mode : new String[]{"+typed", "+strip", ""}) {
                var next = Source.newBuilder("ts", "((n: number) => n + 2)(40)", "next.ts")
                                .mimeType("application/typescript" + mode).cached(false).buildLiteral();
                if (guest.eval(next).asInt() != 42) {
                    throw new AssertionError("Invalid result after Oxc workspace reset");
                }
            }
            for (int i = 0; i < 2000; i++) {
                if (i == 500) {
                    Thread.sleep(1);
                }
                if (function.execute(41).asInt() != 42) {
                    throw new AssertionError("Invalid guest result");
                }
            }
            if (function.execute().asInt() != 42 || !function.execute("a").asString().equals("a1") || function.execute(41).asInt() != 42) {
                throw new AssertionError("Incorrect guest guard fallback");
            }
        }
        String output = trace.toString(StandardCharsets.UTF_8);
        String compiled = output.lines().filter(line -> line.contains("opt done") && line.contains("addTs") && line.contains("|Tier 2|") && line.contains("jit.ts:"))
                        .findFirst().orElseThrow(() -> new AssertionError("No guest Tier 2 compilation. Trace follows\n" + output));
        System.out.println("PASS Shenandoah virtual thread, js.bci=" + bci + " " + compiled);
    }
}
