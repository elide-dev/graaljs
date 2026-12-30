package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.VarNode;

/** Parameter scopes, evaluation order, rest, destructuring and TS-only annotations. */
final class ParameterTest {
    private static final String UNICODE = "/* 🚀 */ function scale(this: { base: number } /* , ) */,\r\n" +
                    "  π /* ? */ ?: number) { return this.base + (π ?? 2); }\r\n" +
                    "scale.length === 1 && scale.call({base: 40}) === 42 && scale.call({base: 41}, 1) === 42";
    private static final String COMPLEX = """
                    /* 🚀 */ function collect(this: { base: number }, π: number, δ: number = π + 1, ...tail: number[]) {
                        return this.base + π + δ + tail.length;
                    }
                    collect.length === 1 && collect.call({base: 19}, 10, undefined, 1, 2) === 42
                    """;
    private static final List<String> PROGRAMS = List.of(
                    COMPLEX,
                    """
                    let steps = 0;
                    function defaults(x: number = ++steps, y: number = ++steps, z: number) { return x + y + z; }
                    defaults.length === 0 && defaults(2, 3, 37) === 42 && steps === 0 &&
                        defaults(undefined, undefined, 39) === 42 && steps === 2 && defaults(null, 2, 40) === 42 && steps === 2
                    """,
                    """
                    function readOuter(read = () => hidden) {
                        let hidden: number = 100;
                        return read();
                    }
                    const hidden: number = 42;
                    const readLater = (read = () => later, later: number = 41) => { later++; return read; };
                    readOuter() === 42 && readLater()() === 42
                    """,
                    """
                    const arrow = (first?: number, ...rest: number[]) => (first ?? 40) + rest.length;
                    function copyRest<T>(...values: T[]) { return values; }
                    arrow.length === 1 && arrow(undefined, 0, 1) === 42 && copyRest.length === 0 &&
                        copyRest<number>(1, 42)[1] === 42 && copyRest() !== copyRest()
                    """,
                    """
                    const nested = ({ pair: [first,, third = first] = [21] }: any = {}) => first + third;
                    const restPattern = ({n: x, ...other}: any, ...[y, z]: number[]) => x + other.b + y + z;
                    nested() === 42 && nested({pair: [40,0,2]}) === 42 && nested.length === 0 &&
                        restPattern.length === 1 && restPattern({n: 28, b: 5}, 6, 3) === 42
                    """,
                    """
                    const binding = ({ value = 41 }: {value?: number}, [step]: number[], x = value + step) => x;
                    binding.length === 2 && binding({}, [1]) === 42
                    """,
                    """
                    const selfDefault = function inside(fn = inside) { return fn; };
                    function infer(cb = (n: number) => n) { return cb.name; }
                    selfDefault() === selfDefault && infer() === 'cb'
                    """,
                    """
                    function withThis(this: {base: number}, read = () => this.base) { return read(); }
                    withThis.call({base: 42}) === 42
                    """,
                    """
                    function detached(x: number, y = 2) { arguments[0] = 0; return x + y; }
                    function unpack(x: number, get = () => arguments[0]) { return get(); }
                    function detachedRest(x: number, ...items: number[]) { arguments[0] = 0; return x + items.length; }
                    detached(40) === 42 && unpack(42) === 42 && detachedRest(40, 1, 2) === 42
                    """,
                    """
                    function copy(x = 42) { var x; return x; }
                    function separate(a = 41, read = () => a) { var a = a + 1; return a === 42 && read() === 41; }
                    copy() === 42 && separate()
                    """,
                    """
                    function hoisted() {
                        let result = 0;
                        { result = local(20); function local(x: number) { return x + 1; } }
                        return result + local(20);
                    }
                    function veto(name = 42) { { function name() { return 1; } } return name; }
                    function laterLexical() { { function read() { return 1; } } let read = 42; return read; }
                    hoisted() === 42 && veto() === 42 && laterLexical() === 42
                    """,
                    """
                    function strictBlock() {
                        "use strict";
                        { function local() { return 42; } }
                        return typeof local;
                    }
                    function redeclared(n = 1) { var arguments; return arguments[0]; }
                    strictBlock() === 'undefined' && redeclared(42) === 42
                    """,
                    """
                    const methods = {
                        value: 40, plus(n: number = this.value) { return n + 2; },
                        get total() { return this.plus(); }, set total(n: number) { this.value = n; },
                        ['computed'](v: number = 42) { return v; }
                    };
                    const descriptor = Object.getOwnPropertyDescriptor(methods, 'total');
                    methods.total === 42 && descriptor.get.name === 'get total' &&
                        descriptor.set.name === 'set total' && methods.computed.name === 'computed'
                    """,
                    "function* counter(start: number = 42) { return start; } counter().next().value === 42",
                    UNICODE,
                    "function read(this: import('./types').Box) { return this.value; } read.length === 0 && read.call({value: 42}) === 42",
                    """
                    function pick<T>(this: {value: T}, x?: T, y?) { return x ?? y ?? this.value; }
                    const box = {value: 42, pick};
                    pick.length === 2 && box.pick<number>() === 42 && box.pick(0) === 0 && box.pick(undefined, 3) === 3
                    """,
                    """
                    function capture(this: {base: number}, x?: number) {
                        return (y?: number) => this.base + (x ?? 1) + (y ?? 1);
                    }
                    const inner = capture.call({base: 40});
                    inner.length === 1 && inner.call({base: 0}) === 42
                    """,
                    "function receiver(this: number) { return this.valueOf(); } receiver.length === 0 && receiver.call(42) === 42",
                    "function trailing(this: void,) { return 42; } trailing.length === 0 && trailing() === 42",
                    "const identity = (arg?) => arg; identity.length === 1 && identity() === undefined && identity('ok') === 'ok'",
                    "const append = (x: string, y?: string) => x + (y ?? '!'); append.length === 2 && append('ok') === 'ok!'");
    private static final String ASYNC = """
                    async function add(this: {base: number}, n?: number): Promise<number> { return this.base + (n ?? 2); }
                    const getBase = async (x?: number) => x ?? 40;
                    export const answer = await add.call({base: await getBase()});
                    export const arity = add.length + getBase.length;
                    const pick = async ({n = 40}: {n?: number} = {}, ...rest: number[]) => n + rest.length;
                    export const restResult = await pick(undefined, 1, 2);
                    """;

