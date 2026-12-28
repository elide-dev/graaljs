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
        String mime = switch (args[0]) {
            case "direct" -> "application/typescript+ir";
            case "typed" -> "application/typescript+typed";
            case "strip" -> "application/typescript";
            default -> throw new IllegalArgumentException(args[0]);
        };
        var file = Path.of(args[1]);
        var text = Files.readString(file);
        var input = Source.newBuilder("ts", text, file.getFileName().toString()).mimeType(mime).cached(false).buildLiteral();
        int count = Integer.parseInt(args[4]);
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        if (bean.getCurrentThreadAllocatedBytes() < 0) {
            throw new IllegalStateException("Thread allocation accounting unavailable");
        }
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("engine.Compilation", args[2]).option("js.bci", args[3]).build();
                        var control = new PrintStream(Files.newOutputStream(Path.of(args[5])), true);
                        var ack = Files.newBufferedReader(Path.of(args[6]))) {
            parse(context, input, count);
            parse(context, input, count);
            // Time independent batches while counters are disabled. Avoid sampling or profiling
            // the timed work. RSS covers the whole JVM, including both sets of batches.
            var ns = new long[5];
            var bytes = new long[ns.length];
            for (int i = 0; i < ns.length; i++) {
                long allocated = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                parse(context, input, count);
                ns[i] = System.nanoTime() - start;
                bytes[i] = bean.getCurrentThreadAllocatedBytes() - allocated;
            }
            counter(control, ack, "enable");
            parse(context, input, count);
            counter(control, ack, "disable");
            Arrays.sort(ns);
            Arrays.sort(bytes);
            System.out.println("RESULT " + text.hashCode() + " " + ns[ns.length / 2] + " " + bytes[bytes.length / 2]);
        }
    }
}
