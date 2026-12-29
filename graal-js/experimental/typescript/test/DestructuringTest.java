package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Compare direct object bindings with GraalJS's own parser in a separate realm. */
final class DestructuringTest {
    private static final String PRELUDE = """
                    const trace = [];
                    function provide() {
                        trace.push('rhs');
                        let reads = 0;
                        const source = {
                            get first() {
                                trace.push(this === source ? 'first' : 'wrong');
                                return 20 + reads++;
                            }
                        };
                        return Object.setPrototypeOf(source, {
                            get inherited() {
                                trace.push(this === source ? 'inherited' : 'wrong');
                                return 1;
                            }
                        });
                    }
                    function observe(read) {
                        return { first: 40, get second() { return read() + 2; } };
                    }
                    const sentinel = {};
                    const abrupt = {
                        get before() { trace.push('before'); return 0; },
                        get stop() { trace.push('stop'); throw sentinel; },
                        get after() { trace.push('after'); return 1; }
                    };
                    function catchesOriginal(action) {
                        try { action(); } catch (e) { return e === sentinel; }
                        return false;
                    }
                    """;
    private static final String UNICODE = "/* 🚀 */ const { π: left, 右 }: Pair<number> = { π: 20, 右: 22 }; left + 右";
    private static final String MODULE = """
                    export const { left: one, right }: Pair<number> = {left: 20, right: 22};
                    export let { answer: total } = {answer: one + right};
                    export function bump() { return ++total; }
                    """;

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Source direct(String text) {
        return Source.newBuilder("ts", text, "destructuring.ts").mimeType("application/typescript+ir").buildLiteral();
    }

    private static void metadata() {
        for (String text : List.of(UNICODE, MODULE,
                        "let { value: n }: {value: number} = {value: 42}; n",
                        "const { f }: { f: (x: number) => number } = {f: (x: number) => x}; f(42)")) {
            var source = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "bindings.ts").build();
            var types = DirectIR.parse(source).types();
            var expected = TypeScript.parse(text, TypeScript.Mode.TYPED, false).types();
            check(!types.isEmpty() && types.equals(expected), text + " expected " + expected + " got " + types);
            var first = types.getFirst();
            check(first.parent() == -1 && first.ownerKind().equals("VariableDeclarator"), first);
            if (text.equals(UNICODE)) {
                check(first.owner().text(text).equals("{ π: left, 右 }: Pair<number> = { π: 20, 右: 22 }"), first.owner());
                check(first.span().text(text).equals(": Pair<number>"), first.span());
            }
        }
    }

    private static void expectFailure(Context context, Source source, String kind) {
        try {
            context.eval(source);
            throw new AssertionError("Expected " + kind + " for " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isSyntaxError() && e.getMessage().contains(kind), e);
        }
    }

    private static void compareFailure(Context ts, Context js, String text, String kind) {
        expectFailure(js, Source.newBuilder("js", text, "bindings.js").buildLiteral(), kind);
        expectFailure(ts, direct(text), kind);
    }

    private static void compare(Context ts, Context js, String text, String javascript) {
        int expected = js.eval("js", javascript).asInt();
        int actual = ts.eval(direct(text)).asInt();
        check(expected == 42 && actual == expected, text + " expected " + expected + " got " + actual);
    }

    private static void scripts(boolean bci, boolean lazy) {
        try (var js = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build();
                        var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build()) {
            js.eval("js", PRELUDE);
            ts.eval("js", PRELUDE);
            compare(ts, js, UNICODE, UNICODE.replace(": Pair<number>", ""));
            compare(ts, js, "let { value: n }: {value: number} = {value: 41}; ++n", "let {value: n} = {value: 41}; ++n");
            for (String text : List.of(
                            "const { first, inherited: middle, first: again, } = provide(); first + middle + again",
                            "const { missing: absent } = {}; absent === undefined ? 42 : 0",
                            "const { length } = 'abc'; length * 14",
                            "function nested(x) { { const { value: x } = {value: 20}; if (x !== 20) return 0; } return x; } nested(42)",
                            "const read = obj => { const {x, y: z} = obj; return x + z; }; read({x: 20, y: 22})",
                            "const count = obj => { let {value: current} = obj; return () => ++current; }; const next = count({value: 40}); next(); next()",
                            "function order() { const { first, second } = observe(() => first); return second; } order()",
                            "catchesOriginal(() => { const {before, stop, after} = abrupt; }) ? 42 : 0")) {
                compare(ts, js, text, text);
            }
            for (var context : List.of(ts, js)) {
                String trace = context.eval("js", "trace.join(',')").asString();
                check(trace.equals("rhs,first,inherited,first,before,stop"), trace);
            }
            compareFailure(ts, js, "function tdz() { const { value: n } = n; } tdz()", "ReferenceError");
            compareFailure(ts, js, "function early() { let { first, second } = observe(() => second); } early()", "ReferenceError");
            compareFailure(ts, js, "function fixed() { const { x } = {x: 1}; x = 2; } fixed()", "TypeError");
            compareFailure(ts, js, "function nil() { const { x } = null; } nil()", "TypeError");
            compareFailure(ts, js, "function unset() { let { x } = undefined; } unset()", "TypeError");
            for (String text : List.of("const { x: dup, y: dup } = obj;", "let { x };", "const { x = 1 } = obj;",
                            "const { x: { y } } = obj;", "const { ...rest } = obj;", "const { [key]: x } = obj;",
                            "for (let {x} = {x: 0}; x < 1; ++x) {}", "for (const {x}: Pair = obj; x; ) {}",
                            "const [x] = arr;", "({ x } = obj);", "function f({ x }) { return x; }")) {
                try {
                    ts.parse(direct(text));
                    throw new AssertionError("Expected a syntax error for " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
    }

    static void run(boolean bci) {
        metadata();
        scripts(bci, false);
        if (!bci) {
            scripts(false, true);
        }
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            var ns = ts.eval(direct(MODULE));
            check(ns.getMemberKeys().equals(Set.of("one", "right", "total", "bump")), ns.getMemberKeys());
            check(ns.getMember("total").asInt() == 42 && ns.invokeMember("bump").asInt() == 43 && ns.getMember("total").asInt() == 43, ns);
            var awaited = ts.eval(direct("const { default: answer } = await Promise.resolve({default: 42}); export { answer };"));
            check(awaited.getMember("answer").asInt() == 42, awaited);
        }
        System.out.println("PASS flat object bindings, evaluation order, TDZ, capture and live exports, js.bci=" + bci);
    }
}
