/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

import java.io.BufferedReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.FutureTask;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/** One frontend and one input per JVM. Protocol shared with ci/elide/perf/bench.py. */
public final class ParseProbe {
    private static void counter(PrintStream control, BufferedReader ack, String action) throws Exception {
        control.println(action);
        String response = ack.readLine();
        if (response == null || !"ack".equals(response.trim())) {
            throw new IllegalStateException("perf did not acknowledge " + action);
        }
    }

    private static void parse(Context context, Source input, int count) {
        Value result = null;
        for (int i = 0; i < count; i++) {
            result = context.parse(input);
        }
        if (result == null || !result.canExecute()) {
            throw new IllegalStateException("Expected executable parse result");
        }
    }

    public static void main(String[] args) throws Exception {
        if (Boolean.getBoolean("ts.bench.virtual")) {
            var task = new FutureTask<Void>(() -> {
                if (!Thread.currentThread().isVirtual()) {
                    throw new IllegalStateException("Expected virtual thread");
                }
                run(args);
                return null;
            });
            Thread.startVirtualThread(task);
            task.get();
        } else {
            run(args);
        }
    }

    private static long allocated(com.sun.management.ThreadMXBean bean) {
        // ThreadMXBean has no per-virtual-thread allocation counter.
        return Thread.currentThread().isVirtual() ? bean.getTotalThreadAllocatedBytes() : bean.getCurrentThreadAllocatedBytes();
    }

    private static void run(String[] args) throws Exception {
        String mime = switch (args[0]) {
            case "module" -> "application/typescript+module";
            case "js" -> "application/javascript+module";
            case "oxc" -> System.getProperty("ts.bench.mime", "application/typescript");
            case "typed" -> "application/typescript+typed";
            case "strip" -> "application/typescript+strip";
            default -> throw new IllegalArgumentException(args[0]);
        };
        var file = Path.of(args[1]);
        var text = Files.readString(file);
        var input = Source.newBuilder("js".equals(args[0]) ? "js" : "ts", text, file.getFileName().toString()).mimeType(mime).cached(false).buildLiteral();
        int count = Integer.parseInt(args[4]);
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (allocated(bean) < 0) {
            throw new IllegalStateException("Thread allocation accounting unavailable");
        }
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("engine.Compilation", args[2]).option("js.bci", args[3]).build();
                        var control = new PrintStream(Files.newOutputStream(Path.of(args[5])), true);
                        var ack = Files.newBufferedReader(Path.of(args[6]))) {
            var compiler = ManagementFactory.getCompilationMXBean();
            if (compiler == null || !compiler.isCompilationTimeMonitoringSupported()) {
                throw new IllegalStateException("Compilation time monitoring unavailable");
            }
            int warmup = Integer.getInteger("ts.bench.warmup", 2);
            for (int i = 0; i < warmup; i++) {
                parse(context, input, count);
            }
            long beforeTiming = compiler.getTotalCompilationTime();
            // Time independent batches while counters are disabled. Avoid sampling or profiling
            // the timed work. RSS covers the whole JVM, including both sets of batches.
            var ns = new long[5];
            var bytes = new long[ns.length];
            for (int i = 0; i < ns.length; i++) {
                long allocated = allocated(bean);
                long start = System.nanoTime();
                parse(context, input, count);
                ns[i] = System.nanoTime() - start;
                bytes[i] = allocated(bean) - allocated;
            }
            long beforeCounting = compiler.getTotalCompilationTime();
            counter(control, ack, "enable");
            parse(context, input, count);
            counter(control, ack, "disable");
            long afterCounting = compiler.getTotalCompilationTime();
            // Report process-wide compiler activity separately. Never subtract it
            // from the counters or throw away trials in which compilation ran.
            Files.writeString(Path.of(args[5]).resolveSibling("compilation-ms"),
                            (beforeCounting - beforeTiming) + " " + (afterCounting - beforeCounting));
            Arrays.sort(ns);
            Arrays.sort(bytes);
            System.out.println("RESULT " + text.hashCode() + " " + ns[ns.length / 2] + " " + bytes[bytes.length / 2]);
        }
    }
}
