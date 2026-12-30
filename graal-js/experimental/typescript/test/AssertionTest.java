package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.IdentNode;

/** Type assertions preserve the runtime expression, even when textual erasure would change its parse. */
final class AssertionTest {
    private static final String PRELUDE = """
                    let order = 0;
                    const box = { base: 40, plus(n) { return this.base + n; } };
                    function receiver() { order = order * 10 + 1; return box; }
                    function key() { order = order * 10 + 2; return 'plus'; }
                    function argument() { order = order * 10 + 3; return 2; }
                    """;

    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "assertions.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static OxcProgram parse(String text) {
        return OxcProgram.parse(com.oracle.truffle.api.source.Source.newBuilder("ts", text, "assertions.ts").build());
    }

    private static void metadata() {
        for (String text : List.of(
                        "const result = (<Wrapper<Ready>>(run<Ready>(π! as Ready))) satisfies Readonly<Wrapper<Ready>>;",
                        "const keep = <T,>(π: T): T => π! as T;",
                        "const example = value => <number>(value as unknown);",
                        "const r = obj.get!<number>(arg() as const) satisfies number;",
                        "const f = (x => x + 1) as (x: number) => number; f(41)",
                        "const x = 42 as {}; const y = <[]>(x);",
                        "const value = < /* π */ number /* 🚀 */ > 42;",
                        "const p = obj![name!]!;")) {
            var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
            var actual = parse(text).types();
            check(actual.equals(typed.types()), text + " expected " + typed.types() + " got " + actual);
            check(typed.hints().isEmpty(), typed.hints());
        }
        String expression = "<Box<T>>(π! as unknown) satisfies number";
        String text = "/* 🚀 */ " + expression + ";";
        var ir = parse(text);
        var node = ((ExpressionStatement) ir.root().getBody().getStatements().getFirst()).getExpression();
        check(node instanceof IdentNode && text.substring(node.getStart(), node.getFinish()).equals(expression), node);
        check(text.substring(node.getStartWithoutParens(), node.getFinishWithoutParens()).equals("π"), node);
        var roots = ir.types().stream().filter(type -> type.parent() == -1).toList();
        check(roots.stream().map(TypeScript.TypeNode::ownerKind).toList().equals(
                        List.of("TSTypeAssertion", "TSAsExpression", "TSSatisfiesExpression")), roots);
        check(roots.get(1).owner().text(text).equals("π! as unknown"), roots);
        check(roots.getLast().owner().text(text).equals(expression), roots);
    }

    private static void compare(Context ts, Context js, String code, String reference) {
        int expected = js.eval("js", reference).asInt();
        int actual = ts.eval(oxc(code)).asInt();
        check(actual == expected, code + " expected " + expected + " got " + actual);
    }

    private static void runtimeError(Context ts, String text, String expected) {
        try {
            ts.eval(oxc(text));
            throw new AssertionError("Expected " + expected + " for " + text);
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isSyntaxError() && Objects.requireNonNull(e.getMessage()).contains(expected), e);
        }
    }

    static void run(boolean bci) {
        metadata();
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                        .option("js.esm-eval-returns-exports", "true").build();
                        var js = Context.newBuilder("js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            ts.eval("js", PRELUDE);
            js.eval("js", PRELUDE);
            compare(ts, js, "(42 as unknown as string) + 1", "42 + 1");
            compare(ts, js, "null! ?? 42", "null ?? 42");
            compare(ts, js, "42 satisfies string", "42");
            compare(ts, js, "42 as import('./absent').Value", "42");
            compare(ts, js, "<string><unknown>42", "42");
            compare(ts, js, "const n: number = <number>(41 as unknown); n! + 1", "const n = 41; n + 1");
            compare(ts, js, "((x: number) => <number>(x as unknown))(42)", "(x => x)(42)");
            compare(ts, js, "(40 /* 🚀 */ as /* π */ number) + 2", "40 + 2");
            compare(ts, js, "(box.plus as (n: number) => number)(2)", "(box.plus)(2)");
            compare(ts, js, "(<Fn>box.plus)(2)", "(box.plus)(2)");
            compare(ts, js, "(receiver() satisfies Box)[key()!]!<number>(argument() as const)", "receiver()[key()](argument())");
            compare(ts, js, "order", "order");
            compare(ts, js, "box!.base = 41; box.base! + 1", "box.base = 41; box.base + 1");
            compare(ts, js, "const arr = [21] as const; arr![0]! * 2", "const arr = [21]; arr[0] * 2");
            // Plain erasure could introduce a directive, a block body or a bare return.
            compare(ts, js, "function sloppy(){'use strict' as string; return this;} sloppy() === this ? 42 : 0",
                            "function sloppy(){('use strict'); return this;} sloppy() === this ? 42 : 0");
            compare(ts, js, "const make = () => <{value: number}>{value: 42}; make().value", "const make = () => ({value: 42}); make().value");
            compare(ts, js, "function read(){return <number>\n42;} read()", "function read(){return 42;} read()");
            String arrow = "(π: number) => π as number";
            ts.eval(oxc("const reflect = (" + arrow + ") satisfies (x: number) => number;"));
            check(ts.eval("js", "reflect.name").asString().equals("reflect"), "erased function name");
            check(ts.eval("js", "reflect.toString()").asString().equals(arrow), "erased function source");
            var module = ts.eval(oxc("export default await Promise.resolve(42 as const) as number;"));
            check(module.getMember("default").asInt() == 42, module);
            runtimeError(ts, "null!.value", "TypeError");
            runtimeError(ts, "missing! as number", "ReferenceError");
            for (String text : List.of("1 as", "1 satisfies", "<number>", "value as import('./types').",
                            "obj?.value = 1", "++x?.value", "x as const satisfies")) {
                try {
                    ts.parse(oxc(text));
                    throw new AssertionError("Expected a syntax error for " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS assertion metadata, transparent calls, source ranges and evaluation, js.bci=" + bci);
    }
}
