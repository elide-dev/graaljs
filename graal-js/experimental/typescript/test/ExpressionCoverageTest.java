package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.LiteralNode;

/** Exercise Oxc expression lowering with GraalJS's own parser as an execution oracle. */
final class ExpressionCoverageTest {
    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "expressions.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean result, Object message) {
        if (!result) {
            throw new AssertionError(message);
        }
    }

    private static String wrap(String body) {
        return "JSON.stringify([(() => { " + body + " })()])";
    }

    private static void compareTyped(Context ts, Context js, String body, String javascript) {
        try {
            String expected = js.eval("js", wrap(javascript)).asString();
            String actual = ts.eval(oxc(wrap(body))).asString();
            check(expected.equals(actual), body + " expected " + expected + " got " + actual);
        } catch (PolyglotException e) {
            throw new AssertionError(body, e);
        }
    }

    private static void compare(Context ts, Context js, String... cases) {
        for (String code : cases) {
            compareTyped(ts, js, code, code);
        }
    }

    private static void optional(Context ts, Context js) {
        compare(ts, js,
                        "let i = 0; const n = null; return [n?.[++i]?.(++i).field, n?.fn(++i), n?.[i].x, delete n?.[++i], i];",
                        "let i = 0; const n = {}; return [n.fn?.(++i), n?.[i++]?.()?.x, delete n?.missing, i];",
                        "const a = {x: 42}; const deleted = delete a?.x; return [deleted, 'x' in a];",
                        "const a = {x: 42, f() {return this.x}}; return [a?.f(), a.f?.(), a?.['f']?.(), (a?.f)()];",
                        "const a = {x: 40, f(n) {return {g: () => this.x + n}}}; return a?.f?.(2).g();",
                        "const f = () => ({a: 42}); return f?.().a;",
                        "const obj = {n: 0, get f() { ++this.n; return null; }}; obj.f?.(); return obj.n;");
        compareTyped(ts, js, "const n: Box | null = null; return [n?.f!(), n?.x!.y, n?.[0]!, n?.f<number>(42), n?.x!?.z, n?.f!!().x, n?.f!.call!(n)];",
                        "const n = null; return [n?.f(), n?.x.y, n?.[0], n?.f(42), n?.x?.z, n?.f().x, n?.f.call(n)];");
        compareTyped(ts, js, "const o = {x: 40, add<T>(y: number) {return this.x + y;}}; return [o.add?.<number>(2), o?.add!<number>(2), o?.['add']!(2)];",
                        "const o = {x: 40, add(y) {return this.x + y;}}; return [o.add?.(2), o?.add(2), o?.['add'](2)];");
        compareTyped(ts, js, "let i = 40; const n: Box | null = null; return [n?.x! ?? ++i, n?.f!(++i), i];",
                        "let i = 40; const n = null; return [n?.x ?? ++i, n?.f(++i), i];");
    }

    private static void assignments(Context ts, Context js) {
        compare(ts, js,
                        "let x = 42; return [x += 2, x -= 1, x *= 3, x /= 2, x %= 8, x **= 2];",
                        "let x = -1; return [x >>>= 1, x >>= 2, x <<= 3, x &= 1023, x ^= 7, x |= 5];",
                        "let x = 0, y = 1, n = null, i = 0; return [x &&= ++i, y ||= ++i, x ??= ++i, n ??= ++i, i];",
                        "let i = 0, j = 0; const a = [40]; a[i++] += ++j; return [a[0]++, ++a[0], i, j];",
                        "const x = {n: 42}; return [(x.n) -= 1, --x.n, x.n++, ++x.n];",
                        "let a; a ??= function(){}; let b = 1; b &&= () => 1; let c; c ||= function(){}; return [a.name, b.name, c.name];",
                        "let a; a ??= class {}; let b = 1; b &&= class {}; let c; c ||= class {}; return [a.name, b.name, c.name];",
                        "let i = 1; return (i++, ++i, i * 14);");
        compareTyped(ts, js, "let x: number = 40; (x as number) += 1; return ++x!;", "let x = 40; x += 1; return ++x;");
        compareTyped(ts, js, """
                        const log: string[] = [];
                        const o = {get v() {log.push('read'); return 0;}, set v(n: number) {log.push('write' + n);}};
                        function obj() {log.push('obj'); return o;}
                        function key() {log.push('key'); return 'v';}
                        function rhs() {log.push('rhs'); return 42;}
                        obj()[key()] ||= rhs();
                        obj()[key()] &&= rhs();
                        return log;
                        """, """
                        const log = [];
                        const o = {get v() {log.push('read'); return 0;}, set v(n) {log.push('write' + n);}};
                        function obj() {log.push('obj'); return o;}
                        function key() {log.push('key'); return 'v';}
                        function rhs() {log.push('rhs'); return 42;}
                        obj()[key()] ||= rhs();
                        obj()[key()] &&= rhs();
                        return log;
                        """);
    }

    private static void spreadAndObjects(Context ts, Context js) {
        compare(ts, js,
                        "const a = [, 1, , ...[2, , 3], ,]; return [a.length, Object.keys(a), [...a], ...'🚀'];",
                        "const a = [1, 2]; return Math.max(0, ...a, ...[3], 4);",
                        "function F(x,y) {this.total = x+y;} return new F(...[40,2]).total;",
                        "let i = 0; const obj = {...null, ...undefined, ...'ab', ...{get n() {return ++i;}}, n: 42}; return [obj, i];",
                        "const s = Symbol(); const obj = {...{[s]: 42}}; return obj[s];",
                        "const src = {['__proto__']: 42}; const dst = {...src}; return [Object.getPrototypeOf(dst) === Object.prototype, dst.__proto__];",
                        "const proto = {x: 40}; const o = {__proto__: proto, add(y) {return super.x + y;}}; return [o.add(2), Object.keys(o)];",
                        "return Object.getPrototypeOf({__proto__: function(){}}).name;",
                        "const __proto__ = 42; return [({__proto__}).__proto__, ({['__proto__']: 42}).__proto__, Object.getPrototypeOf({'__proto__': null})];",
                        "const o = {3n: 42, 1e21: function() {}, x: class{}, ['y']: class{}}; return [o[3],o[1e21].name,o.x.name,o.y.name];",
                        "const k = 'next'; const o = {n: 40, get [k]() { return this.n; }, set [k](v) { this.n = v; }}; o.next += 2; return o.n;",
                        "const k = Symbol('key'); const o = {[k]() { return 42; }, 'str': () => 1, 42: function() {}}; return [o[k](),o[k].name,o.str.name,o[42].name];",
                        "const o = {x: 1, set x(v) { this.y = v; }, get x() { return this.y; }}; o.x = 42; return o.x;",
                        "const key = 'x'; const o = { [key]: function(){}, m() {}, get a() {}, set b(x) {} }; const d = Object.getOwnPropertyDescriptors(o); return [o.x.name,o.m.name,d.a.get.name,d.b.set.name];");
        compareTyped(ts, js, "const args: [number, number] = [40,2]; const add = (x:number,y:number) => x+y; return add(...args);",
                        "const args = [40,2]; const add = (x,y) => x+y; return add(...args);");
    }

    private static void functions(Context ts, Context js) {
        compare(ts, js,
                        "function f(x) { x = 40; arguments[0] += 2; return [x, arguments[0], arguments.length]; } return f(1, 2);",
                        "function f(x) {'use strict'; x = 40; arguments[0] += 2; return [x, arguments[0]]; } return f(1);",
                        "function f() { return () => () => arguments[0]; } return f(42)()();",
                        "function f(arguments) { return () => arguments; } return f(42)();",
                        "function f() {arguments = 42;} f(); return Object.hasOwn(globalThis, 'arguments');",
                        "function f() {({arguments} = {arguments: 42});} f(); return Object.hasOwn(globalThis, 'arguments');",
                        "function f() {++arguments;} f(); return Object.hasOwn(globalThis, 'arguments');",
                        "function f() { const arguments = [42]; return arguments[0]; } return f();",
                        "function F() {this.ok = (() => new.target === F)();} return new F().ok;",
                        "function* gen(x) {const y = yield x; yield* [1,2]; return y;} const g = gen(42); return [g.next(),g.next(5),g.next(),g.next()];",
                        "const obj = {x: 42, *gen() { yield this.x; yield; }}; return [...obj.gen()];",
                        "const o = { *[Symbol.iterator]() {yield 1; yield 2;} }; return [0, ...o, 3];",
                        "function* gen() {yield yield 1;} const g = gen(); return [g.next(),g.next(42),g.next()];",
                        "let closed = false; function* gen() {try {yield 1;} finally {closed = true;}} const it = gen(); it.next(); it.return(); return closed;");
        compareTyped(ts, js, "function* seq<T>(a: T[]): Generator<T> {yield* a;} return [...seq<number>([1,2])];",
                        "function* seq(a) {yield* a;} return [...seq([1,2])];");
        var module = ts.eval(oxc("async function* g(): AsyncGenerator<number> { yield await Promise.resolve(42); } export const n = (await g().next()).value;"));
        check(module.getMember("n").asInt() == 42, module);
    }

    private static void literals(Context ts, Context js) {
        compare(ts, js,
                        "return [0xff_ffn, 0b101010n, 0o52n, 1_000_000_000_000_000n, 2n ** 80n].map(x => x.toString());",
                        "return [typeof 42n, 42n === 42, -0n === 0n, 9007199254740993n > 9007199254740992n];",
                        "const r = /a[\\/]b/gi; return [r.test('A/B'), r.lastIndex, r.flags, r.source];",
                        "return /(?<group>π+)/u.exec('ππ').groups.group;",
                        "function make() {return /x/g;} const a = make(); a.test('x'); return [a === make(), make().lastIndex];",
                        "return [6/2, /[/]/.test('/'), /\\//.test('/')];");
    }

    private static void errors(Context ts) {
        for (String code : List.of("n?.x = 1", "n?.x++", "new f?.()", "a ?? b || c", "const x = [...];", "fn(...);", "1n = 0;",
                        "({ __proto__: null, '__proto__': null })", "function *g() { yield*; }", "function f() { 'use strict'; arguments = 42; }",
                        "n?.x! = 42;", "(n?.x as number)++;", "a?.b`x`", "let f = function(){yield 1;};",
                        "const x = 0b2n;", "const x = 42.0n;", "const x = /(/;", "const x = /x/gg;", "function f() { return /[a-/; }")) {
            try {
                ts.parse(oxc(code));
                throw new AssertionError("Invalid expression accepted " + code);
            } catch (PolyglotException e) {
                check(e.isSyntaxError() && !e.isInternalError(), code + " " + e);
            }
        }
        for (String code : List.of("(null?.x).y", "(null?.x)!.y", "(null?.f)!()", "(() => null)?.()!.x", "null?.x.y ?? ({}).missing()", "[...42]", "Math.max(...null)", "42n + 1", "new ({m(){}}).m()")) {
            try {
                ts.eval(oxc(code));
                throw new AssertionError("Expected TypeError for " + code);
            } catch (PolyglotException e) {
                check(e.isGuestException() && !e.isSyntaxError() && Objects.requireNonNull(e.getMessage()).contains("TypeError"), code + " " + e);
            }
        }
    }

    private static void spans() {
        String code = "/* 🚀 */ π?.f?.<number>(...items); a[π] /* += */ += 42; [, ...xs]; /ab/g; 42n; π?.f!();";
        var ir = OxcProgram.parse(com.oracle.truffle.api.source.Source.newBuilder("ts", code, "expressions.ts").build());
        var statements = ir.root().getBody().getStatements();
        var call = (CallNode) ((ExpressionStatement) statements.get(0)).getExpression();
        check(call.isOptionalChain() && call.isOptional() && code.substring(call.getStart(), call.getFinish()).equals("π?.f?.<number>(...items)"), call);
        var spread = call.getArgs().getFirst();
        check(spread.isTokenType(TokenType.SPREAD_ARGUMENT) && code.substring(spread.getStart(), spread.getFinish()).equals("...items"), spread);
        var update = (BinaryNode) ((ExpressionStatement) statements.get(1)).getExpression();
        check(update.isTokenType(TokenType.ASSIGN_ADD) && Token.descPosition(update.getToken()) == code.indexOf("+= 42"), update);
        var array = (LiteralNode.ArrayLiteralNode) ((ExpressionStatement) statements.get(2)).getExpression();
        check(array.hasSpread() && array.getElementExpressions().getFirst() == null, array);
        var regexp = ((ExpressionStatement) statements.get(3)).getExpression();
        check(code.substring(regexp.getStart(), regexp.getFinish()).equals("/ab/g"), regexp);
        var bigint = ((ExpressionStatement) statements.get(4)).getExpression();
        check(code.substring(bigint.getStart(), bigint.getFinish()).equals("42n"), bigint);
        var chain = (CallNode) ((ExpressionStatement) statements.get(5)).getExpression();
        check(chain.isOptionalChain() && !chain.isOptional() && !chain.getFunction().isParenthesized(), chain);
        check(code.substring(chain.getStart(), chain.getFinish()).equals("π?.f!()"), chain);
    }

    static void run(boolean bci) {
        spans();
        try (var ts = Context.newBuilder("ts", "js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                        .option("js.esm-eval-returns-exports", "true").build();
                        var js = Context.newBuilder("js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            optional(ts, js);
            assignments(ts, js);
            spreadAndObjects(ts, js);
            functions(ts, js);
            literals(ts, js);
            errors(ts);
        }
        System.out.println("PASS optional chains, assignments, spreads, object methods, generators, arguments, RegExp and BigInt, js.bci=" + bci);
    }
}
