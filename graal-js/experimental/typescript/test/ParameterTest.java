package com.oracle.truffle.js.typescript;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.VarNode;

/** Optional values still occupy argument slots. The TS receiver occupies none. */
final class ParameterTest {
    private static final String UNICODE = "/* 🚀 */ function scale(this: { base: number } /* , ) */,\r\n" +
                    "  π /* ? */ ?: number) { return this.base + (π ?? 2); }\r\n" +
                    "scale.length === 1 && scale.call({base: 40}) === 42 && scale.call({base: 41}, 1) === 42";
    private static final List<String> PROGRAMS = List.of(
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
            check(function.getNumOfParams() == 1 && function.getLength() == 1, function);
            var parameter = function.getParameters().getFirst();
            check(parameter.getStart() == text.indexOf("π") && parameter.getFinish() == text.indexOf("π") + 1, parameter);
        }
        return stripped;
    }

    static void run(boolean bci) {
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build();
                        var js = Context.newBuilder("js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            for (String text : PROGRAMS) {
                check(js.eval("js", compareMetadata(text)).asBoolean(), text);
                check(ts.eval(oxc(text)).asBoolean(), text);
            }
            compareMetadata(ASYNC);
            var module = ts.eval(oxc(ASYNC));
            check(module.getMember("answer").asInt() == 42 && module.getMember("arity").asInt() == 2, module);
            for (String invalid : List.of("(this: void) => 1", "function f(x, this: object) {}", "function f(x?, y) {}",
                            "(x? = 42) => x", "function f(this: import('./types').) {}", "(x?: number, ...args) => x")) {
                try {
                    ts.parse(oxc(invalid));
                    throw new AssertionError("Unexpected Oxc support for " + invalid);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS optional values, receiver annotations and parameter spans, js.bci=" + bci);
    }
}
