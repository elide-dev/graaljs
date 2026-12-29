package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.oracle.truffle.api.source.Source;

final class BoundaryTest {
    static void rejects(Class<? extends Throwable> expected, Runnable action) {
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

    private static void malformedEdits(int... words) {
        rejects(IllegalStateException.class, () -> OxcStrip.decode("π", 2, false, MemorySegment.ofArray(words), MemorySegment.NULL));
    }

    private static void malformedFacts(int... words) {
        rejects(IllegalStateException.class, () -> OxcStrip.decode("π", 2, false, MemorySegment.NULL, MemorySegment.ofArray(words)));
    }

    private static void strip() {
        malformedEdits(0, 2); // Truncated edit.
        malformedEdits(0, 2, 2); // Invalid statement flag.
        malformedEdits(0, 1, 0); // Inside a UTF-8 character.
        malformedEdits(2, 0, 0);
        malformedEdits(0, 3, 0);
        malformedEdits(0, 0, 1);
        malformedFacts(0, 2, 0, 2, -1, 1); // Truncated fact.
        malformedFacts(0, 2, 0, 2, 0, 1, 1); // Self-parent.
        malformedFacts(0, 2, 0, 2, -1, Integer.MAX_VALUE, 1);
        malformedFacts(0, 2, 0, 2, -1, 1, -1);
        malformedFacts(0, 2, 0, 0, -1, 1, 1); // Outside owner.
        malformedFacts(0, 2, 0, 2, -1, 1, 1, 0, 2, 0, 2, 0, 1, 2); // Inconsistent subtree owner.
    }

    private static void records() {
        var source = Source.newBuilder("ts", "1", "record.ts").build();
        try (var scope = Arena.ofConfined()) {
            var op = scope.allocate(TsNativesFFM.IrOp_LAYOUT);
            var offsets = new TypeScript.Offsets("1", 1);
            op.set(ValueLayout.JAVA_INT, TsNativesFFM.IrOp_finish_OFFSET, 1);
            // A lone record cannot form a complete script. Also check unknown tags.
            for (int tag = 1; tag <= 71; tag++) {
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
        rejects(IllegalStateException.class, () -> decode(text, records));
    }

    private static DirectIR decode(String text, Op... records) {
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
            return DirectIR.decode(source, text, offsets, ops);
        }
    }

    private static void malformedScopes() {
        String function = "function f(){}";
        var header = new Op(8, 0, 14, 9, 10);
        var body = new Op(12, 12, 14, 0, 0);
        var close = new Op(13, 13, 14, 0, 0);
        malformedStream(function, new Op(69, 0, 14, 9, 0), body, close, new Op(5, 0, 14, 0, 0));
        malformedStream(function, header, body); // Missing scope close.
        malformedStream(function, header, new Op(12, 12, 14, 1, 0), close); // Arity mismatch.
        malformedStream(function, header, body, close, close);
        malformedStream(function, header, body, new Op(13, 12, 13, 0, 0));
        malformedStream(function, new Op(8, 0, 14, 9, Long.MAX_VALUE), body, close);
        malformedStream("function f(x){}", new Op(8, 0, 15, 9, 10), new Op(9, 11, 12, 12, 2),
                        new Op(12, 13, 15, 1, 0), new Op(13, 14, 15, 0, 0));
        malformedStream("function f(this){}", new Op(8, 0, 18, 9, 10), new Op(63, 11, 15, 0, 1),
                        new Op(12, 16, 18, 0, 0), new Op(13, 17, 18, 0, 0));
        malformedStream("f()", new Op(2, 0, 1, 0, 0), new Op(15, 0, 3, 1000, 0), new Op(5, 0, 3, 0, 0));
        malformedStream("new C", new Op(2, 4, 5, 0, 0), new Op(61, 0, 5, 1, 0), new Op(5, 0, 5, 0, 0));
        malformedStream("1!", new Op(1, 0, 1, 0, 0), new Op(59, 0, 2, 1, 0), new Op(5, 0, 2, 0, 0));
        malformedStream("1 as number", new Op(1, 0, 1, 0, 0), new Op(56 | (255 << 8), 5, 11, 0, packed(0, 11)), new Op(5, 0, 11, 0, 0));
        malformedStream("1{}", new Op(1, 0, 1, 0, 0), new Op(14, 1, 3, 0, 0), new Op(13, 2, 3, 0, 0));
        malformedStream("x=>x", new Op(24, 0, 4, 0, 0), new Op(9, 0, 1, 1, 0), new Op(25, 3, 4, 1, 0), new Op(2, 3, 4, 0, 0));
        var init = new Op(2, 10, 11, 0, 0);
        var destructure = new Op(64, 0, 11, 1, packed(6, 9));
        malformedStream("const {x}=o", init, destructure);
        malformedStream("const {x}=o", init, new Op(65, 0, 11, Integer.MAX_VALUE, packed(6, 9)));
        malformedStream("const {x}=o", init, destructure, new Op(66, 7, 8, 2, packed(7, 8)));
        malformedStream("const {x}=o", init, destructure, new Op(66, 7, 8, 1, packed(10, 11)));
        malformedStream("`x`", new Op(67, 0, 3, 0, 100));
        malformedStream("`\\n`", new Op(67, 0, 4, 0, 2));
        malformedStream("`\\n`", new Op(67, 0, 4, 0, 2), new Op(67, 0, 4, 4, 0x1_000a));
        malformedStream("`x`", new Op(67, 0, 3, 0, 0), new Op(68, 0, 3, Integer.MAX_VALUE, 0));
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

    private static void attributes() {
        String text = "import 'a' with {type:'json'}";
        var header = new Op(38, 0, text.length(), 0, 0);
        long clause = packed(16, 29);
        var request = new Op(39, 7, 10, 1, clause);
        var attribute = new Op(49, 17, 21, 0, packed(22, 28));
        if (!decode(text, header, request, attribute).needsImportAttributes()) {
            throw new AssertionError("lost attribute option guard");
        }
        malformedStream(text, header, attribute);
        malformedStream(text, header, request);
        malformedStream(text, header, request, attribute, attribute);
        malformedStream(text, header, new Op(39, 7, 10, Integer.MAX_VALUE, clause), attribute);
        malformedStream(text, header, new Op(39, 7, 10, 1, packed(10, 29)), attribute);
        malformedStream(text, header, new Op(39, 7, 10, -1, clause), attribute);
        malformedStream(text, header, request, new Op(49, 17, 21, 0, packed(21, 28)));
        malformedStream(text, header, request, new Op(49, 17, 21, 0, packed(22, 29)));
        malformedStream(text, header, request, new Op(49, 17, 21, 1, packed(22, 28)));
        String duplicate = "import 'a' with {type:'json',type:'json'}";
        malformedStream(duplicate, new Op(38, 0, duplicate.length(), 0, 0), new Op(39, 7, 10, 2, packed(16, duplicate.length())),
                        attribute, new Op(49, 29, 33, 0, packed(34, 40)));
    }

    private static void generics() {
        String text = "f<T>()";
        var callee = new Op(2, 0, 1, 0, 0);
        var arguments = new Op(51, 1, 4, 2, packed(0, 6));
        var reference = new Op(52, 2, 3, 0, 0);
        var name = new Op(52 | (1 << 8), 2, 3, 1, 0);
        var call = new Op(15, 0, 6, 0, 0);
        var expression = new Op(5, 0, 6, 0, 0);
        if (decode(text, callee, arguments, reference, name, call, expression).types().size() != 3) {
            throw new AssertionError("lost generic metadata");
        }
        malformedStream(text, callee, arguments, reference, name, expression);
        malformedStream(text, callee, arguments, reference, name, new Op(15, 0, 6, 1, 0), expression);
        malformedStream(text, callee, arguments, reference, new Op(52 | (62 << 8), 2, 3, 1, 0), call, expression);
        malformedStream(text, callee, arguments, reference, new Op(name.tag(), 2, 3, 2, 0), call, expression);
        malformedStream(text, callee, arguments, reference, new Op(name.tag(), 2, 3, 0, 0), call, expression);
        malformedStream(text, callee, arguments, reference, new Op(name.tag(), 1, 3, 1, 0), call, expression);
        malformedStream(text, callee, arguments, name, reference, call, expression);
        for (int count : new int[]{-1, 0, 1, 3, Integer.MAX_VALUE}) {
            malformedStream(text, callee, new Op(51, 1, 4, count, packed(0, 6)), reference, name, call, expression);
        }
        for (int tag : new int[]{50, 53, 54, 55, 62}) {
            malformedStream(text, new Op(tag, 1, 4, 2, packed(0, 6)), reference, name);
        }
    }

    private static void independentArenas() throws Exception {
        try (var pool = Executors.newFixedThreadPool(4)) {
            var work = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; ++i) {
                int worker = i;
                work.add(pool.submit(() -> {
                    for (int round = 0; round < 100; ++round) {
                        String text = switch (round % 3) {
                            case 0 -> "function f" + worker + "(π: number): number { let x: number = π + " + round + "; return x; }";
                            case 1 -> "type Box<T> = {π:T}; const box: Box<number> = {π:" + round + "};";
                            default -> "async function f<T>(π: T): Promise<T> { return await π; } f<number>(" + round + ");";
                        };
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
        strip();
        OxcArenaTest.run();
        records();
        malformedScopes();
        malformedAsync();
        attributes();
        generics();
        independentArenas();
        System.out.println("PASS ABI, malformed results and 400 concurrent arena comparisons");
    }
}
