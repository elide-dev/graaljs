package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.js.nodes.NodeFactory;
import com.oracle.truffle.js.nodes.bytecode.JSBytecodeRootNode;
import com.oracle.truffle.js.parser.JavaScriptTranslator;
import com.oracle.truffle.js.runtime.JSRealm;

/** Compare Oxc-backed TS execution with independent JS parsing in a separate global scope. */
final class FunctionTest {
    private static final String ADD = """
                    /* 🚀 */ function add(π: number, b: number): number {
                        const sum: number = π + b;
                        return sum;
                    }
                    add(20, 22)
                    """;

    // All scripts have distinct global names, since each interpreter runs the corpus in one pair of realms.
    private static final List<String> PROGRAMS = List.of(
                    ADD,
                    "function laterInit(x) { let result: number; result = x + 1; return result; } laterInit(41)",
                    "function mutate(v) { v = v + 1; return v; } mutate(41)",
                    "function empty() { return; } function fallthrough() {} empty() + fallthrough()",
                    "let current = 0; function next() { current = current + 1; return current; } add(next() * 10, next())",
                    """
                    function counter(seed: number) {
                        let n: number = seed;
                        function increment() { return n = n + 1; }
                        return increment;
                    }
                    const a = counter(1);
                    const b = counter(3);
                    a() * 100 + b() * 10 + a()
                    """,
                    "counter(41)()",
                    "(add)(40, 2)",
                    """
                    const buildReader = function self(seed: number) {
                        const read = () => () => this.base + seed;
                        if (seed < 2) return self.call(this, seed + 1);
                        return read();
                    };
                    buildReader.call({base: 40}, 0).call({base: 0})
                    """,
                    "function declaredLater() { return getter(); function getter() { return declaredLater; } } declaredLater(); 42",
                    "function init() { let value; return value; } init() + 0",
                    "function ref() { return ref; } function fromSelf() { return ref()(); } fromSelf()(1); 42",
                    "function twice(v: number) { return v * 2; } add(twice(10), twice(11))",
                    "const earlier = later(41); function later(x) { return x + 1; } earlier",
                    "function local() { return hoisted(21); function hoisted(x) { return x * 2; } } local()",
                    "function digits(a, b, c) { return a * 100 + b * 10 + c; } digits(1, 2, 3)",
                    "function first(a) { return a; } first(42, 99)",
                    "function second(a, b) { return a + b; } second(42)",
                    "function stop() { return 42; unresolved(); } stop()",
                    "function shadow(x: number) { { let x: number = 42; return x; } } shadow(0)",
                    "let outer: number = 20; { const outer = 1; outer; } outer + 22",
                    "function afterBlock(v) { { const v = 0; v; } return v; } afterBlock(42)",
                    "function use(fn, value) { return fn(value); } use(twice, 21)",
                    """
                    function make(base: number) {
                        function plus(delta: number): number { return base + delta; }
                        return plus;
                    }
                    const plus10 = make(10);
                    const plus20 = make(20);
                    plus10(4) + plus20(8)
                    """,
                    """
                    function factory(seed) {
                        function read() { return captured; }
                        let captured: number = seed * 2;
                        return read;
                    }
                    const saved = factory(21);
                    saved()
                    """,
                    """
                    function outerFn(seed) {
                        function middle(n) {
                            function inner(x) { return seed + n + x; }
                            return inner;
                        }
                        return middle;
                    }
                    const mid = outerFn(10);
                    const leaf = mid(20);
                    leaf(12)
                    """);

    private static Source typescript(String text) {
        return Source.newBuilder("ts", text, "functions.ts").mimeType("application/typescript").buildLiteral();
    }

