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
            for (int tag = 1; tag <= 49; tag++) {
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

    private static long packed(int start, int end) {
        return ((long) start << 32) | end;
    }

    private static void malformedAsync() {
        var number = new Op(1, 6, 7, 0, 0);
        var await = new Op(44, 0, 7, 0, 0);
        var expression = new Op(5, 0, 7, 0, 0);
        malformedStream("await 1", number, await, expression); // A script cannot acquire module flags.
        malformedStream("await 1", new Op(38, 0, 7, 0, 0), number, new Op(44, 0, 7, 1, 0), expression);
        malformedStream("function f(){await 1}", new Op(38, 0, 21, 0, 0), new Op(8, 0, 21, 9, 10),
                        new Op(12, 12, 21, 0, 0), new Op(1, 19, 20, 0, 0), new Op(44, 13, 20, 0, 0),
                        new Op(5, 13, 20, 0, 0), new Op(13, 20, 21, 0, 0)); // Ordinary function nested in a module.
        malformedStream("function f(){}", new Op(46, 0, 14, 9, 10), new Op(12, 12, 14, 0, 0), new Op(13, 13, 14, 0, 0));
        malformedStream("x=>x", new Op(47, 0, 4, 0, 0), new Op(9, 0, 1, 1, 0), new Op(25, 3, 4, 1, 0),
                        new Op(2, 3, 4, 0, 0), new Op(26, 3, 4, 0, 0), new Op(5, 0, 4, 0, 0));
        for (int arity : new int[]{0, 2, Integer.MAX_VALUE}) {
            malformedStream("import(x)", new Op(2, 7, 8, 0, 0), new Op(45, 0, 9, arity, 0), new Op(5, 0, 9, 0, 0));
        }
        String text = "function f(): Promise<number> {}";
        var function = new Op(8, 0, 32, 9, 10);
        var returns = new Op(11 | (4 << 8), 12, 29, 14, packed(0, 32));
        var body = new Op(12, 30, 32, 0, 0);
        var close = new Op(13, 31, 32, 0, 0);
        malformedStream(text, function, returns, body, close); // Missing type arguments.
        malformedStream(text, function, returns, new Op(48, 21, 29, 21, packed(21, 28)), body, close);
        malformedStream(text, function, returns, new Op(48, 21, 29, 20, packed(22, 28)), body, close);
        malformedStream(text, function, returns, new Op(48 | (4 << 8), 21, 29, 21, packed(22, 28)), body, close);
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
        malformedAsync();
        independentArenas();
        System.out.println("PASS ABI, malformed results and 400 concurrent arena comparisons");
    }
}
