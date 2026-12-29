package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** A namespace has one shared object, a lexical scope per body and live property references. */
final class NamespaceTest {
    private static final String PROGRAM = """
                    export namespace Counter {
                        export let [a, b = a + 40]: [number, number?] = [2];
                        export let {value: x, y = x + 40} = {value: 2};
                        export let total = 10;
                        export function read() { return future; }
                        const privateValue = 21;
                        export function double() { return privateValue * 2; }
                    }
                    const first = Counter;
                    const total = -1;
                    export namespace Counter {
                        export const future = 42;
                        export function bump() { return ++Counter.total; }
                        export function local(total: number) { return () => total; }
                        export function hidden() { return typeof privateValue; }
                        export namespace Nested { export let n = 40; }
                    }
                    export namespace Counter.Nested {
                        export function answer() { return n + a; }
                    }
                    export namespace Types { export interface Box<T> { value: T } }
                    const initial = Counter.b;
                    Counter.total = 41;
                    const result = [first === Counter, initial, Counter.y, Counter.bump(), Counter.total, total,
                        Counter.read(), Counter.double(), Counter.local(42)(), Counter.hidden(), Counter.Nested.answer()];
                    Counter.Nested.n = 41;
                    export default [...result, Counter.Nested.answer()].join(',');
                    """;
    private static final String EXPECTED = "true,42,42,42,42,-1,42,42,42,undefined,42,43";

    private static Source source(String text, String name) {
        return Source.newBuilder("ts", text, name).mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static void compareWithBun() throws IOException {
        if (System.getenv("TS_BUN") == null) {
            return;
        }
        var dir = Files.createTempDirectory("graaljs-ts-namespace-");
        try {
            Files.writeString(dir.resolve("namespaces.ts"), PROGRAM);
            ResolutionTest.reference(dir, "TS_BUN", "namespaces.ts", EXPECTED);
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void scripts(Context ts) {
        for (String code : List.of(
                        "namespace Test {export let [a,b=a+40]=[2]} Test.b === 42",
                        "namespace Defaults {export let [a,b=a+39]=[2];} namespace Defaults {export function inc(){return ++b;}} Defaults.inc() === 42",
                        "namespace M {export let x=1;} namespace M {export function get(){return x;}} M.get() === 1",
                        "namespace Multi {export let a: number /* = */ = 2, b: number = a + 40;} Multi.b === 42",
                        "namespace Capture {export let [a,b=()=>a]=[2];} Capture.a = 42; Capture.b() === 42",
                        "namespace Mapped {export const {key, [key]: value, ...rest} = {key:'n', n:40, extra:2};} Mapped.value + Mapped.rest.extra === 42",
                        "namespace Mixed {export let [{n},...tail]=[{n:40},2]; export const answer=n+tail[0];} Mixed.answer === 42",
                        "namespace Unset {export let x: number;} !Object.hasOwn(Unset,'x')",
                        "namespace Var {export var x=42;} namespace Var {export var x;} Var.x === 42",
                        "namespace Forward {export function f(){return value;}} namespace Forward {export const value=42;} Forward.f() === 42",
                        "namespace Live {export let value=40; export function inc(){value++;}} Live.value=41; Live.inc(); Live.value === 42",
                        "namespace Assign {export let x=0;} namespace Assign {export function run(){({x}={x:42});}} Assign.run(); Assign.x === 42",
                        "namespace Local {export let x=1;} namespace Local {const x=42;export function f(){return x;}} Local.f() === 42 && Local.x === 1",
                        "namespace Block {export let x=1; export function f(){ {let x=42; return () => x;} }} Block.f()() === 42",
                        "namespace Private {namespace A {export const x=42;} export const value=A.x;} namespace Private {export const hidden=typeof A;} " +
                                        "Private.value === 42 && Private.hidden === 'undefined' && !('A' in Private)",
                        "namespace Top {export let x=1; export namespace Sub {export let x=42;} export namespace Sub {export function get(){return x;}}} Top.Sub.get() === 42",
                        "namespace Tree.Leaf {export const value=42;} namespace Tree {export function get(){return Leaf.value;}} Tree.get() === 42",
                        "/* 🚀 */ namespace Καφές {export let π=41;} namespace Καφές {export function read(){return ++\\u03c0;}} Καφές.read() === 42",
                        "function fn(n:number){return fn.step+n;} namespace fn {export const step=2;} fn(40) === 42",
                        "class Point {value=40;} namespace Point {export const offset=2;} new Point().value + Point.offset === 42",
                        "namespace Factory {export class Item {value=42;}} namespace Factory {export function make(){return new Item();}} Factory.make().value === 42",
                        "module Legacy {export const answer=42;} Legacy.answer === 42",
                        "declare namespace External {export let x:number;} typeof External === 'undefined'",
                        "namespace Erased {export interface T {}; export type Value=number;} typeof Erased === 'undefined'",
                        "namespace TypePath.Only {type T=string;} typeof TypePath === 'undefined'",
                        "namespace AliasOnly {import X = Missing.Value;} typeof AliasOnly === 'undefined'",
                        "namespace Empty {} typeof Empty === 'undefined'")) {
            try {
                check(ts.eval(source(code, "local.ts")).asBoolean(), code);
            } catch (PolyglotException e) {
                throw new AssertionError(code, e);
            }
        }
        for (String code : List.of("namespace N {export const x=;}", "namespace A. {}", "function f(){namespace Local {export const x=42;}}",
                        "namespace Broken {export let [a,a]=[1,2];}")) {
            try {
                ts.parse(source(code, "invalid.ts"));
                throw new AssertionError("Accepted invalid namespace " + code);
            } catch (PolyglotException e) {
                check(e.isSyntaxError() && !e.isInternalError(), code + " " + e);
            }
        }
    }

    static void run(boolean bci) throws IOException {
        if (!bci) {
            compareWithBun();
        }
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            var exports = ts.eval(source(PROGRAM, "namespaces.mts"));
            check(exports.getMemberKeys().equals(Set.of("Counter", "default")), exports.getMemberKeys());
            check(exports.getMember("default").asString().equals(EXPECTED), exports.getMember("default"));
            var counter = exports.getMember("Counter");
            counter.putMember("total", 99);
            check(counter.invokeMember("bump").asInt() == 100 && !counter.hasMember("privateValue"), counter);
            scripts(ts);
        }
        System.out.println("PASS TypeScript namespace merging, shadowing, live properties, destructuring and erasure, js.bci=" + bci);
    }
}