    private static void check(boolean test, Object detail) {
        if (!test) {
            throw new AssertionError(detail);
        }
    }

    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "parameters.ts").mimeType("application/typescript").buildLiteral();
    }

    private static String compareMetadata(String text) {
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "parameters.ts").build();
        var ir = OxcProgram.parse(source);
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(typed.types()), "Oxc types " + ir.types() + " expected " + typed.types());
        var stripped = TypeScript.parse(text, TypeScript.Mode.STRIP, false).javascript();
        check(stripped.equals(typed.javascript()) && stripped.length() == text.length(), stripped);
        if (text.equals(UNICODE)) {
            var receiver = ir.types().getFirst();
            check(receiver.ownerKind().equals("TSThisParameter") && receiver.owner().text(text).equals("this: { base: number }"), receiver);
            var optional = ir.types().getLast();
            check(optional.ownerKind().equals("FormalParameter") && optional.owner().text(text).equals("π /* ? */ ?: number"), optional);
            check(stripped.contains("/* , ) */") && stripped.contains("/* ? */") && stripped.indexOf("π") == text.indexOf("π"), stripped);
            var declaration = (VarNode) ir.root().getBody().getStatements().getFirst();
            var function = (FunctionNode) declaration.getInit();
            check(Objects.requireNonNull(function).getNumOfParams() == 1 && function.getLength() == 1, function);
            var parameter = function.getParameters().getFirst();
            check(parameter.getStart() == text.indexOf("π") && parameter.getFinish() == text.indexOf("π") + 1, parameter);
        }
        if (text.equals(COMPLEX)) {
            var declaration = (VarNode) ir.root().getBody().getStatements().getFirst();
            var function = (FunctionNode) declaration.getInit();
            check(Objects.requireNonNull(function).getNumOfParams() == 3 && function.getLength() == 1 && function.getParameters().isEmpty(), function);
            var block = function.getBody();
            check(block.isParameterBlock() && block.getScope().isFunctionParameterScope(), block);
            for (int i = 0; i < 3; i++) {
                var id = ((VarNode) block.getStatements().get(i)).getName();
                String spelling = List.of("π", "δ", "tail").get(i);
                check(id.getStart() == text.indexOf(spelling) && id.getFinish() == id.getStart() + spelling.length(), id);
                check(id.isRestParameter() == (i == 2), id);
            }
            check(ir.types().stream().anyMatch(t -> t.ownerKind().equals("FormalParameterRest") &&
                            t.owner().text(text).equals("...tail: number[]")), ir.types());
        }
        return stripped;
    }

    private static void compare(boolean bci, boolean lazy) {
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.lazy-translation", Boolean.toString(lazy))
                        .option("js.esm-eval-returns-exports", "true").build();
                        var js = Context.newBuilder("js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            for (String text : PROGRAMS) {
                check(js.eval("js", compareMetadata(text)).asBoolean(), text);
                check(ts.eval(oxc(text)).asBoolean(), text);
            }
            check(ts.eval("js", "methods.plus.toString()").asString().equals("plus(n: number = this.value) { return n + 2; }"), "lost method key");
            compareMetadata(ASYNC);
            var module = ts.eval(oxc(ASYNC));
            check(module.getMember("answer").asInt() == 42 && module.getMember("arity").asInt() == 2, module);
            check(module.getMember("restResult").asInt() == 42, module);
            for (String tdz : List.of("((a = a) => a)()", "((a = b, b = 42) => a)()", "(({n = n}) => n)({})",
                            "(() => { const outer = 42; return ((value = outer, outer = 1) => value)(); })()")) {
                try {
                    ts.eval(oxc(tdz));
                    throw new AssertionError("Expected a temporal dead zone for " + tdz);
                } catch (PolyglotException e) {
                    check(e.isGuestException() && !e.isSyntaxError() && Objects.requireNonNull(e.getMessage()).contains("ReferenceError"), e);
                }
            }
            for (String invalid : List.of("(this: void) => 1", "function f(x, this: object) {}", "function f(x?, y) {}",
                            "(x? = 42) => x", "function f(this: import('./types').) {}", "(...xs, next) => xs",
                            "function bad(...xs = []) {}", "function bad(x = 1, x) {}", "({x}, x) => x",
                            "function bad(x = 1) { let x; }", "function bad(a = 1) { 'use strict'; }")) {
                try {
                    ts.parse(oxc(invalid));
                    throw new AssertionError("Unexpected Oxc support for " + invalid);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS defaults, rest, parameter patterns, receiver annotations, source spans and scopes, js.bci=" + bci + ", lazy=" + lazy);
    }

    static void run(boolean bci) {
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.annex-b", "false").build()) {
            check(ts.eval(oxc("function test() { { function local() {} } return typeof local; } test()")).asString().equals("undefined"), "Annex B disabled");
        }
        compare(bci, false);
        if (!bci) {
            compare(false, true);
        }
    }
}
