package com.oracle.truffle.js.typescript;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/** Run the same programs through GraalJS's own parser and the Oxc TypeScript frontend. */
final class FlowTest {
    // Each realm gets its own initial objects so writes and call order are observable.
    private static final String PRELUDE = """
                    const key = 'plus';
                    const box = { base: 40, plus(n) { return this.base + n; }, nested: { value: 42 }, π: 2 };
                    const values = [20, 22];
                    let order = 0;
                    function receiver() { order = order * 10 + 1; return box; }
                    function method() { order = order * 10 + 2; return key; }
                    function argument() { order = order * 10 + 3; return 2; }
                    function unreachable() { throw new Error('unexpected evaluation'); }
                    """;

    private static final String TYPED_ARROW = """
                    /* 🚀 */ const scale = (π: number, flag: boolean): number => flag ? π * 2 : π;
                    scale(21, true)
                    """;

    private static final List<String> PROGRAMS = List.of(
                    TYPED_ARROW,
                    "const data = { name: 'item', items: [20, 22] }; data.items[0] + data.items[1]",
                    "const π = 42; const record = { π }; record.π",
                    "const math = { twice: (n: number) => n * 2 }; math.twice(21)",
                    "math.twice.name === 'twice'",
                    "[1, 2, 3].map((x: number) => x * 2).reduce((a, b) => a + b, 0)",
                    "let state = { n: 0 }; state.n = 42; state.n",
                    "function getter() { return () => this.value; } const holder = { value: 42, getter }; holder.getter()()",
                    "const entries = []; for (let index = 0; index < 4; index++) entries.push(() => index); entries[1]() + entries[2]()",
                    "const named = (x => x); named.name === 'named'",
                    "let assigned; assigned = x => x + 1; assigned.name === 'assigned'",
                    "function bind() { return () => () => this.base; } box.bind = bind; const fetch = box.bind(); fetch()()",
                    "this === (() => this)()",
                    "let stable = 0; do { stable++; } while (stable < 4); stable",
                    "let total = 0; for (let j: number = 0; j < 8; j++) { if (j === 2) continue; if (j === 6) break; total = total + j; } total",
                    "let ix; for (ix = 3; ix > 0; --ix) ; ix",
                    "let stop = 0; for (;;) { if (++stop === 3) break; } stop",
                    "let a; let b; for (let k = 0; k < 2; ++k) { if (k) b = () => k; else a = () => k; } a() * 10 + b()",
                    "let captured; for (const n: number = 42;;) { captured = () => n; break; } captured()",
                    "let turns = 0; do if (++turns < 2) continue; else break; while (true); turns",
                    "let steps = 0; for (; steps < 3; ++steps) while (true) break; steps",
                    "let doCount = 0; do doCount = doCount + 1; while (false); doCount",
                    "let post = 7; post-- + ++post",
                    "let outer = 0; while (outer < 10) { outer++; if (outer < 4) continue; break; } outer",
                    "let emptyLoop = 0; for (; emptyLoop < 5;) emptyLoop++; emptyLoop",
                    "const fib = (n: number): number => n < 2 ? n : fib(n - 1) + fib(n - 2); fib(9)",
                    "function abs(n) { if (n < 0) return -n; return +n; } abs(-42)",
                    "0 ?? unreachable()",
                    "null ?? 42",
                    "undefined ?? 42",
                    "~1",
                    "box['plus'](2)",
                    "box.extra = values[1]; box.extra",
                    "values[0] = 21; values[0] * 2",
                    "box['π'] = 3; box.π",
                    "('🚀' + 'π').length",
                    "const label = { text: 'π🚀' }; label.text",
                    "const empty = () => ''; empty()",
                    "const reflect = x => x + 1; reflect.toString()",
                    "const stringify = (s: string): string => s + '!'; stringify('ready') === 'ready!'",
                    "let captures = 9; const close = () => { const inner = () => captures; return inner; }; close()()",
                    "function failIf(n) { if (!n) throw 1; return n; } failIf(42)",
                    "if (true) 42; else unreachable();",
                    "if (false) unreachable(); else { const answer = 42; answer; }",
                    "let x = 0; if (true) if (false) x = 1; else x = 42; x",
                    "function choose(n: number) { if (n < 1) return 0; else if (n === 1) return 1; return 2; } choose(1)",
                    "function branch(n) { if (n) { let n = 42; return n; } else { return 0; } } branch(1)",
                    "let tick = 0; while (tick < 5) tick = tick + 1; tick",
                    "let sum = 0; let i = 0; while (i < 6) { i = i + 1; const n = i; sum = sum + n; } sum",
                    "function early(n) { while (n > 0) { n = n - 1; if (n === 1) return 42; } return 0; } early(3)",
                    "let zero = 0; while (false) zero = unreachable(); zero",
                    "true ? 42 : unreachable()",
                    "false ? unreachable() : false ? unreachable() : 42",
                    "let hits = 0; false && (hits = 1); true || (hits = 2); hits",
                    "let calls = 0; true && (calls = calls + 1); false || (calls = calls + 2); calls",
                    "null && unreachable()",
                    "0 || 42",
                    "42 && 7",
                    "!!(null || 42)",
                    "!false && !0 && !null && !true === false",
                    "box.nested.value",
                    "box.base + box.π",
                    "values[0] + values[2 - 1]",
                    "box.plus(2)",
                    "(box.plus)(2)",
                    "box[key](2)",
                    "receiver()[method()](argument()) + order",
                    "box.missing === undefined",
                    "const asyncIdentity = async x => x; asyncIdentity.constructor.name",
                    "(async () => { await 1; return 42; })().constructor.name",
                    "const inc = n => n + 1; inc(41)",
                    "((n: number): number => { let y = n * 2; return y; })(21)",
                    "const make = (base: number) => (delta: number) => base + delta; make(40)(2)",
                    "const apply = (fn, arg) => fn(arg); apply(n => n + 2, 40)",
                    "const count = (seed: number) => () => { seed = seed + 1; return seed; }; const counter = count(40); counter(); counter()",
                    "const positive = (n: number): boolean => n > 0; positive(42)",
                    "const shadow = (n: number) => { if (n > 0) { let n = 42; return n; } return 0; }; shadow(1)",
                    // A nested arrow body starts a new function scope inside the enclosing expression.
                    "20 + ((value: number) => value * 2)(11)",
                    "function combine(a, fn, b) { return fn(a) + b; } combine(10, x => { return x * 2; }, 22)",
                    "const pick = (flag: boolean) => flag ? (x => x) : (x => x + 2); pick(false)(40)");

