package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

final class DeclarationTest {
    private static void check(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    static void run() {
        String code = """
                        /* 🚀 */ import type { External } from './absent';
                        export const π: number;
                        export class Box<T extends External> { constructor(item: T); get value(): T; }
                        export default interface API { <T>(value: T): Box<T> }
                        """;
        var types = TypeScript.declarations(code);
        check(types.stream().filter(n -> n.parent() == -1).count() == 4, types);
        check(types.stream().allMatch(n -> n.ownerKind().equals("Program")), types);
        check(types.stream().anyMatch(n -> n.kind().equals("TSNumberKeyword") && n.span().start() == code.indexOf("number")), types);
        check(types.stream().anyMatch(n -> n.span().text(code).equals("π")), types);
        check(TypeScript.declarations("").isEmpty(), "empty declaration file");
        check(!TypeScript.declarations("declare function fn(x: string): number; export = fn;").isEmpty(), "declaration export assignment");
        try {
            TypeScript.declarations("export interface Broken { field: }");
            throw new AssertionError("Invalid signature accepted");
        } catch (IllegalArgumentException expected) {
            check(Objects.requireNonNull(expected.getMessage()).contains("byte"), expected);
        }
        check(types.getFirst().span().text(code).startsWith("import type"), "facts expired");
        for (var mode : TypeScript.Mode.values()) {
            var stripped = TypeScript.parse("export default interface X { value: number }", mode, true);
            check(!stripped.javascript().contains("export"), stripped);
        }
        System.out.println("PASS declaration grammar, detached signatures and ambient exports");
    }

    static void runtime(boolean bci) {
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            for (String code : List.of(
                            "declare class Ambient { value: number; } declare let unused: number; typeof Ambient === 'undefined' && typeof unused === 'undefined'",
                            "function overload(n: number): number; function overload(n: string): string; function overload(n: any) {return n;} overload(42) === 42",
                            "function direct(a: number){ return eval('a + 2') } direct(40) === 42",
                            "function nested(a: number){ let b=2; return function(){return eval('a+b')} } nested(40)() === 42",
                            "function params(a: number, b=eval('a + 2')){return b} params(40) === 42",
                            "function indirect(hidden: number){return eval?.('typeof hidden')} indirect(1) === 'undefined'",
                            "function shadow(eval: Function) { return eval(42); } shadow(x => x) === 42",
                            "function own() { return eval('arguments[0]') } own(42) === 42",
                            "function lexical(){return ((x: number) => (()=>eval('arguments[0]+2'))())(1)} lexical(40) === 42",
                            "function receiver() {return (()=>eval('this.x'))()} receiver.call({x:42}) === 42",
                            "class Base { get n() { return 2; } } class Child extends Base { x=40; f() { return eval('this.x + super.n'); } } new Child().f() === 42")) {
                check(ts.eval(Source.newBuilder("ts", code, "scope.ts").mimeType("application/typescript").buildLiteral()).asBoolean(), code);
            }
        }
        System.out.println("PASS overloads, ambient declarations and JS evaluation scopes bci=" + bci);
    }
}
