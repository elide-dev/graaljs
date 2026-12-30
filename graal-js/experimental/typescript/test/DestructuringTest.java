package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.VarNode;

/** Compare Oxc binding and assignment patterns with GraalJS's own parser in a separate realm. */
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
                    function iterator(close) {
                        return {
                            [Symbol.iterator]() { return this; },
                            next() { return {value: undefined, done: false}; },
                            return() { close(); return {}; }
                        };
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

    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "destructuring.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void metadata() {
        for (String text : List.of(UNICODE, MODULE,
                        "let { value: n }: {value: number} = {value: 42}; n",
                        "const { f }: { f: (x: number) => number } = {f: (x: number) => x}; f(42)")) {
            var source = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "bindings.ts").build();
            var types = OxcProgram.parse(source).types();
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

    private static void sourceRanges() {
        String text = "/* 🚀 */ const [ , {π: [左 /* = */ = 42]}, ...尾]: Pair = xs;";
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "range.ts").build();
        var ir = OxcProgram.parse(input);
        var statements = ir.root().getBody().getStatements();
        for (int i = 0; i < 2; i++) {
            var name = ((VarNode) statements.get(i)).getName();
            check(text.substring(name.getStart(), name.getFinish()).equals(i == 0 ? "左" : "尾"), name);
        }
        var assignment = (BinaryNode) ((ExpressionStatement) statements.getLast()).getExpression();
        var elements = ((LiteralNode.ArrayLiteralNode) assignment.getLhs()).getElementExpressions();
        check(elements.size() == 3 && elements.getFirst() == null, elements);
        var object = (ObjectNode) elements.get(1);
        var nested = (LiteralNode.ArrayLiteralNode) object.getElements().getFirst().getValue();
        var init = (BinaryNode) Objects.requireNonNull(nested).getElementExpressions().getFirst();
        check(text.substring(init.getStart(), init.getFinish()).equals("左 /* = */ = 42"), init);
        var rest = elements.getLast();
        check(text.substring(rest.getStart(), rest.getFinish()).equals("...尾"), rest);
        check(ir.types().getFirst().span().text(text).equals(": Pair"), ir.types());
    }

    private static void expectFailure(Context context, Source source, String kind) {
        try {
            context.eval(source);
            throw new AssertionError("Expected " + kind + " for " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isSyntaxError() && Objects.requireNonNull(e.getMessage()).contains(kind), e);
        }
    }

    private static void compareFailure(Context ts, Context js, String text, String kind) {
        expectFailure(js, Source.newBuilder("js", text, "bindings.js").buildLiteral(), kind);
        expectFailure(ts, oxc(text), kind);
    }

    private static void compare(Context ts, Context js, String text, String javascript) {
        int expected = js.eval("js", javascript).asInt();
        int actual = ts.eval(oxc(text)).asInt();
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
            compare(ts, js, "const [ , {π: [左 /* = */ = 40]}, ...尾]: Pair = [0, {π: []}, 2]; 左 + 尾[0]",
                            "const [ , {π: [左 = 40]}, ...尾] = [0, {π: []}, 2]; 左 + 尾[0]");
            compare(ts, js, "let out: number; [out!] = [42]; out", "let out; [out] = [42]; out");
            compare(ts, js, "let fallback: number; [(fallback as number) = 42] = []; fallback", "let fallback; [fallback = 42] = []; fallback");
            compare(ts, js, "let target: number; ({x: target as number} = {x: 42}); target", "let target; ({x: target} = {x: 42}); target");
            for (String body : List.of(
                            "const [a, , b, ...tail] = [19, 0, 21, 2]; return a + b + tail[0];",
                            "const [{a: x, b: y = x + 2} = {a: 20}] = []; return x + y;",
                            "const [first = 40, second = first + 2] = []; return second;",
                            "const [first, ...[next, last]] = [19, 21, 2]; return first + next + last;",
                            "const [head, ...{length}] = [40, 0, 0]; return head + length;",
                            "const {x = 40, ...rest} = {y: 2}; return x + rest.y;",
                            "const {0: first, '1': next, ...rest} = [20, 22]; return first + next + Object.keys(rest).length;",
                            "const {1n: second} = [0, 42]; return second;",
                            "const {1e21: value} = JSON.parse('{\"1e+21\":42}'); return value;",
                            "const {eval: value = 42} = {}; return value;",
                            "const key = 'x'; const {[key]: [n], ...tail} = {x: [20], y: 22}; return n + tail.y + ('x' in tail ? 1 : 0);",
                            "let i = 0; const {[++i]: first = ++i, [++i]: next = ++i} = {}; return next * 10 + first;",
                            "const [name = function() {}] = []; return name.name === 'name' ? 42 : 0;",
                            "const {old: renamed = () => 1} = {}; return renamed.name === 'renamed' ? 42 : 0;",
                            "let count = 0; const [a = ++count, b = ++count] = [null, 42]; return count + b;",
                            "const empty = {}; const {} = empty; const [] = []; return 42;",
                            "let a; let b; [a, b] = [40, 2]; [a, b] = [b, a]; return b + a;",
                            "let a; let rest; ({a = 20, ...rest} = {b: 22}); return a + rest.b;",
                            "const box = {}; [box.value, ...box.tail] = [40, 2]; return box.value + box.tail[0];",
                            "const box = {}; ({['x']: [box[0] = 40], ...box.tail} = {x: [], y: 2}); return box[0] + box.tail.y;",
                            "let obj; const key = Symbol(); const source = {}; source[key] = 42; ({[key]: obj} = source); return obj;",
                            "const arr = [42]; let x; return ([x] = arr) === arr ? x : 0;",
                            "let closed = 0; const [x = 41] = iterator(() => ++closed); return x + closed;",
                            "let closed = 0; const ok = catchesOriginal(() => { const [x = abrupt.stop] = iterator(() => ++closed); }); return ok ? 41 + closed : 0;")) {
                String source = "(() => { " + body + " })()";
                compare(ts, js, source, source);
            }
            for (var context : List.of(ts, js)) {
                check(context.eval("js", "trace.join(',')").asString().equals("rhs,first,inherited,first,before,stop,stop"), "abrupt iterator close");
            }
            compareFailure(ts, js, "function later() { const [x = y, y = 42] = []; } later()", "ReferenceError");
            compareFailure(ts, js, "function nestedNil() { const [{x}] = [null]; } nestedNil()", "TypeError");
            compareFailure(ts, js, "function frozen() { const x = 1; [x] = [42]; } frozen()", "TypeError");
            for (String text : List.of("const { x: dup, y: dup } = obj;", "let { x };", "const [a, a] = arr;",
                            "const [...x, y] = arr;", "const [...x = []] = arr;", "const { ...rest, x } = obj;",
                            "const " + "[".repeat(136) + "x" + "]".repeat(136) + " = [];", "const {x: a.b} = obj;", "let { [{}] } = obj;", "([1] = arr);", "({x: 1} = obj);")) {
                try {
                    ts.parse(oxc(text));
                    throw new AssertionError("Expected a syntax error for " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
    }

    static void run(boolean bci) {
        metadata();
        sourceRanges();
        scripts(bci, false);
        if (!bci) {
            scripts(false, true);
        }
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            var ns = ts.eval(oxc(MODULE));
            check(ns.getMemberKeys().equals(Set.of("one", "right", "total", "bump")), ns.getMemberKeys());
            check(ns.getMember("total").asInt() == 42 && ns.invokeMember("bump").asInt() == 43 && ns.getMember("total").asInt() == 43, ns);
            var nested = ts.eval(oxc("export const [{left: one, right = one + 2, ...other}, ...tail]: Pair = [{left: 20}, 2];"));
            check(nested.getMemberKeys().equals(Set.of("one", "right", "other", "tail")), nested.getMemberKeys());
            check(nested.getMember("one").asInt() + nested.getMember("right").asInt() == 42, nested);
            check(nested.getMember("tail").getArrayElement(0).asInt() == 2 && nested.getMember("other").getMemberKeys().isEmpty(), nested);
            var computed = ts.eval(oxc("""
                            export let count = 0;
                            export const { [++count]: [, answer = ++count + 40, ...tail], ...other } = {1: [7, undefined, 2], spare: 3};
                            """));
            check(computed.getMemberKeys().equals(Set.of("count", "answer", "tail", "other")), computed.getMemberKeys());
            check(computed.getMember("count").asInt() == 2 && computed.getMember("answer").asInt() == 42, computed);
            check(computed.getMember("tail").getArrayElement(0).asInt() == 2 && computed.getMember("other").getMember("spare").asInt() == 3, computed);
            var awaited = ts.eval(oxc("const { default: answer } = await Promise.resolve({default: 42}); export { answer };"));
            check(awaited.getMember("answer").asInt() == 42, awaited);
        }
        System.out.println("PASS destructuring bindings and assignments, evaluation order, TDZ, iterator close and live exports, js.bci=" + bci);
    }
}
