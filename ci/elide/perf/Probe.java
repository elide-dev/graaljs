/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

import java.io.BufferedReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Value;

/** Run one trusted, self-checking JS workload in a fresh context. */
public final class Probe {
    private static void counter(PrintStream control, BufferedReader ack, String action) throws Exception {
        control.println(action);
        // Some perf versions terminate acknowledgments with a NUL after the newline.
        String response = ack.readLine();
        if (response == null || !"ack".equals(response.trim())) {
            throw new IllegalStateException("perf did not acknowledge " + action);
        }
    }

    private static long run(Value fn, int count) {
        long result = 0;
        for (int i = 0; i < count; i++) {
            result = 31 * result + fn.execute().asLong();
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        if (Boolean.parseBoolean(args[1]) && !Engine.supportsCompilation()) {
            throw new IllegalStateException("Guest compilation requested but unavailable");
        }
        try (var ctx = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("engine.Compilation", args[1])
                        .option("js.bci", args[2]).option("js.temporal", "true").build()) {
            Value fn = ctx.eval("js", Files.readString(Path.of(args[0])));
            if (args.length == 3) {
                System.out.println("RESULT " + run(fn, 1));
                return;
            }
            int count = Integer.parseInt(args[3]);
            run(fn, count);
            var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            if (bean.getCurrentThreadAllocatedBytes() < 0) {
                throw new IllegalStateException("Thread allocation accounting unavailable");
            }
            try (var control = new PrintStream(Files.newOutputStream(Path.of(args[4])), true);
                            var ack = Files.newBufferedReader(Path.of(args[5]))) {
                counter(control, ack, "enable");
                long bytes = bean.getCurrentThreadAllocatedBytes();
                long start = System.nanoTime();
                long result = run(fn, count);
                long elapsed = System.nanoTime() - start;
                long allocated = bean.getCurrentThreadAllocatedBytes() - bytes;
                counter(control, ack, "disable");
                System.out.println("RESULT " + result + " " + elapsed + " " + allocated);
            }
        }
    }
}
