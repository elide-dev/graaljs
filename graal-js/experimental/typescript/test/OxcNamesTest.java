package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;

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

    private static org.graalvm.polyglot.Source oxc(String text) {
        return org.graalvm.polyglot.Source.newBuilder("ts", text, "names.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void execution(boolean bci) {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            for (String text : List.of(
                            "const \\u0078: number = 42; x",
                            "const π = 42; \\u03c0",
                            "const \\u{10400} = 40; 𐐀 + 2",
                            "const {\\u03c0: n} = {π: 42}; n",
                            "const obj = {\\u0061: 42}; obj.a + obj.\\u{61} - 42",
                            "function \\u0066(\\u03c3: number) { return σ; } f(42)",
                            "const Δ = 40; (() => { const \\u0394 = 2; return Δ; })() + Δ")) {
                check(context.eval(oxc(text)).asInt() == 42, text);
            }
            var module = context.eval(oxc("const \\u03b2 = 42; export {β as \\u{3b3}};"));
            check(module.getMember("γ").asInt() == 42, "escaped export alias");
            for (String text : List.of("const a = 1; const \\u0061 = 2;", "const \\u0030 = 0;", "const \\u{110000} = 1;", "const \\uD800 = 1;")) {
                try {
                    context.parse(oxc(text));
                    throw new AssertionError("Invalid name accepted " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e.toString());
                }
            }
        }
    }

    static void run() {
        execution(false);
        execution(true);
        for (int hash : new int[]{0, 63, -1, Integer.MIN_VALUE}) {
            var table = new OxcNames();
            int first = table.intern("..Aa", 2, 4, hash);
            var saved = table.value(first);
            int second = table.intern("BB", 0, 2, hash);
            check(first != second && table.value(second) != saved, "hash collision aliased two names");
            check(table.value(table.intern("Aa", 0, 2, hash)) == saved, "exact hit missed");
            for (String spelling : new String[]{"Aa", "BB", "Ππ", "Aa", "𐐀", "δ", "é", "é"}) {
                int slot = table.intern(spelling, 0, spelling.length(), hash);
                check(Objects.requireNonNull(table.spelling(slot)).equals(spelling) && Objects.requireNonNull(table.value(slot)).toJavaStringUncached().equals(spelling), spelling);
            }
            check(Objects.requireNonNull(saved).toJavaStringUncached().equals("Aa"), "eviction mutated an existing name");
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
            String escaped = "/*🚀*/ const \\u03baόσμος = 3;";
            var decoded = declaration(pool, escaped).getName();
            check(decoded.getName() == first.getName() && decoded.getNameTS() == first.getNameTS(), "escaped name missed canonical spelling");
            check(escaped.substring(decoded.getStart(), decoded.getFinish()).equals("\\u03baόσμος"), "raw spelling span");
            var astral = declaration(pool, "const \\u{10400} = 1;").getName();
            for (int i = 0; i < 128; i++) {
                declaration(pool, "const temporary" + i + " = 3;");
            }
            check(astral.getNameTS().toJavaStringUncached().equals("𐐀"), "escaped name expired after arena reset");
            check(first.getNameTS().toJavaStringUncached().equals("κόσμος"), "lost name after arena reuse");
        }
    }
}
