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
            for (int tag = 1; tag <= 44; tag++) {
                if (tag == 38) {
                    // A module containing just erased declarations can consist of its header.
                    continue;
                }
                op.set(ValueLayout.JAVA_INT, TsNativesFFM.IrOp_tag_OFFSET, tag);
                rejects(IllegalStateException.class, () -> DirectIR.decode(source, "1", offsets, op));
            }
            rejects(IllegalStateException.class, () -> DirectIR.decode(source, "1", offsets, op.asSlice(0, 1)));
        }
    }

    private record Op(int tag, int start, int end, int aux, long bits) {}

    private static void malformedStream(String text, Op... records) {
        var source = Source.newBuilder("ts", text, "broken.ts").build();
        var offsets = new TypeScript.Offsets(text, text.length());
        try (var scope = Arena.ofConfined()) {
            var ops = scope.allocate(TsNativesFFM.IrOp_LAYOUT, records.length);
            for (int i = 0; i < records.length; ++i) {
                long base = i * TsNativesFFM.IrOp_LAYOUT.byteSize();
                var op = records[i];
                ops.set(ValueLayout.JAVA_INT, base + TsNativesFFM.IrOp_tag_OFFSET, op.tag);
                ops.set(ValueLayout.JAVA_INT, base + TsNativesFFM.IrOp_start_OFFSET, op.start);
                ops.set(ValueLayout.JAVA_INT, base + TsNativesFFM.IrOp_finish_OFFSET, op.end);
                ops.set(ValueLayout.JAVA_INT, base + TsNativesFFM.IrOp_aux_OFFSET, op.aux);
                ops.set(ValueLayout.JAVA_LONG, base + TsNativesFFM.IrOp_bits_OFFSET, op.bits);
            }
            rejects(IllegalStateException.class, () -> DirectIR.decode(source, text, offsets, ops));
        }
    }

    private static void malformedScopes() {
        String function = "function f(){}";
        var header = new Op(8, 0, 14, 9, 10);
        var body = new Op(12, 12, 14, 0, 0);
        var close = new Op(13, 13, 14, 0, 0);
        malformedStream(function, header, body); // Missing scope close.
        malformedStream(function, header, new Op(12, 12, 14, 1, 0), close); // Arity mismatch.
        malformedStream(function, header, body, close, close);
        malformedStream(function, header, body, new Op(13, 12, 13, 0, 0));
        malformedStream(function, new Op(8, 0, 14, 9, Long.MAX_VALUE), body, close);
        malformedStream("f()", new Op(2, 0, 1, 0, 0), new Op(15, 0, 3, 1000, 0), new Op(5, 0, 3, 0, 0));
        malformedStream("1{}", new Op(1, 0, 1, 0, 0), new Op(14, 1, 3, 0, 0), new Op(13, 2, 3, 0, 0));
        malformedStream("x=>x", new Op(24, 0, 4, 0, 0), new Op(9, 0, 1, 1, 0), new Op(25, 3, 4, 1, 0), new Op(2, 3, 4, 0, 0));
        malformedStream("[]", new Op(35, 0, 2, Integer.MAX_VALUE, 0));
        malformedStream("{}", new Op(37, 0, 2, Integer.MAX_VALUE, 0));
        malformedStream("x.y", new Op(2, 0, 1, 0, 0), new Op(21, 0, 3, 1, 0));
        malformedStream("if(x){}", new Op(2, 3, 4, 0, 0), new Op(27, 0, 7, 1, 0), new Op(14, 5, 7, 0, 0), new Op(13, 6, 7, 0, 0));
        malformedStream("for(;;){}", new Op(29, 0, 9, 4, 0), new Op(14, 7, 9, 0, 0), new Op(13, 8, 9, 0, 0));
        var module = new Op(38, 0, 1, 0, 0);
        malformedStream("xy", module);
        malformedStream("x", module, module);
        malformedStream("x", module, new Op(39, 0, 1, 0, 0));
        malformedStream("x", module, new Op(40, 0, 1, 1, 0)); // No request.
        malformedStream("x", module, new Op(41, 0, 1, 0, 0)); // Empty alias.
        malformedStream("x", module, new Op(41, 0, 1, 2, 0)); // No request.
        malformedStream("x", module, new Op(42, 0, 1, 0, 0)); // No operand.
        malformedStream("1", new Op(257, 0, 1, 0, 0), new Op(5, 0, 1, 0, 0));
    }

    private static void independentArenas() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var work = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; ++i) {
                int worker = i;
                work.add(pool.submit(() -> {
                    for (int round = 0; round < 100; ++round) {
                        String text = "function f" + worker + "(π: number): number { let x: number = π + " + round + "; return x; }";
                        var input = Source.newBuilder("ts", text, "worker.ts").build();
                        var ir = DirectIR.parse(input);
                        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
                        if (!ir.types().equals(typed.types()) || !ir.root().getSource().getContent().equals(text)) {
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
        malformedScopes();
        independentArenas();
        System.out.println("PASS ABI, malformed results and 400 concurrent arena comparisons");
    }
}
