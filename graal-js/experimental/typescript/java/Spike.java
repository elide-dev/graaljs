package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

public final class Spike {
    private static final String SAMPLE = """
                    type Pair<T> = [T, T];
                    interface Box<T> { value: T }
                    function add(a: number, b: number): number { return a + b; }
                    const box: Box<Pair<number>> = { value: [20, 22] };
                    add(...box.value)
                    """;

    private static Source direct(String text, String name) {
        return Source.newBuilder("ts", text, name).mimeType("application/typescript+ir").buildLiteral();
    }

    private static Source source(String name, String text, TypeScript.Mode mode) {
        String mime = mode == TypeScript.Mode.TYPED ? "application/typescript+typed" : "application/typescript";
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
        var sample = TypeScript.parse(SAMPLE, TypeScript.Mode.TYPED, false);
        check(sample.hints().size() == 3, sample);
        System.out.println("Candidate guards " + sample.hints());
    }

    private static void expectSyntaxError(Context context, Source input) {
        try {
            context.parse(input);
            throw new AssertionError(input);
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    private static void fixtures(Context context, TypeScript.Mode mode) throws IOException {
        String root = System.getenv("NODE_TS_FIXTURES");
        if (root == null) {
            return;
        }
        for (String path : List.of("ts/test-typescript.ts", "ts/test-union-types.ts", "ts/test-import-types.ts",
                        "ts/test-empty-file.ts", "ts/test-export-foo.ts", "mts/test-mts-export-foo.mts",
                        "cts/test-cts-export-foo.cts", "ts/test-commonjs-parsing.ts", "ts/test-whitespacing.ts")) {
            context.parse(source(path, Files.readString(Path.of(root, path)), mode));
        }
        for (String path : List.of("ts/test-enums.ts", "ts/test-namespaces.ts", "ts/test-parameter-properties.ts",
                        "ts/test-experimental-decorators.ts", "ts/test-invalid-syntax.ts")) {
            expectSyntaxError(context, source(path, Files.readString(Path.of(root, path)), mode));
        }
        System.out.println("PASS Node fixture parsing " + mode);
    }

    private static void verifyDirect(Context context) {
        String text = "/* 🚀 */ const π: number = 20;\nconst extra: number = 1; (π + extra) * 2";
        context.parse(direct("", "empty.ts"));
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "direct.ts").build();
        var ir = DirectIR.parse(input);
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(typed.types()), ir.types());
        check(context.eval(direct(text, "direct.ts")).asInt() == 42, text);
        for (String expr : List.of("1 + 2 * 3", "10 / 4", "3 - 5", "19 % 7", "π + 22", "2.5 * 4", "0 / 0", "0xffffffff + 1")) {
            double expected = context.eval("js", expr).asDouble();
            double actual = context.eval(direct(expr, "expr.ts")).asDouble();
            check(Double.compare(expected, actual) == 0, expr);
        }
        for (String bad : List.of("const a = 1; const a = 2;", "const a: = 1;", "let a = 1;", "function f() {}",
                        "export const x = 2;", "const x: string = 1;", "'use strict'; 2", "42 as number")) {
            expectSyntaxError(context, direct(bad, "unsupported.ts"));
        }
        try {
            context.eval(direct("before; const before: number = 1;", "tdz.ts"));
            throw new AssertionError("Expected a temporal dead zone error");
        } catch (PolyglotException e) {
            check(e.isGuestException() && e.getMessage().contains("ReferenceError"), e);
        }
    }

    private static void verifyEngine(boolean bci) throws IOException {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).build()) {
            verifyDirect(context);
            check(context.eval("js", "40 + 2").asInt() == 42, "ordinary JS");
            expectSyntaxError(context, Source.newBuilder("js", "const x: number = 42", "plain.js").buildLiteral());
            for (var mode : TypeScript.Mode.values()) {
                fixtures(context, mode);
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
                for (String bad : List.of("enum Flag { Yes }", "namespace N { export const a = 1 }",
                                "class X { constructor(public x: number) {} }", "const x: = 42;")) {
                    expectSyntaxError(context, source("bad.ts", bad, mode));
                }
            }
        }
        System.out.println("PASS direct IR, strip and typed, js.bci=" + bci);
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            verifyFrontend();
            verifyEngine(false);
            verifyEngine(true);
            return;
        }
        if (args[0].equals("--bench")) {
            ParseBench.run(Boolean.parseBoolean(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            return;
        }
        Path file = Path.of(args[0]);
        TypeScript.Mode mode = args.length == 2 && args[1].equals("--strip") ? TypeScript.Mode.STRIP : TypeScript.Mode.TYPED;
        if (args.length == 2 && args[1].equals("--inspect")) {
            String text = Files.readString(file);
            var program = TypeScript.parse(text, mode, file.toString().endsWith(".mts"));
            for (int i = 0; i < program.types().size(); i++) {
                var node = program.types().get(i);
                System.out.printf("%d parent=%d %s [%d,%d) %s%n", i, node.parent(), node.kind(),
                                node.span().start(), node.span().end(), node.span().text(text));
            }
            program.hints().forEach(System.out::println);
            return;
        }
        try (var context = Context.newBuilder("js", "ts").build()) {
            String text = Files.readString(file);
            String name = file.getFileName().toString();
            var input = args.length == 2 && args[1].equals("--ir") ? direct(text, name) : source(name, text, mode);
            System.out.println(context.eval(input));
        }
    }
}