    private static Source typescript(String code) {
        return Source.newBuilder("ts", code, "flow.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void compare(Context js, Context ts, String code) {
        // The fixture corpus uses only these annotation forms. Keep the oracle independent of strip mode.
        String reference = code.replace(": number", "").replace(": boolean", "").replace(": string", "");
        Value expected = js.eval("js", reference);
        Value actual;
        try {
            actual = ts.eval(typescript(code));
        } catch (PolyglotException e) {
            throw new AssertionError(code, e);
        }
        boolean equal = expected.isNumber() && actual.isNumber() && Double.compare(expected.asDouble(), actual.asDouble()) == 0 ||
                        expected.isBoolean() && actual.isBoolean() && expected.asBoolean() == actual.asBoolean() ||
                        expected.isString() && actual.isString() && expected.asString().equals(actual.asString()) ||
                        expected.isNull() && actual.isNull() && expected.toString().equals(actual.toString());
        if (!equal) {
            throw new AssertionError(code + " expected " + expected + " got " + actual);
        }
    }

    private static void rejects(Context ts, String code) {
        try {
            ts.parse(typescript(code));
            throw new AssertionError("Expected a TypeScript syntax error for " + code);
        } catch (PolyglotException e) {
            if (!e.isSyntaxError() || e.isInternalError()) {
                throw new AssertionError(code, e);
            }
        }
    }

    private static void expectTypeError(Context context, Source source) {
        try {
            context.eval(source);
            throw new AssertionError("Expected a TypeError for " + source.getCharacters());
        } catch (PolyglotException e) {
            if (!e.isGuestException() || e.isSyntaxError() || !e.getMessage().contains("TypeError")) {
                throw new AssertionError(source.getCharacters().toString(), e);
            }
        }
    }

    private static void checkMetadata() {
        checkMetadata(TYPED_ARROW);
        checkMetadata("/* 🚀 */ const label = async (π: string): Promise /* π */ < string > => await π;");
        checkMetadata("const flag = async (): Promise<boolean> => { return await true; };");
        checkMetadata("const copy = async <T,>(π: T): Promise<T> => await π; copy<string>('ok');");
        checkMetadata("const keep = <T extends {id: number}>(x: T): T => x; keep<{id: number}>({id: 42});");
        checkMetadata("const fn: number = (x: number): number => x; fn(42)");
        checkMetadata("let a: number = 0; for (let i: number = 0; i < 2; i++) a = a + i;");
    }

    private static void checkMetadata(String code) {
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", code, "flow.ts").build();
        var expected = TypeScript.parse(code, TypeScript.Mode.TYPED, false).types();
        var actual = OxcProgram.parse(input).types();
        if (actual.isEmpty() || !actual.equals(expected)) {
            throw new AssertionError("Arrow metadata expected " + expected + " got " + actual);
        }
    }

    private static void checkNesting() {
        // Unbraced for bodies bypass statement vectors and can have no expression children.
        // Parse only so this checks the reader's own limit before either Truffle backend runs.
        String loops = "for (;;) ".repeat(128) + ";";
        OxcProgram.parse(com.oracle.truffle.api.source.Source.newBuilder("ts", loops, "depth.ts").build());
        for (String source : List.of("for (;;) " + loops, "if (true) ".repeat(129) + ";", "const deepArrow = " + "() => ".repeat(129) + "42;")) {
            var input = com.oracle.truffle.api.source.Source.newBuilder("ts", source, "depth.ts").build();
            BoundaryTest.rejects(TypeScriptSyntaxError.class, () -> OxcProgram.parse(input));
        }
    }

    static void run(boolean bci) {
        checkMetadata();
        checkNesting();
        comparePrograms(bci, false);
        if (!bci) {
            comparePrograms(false, true);
        }
    }

    private static void comparePrograms(boolean bci, boolean lazy) {
        try (var js = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build();
                        var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build()) {
            js.eval("js", PRELUDE);
            ts.eval("js", PRELUDE);
            for (String code : PROGRAMS) {
                compare(js, ts, code);
            }
            int count = PROGRAMS.size();
            for (String op : List.of("<", "<=", ">", ">=", "==", "!=", "===", "!==")) {
                for (String pair : List.of("1 %s 2", "2 %s 1", "1 %s 1", "false %s 0", "null %s undefined", "NaN %s NaN")) {
                    compare(js, ts, pair.formatted(op));
                    count++;
                }
            }
            for (String code : List.of("null.value", "box.missing(1)", "values[0]()")) {
                expectTypeError(js, Source.newBuilder("js", code, "reference.js").buildLiteral());
                expectTypeError(ts, typescript(code));
            }
            try {
                ts.eval(typescript("failIf(0)"));
                throw new AssertionError("throw was ignored");
            } catch (PolyglotException e) {
                if (!e.isGuestException() || e.getGuestObject().asInt() != 1) {
                    throw new AssertionError(e);
                }
            }
            for (String code : List.of("[1,,2]", "[...values]", "({ ...box })", "({ __proto__: box })",
                            "break;", "continue;", "while (false) { const invalid = () => { break; }; }",
                            "box?.base", "box.plus?.(1)", "box.base++", "({ get x() { return 1; } })",
                            "for (const value of values) value;",
                            "async (x = 1) => x", "(x = 1) => x", "(...xs) => xs", "({x}) => x",
                            "while (false) { return 1; }", "if (true) let invalid = 1;")) {
                rejects(ts, code);
            }
            System.out.println("PASS " + count + " flow, comparison, arrow and property comparisons, js.bci=" + bci + ", lazy=" + lazy);
        }
    }
}
