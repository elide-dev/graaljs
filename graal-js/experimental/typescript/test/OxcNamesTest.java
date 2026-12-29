package com.oracle.truffle.js.typescript;

import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.source.Source;

/** Exercise Oxc hash collisions, name ownership and reuse after a bump arena reset. */
final class OxcNamesTest {
    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }

    private static VarNode declaration(OxcWorkspace pool, String text) {
        var input = Source.newBuilder("ts", text, "names.ts").build();
        var program = OxcParse.program(input, text, 0, false, false, pool);
        return (VarNode) program.root().getBody().getStatements().getFirst();
    }

    static void run() {
        for (int hash : new int[]{0, 63, -1, Integer.MIN_VALUE}) {
            var table = new OxcNames();
            int first = table.intern("..Aa", 2, 4, hash);
            var saved = table.value(first);
            int second = table.intern("BB", 0, 2, hash);
            check(first != second && table.value(second) != saved, "hash collision aliased two names");
            check(table.value(table.intern("Aa", 0, 2, hash)) == saved, "exact hit missed");
            for (String spelling : new String[]{"Aa", "BB", "Ππ", "Aa", "𐐀", "δ", "é", "é"}) {
                int slot = table.intern(spelling, 0, spelling.length(), hash);
                check(table.spelling(slot).equals(spelling) && table.value(slot).toJavaStringUncached().equals(spelling), spelling);
            }
            check(saved.toJavaStringUncached().equals("Aa"), "eviction mutated an existing name");
        }
        var table = new OxcNames();
        String longName = "x".repeat(65);
        int slot = table.intern(longName, 0, longName.length(), 1);
        table.finish();
        check(table.spelling(slot) == null && table.value(slot) == null, "retained oversized identifier");
        try (var pool = new OxcWorkspace()) {
            var first = declaration(pool, "const κόσμος: number = 1;").getName();
            var next = declaration(pool, "/*🚀*/ const κόσμος = 2;").getName();
            check(first.getName() == next.getName() && first.getNameTS() == next.getNameTS(), "expected both stable representations");
            check(first.getStart() != next.getStart(), "incorrect occurrence span");
            for (int i = 0; i < 128; i++) {
                declaration(pool, "const temporary" + i + " = 3;");
            }
            check(first.getNameTS().toJavaStringUncached().equals("κόσμος"), "lost name after arena reuse");
        }
    }
}
