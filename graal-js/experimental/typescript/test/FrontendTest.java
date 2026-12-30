package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.VarNode;

public final class FrontendTest {
    private static final String SAMPLE = """
                    type Pair<T> = [T, T];
                    interface Box<T> { value: T }
                    function add(a: number, b: number): number { return a + b; }
                    const box: Box<Pair<number>> = { value: [20, 22] };
                    add(...box.value)
                    """;

    private static Source oxc(String text, String name) {
        return Source.newBuilder("ts", text, name).mimeType("application/typescript").buildLiteral();
    }

    private static Source source(String name, String text, TypeScript.Mode mode) {
        String mime = mode == TypeScript.Mode.TYPED ? "application/typescript+typed" : "application/typescript+strip";
        return Source.newBuilder("ts", text, name).mimeType(mime).buildLiteral();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void verifyFrontend() {
        String text = "/* 🚀 */ const π: number = 42;\r\ntype U = [string,\nboolean];\nπ";
        var plain = TypeScript.parse(text, TypeScript.Mode.STRIP, false);
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(plain.types().isEmpty(), plain);
        check(plain.javascript().equals(typed.javascript()), typed);
        check(text.length() == typed.javascript().length(), typed);
        check(typed.javascript().indexOf("42") == text.indexOf("42"), typed);
        for (int i = 0; i < text.length(); i++) {
            if ("\r\n".indexOf(text.charAt(i)) >= 0) {
                check(typed.javascript().charAt(i) == text.charAt(i), i);
            }
        }
        check(typed.hints().size() == 1, typed);
        check(typed.hints().getFirst().owner().text(text).equals("π: number = 42"), typed);
        var tuple = typed.types().stream().filter(t -> t.kind().equals("TSTupleType")).findFirst().orElseThrow();
        check(typed.types().get(tuple.parent()).kind().equals("TSTypeAliasDeclaration"), tuple);
        var mixed = TypeScript.parse("let x: number | string = 2; x as number;", TypeScript.Mode.TYPED, false);
        check(mixed.hints().isEmpty(), mixed);
        check(mixed.types().stream().anyMatch(t -> t.ownerKind().equals("TSAsExpression")), mixed);
        var big = TypeScript.parse("function id(i: bigint): bigint { const x: bigint = i; return x; }", TypeScript.Mode.TYPED, false);
        check(big.hints().size() == 3 && big.hints().stream().allMatch(h -> h.candidate() == TypeScript.Candidate.BIGINT), big);
        var sample = TypeScript.parse(SAMPLE, TypeScript.Mode.TYPED, false);
        check(sample.hints().size() == 3, sample);
        System.out.println("Candidate guards " + sample.hints());
    }

    private static void expectSyntaxError(Context context, Source input) {
        try {
            context.parse(input);
            throw new AssertionError(input);
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError() && Objects.requireNonNull(e.getMessage()).startsWith("SyntaxError: "), e);
        }
    }

    private static void checkSyntaxLocation(Context context, String mime, String text, int line, int column, int index, String token) {
        var source = Source.newBuilder("ts", text, "broken.ts").mimeType(mime).buildLiteral();
        try {
            context.eval(source);
            throw new AssertionError(source);
        } catch (PolyglotException error) {
            check(error.isSyntaxError() && !error.isInternalError(), error);
            check(Objects.requireNonNull(error.getMessage()).startsWith("SyntaxError: broken.ts:" + line + ":" + (column - 1) + " "), error);
            if (text.startsWith("\t")) {
                check(error.getMessage().endsWith(System.lineSeparator() + text + System.lineSeparator() + "\t      ^"), error);
            }
            var section = error.getSourceLocation();
            check(section != null && section.getSource().equals(source), error);
            check(section.getStartLine() == line && section.getStartColumn() == column, section);
            check(section.getCharIndex() == index && section.getCharacters().toString().equals(token), section);
        }
    }

    private static void syntaxLocations(Context context) {
        for (String mime : List.of("application/typescript", "application/typescript+module", "application/typescript+strip", "application/typescript+typed")) {
            checkSyntaxLocation(context, mime, "let ok = 1;\nlet = ;\n", 2, 7, 18, ";");
            String unicode = "let π = 1;\r\n/* 🚀 */ let = ;\n";
            checkSyntaxLocation(context, mime, unicode, 2, 16, unicode.lastIndexOf(';'), ";");
            String tab = "\tlet = ;";
            checkSyntaxLocation(context, mime, tab, 1, 8, tab.indexOf(';'), ";");
            String unfinished = "const a =\n";
            checkSyntaxLocation(context, mime, unfinished, 2, 1, unfinished.length(), "");
        }
    }

