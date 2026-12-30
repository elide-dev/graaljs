package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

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
                    let closed = 0;
                    function* closable() {
                        try { yield 42; yield 17; } finally { closed++; }
                    }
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
                    "for (const value of values) value;",
                    "const reads = []; for (let item of values) reads.push(() => item); reads[0]() + reads[1]()",
                    "const keys = []; for (const key in {a: 1, b: 2}) keys.push(() => key); keys[0]() + keys[1]()",
                    "let lhs; for (lhs of [20, 42]) {} lhs",
                    "const target = {}; for (target.k in {a: 1, b: 2}) {} target.k",
                    "let assignedKey; for ({k: assignedKey} of [{k: 42}]) {} assignedKey",
                    "let nestedSum = 0; for (const [n, {x = 2}] of [[40, {}]]) nestedSum = nestedSum + n + x; nestedSum",
                    "let letters = ''; for (const [initial] in {abc: 1, xyz: 2}) letters = letters + initial; letters",
                    "let patternSum = 0; for (let {x} = {x: 0}; x < 3; ++x) patternSum = patternSum + x; patternSum",
                    "function legacyLoop() { for (var k = 42 in {}) {} return k; } legacyLoop()",
                    "function annexBranch() { if (true) function f() { return 42; } return f(); } annexBranch()",
                    "function varBranch() { if (true) var a = 40, b = 2; return a + b; } varBranch()",
                    "for (const item of closable()) break; closed",
                    "try { for (const item of closable()) throw item; } catch (e) {} closed",
                    "function hoistLoop() { for (var v of values) {} return v; } hoistLoop()",
                    "function hoistPattern() { for (var [v] of [[42]]) {} return v; } hoistPattern()",
                    "let tdz; try { for (let values of values) {} } catch (e) { tdz = e.name; } tdz",
                    "let immutable; try { for (const v of values) v = 0; } catch (e) { immutable = e.name; } immutable",
                    "let caught; try { throw 42; } catch (e: unknown) { caught = () => e; } caught()",
                    "let optional = 0; try { throw 'boom'; } catch { optional = 42; } optional",
                    "try { throw {k: [42]}; } catch ({k: [answer]}) { answer }",
                    "try { throw {}; } catch ({first = 40, second = first + 2}) { second }",
                    "let stateAfter = ''; try { throw 'a'; } catch (e) { stateAfter = e; } finally { stateAfter = stateAfter + 'b'; } stateAfter",
                    "function cleanup() { try { return 0; } finally { return 42; } } cleanup()",
                    "try { try { throw 41; } finally { 0; } } catch (e) { e + 1 }",
                    "let trace = ''; for (const n of values) { try { if (n === 20) continue; break; } finally { trace = trace + n; } } trace",
                    "let which = 1; switch (which) { case 1: let which = 42; which; break; default: 0; }",
                    "switch (0) {}",
                    "let cases = 0; switch (3) { case 1: cases++; break; default: cases = 40; case 2: cases = cases + 2; } cases",
                    "let caseTDZ; try { switch (1) { case 0: let x = 42; case 1: x; } } catch (e) { caseTDZ = e.name; } caseTDZ",
                    "let callsToSwitch = 0; switch (++callsToSwitch) { case 1: break; case unreachable(): break; } callsToSwitch",
                    "let escaped = 0; exit: try { escaped = 40; break exit; } finally { escaped = escaped + 2; } escaped",
                    "let labels = 0; outer: for (const a of [1, 2]) { for (const b of [1, 2]) { labels++; continue outer; } } labels",
                    "let switched = 0; for (const n of [1, 2, 3]) { switch (n) { case 2: continue; default: break; } switched = switched + n; } switched",
                    "label: { debugger; break label; unreachable(); } 42",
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
        String reference = code.replace(": number", "").replace(": boolean", "").replace(": string", "").replace(": unknown", "").replace(": any", "");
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
            if (!e.isGuestException() || e.isSyntaxError() || !Objects.requireNonNull(e.getMessage()).contains("TypeError")) {
                throw new AssertionError(source.getCharacters().toString(), e);
            }
        }
    }

    private static void checkMetadata() {
        checkMetadata(TYPED_ARROW);
        checkMetadata("/* 🚀 */ try { throw 42; } catch (π: unknown) { switch (π) { case 42: const x: number = 1; break; } }");
        checkMetadata("for (const k of [20, 22]) { const read = (): number => k; }");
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
            throw new AssertionError("Flow metadata expected " + expected + " got " + actual);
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
        checkAsyncIteration(bci);
        checkResources(bci);
        comparePrograms(bci, false);
        if (!bci) {
            comparePrograms(false, true);
        }
    }

    private static Context resourceContext(boolean bci, boolean enabled) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci))
                        .option("js.explicit-resource-management", Boolean.toString(enabled))
                        .option("js.esm-eval-returns-exports", "true").build();
    }

    private static void checkResources(boolean bci) {
        String prelude = """
                        const trace = [];
                        const resource = n => ({ n, [Symbol.dispose]() { trace.push(n); } });
                        const asyncResource = n => ({ n, async [Symbol.asyncDispose]() { await 0; trace.push(n); } });
                        """;
        try (var ts = resourceContext(bci, false)) {
            rejects(ts, "{ using x = null; }");
            rejects(ts, "async function disabled() { await using x = null; }");
            rejects(ts, "for (using x of []) {}");
        }
        try (var js = resourceContext(bci, true); var ts = resourceContext(bci, true)) {
            js.eval("js", prelude);
            ts.eval("js", prelude);
            checkMetadata("/* 🚀 */ { using π: any = resource(42); π.n; }");
            for (String code : List.of(
                            "{ using x: any = resource(1), y = resource(2); x.n + y.n; }",
                            "function early() { using x = resource(3); return x.n; } early()",
                            "const arrow = () => { using x = resource(4); return x.n; }; arrow()",
                            "try { using x = resource(5); throw x.n; } catch (n) { n }",
                            "for (using x = resource(6);;) { break; } trace.join(',')",
                            "for (using x of [resource(7), resource(8)]) { if (x.n === 7) continue; break; } trace.join(',')")) {
                compare(js, ts, code);
            }
            if (!"2,1,3,4,5,6,7,8".equals(ts.eval("js", "trace.join(',')").asString())) {
                throw new AssertionError("Synchronous resource disposal order");
            }
            for (String invalid : List.of("{ using x; }", "{ using {x} = resource(1); }", "for (using x in {}) {}",
                            "switch (1) { case 1: using x = null; }", "function sync() { await using x = null; }")) {
                rejects(ts, invalid);
            }
            var source = Source.newBuilder("ts", """
                            await using finalResource: any = asyncResource(12);
                            async function run() {
                                await using last = asyncResource(11);
                                for await (await using item of [asyncResource(9), asyncResource(10)]) {
                                    if (item.n === 9) continue;
                                    break;
                                }
                                return 42;
                            }
                            export default await run();
                            """, "resources.mts").mimeType("application/typescript").buildLiteral();
            int answer = ts.eval(source).getMember("default").asInt();
            String order = ts.eval("js", "trace.join(',')").asString();
            if (answer != 42 || !"2,1,3,4,5,6,7,8,9,10,11,12".equals(order)) {
                throw new AssertionError("Asynchronous resource disposal order " + order);
            }
        }
    }

    private static void checkAsyncIteration(boolean bci) {
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            var source = Source.newBuilder("ts", """
                            let total: number = 0;
                            for await (const n of [Promise.resolve(20), 22]) total = total + n;
                            export default total;
                            """, "iteration.mts").mimeType("application/typescript").buildLiteral();
            if (ts.eval(source).getMember("default").asInt() != 42) {
                throw new AssertionError("Top-level async iteration did not settle");
            }
            ts.eval(typescript("""
                            async function collect() {
                                const captured = [];
                                for await (const {n} of [{n: 20}, {n: 22}]) captured.push(() => n);
                                return captured[0]() + captured[1]();
                            }
                            collect().then(n => { globalThis.collected = n; });
                            """));
            if (ts.eval("js", "globalThis.collected").asInt() != 42) {
                throw new AssertionError("Async iteration lost per-iteration captures");
            }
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
            for (String code : List.of("break;", "continue;", "while (false) { const invalid = () => { break; }; }",
                            "switch (0) { case 0: continue; }", "switch (1) { default: break; default: break; }",
                            "switch (1) { case 1: const fail = () => { break; }; }", "switch (0) { case 0: let x; case 1: let x; }",
                            "noLoop: { continue noLoop; }", "while (false) break missing;", "label: label: while (false) {}",
                            "try {}", "try {} catch (a = 1) {}", "try {} catch (e) { let e; }",
                            "'use strict'; for (var k = 1 in {}) {}", "for (var n = 0 of []) {}",
                            "for (let x = 0 of values) {}", "for (const a, b in values) {}", "function sync() { for await (const v of []) {} }",
                            "while (false) { return 1; }", "if (true) let invalid = 1;")) {
                rejects(ts, code);
            }
            System.out.println("PASS " + count + " flow, comparison, arrow and property comparisons, js.bci=" + bci + ", lazy=" + lazy);
        }
    }
}
