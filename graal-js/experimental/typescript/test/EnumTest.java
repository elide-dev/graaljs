package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Execute enum declarations through the borrowed AST and compare a common subset to Bun. */
final class EnumTest {
    private static final String PROGRAM = """
                    export enum Flags { None, One = 1 << 0, Two = 1 << 1, Both = One | Two, Next, Name = "name", Copy = Name, Label = Name + "!" }
                    const first = Flags;
                    export enum Flags { Extra = Next + 1, Last }
                    const enum Colors { Red = -2, Green, Blue, Cyan = 3, Aqua = 3 }
                    enum Label { "quoted-key" = "value", π = 42, Result = π - 1, Ref = Flags.Both + 2 }
                    enum Qualified { A = Label.Result, B, C = Flags.Label }
                    let calls = 0;
                    function next() { calls++; return 42; }
                    enum Mixed { Value = next(), Captured = ((n: number) => n + Value)(1), Shadow = ((Value: number) => Value)(3) }
                    export default [first === Flags, Flags.Both, Flags[4], Flags.Last, Flags[6], Flags.Name, Flags.Copy, Flags.Label,
                        Flags["name"] === undefined, Colors.Green, Colors[-1], Colors[3], Label["quoted-key"], Label[42], Label.Ref,
                        Qualified.B, Qualified.C, Qualified["name!"] === undefined, Mixed[42], Mixed.Captured, Mixed.Shadow, calls].join(",");
                    """;
    private static final String EXPECTED = "true,3,Next,6,Last,name,name,name!,true,-1,Green,Aqua,value,π,5,42,name!,true,Value,43,3,1";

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
        var dir = Files.createTempDirectory("graaljs-ts-enum-");
        try {
            Files.writeString(dir.resolve("flags.ts"), PROGRAM);
            ResolutionTest.reference(dir, "TS_BUN", "flags.ts", EXPECTED);
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    private static void sourceRanges() {
        String text = "/* 🚀 */ enum Δ { π = 42, Φ = (π as number) + 1 }";
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "unicode.ts").build();
        var program = OxcProgram.parse(input);
        var root = program.root().getBody().getStatements();
        check(root.getFirst().getStart() == text.indexOf("enum") && root.getLast().getFinish() == text.length(), root);
        check(program.types().stream().anyMatch(type -> type.span().start() == text.indexOf("number") &&
                        type.span().end() == text.indexOf("number") + 6), program.types());
    }

    static void run(boolean bci) throws IOException {
        if (!bci) {
            compareWithBun();
        }
        sourceRanges();
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                        .option("js.esm-eval-returns-exports", "true").build()) {
            var exports = ts.eval(source(PROGRAM, "flags.mts"));
            check(exports.getMember("default").asString().equals(EXPECTED), exports.getMember("default"));
            check(exports.getMember("Flags").getMember("Extra").asInt() == 5 && !exports.hasMember("Mixed"), exports);
            for (String code : List.of(
                            "enum Color { Red, Green, Blue } Color[0] === 'Red' && Color.Blue === 2",
                            "enum E { E = 41, Result = E + 1 } E.Result === 42",
                            "enum Names { ['π'] = 42, [`𐐀`] = 'tag' } Names.π === 42 && Names['𐐀'] === 'tag'",
                            "enum Text { Item = 'v', Alias = Item, Copy = Text.Alias } Text.Copy === 'v' && Text.v === undefined",
                            "enum Quoted { '' = 1, ':enum' = 2, 'x-y' = 3, Last } Quoted[''] === 1 && Quoted[':enum'] === 2 && Quoted.Last === 4",
                            "let reads = 0; enum Saved { A = 3 } Object.defineProperty(Saved, 'A', {get: () => ++reads}); enum Saved { B = 4 } reads === 0 && Saved.B === 4",
                            "enum Mode { Read = 40 } namespace Mode { export function read() { return Mode.Read + 2 } } Mode.read() === 42",
                            "namespace N { export enum Role { User = 41, Admin } } N.Role.Admin === 42 && N.Role[42] === 'Admin'",
                            "enum Empty {} Object.keys(Empty).length === 0",
                            "enum Merge { A, B } enum Merge { C, D = B + 41 } Merge.C === 0 && Merge[0] === 'C' && Merge.D === 42",
                            "declare enum External { A } typeof External === 'undefined'",
                            "function local(n: number) { enum L { A = n, B = A + 2 } return () => L.B; } local(40)() === 42",
                            "let branch; { enum Hidden { A = 42 } branch = Hidden.A; } branch === 42 && typeof Hidden === 'undefined'",
                            "const Outer = 3; enum Local { Outer = 40, Value = Outer + 2 } Local.Value === 42 && Outer === 3")) {
                check(ts.eval(source(code, "local.ts")).asBoolean(), code);
            }
            for (String code : List.of("enum E { A = }", "enum E { A, A }", "enum E { S = 's', T }", "enum E { [bad()] = 42 }")) {
                try {
                    ts.parse(source(code, "invalid.ts"));
                    throw new AssertionError("Accepted invalid enum " + code);
                } catch (PolyglotException error) {
                    check(error.isSyntaxError() && !error.isInternalError(), error);
                }
            }
        }
        System.out.println("PASS TypeScript numeric, string, computed, merged and exported enums, js.bci=" + bci);
    }
}
