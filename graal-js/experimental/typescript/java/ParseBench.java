package com.oracle.truffle.js.typescript;

import java.lang.management.ManagementFactory;
import java.util.Arrays;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

/** Exploratory uncached Context.parse measurements. No guest execution. */
final class ParseBench {
    private static final int ROUNDS = 9;
    private static final String[] MODES = {"application/typescript", "application/typescript+typed", "application/typescript+ir"};

    static void run(boolean bci, int declarations, int batch) {
        var code = new StringBuilder();
        for (int i = 0; i < declarations; ++i) {
            code.append("const x").append(i).append(": number = (20 + 1) * 2;\n");
        }
        code.append("x0");
        var inputs = Arrays.stream(MODES).map(mime -> Source.newBuilder("ts", code.toString(), "bench.ts")
                        .mimeType(mime).cached(false).buildLiteral()).toArray(Source[]::new);
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long[][] ns = new long[MODES.length][ROUNDS];
        long[][] bytes = new long[MODES.length][ROUNDS];
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            for (int round = -ROUNDS; round < ROUNDS; ++round) {
                for (int i = 0; i < inputs.length; ++i) {
                    int index = Math.floorMod(i + round, inputs.length);
                    long prior = bean.getCurrentThreadAllocatedBytes();
                    long start = System.nanoTime();
                    for (int n = 0; n < batch; n++) {
                        context.parse(inputs[index]);
                    }
                    long elapsed = System.nanoTime() - start;
                    if (round >= 0) {
                        ns[index][round] = elapsed / batch;
                        bytes[index][round] = (bean.getCurrentThreadAllocatedBytes() - prior) / batch;
                    }
                }
            }
        }
        for (int i = 0; i < inputs.length; ++i) {
            Arrays.sort(ns[i]);
            Arrays.sort(bytes[i]);
            System.out.printf("bci=%s declarations=%d %s %d ns/parse %d Java bytes/parse%n",
                            bci, declarations, MODES[i], ns[i][ROUNDS / 2], bytes[i][ROUNDS / 2]);
        }
    }
}
