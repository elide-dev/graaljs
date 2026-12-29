package com.oracle.truffle.js.typescript;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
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
                        var ir = OxcProgram.parse(input);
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
        rejects(IllegalArgumentException.class, () -> TypeScript.validate("after π\uDFFF"));
        for (String text : new String[]{"", "123", "/*\0*/42", "/*\u007f\u0080\u07ff\u0800π🚀*/42"}) {
            OxcParse.read(text, 16, (scope, bytes, code, view) -> {
                byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
                if (bytes != utf8.length || !code.isReadOnly() || code.byteSize() != bytes + 1L ||
                                code.asSlice(0, bytes).mismatch(MemorySegment.ofArray(utf8)) != -1) {
                    throw new AssertionError("Incorrect UTF-8 parse buffer");
                }
                return null;
            });
        }
        strip();
        OxcArenaTest.run();
        OxcNamesTest.run();
        independentArenas();
        System.out.println("PASS ABI, malformed results and 400 concurrent arena comparisons");
    }
}