    private static String javascript(String text) {
        // This corpus uses only literal ": number" annotations. Keep the reference independent of the TS stripper.
        return text.replace(": number", "");
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void compareMetadata() {
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", ADD, "functions.ts").build();
        var actual = OxcProgram.parse(input).types();
        var typed = TypeScript.parse(ADD, TypeScript.Mode.TYPED, false);
        check(actual.equals(typed.types()), "Oxc types " + actual + " expected " + typed.types());
        var hints = typed.hints();
        check(hints.stream().map(TypeScript.Hint::ownerKind).toList().equals(
                        List.of("FormalParameter", "FormalParameter", "Function", "VariableDeclarator")), hints);
        check(hints.getFirst().owner().text(ADD).equals("π: number"), hints);
    }

    private static OxcProgram parseModule(String text) {
        return OxcProgram.parse(com.oracle.truffle.api.source.Source.newBuilder("ts", text, "async.mts").build());
    }

    private static void comparePromiseMetadata() {
        String text = """
                        /* 🚀 */ export async function load(π: number): Promise /* π */ < /* 🚀 */ number > {
                            return await π;
                        }
                        async function discard(): Promise<void> { await 0; }
                        function plain(): Promise<string> { return Promise.resolve('ok'); }
                        async function nested(): Promise<Promise<number>> { return 42; }
                        async function imported(): Promise<import('./types').Value> { return 42; }
                        async function identity<T>(value: T): Promise<T> { return await value; }
                        async function unknownValue(value: unknown): Promise<unknown> { return value; }
                        """;
        var ir = parseModule(text);
        var reference = TypeScript.parse(text, TypeScript.Mode.TYPED, true);
        check(!ir.types().isEmpty() && ir.types().equals(reference.types()), ir.types());
        check(reference.hints().size() == 1 && reference.hints().getFirst().ownerKind().equals("FormalParameter"), reference.hints());
        check(ir.types().stream().anyMatch(node -> node.kind().equals("TSImportType") && node.ownerKind().equals("Function") &&
                        node.owner().text(text).startsWith("async function imported")), "missing type-only import on async return");
        check(!ir.root().isAsync(), "nested await marked the module async");
        check(parseModule("if (true) { await 1; }").root().isAsync(), "module await inside a block");
        check(!parseModule("const f = async () => await 42;").root().isAsync(), "arrow await marked the module async");
        check(!parseModule("import('x' /* , */)").needsImportAttributes(), "comma in a comment");
        check(!parseModule("import('x' // ,\n)").needsImportAttributes(), "comma in a line comment");
        check(parseModule("import('x' /* , */ ,)").needsImportAttributes(), "trailing import comma");
        check(parseModule("const f = () => import('x', {});").needsImportAttributes(), "import options in nested arrow");
    }

    private static void checkAnnotations(Context ts) {
        String text = """
                        function join(a: string, b: string): string { return a + b; }
                        function pass(v: boolean): boolean { return v; }
                        function discard(value: number): void { let unused: number = value; }
                        function untrusted(v: string): string { return v; }
                        """;
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "types.ts").build();
        var ir = OxcProgram.parse(input);
        var reference = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(reference.types()), ir.types());
        ts.eval(typescript(text));
        check(ts.eval("js", "join('a', 'b')").asString().equals("ab"), "JS to TS call");
        check(ts.eval("js", "pass(true)").asBoolean(), "boolean");
        check(ts.eval("js", "discard(42) === undefined").asBoolean(), "void");
        check(ts.eval(typescript("untrusted(42)")).asInt() == 42, "no string coercion");
        check(ts.eval("js", "declaredLater() === declaredLater").asBoolean(), "self reference");
        check(ts.eval("js", "join.toString()").asString().equals(text.lines().findFirst().orElseThrow()), "function source");
    }

    private static void checkCallable(Value expected, Value actual) {
        check(actual.canExecute(), actual);
        check(actual.getMember("length").asInt() == expected.getMember("length").asInt(), "function length");
        check(actual.getMember("name").asString().equals(expected.getMember("name").asString()), "function name");
        // Type annotations must never coerce a caller's arguments.
        check(actual.execute("4", 2).asString().equals(expected.execute("4", 2).asString()), "dynamic addition");
        check(actual.execute(40, 2).asInt() == 42, "numeric call after dynamic call");
    }

    private static void runtimeError(Context context, Source source, String kind) {
        try {
            context.eval(source);
            throw new AssertionError("Expected " + kind + " for " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isSyntaxError() && e.getMessage().contains(kind), e);
        }
    }

    private static void compareFailure(Context js, Context ts, String text, String kind) {
        runtimeError(js, Source.newBuilder("js", javascript(text), "reference.js").buildLiteral(), kind);
        runtimeError(ts, typescript(text), kind);
    }

    private static void reject(Context ts, String text) {
        try {
            ts.parse(typescript(text));
            throw new AssertionError("Unexpected TypeScript support for " + text);
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    static void run(boolean bci) {
        compareMetadata();
        comparePromiseMetadata();
        compareExecution(bci, false);
        if (!bci) {
            compareExecution(false, true);
        } else {
            bytecodeUpdate();
        }
    }

    // Force instrumentation to request fresh IR after the first arena has been freed.
    private static void bytecodeUpdate() {
        String text = """
                        function make(x: number) {
                            function increment(): number { return x = x + 1; }
                            return increment;
                        }
                        const saved = make(40);
                        saved()
                        """;
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", "default").build()) {
            context.initialize("js");
            context.enter();
            try {
                var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "update.ts").build();
                var realm = JSRealm.get(null);
                var js = realm.getContext();
                var updates = new AtomicInteger();
                var script = JavaScriptTranslator.translateParsedScript(NodeFactory.getInstance(js), js, input, OxcProgram.parse(input).root(), () -> {
                    updates.incrementAndGet();
                    return OxcProgram.parse(input).root();
                });
                var roots = ((JSBytecodeRootNode) script.getRootNode()).getRootNodes();
                check(roots.count() == 3 && updates.get() == 0, "initial translation must share one parse");
                check(script.run(realm).equals(41), "initial closure");
                roots.update(BytecodeConfig.COMPLETE);
                check(roots.count() == 3 && updates.get() == 1, "expected one instrumentation reparse");
                check(context.eval("js", "saved()").asInt() == 42, "lost live capture on update");
            } finally {
                context.leave();
            }
        }
        System.out.println("PASS bytecode update and live closure");
    }

    private static void checkCallLocation(Context ts) {
        String text = "function badCall(π: number) {\n    /* 🚀 */ return π(42);\n} badCall(1)";
        try {
            ts.eval(typescript(text));
            throw new AssertionError("Calling a number should fail");
        } catch (PolyglotException e) {
            check(e.isGuestException() && e.getMessage().contains("TypeError"), e);
            var section = e.getSourceLocation();
            check(section != null && section.getCharacters().toString().equals("π(42)"), section);
            check(section.getSource().getName().equals("functions.ts") && section.getStartLine() == 2, section);
            check(section.getCharIndex() == text.indexOf("π(42)"), section);
        }
    }

    private static void compareExecution(boolean bci, boolean lazy) {
        try (var js = Context.newBuilder("js").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build();
                        var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy)).build()) {
            for (String text : PROGRAMS) {
                double expected = js.eval("js", javascript(text)).asDouble();
                double actual = ts.eval(typescript(text)).asDouble();
                check(Double.compare(expected, actual) == 0, text + " expected " + expected + " got " + actual);
            }
            checkAnnotations(ts);
            checkCallLocation(ts);
            checkCallable(js.eval("js", "add"), ts.eval(typescript("add")));
            compareFailure(js, ts, "function immutable() { const val = 1; val = 2; } immutable()", "TypeError");
            compareFailure(js, ts, "function earlyWrite() { y = 42; let y; } earlyWrite()", "ReferenceError");
            compareFailure(js, ts, "function tdz() { return laterLocal; const laterLocal = 1; } tdz()", "ReferenceError");
            compareFailure(js, ts, "function early() { return read(); let v = 2; function read() { return v; } } early()", "ReferenceError");
            compareFailure(js, ts, "function hidden() { { let x = 1; } return x; } hidden()", "ReferenceError");
            compareFailure(js, ts, "function invoke(f) { return f(); } invoke(42)", "TypeError");
            for (String text : List.of("return 1;", "let x = 0; x += 42", "obj.x += 1", "function dup(x, x) {}",
                            "function f(x) { let x = 2; }", "function f() { const y = 1; let y = 2; }",
                            "function f(x = 1) { return x; }",
                            "function f(...xs: number[]) { return xs; }", "function f<T>({x}: T): T { return x; }",
                            "async function* f() { yield 1; }", "function* f() { yield 1; }",
                            "function f() { return arguments; }",
                            "f(...args)", "f?.(1)", "f<number>(...args)", "obj?.f(1)", "eval(1)")) {
                reject(ts, text);
            }
        }
        System.out.println("PASS function metadata, calls, closures and lexical scopes, js.bci=" + bci + ", lazy=" + lazy);
    }
}
