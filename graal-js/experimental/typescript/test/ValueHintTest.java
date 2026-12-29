package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeHintTest.guards;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.js.nodes.bytecode.JSBytecodeRootNode;

/** Local and return hints describe one evaluated value. They never constrain later writes or reads. */
final class ValueHintTest {
    private static final Source PROGRAM = Source.newBuilder("ts", """
                    function locals(xs) {
                        let n: number = xs[0], s: string = xs[1];
                        const b: boolean = xs[2];
                        var i: bigint = xs[3];
                        return [n, s, b, i];
                    }
                    function numeric(x): number { return x; }
                    globalThis.textual = (x): string => x;
                    globalThis.flag = ({ method(x): boolean { return x; } }).method;
                    function factory() { return function inner(x): bigint { return x; }; }
                    globalThis.integer = factory();
                    function capture(initial) {
                        let cell: number = initial;
                        return { read(): number { return cell; }, write(x) { cell = x; } };
                    }
                    globalThis.saved = capture(42);
                    function completion(f, override): number {
                        try { return f("result"); }
                        finally {
                            f("finally");
                            if (override) return override;
                        }
                    }
                    function branches(x): number {
                        if (x === null) return;
                        if (x === 0) return x;
                        if (x) return -1;
                    }
                    function named() { const callback: number = () => 42; return callback.name; }
                    function tdz() { let value: number = value; return value; }
                    type Alias = number;
                    function excluded(x): Alias {
                        let pending: string;
                        const union: string | number = x;
                        const copy = union as number;
                        pending = copy;
                        return pending;
                    }
                    async function deferred(x): number { return x; }
                    function* steps(x): string { yield x; return x; }
                    async function resumed(x) { const y: string = await x; return y; }
                    function* paused(x) { const y: number = yield x; return y; }
                    function fallback(next, x: string = next()) { return x; }
                    """, "values.ts").mimeType("application/typescript").buildLiteral();

    private static final String VERIFY = """
                    (() => {
                        const obj = { [Symbol.toPrimitive]() { throw new Error("coerced"); } };
                        const returns = [numeric, textual, flag, integer];
                        for (const args of [[42, "str", true, 7n], [-0, "", false, 0n], [NaN, "ok", true, -1n],
                                            [obj, obj, obj, obj], [null, Symbol(), 0, 1], [], [1, "again", true, 2n]]) {
                            const values = locals(args);
                            for (let i = 0; i < returns.length; i++) {
                                if (!Object.is(values[i], args[i]) || !Object.is(returns[i](args[i]), args[i])) {
                                    throw new Error("changed value at " + i);
                                }
                            }
                        }
                        if (saved.read() !== 42) throw new Error("lost closure");
                        saved.write(obj);
                        if (saved.read() !== obj || capture(3).read() !== 3) throw new Error("changed binding");
                        saved.write(42);
                        const events = [];
                        const record = e => { events.push(e); return obj; };
                        if (completion(record) !== obj || completion(record, "other") !== "other" ||
                            events.join() !== "result,finally,result,finally") throw new Error("completion");
                        if (branches(null) !== undefined || branches() !== undefined || branches(0) !== 0 ||
                            branches(1) !== -1) throw new Error("return branches");
                        try { tdz(); throw new Error("missing TDZ"); }
                        catch (e) { if (!(e instanceof ReferenceError)) throw e; }
                        const gen = steps(obj);
                        if (gen.next().value !== obj || gen.next().value !== obj || !(deferred(obj) instanceof Promise)) {
                            throw new Error("suspension");
                        }
                        const suspended = paused(41);
                        if (suspended.next().value !== 41 || suspended.next(obj).value !== obj) throw new Error("yield");
                        globalThis.resumeOK = false;
                        resumed(obj).then(value => { globalThis.resumeOK = value === obj; });
                        let calls = 0;
                        const next = () => { calls++; return obj; };
                        if (fallback(next) !== obj || fallback(next, "x") !== "x" || calls !== 1) throw new Error("default");
                        if (named() !== "callback" || excluded(obj) !== obj) throw new Error("binding semantics");
                    })()
                    """;

    private static RootNode verify(Context context, boolean bci, boolean enabled) {
        context.eval("js", VERIFY);
        if (!context.eval("js", "resumeOK").asBoolean()) {
            throw new AssertionError("await changed the value");
        }
        context.enter();
        try {
            for (String name : List.of("numeric", "textual", "flag", "integer", "capture", "fallback")) {
                guards(name, bci, enabled ? 1 : 0);
            }
            for (String name : List.of("factory", "excluded", "deferred", "steps")) {
                guards(name, bci, 0);
            }
            guards("branches", bci, enabled ? 2 : 0);
            return guards("locals", bci, enabled ? 4 : 0);
        } finally {
            context.leave();
        }
    }

    static void run(boolean bci) {
        for (boolean enabled : new boolean[]{false, true}) {
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .option("js.bci", bci ? "default" : "false").option("ts.type-hints", Boolean.toString(enabled)).build()) {
                context.eval(PROGRAM);
                if (verify(context, bci, enabled) instanceof JSBytecodeRootNode root) {
                    if (!root.getRootNodes().update(BytecodeConfig.COMPLETE)) {
                        throw new AssertionError("Expected instrumentation reparse");
                    }
                    verify(context, bci, enabled);
                }
            }
        }
        System.out.println("PASS local and return guards, value identity, closures, completion and reparsing, js.bci=" + bci);
    }
}
