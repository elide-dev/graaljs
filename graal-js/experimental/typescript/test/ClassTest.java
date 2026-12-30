package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.ClassNode;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.VarNode;

/** Exercise GraalJS's class translator with the borrowed TypeScript AST. */
final class ClassTest {
    private static final String GENERIC = """
                    /* π */ class Box<T> {
                        value: T;
                        constructor(n: T) { this.value = n; }
                        read(): T { return this.value; }
                    }
                    new Box<number>(42).read() === 42
                    """;

    private static final List<String> CASES = List.of(
                    GENERIC,
                    """
                    interface Readable<T> { read(): T; }
                    abstract class Abstract implements Readable<number> {
                        abstract id: number;
                        abstract read(): number;
                        abstract accessor erased: string;
                        declare ambient: string;
                        [key: string]: any;
                    }
                    class Concrete extends Abstract {
                        id!: number;
                        optional?: string;
                        constructor(n: number);
                        constructor(n: number) { super(); this.id = n; }
                        override read(): number { return this.id; }
                    }
                    const concrete = new Concrete(42);
                    concrete.read() === 42 && !('erased' in concrete) && Object.keys(concrete).join() === 'id,optional'
                    """,
                    """
                    const Local = class Inner { static self = Inner; };
                    const Inferred = class { static atDefinition = this.name; };
                    class Names {
                        a = class {}; ['b'] = class { static atDefinition = this.name; };
                        ['c'] = function inner() {}; 'd' = () => 1;
                    }
                    const names = new Names();
                    Local.self === Local && typeof Inner === 'undefined' && Inferred.atDefinition === 'Inferred' &&
                        [names.a.name, names.b.atDefinition, names.c.name, names.d.name].join() === 'a,b,inner,d'
                    """,
                    """
                    class Parent {
                        constructor(public n: number) {}
                        get total() { return this.n; }
                        static base = 40;
                    }
                    class Child extends Parent {
                        #step = 2;
                        override get total() { return (() => super.total + this.#step)(); }
                        static #private = super.base;
                        static { const step: number = 2; this.answer = this.#private + step; }
                    }
                    new Child(40).total === 42 && Child.answer === 42 && Child.length === 0
                    """,
                    """
                    class Brand {
                        #\\u0061 = 40;
                        #read() { return this.#a; }
                        has(o: object) { return #a in o; }
                        get #value() { return this.#read(); }
                        static read(o?: Brand) { return o?.#value; }
                        set #value(n: number) { this.#a = n; }
                        step() { this.#value += 2; }
                    }
                    const brand = new Brand();
                    brand.step();
                    brand.has(brand) && !brand.has({}) && Brand.read() === undefined && Brand.read(brand) === 42
                    """,
                    """
                    let count = 0;
                    class Computed { [String(++count)] = 40; [String(++count)]() { return this[1] + 2; } }
                    new Computed()[2]() === 42 && new Computed()[2]() === 42 && count === 2
                    """,
                    // Bun 1.5.0 defines parameter properties before user fields and writes the values
                    // on constructor entry, or immediately after super() in a derived constructor.
                    """
                    class Ordered {
                        before = Object.keys(this).join();
                        initial = this.value;
                        constructor(public value: number, private readonly extra: number = 2) {}
                        read() { return this.value + this.extra; }
                    }
                    const ordered = new Ordered(40);
                    ordered.before === 'value,extra' && ordered.initial === undefined && ordered.read() === 42 && Ordered.length === 1
                    """,
                    """
                    class Base { set value(n: number) { throw new Error('inherited setter'); } }
                    class Derived extends Base {
                        initial = this.value;
                        constructor(public override value: number = 42) { return super(); }
                    }
                    const derived = new Derived();
                    derived.initial === undefined && derived.value === 42
                    """,
                    """
                    class Root {}
                    class Early extends Root {
                        constructor(readonly value = 42, self = super()) {}
                    }
                    class Scoped extends Root {
                        constructor(public value = 40, readonly branch = true) {
                            value += 2;
                            if (branch) { super(); let value = 0; }
                            else { ((value: number) => (() => super())())(0); }
                        }
                    }
                    new Early().value === 42 && new Scoped().value === 42 && new Scoped(40, false).value === 42
                    """,
                    """
                    const seen: string[] = [];
                    function trace(v: any, ctx: any) { seen.push(ctx.kind + ':' + ctx.name); return v; }
                    function inc(_: any, ctx: any) { return (n: number) => n + 2; }
                    function double(v: any, ctx: any) { return {init(n: number) { return n * 2; }}; }
                    function extend(cls: any, ctx: any) { return class extends cls { static answer = 42; }; }
                    @extend class Decorated {
                        @inc #value = 40;
                        @double accessor other = 21;
                        @trace get #pair() { return this.#value; }
                        @trace set #pair(v: number) { this.#value = v; }
                        @trace read() { return this.#pair; }
                        write(v: number) { this.#pair = v; }
                    }
                    const decorated = new Decorated();
                    const first = decorated.read();
                    decorated.write(1);
                    first === 42 && decorated.read() === 1 && decorated.other === 42 && Decorated.answer === 42 &&
                        seen.join() === 'getter:#pair,setter:#pair,method:read'
                    """);

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Source source(String text) {
        return Source.newBuilder("ts", text, "classes.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void metadata() {
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", GENERIC, "classes.ts").build();
        var program = OxcProgram.parse(source);
        var node = (ClassNode) ((VarNode) program.root().getBody().getStatements().getFirst()).getInit();
        var ctor = (FunctionNode) Objects.requireNonNull(node).getConstructor().getValue();
        check(Objects.requireNonNull(ctor).isClassConstructor() && ctor.getLength() == 1, ctor);
        check(node.getStart() == GENERIC.indexOf("class") && node.getFinish() == GENERIC.lastIndexOf('}') + 1, node);
        var types = TypeScript.parse(GENERIC, TypeScript.Mode.TYPED, false).types();
        check(!types.isEmpty() && types.equals(program.types()), program.types());
        check(types.stream().anyMatch(type -> type.owner().text(GENERIC).equals("n: T")), types);
    }

    private static void run(boolean bci, boolean lazy) {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy))
                        .option("js.esm-eval-returns-exports", "true").option("js.ecmascript-version", "staging").build()) {
            for (String text : CASES) {
                check(context.eval(source(text)).asBoolean(), text);
            }
            var exports = context.eval(source("""
                            export class Named { constructor(readonly n: number) {} }
                            export default class extends Named { static atDefinition = this.name; }
                            """));
            var named = exports.getMember("Named");
            var anon = exports.getMember("default");
            check(named.getMember("name").asString().equals("Named") && anon.getMember("name").asString().equals("default"), exports);
            check(anon.getMember("atDefinition").asString().equals("default") && anon.newInstance(42).getMember("n").asInt() == 42, anon);
            var other = context.eval(source("export default class Actual { static self = Actual; }"));
            check(other.getMember("default").getMember("self").getMember("name").asString().equals("Actual"), other);
            for (String text : List.of("const Bad = class X extends X {};", "class Key { [Key]() {} }")) {
                try {
                    context.eval(source(text));
                    throw new AssertionError("Expected temporal dead zone for " + text);
                } catch (PolyglotException e) {
                    check(e.isGuestException() && Objects.requireNonNull(e.getMessage()).contains("ReferenceError"), e);
                }
            }
            for (String text : List.of("class A { constructor(private {x}: any) {} }", "class A { #x; #x; }",
                            "class A { get #x() {} static set #x(v) {} }", "class A { read() { return this.#missing; } }",
                            "class A { constructor() { super(); } }", "class A { declare #x: number; }")) {
                try {
                    context.parse(source(text));
                    throw new AssertionError("Accepted invalid class " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS classes, parameter properties, private names, decorators and exports, js.bci=" + bci + ", lazy=" + lazy);
    }

    static void run(boolean bci) {
        metadata();
        run(bci, false);
        if (!bci) {
            run(false, true);
        }
    }
}