    private static void sharedNames(Context context) {
        String code = "const κόσμος = 42; const box = {κόσμος}; box.κόσμος";
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", code, "names.ts").build();
        var statements = OxcProgram.parse(input).root().getBody().getStatements();
        var declaration = ((VarNode) statements.getFirst()).getName();
        var access = (AccessNode) ((ExpressionStatement) statements.getLast()).getExpression();
        check(declaration.getNameTS() == access.getPropertyTS(), "Expected the same spelling to share storage");
        check(declaration.getStart() < access.getStart(), "Each occurrence needs its own source position");
        check(context.eval(oxc(code, "names.ts")).asInt() == 42, code);
        // Aa and BB have the same Java hash. Identical names can also be bound in unrelated scopes.
        String nested = "const Aa = 40; const BB = 2; function add(Aa: number) {return Aa + BB;} add(Aa)";
        check(context.eval(oxc(nested, "collision.ts")).asInt() == 42, nested);
    }

    private static void verifyDirect(Context context) {
        sharedNames(context);
        String text = "/* 🚀 */ const π: number = 20;\nconst extra: number = 1; (π + extra) * 2";
        context.parse(oxc("", "empty.ts"));
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "arithmetic.ts").build();
        var ir = OxcProgram.parse(input);
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(typed.types()), ir.types());
        check(context.eval(oxc(text, "arithmetic.ts")).asInt() == 42, text);
        for (String expr : List.of("1 + 2 * 3", "10 / 4", "3 - 5", "19 % 7", "π + 22", "2.5 * 4", "0 / 0", "0xffffffff + 1")) {
            double expected = context.eval("js", expr).asDouble();
            double actual = context.eval(oxc(expr, "expr.ts")).asDouble();
            check(Double.compare(expected, actual) == 0, expr);
        }
        // These operators use Oxc discriminants and the original token spans.
        for (String expr : List.of("2 ** 3 ** 2", "1 << 7", "-20 >> 2", "-20 >>> 2", "42 | 3", "45 ^ 7", "31 & 15",
                        "1 /* + */ + 41", "40 // +\n+ 2", "40\u00a0+ 2", "41 + /* 🚀 */ 1", "40 + +2", "40 - -2")) {
            double expected = context.eval("js", expr).asDouble();
            check(Double.compare(expected, context.eval(oxc(expr, "operators.ts")).asDouble()) == 0, expr);
        }
        for (String expr : List.of("typeof absent === 'undefined'", "typeof 42 === 'number'", "void(42) === undefined",
                        "'value' in {value: 42}", "[] instanceof Array")) {
            check(context.eval(oxc(expr, "operators.ts")).asBoolean(), expr);
        }
        check(context.eval(oxc("typeof (42 as number) === 'number'", "typeof.ts")).asBoolean(), "erased typeof");
        for (String bad : List.of("const let = 1; let", "const a = 1; const a = 2;", "const a: = 1;", "var ;", "function f(...x, y) {}",
                        "const x: number | = 1;", "'use strict'; delete x", "42 as")) {
            expectSyntaxError(context, oxc(bad, "unsupported.ts"));
        }
        try {
            context.eval(oxc("before; const before: number = 1;", "tdz.ts"));
            throw new AssertionError("Expected a temporal dead zone error");
        } catch (PolyglotException e) {
            check(e.isGuestException() && Objects.requireNonNull(e.getMessage()).contains("ReferenceError"), e);
        }
    }

    private static void verifyEngine(boolean bci) throws IOException {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).build()) {
            syntaxLocations(context);
            verifyDirect(context);
            differential(context);
            check(context.eval("js", "40 + 2").asInt() == 42, "ordinary JS");
            expectSyntaxError(context, Source.newBuilder("js", "const x: number = 42", "plain.js").buildLiteral());
            TemplateTest.run(context);
            NodeFixturesTest.run(context, bci);
            for (var mode : TypeScript.Mode.values()) {
                // Oxc only tokenizes the literal. The ordinary GraalJS parser checks the pattern.
                check(context.eval(source("pattern.ts", "((s: string) => /^a+b$/i.test(s))('Aaab')", mode)).asBoolean(), mode);
                expectSyntaxError(context, source("pattern-error.ts", "const pattern: RegExp = /(/", mode));
                expectSyntaxError(context, source("bad.cts", "export const x = 1;", mode));
                context.eval(source("export.ts", "export const x: number = 42;", mode));
                check(!TypeScript.parse("import type { T } from 'missing';", mode, false).module(), mode);
                for (String code : List.of(
                                "(function() {" + SAMPLE.replace("add(...", "return add(...") + "})()",
                                "(() => { let n = 41\ntype T = number;\n(n += 1); return n; })()",
                                "((x?: number) => x!)(42)",
                                "(() => { function id<T>(x: T): T { return x; } return id<number>(42); })()",
                                "({ x: 42 } satisfies { x: number }).x",
                                "((42 as unknown) as number)",
                                "/* 🚀 */ ((π: number) => π)(42)",
                                "'x as number'.length + 31",
                                "(() => { const v: number = 42; return v; })()")) {
                    check(context.eval(source("test.ts", code, mode)).asInt() == 42, code);
                }
                var wrong = context.eval(source("dynamic.ts", "((x: number): number => x + 1)('4')", mode));
                check(wrong.asString().equals("41"), wrong);
                var module = source("entry.mts", "import type { X } from './absent.mts'; export type T = X; globalThis.answer = 42 as number;", mode);
                context.eval(module);
                check(context.eval("js", "answer").asInt() == 42, module);
                for (String bad : List.of("const let = 1; let", "(() => <any>{x: 42})().x",
                                "function f() { 'use strict' as string; return this; } f()",
                                "function f() { 'use strict' satisfies string; return this; } f()",
                                "function f() { 'use strict'!; return this; } f()",
                                "function f() { <string>'use strict'; return this; } f()",
                                "enum Flag { Yes }", "namespace N { export const a = 1 }",
                                "class X { constructor(public x: number) {} }", "const x: = 42;")) {
                    expectSyntaxError(context, source("bad.ts", bad, mode));
                }
            }
        }
        System.out.println("PASS Oxc AST, strip and typed, js.bci=" + bci);
    }

    // Fixed Cartesian corpus. Include signed zero, non-finite values and large integers.
    private static void differential(Context context) {
        var operators = List.of("+", "-", "*", "/", "%");
        var values = List.of("0", "1", "2.5", "1_000", "0xFFFF_FFFF", "9007199254740993", "1e309", "(0 - 1)");
        int count = 0;
        for (String op : operators) {
            for (String left : values) {
                for (String right : values) {
                    String expr = "(" + left + " " + op + " " + right + ")";
                    double expected = context.eval("js", expr).asDouble();
                    String name = "result" + count++;
                    String text = "const " + name + ": number = " + expr + "; " + name;
                    var ir = oxc(text, "case.ts");
                    double actual = context.eval(ir).asDouble();
                    check(Double.compare(actual, expected) == 0, text + " expected " + expected + " got " + actual);
                }
            }
        }
        System.out.println("PASS " + count + " arithmetic comparisons against GraalJS");
    }

    private static void lazySharedEngine(boolean bci) {
        // Leave the languages unspecified so JS claims the sharing layer before ts is known.
        var source = oxc("((n: number) => n * 2)(globalThis.input)", "twice.ts");
        try (var engine = Engine.newBuilder().useSystemProperties(false).allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).build();
                        var first = Context.newBuilder().engine(engine).build()) {
            first.eval("js", "globalThis.input = 42");
            try (var second = Context.newBuilder().engine(engine).build()) {
                second.eval("js", "globalThis.input = 21");
                check(second.eval(source).asInt() == 42, "lazy TypeScript initialization");
                check(first.eval(source).asInt() == 84, "shared code must use the current realm");
            }
            check(first.eval(oxc("globalThis.input as number", "after.ts")).asInt() == 42, "independent parser workspace");
            check(first.eval("ts", "enum Scale { Twice = 2 } Scale.Twice * globalThis.input").asInt() == 84, "plain TypeScript snippet");
        }
    }

    private static void options(boolean bci) {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.v8-compat", "true").build()) {
            try {
                context.parse(oxc("const bad: = 1", "raw.ts"));
                throw new AssertionError("Invalid TypeScript accepted");
            } catch (PolyglotException error) {
                check(error.isSyntaxError() && Objects.requireNonNull(error.getMessage()).equals("SyntaxError: Unexpected token"), error);
                check(error.getSourceLocation().getStartColumn() == 12, error);
            }
        }
        for (String option : List.of("js.strict", "js.const-as-var", "js.ecmascript-version")) {
            String value = option.equals("js.ecmascript-version") ? "2020" : "true";
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .option("js.bci", Boolean.toString(bci)).option(option, value).build()) {
                expectSyntaxError(context, oxc("const x: number = 1_000; x", "legacy.ts"));
            }
        }
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.ecmascript-version", "2021").build()) {
            check(context.eval(oxc("1_000", "modern.ts")).asInt() == 1000, "ES2021");
        }
    }

    public static void main(String[] args) throws Exception {
        ConfigTest.run();
        DeclarationTest.run();
        BoundaryTest.run();
        verifyFrontend();
        for (boolean bci : List.of(false, true)) {
            lazySharedEngine(bci);
            verifyEngine(bci);
            FunctionTest.run(bci);
            FlowTest.run(bci);
            ModuleTest.run(bci);
            AttributeTest.run(bci);
            GenericsTest.run(bci);
            ExpressionCoverageTest.run(bci);
            EnumTest.run(bci);
            ClassTest.run(bci);
            DecoratorMetadataTest.run(bci);
            TypeHintTest.run(bci);
            ValueHintTest.run(bci);
            JsxTest.run(bci);
            AliasTest.run(bci);
            TypeExportTest.run(bci);
            NamespaceTest.run(bci);
            DeclarationTest.runtime(bci);
            AssertionTest.run(bci);
            ConstructorTest.run(bci);
            ParameterTest.run(bci);
            FunctionExpressionTest.run(bci);
            DestructuringTest.run(bci);
            MixedSpecifierTest.run(bci);
            ConfigImportTest.run(bci);
            ConfigResolutionTest.run(bci);
            ResolutionTest.run(bci);
            CommonJSTest.run(bci);
            AsyncModuleTest.run(bci);
            RequireModuleTest.run(bci);
            options(bci);
        }
        System.out.println("PASS frontend suite");
    }
}
