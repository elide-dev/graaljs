package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.VarNode;

/** An expression's local name is distinct from its inferred display name and its enclosing binding. */
final class FunctionExpressionTest {
    private static final String NAMED = "function σ<T>(this: {value: T}, π: T, fallback?: T): T {\r\n    return π ?? fallback ?? this.value;\r\n}";
    private static final String ANONYMOUS = "function (x: number, y?: number): number { return x + (y ?? 1); }";
    private static final String TYPED = "/* 🚀 */ const choose = " + NAMED + ";\r\nconst add = " + ANONYMOUS + ";\r\n" +
                    "choose.name === 'σ' && choose.length === 2 && choose.call({value: 42}, undefined) === 42 && " +
                    "add.name === 'add' && add.length === 2 && add(41) === 42";
    private static final List<String> SCRIPTS = List.of(
                    TYPED,
                    """
                    let factorial = function loop(n: number): number { return n ? n * loop(n - 1) : 1; };
                    const original = factorial;
                    factorial = null;
                    original.name === 'loop' && original(5) === 120
                    """,
                    """
                    const outside = 11;
                    const factory = function outside() { return () => outside; };
                    const saved = factory();
                    saved() === factory && outside === 11
                    """,
                    "const byParam = function shadow(shadow: number) { return shadow; }; byParam(42) === 42",
                    "const byBody = function local() { let local = 42; return local; }; byBody() === 42",
                    "const byHoist = function inner() { return inner(); function inner() { return 42; } }; byHoist() === 42",
                    "const noName = (function () { return function () { return 42; }; })(); noName.name === '' && noName() === 42",
                    "let assigned; assigned = function () { return 42; }; assigned.name === 'assigned' && assigned() === 42",
                    """
                    const target = {
                        base: 40,
                        nested: { read: function named() { return named; } },
                        plus: function (n: number) { return () => this.base + n; }
                    };
                    target.nested.read.name === 'named' && target.nested.read() === target.nested.read &&
                        target.plus.name === 'plus' && target.plus(2).call({base: 0}) === 42
                    """,
                    """
                    const build = function (seed: number) {
                        return function next() { seed++; return {value: seed, next}; };
                    };
                    const advance = build(40);
                    const first = advance();
                    first.next === advance && first.next().value === 42 && build(0)().value === 1
                    """,
                    "new (function Box(x: number) { this.value = x; })(42).value === 42",
                    "const ignoreWrite = function self() { self = 7; return self; }; ignoreWrite() === ignoreWrite");
    private static final String ASYNC = """
                    const recursive = async function countdown(n: number): Promise<number> {
                        return n ? 1 + await countdown(n - 1) : 40;
                    };
                    const anonymous = async function <T>(value: T): Promise<T> { return await value; };
                    export const result = await anonymous<number>(await recursive(2));
                    export const names = recursive.name === 'countdown' && anonymous.name === 'anonymous';
                    export const arity = recursive.length + anonymous.length;
                    """;

    private static void check(boolean result, Object detail) {
        if (!result) {
            throw new AssertionError(detail);
        }
    }

    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "expressions.ts").mimeType("application/typescript").buildLiteral();
    }

    private static String compareMetadata(String text) {
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "expressions.ts").build();
        var ir = OxcProgram.parse(input);
        var reference = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(reference.types()), "Oxc types " + ir.types() + " expected " + reference.types());
        if (text.equals(TYPED)) {
            var statements = ir.root().getBody().getStatements();
            for (int i = 0; i < 2; i++) {
                var fn = (FunctionNode) ((VarNode) statements.get(i)).getInit();
                var source = i == 0 ? NAMED : ANONYMOUS;
                check(!Objects.requireNonNull(fn).isDeclared() && fn.isNamedFunctionExpression() == (i == 0) && fn.isAnonymous() == (i == 1), fn);
                check(text.substring(fn.getStart(), fn.getFinish()).equals(source), fn);
                check(ir.types().stream().anyMatch(type -> type.ownerKind().equals("Function") && type.owner().text(text).equals(source)), source);
            }
        }
        return reference.javascript();
    }

    private static void failure(Context ts, String text, String kind) {
        try {
            ts.eval(oxc(text));
            throw new AssertionError("Expected " + kind + " for " + text);
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isSyntaxError() && Objects.requireNonNull(e.getMessage()).contains(kind), e);
        }
    }

    private static void compare(boolean bci, boolean lazy) {
        try (var js = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build();
                        var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.esm-eval-returns-exports", "true")
                                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build()) {
            for (String text : SCRIPTS) {
                check(js.eval("js", compareMetadata(text)).asBoolean(), text);
                check(ts.eval(oxc(text)).asBoolean(), text);
            }
            check(ts.eval("js", "choose.toString()").asString().equals(NAMED), NAMED);
            check(ts.eval("js", "add.toString()").asString().equals(ANONYMOUS), ANONYMOUS);
            check(ts.eval("js", "typeof loop === 'undefined' && typeof σ === 'undefined' && typeof named === 'undefined'").asBoolean(), "leaked local name");
            compareMetadata(ASYNC);
            var exports = ts.eval(oxc(ASYNC));
            check(exports.getMember("result").asInt() == 42 && exports.getMember("names").asBoolean() && exports.getMember("arity").asInt() == 2, exports);
            failure(ts, "(function hidden() {})(); hidden", "ReferenceError");
            failure(ts, "(function tdz() { return tdz; let tdz = 1; })()", "ReferenceError");
            failure(ts, "export const write = function strictSelf() { strictSelf = 7; }; write()", "TypeError");
            for (String invalid : List.of("const f = function* (a = yield 1) {}", "const f = function (x = ) {}",
                            "(function (x) { let x; })", "const f = function (x: ) {}")) {
                try {
                    ts.parse(oxc(invalid));
                    throw new AssertionError("Unexpected Oxc support for " + invalid);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS function expression names, captures, metadata and execution, js.bci=" + bci + ", lazy=" + lazy);
    }

    static void run(boolean bci) {
        compare(bci, false);
        if (!bci) {
            compare(false, true);
        }
    }
}
