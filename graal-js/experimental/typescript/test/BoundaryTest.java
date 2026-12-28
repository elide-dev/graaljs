package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.oracle.truffle.api.source.Source;

final class BoundaryTest {
    private static void rejects(Class<? extends Throwable> expected, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            if (expected.isInstance(failure)) {
                return;
            }
            throw new AssertionError("Expected " + expected.getName(), failure);
        }
        throw new AssertionError("Expected " + expected.getName());
    }

    private static void malformed(int... words) {
        var data = ByteBuffer.allocate(words.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int word : words) {
            data.putInt(word);
        }
        rejects(IllegalStateException.class, () -> TypeScript.decode("π", 2, data.flip()));
    }

    private static void records() {
        var source = Source.newBuilder("ts", "1", "record.ts").build();
        try (var scope = Arena.ofConfined()) {
            var op = scope.allocate(TsNativesFFM.IrOp_LAYOUT);
            var offsets = new TypeScript.Offsets("1", 1);
            op.set(ValueLayout.JAVA_INT, TsNativesFFM.IrOp_finish_OFFSET, 1);
            // A lone record cannot form a complete script. Also check unknown tags.
            for (int tag = 1; tag <= 8; tag++) {
                op.set(ValueLayout.JAVA_INT, TsNativesFFM.IrOp_tag_OFFSET, tag);
                rejects(IllegalStateException.class, () -> DirectIR.decode(source, "1", offsets, op));
            }
            rejects(IllegalStateException.class, () -> DirectIR.decode(source, "1", offsets, op.asSlice(0, 1)));
        }
    }

    private static void independentArenas() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var work = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; ++i) {
                int worker = i;
                work.add(pool.submit(() -> {
                    for (int round = 0; round < 100; ++round) {
                        String text = "const π" + worker + ": number = " + round + ";";
                        var input = Source.newBuilder("ts", text, "worker.ts").build();
                        var ir = DirectIR.parse(input);
                        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
                        if (!ir.types().equals(typed.types()) || !ir.script().getSource().getContent().equals(text)) {
                            throw new AssertionError(text);
                        }
                    }
                }));
            }
            for (var future : work) {
                future.get();
            }
        }
    }

    static void run() throws Exception {
        TypeScript.Native.load();
        rejects(LinkageError.class, () -> TypeScript.Native.verifyAbi("0".repeat(64)));
        rejects(IllegalArgumentException.class, () -> TypeScript.parse("\uD800", TypeScript.Mode.TYPED, false));
        malformed(0, 0);
        malformed(2, 0, 0);
        malformed(0, -1, 0);
        malformed(0, 0, Integer.MAX_VALUE);
        malformed(0, 1, 0, 1, 0, 0); // Inside a UTF-8 character.
        malformed(0, 1, 2, 0, 0, 0);
        malformed(0, 1, 0, 3, 0, 0);
        malformed(0, 0, 1, 0, 2, 0, 2, 0, 1, 1); // Self-parent.
        malformed(0, 0, 1, 0, 2, 0, 2, -1, Integer.MAX_VALUE, 1);
        records();
        independentArenas();
        System.out.println("PASS ABI, malformed results and 400 concurrent arena comparisons");
    }
}
