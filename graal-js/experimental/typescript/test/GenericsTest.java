package com.oracle.truffle.js.typescript;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Erasure must preserve JS values and receivers, with full Oxc metadata on the side. */
final class GenericsTest {
    private static final String IDENTITY = """
                    /* 🚀 */ function identity<T>(π: T): T { return π; }
                    const copy = <T,>(x: T): T => x;
                    copy<number>(identity<string>(42))
                    """;
    private static final String TYPES = """
                    type Pair<T, U = T> = readonly [T, U];
                    interface Cell<T> { readonly value: T }
                    interface Box<T> extends Cell<T> { read(): T; map<U>(f: (x: T) => U): Box<U> }
                    type Item<T> = T extends Box<infer U> ? U : never;
                    type Maybe<T> = { [K in keyof T]: T[K] | undefined };
                    function head<T extends Cell<unknown>>(box: T): T['value'] { return box.value; }
                    const pair: Pair<Cell<number>> = [{value: 20}, {value: 22}];
                    head<Cell<number>>(pair[0]) + head<Cell<number>>(pair[1])
                    """;
    private static final String MODULE = """
                    export interface Result<T> { value: T }
                    export type Response<T> = Promise<Result<T>>;
                    export async function load<T>(value: T): Response<T> { return {value}; }
                    const extract = async <T,>(result: Response<T>): Promise<T> => (await result).value;
                    export const answer = await extract<number>(load<number>(42));
                    """;

    private static Source oxc(String text, String name) {
        return Source.newBuilder("ts", text, name).mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean test, Object detail) {
        if (!test) {
            throw new AssertionError(detail);
        }
    }

    private static void metadata(String text, String name) {
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", text, name).build();
        var actual = OxcProgram.parse(source).types();
        var expected = TypeScript.parse(text, TypeScript.Mode.TYPED, name.endsWith(".mts"));
        check(!actual.isEmpty() && actual.equals(expected.types()), "Oxc types " + actual + " expected " + expected.types());
        check(expected.hints().isEmpty(), "Nested type arguments or constraints leaked into hints " + expected.hints());
    }

    private static void reject(Context ts, String text) {
        try {
            ts.parse(oxc(text, "invalid.ts"));
            throw new AssertionError("Unexpected Oxc support for " + text);
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    static void run(boolean bci) {
        for (String text : List.of(IDENTITY, TYPES,
                        "type Alias<T> = (this: object, x: T, ...xs: T[]) => T; type Callback = <T>(x: T) => T;",
                        "let elements: readonly (string | number)[]; let result: ns.A<ns.B<boolean | null>>;",
                        "type Tuple = [a: bigint, b?: symbol, ...c: any[]]; type Tag = false | -1 | 42n | 'ok';",
                        "type Guard = (item: unknown) => item is string; type Dict<T> = { [key: string]: T };",
                        "const make = <T extends {key: string}, U = T>(x: U): U => x; (make)<Foo, Bar>({key: 'x'});",
                        "let deep: " + "A<".repeat(63) + "string" + ">".repeat(63) + ";")) {
            metadata(text, "generics.ts");
        }
        metadata(MODULE, "generics.mts");
        String importedType = "type Imported<T> = import('./absent').Value<T>; 42";
        metadata(importedType, "import-type.ts");
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            check(ts.eval(oxc(importedType, "import-type.ts")).asInt() == 42, "type import performed a runtime load");
            check(ts.eval(oxc(IDENTITY, "identity.ts")).asInt() == 42, "type arguments changed the runtime value");
            check(ts.eval("js", "identity.length === 1 && copy.length === 1 && copy.name === 'copy'").asBoolean(), "callable shape");
            check(ts.eval(oxc(TYPES, "types.ts")).asInt() == 42, "nested generic values");
            check(ts.eval("js", "typeof Pair === 'undefined' && typeof Box === 'undefined'").asBoolean(), "runtime type bindings");
            check(ts.eval(oxc("identity<typeof copy>(copy)<number>(42)", "chained.ts")).asInt() == 42, "chained calls");
            check(ts.eval(oxc("identity<never>() === undefined", "empty.ts")).asBoolean(), "zero value arguments");
            check(ts.eval(oxc("""
                            let order = 0;
                            function plus<T>(x: T) { return this.base + x; }
                            const target = {base: 40, plus};
                            function receiver() { order = order * 10 + 1; return target; }
                            function arg() { order = order * 10 + 2; return 2; }
                            receiver().plus<number>(identity<number>(arg())) === 42 && order === 12
                            """, "receiver.ts")).asBoolean(), "lost receiver or argument order");
            var exports = ts.eval(oxc(MODULE, "generics.mts"));
            check(exports.getMember("answer").asInt() == 42 && !exports.hasMember("Result") && !exports.hasMember("Response"), exports);
            check(ts.eval(oxc("const specialized = identity<number>; specialized(42)", "instantiation.ts")).asInt() == 42, "generic instantiation");
            for (String text : List.of("namespace N { export const value = ; }", "type Bad<T> = import('./types').Bad<;",
                            "const unresolved = identity<number,;", "const broken = <T extends>(x:T) => x;",
                            "let deep: " + "A<".repeat(64) + "string" + ">".repeat(64) + ";")) {
                reject(ts, text);
            }
        }
        System.out.println("PASS erased generics, type declarations and Oxc metadata, js.bci=" + bci);
    }
}
