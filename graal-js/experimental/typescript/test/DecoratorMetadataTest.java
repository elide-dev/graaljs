package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

/** Standard decorator metadata crosses the TypeScript and JavaScript parsers in one realm. */
final class DecoratorMetadataTest {
    // Bun 1.5.0 uses a registry fallback when its host has no well-known metadata symbol.
    private static final String SHARED = """
                    const key = Symbol.metadata ?? Symbol.for("Symbol.metadata");
                    const secret = Symbol("secret");
                    const records = new WeakMap<object, string[]>();
                    const seen: object[] = [];
                    function record<T>(_: T, context: DecoratorContext) {
                        const data = context.metadata;
                        const names = records.get(data) ?? [];
                        const d = Object.getOwnPropertyDescriptor(context, "metadata");
                        if (!d || !d.writable || !d.enumerable || !d.configurable) throw new Error("context descriptor");
                        seen.push(data);
                        records.set(data, names);
                        const scope = context.kind === "class" ? "" : context.static ? "static " : "";
                        names.push(scope + context.kind + " " + String(context.name));
                        if (context.kind === "class") data[secret] = 40;
                    }
                    @record class Parent<T> {
                        @record static start(): void {}
                        @record static #counter = 0;
                        @record accessor current: number = 1;
                        @record get #item() { return this.current; }
                        @record set #item(n: number) { this.current = n; }
                        @record #tag?: T;
                        @record [Symbol.toPrimitive]() { return this.#item; }
                        declare onlyType: boolean;
                        constructor(public value: number) {}
                    }
                    class Derived extends Parent<string> {
                        @record next(): number { return this.value + 2; }
                    }
                    class Plain extends Derived {}
                    const parent = Parent[key], child = Derived[key];
                    export default [
                        records.get(parent)?.join("/"), records.get(child)?.join("/"),
                        seen.slice(0, -1).every(m => m === parent), seen.at(-1) === child,
                        Object.getPrototypeOf(parent) === null, Object.getPrototypeOf(child) === parent,
                        !Object.hasOwn(child, secret), child[secret] + 2, !Object.hasOwn(Plain, key), Plain[key] === child,
                        new Plain(40).next(), +new Derived(40)
                    ].join(",");
                    """;
    private static final String EXPECTED = "static method start/accessor current/getter #item/setter #item/method Symbol(Symbol.toPrimitive)/" +
                    "static field #counter/field #tag/class Parent,method next,true,true,true,true,true,42,true,true,42,1";

    // TC39 publishes the metadata on the final constructor before running any static initializers.
    private static final String REPLACEMENT = """
                    const key = Symbol.metadata;
                    const events: string[] = [];
                    let original: any, replacement: any, data: DecoratorMetadata;
                    function trace(_: unknown, ctx: ClassMethodDecoratorContext) {
                        data = ctx.metadata;
                        data.answer = 40;
                        ctx.addInitializer(function () {
                            if (this === replacement && this[key] === data) events.push("method");
                        });
                    }
                    function replace(cls: any, ctx: ClassDecoratorContext) {
                        original = cls;
                        if (Object.hasOwn(cls, key) || ctx.metadata !== data) throw new Error("early publication");
                        ctx.metadata.answer += 2;
                        ctx.addInitializer(function () {
                            if (this === replacement && this[key] === data) events.push("class");
                        });
                        replacement = class extends cls {};
                        return replacement;
                    }
                    function verify(cls: any, ctx: ClassDecoratorContext) {
                        if (cls !== replacement || Object.hasOwn(cls, key) || ctx.metadata !== data) throw new Error("replacement");
                    }
                    @verify @replace class Example {
                        @trace static method() {}
                        static answer = this[key].answer;
                        static { if (this === replacement && this[key] === data) events.push("block"); }
                    }
                    const desc = Object.getOwnPropertyDescriptor(Example, key);
                    Example === replacement && !Object.hasOwn(original, key) && Example.answer === 42 &&
                        desc.value === data && desc.writable && desc.configurable && !desc.enumerable &&
                        events.join() === "method,block,class"
                    """;

    private static final String FACTORY = """
                    function make(n: number) {
                        function save(_: unknown, ctx: ClassDecoratorContext) {
                            if (Object.hasOwn(ctx.metadata, "n")) throw new Error("metadata reused");
                            ctx.metadata.n = n;
                            if (n) ctx.metadata.previous = make(n - 1);
                        }
                        @save class Fresh {}
                        return Fresh[Symbol.metadata];
                    }
                    const a = make(2), b = make(2);
                    a !== b && a.previous !== b.previous && a.n === 2 && a.previous.n === 1 && a.previous.previous.n === 0
                    """;

    private static void check(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static Source source(String code, String name) {
        return Source.newBuilder("ts", code, name).mimeType("application/typescript").buildLiteral();
    }

    private static void compareWithBun() throws IOException {
        if (System.getenv("TS_BUN") == null) {
            return;
        }
        var dir = Files.createTempDirectory("graaljs-ts-metadata-");
        try {
            Files.writeString(dir.resolve("metadata.ts"), SHARED);
            ResolutionTest.reference(dir, "TS_BUN", "metadata.ts", EXPECTED);
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void crossLanguage(Context context) {
        var base = context.eval("js", """
                        function mark(_, ctx) { ctx.metadata.value = 40; }
                        @mark class Base {}
                        Base
                        """);
        var factory = context.eval(source("""
                        (base: typeof Base) => {
                            function mark(_v: unknown, ctx: ClassFieldDecoratorContext) {
                                ctx.metadata.value += 2;
                            }
                            class Typed extends base {
                                @mark field: number = 1;
                            }
                            return Typed;
                        }
                        """, "derive.ts"));
        var derived = factory.execute(base);
        var verify = context.eval("js", """
                        (base, derived) => {
                            const p = base[Symbol.metadata], c = derived[Symbol.metadata];
                            return Object.getPrototypeOf(c) === p && p.value === 40 && c.value === 42;
                        }
                        """);
        check(verify.execute(base, derived).asBoolean(), "JS to TypeScript metadata inheritance");
    }

    static void run(boolean bci) throws IOException {
        if (!bci) {
            compareWithBun();
        }
        for (boolean staging : new boolean[]{false, true}) {
            var builder = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true");
            if (staging) {
                builder.option("js.ecmascript-version", "staging");
            }
            try (var context = builder.build()) {
                check(context.eval("js", """
                                typeof Symbol.metadata === "symbol" && Symbol.keyFor(Symbol.metadata) === undefined &&
                                    Symbol.metadata.description === "Symbol.metadata"
                                """).asBoolean(), "well-known Symbol.metadata");
                var result = context.eval(source(SHARED, "shared.mts")).getMember("default").asString();
                check(EXPECTED.equals(result), result);
                check(context.eval(source(REPLACEMENT, "replacement.ts")).asBoolean(), "replacement and initializers");
                check(context.eval(source(FACTORY, "factory.ts")).asBoolean(), "reentrant metadata isolation");
                if (staging) {
                    crossLanguage(context);
                }
            }
        }
        System.out.println("PASS TypeScript decorator metadata, inheritance, replacement and isolation, js.bci=" + bci);
    }
}
