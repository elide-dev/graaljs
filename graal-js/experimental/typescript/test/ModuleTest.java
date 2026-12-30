package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

/** Exercise the Oxc frontend through the same module loads and calls as ordinary GraalJS. */
final class ModuleTest {
    private static final String TYPESCRIPT = "application/typescript";
    private static final String MODULE = "application/javascript+module";

    private static Context.Builder context(boolean bci) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true");
    }

    private static Source literal(String name, String code) {
        return Source.newBuilder("ts", code, name).mimeType(TYPESCRIPT).buildLiteral();
    }

    private static Source file(Path path) throws IOException {
        boolean js = path.toString().endsWith(".mjs");
        return Source.newBuilder(js ? "js" : "ts", path.toFile()).mimeType(js ? MODULE : TYPESCRIPT).build();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void reject(Context context, Source source) {
        try {
            context.parse(source);
            throw new AssertionError("Expected a syntax error in " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    private static void fails(Context context, Source source, String detail) {
        try {
            context.eval(source);
            throw new AssertionError("Expected module failure in " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isInternalError() && Objects.requireNonNull(e.getMessage()).contains(detail), e);
        }
    }

    private static void standalone(Context ts) {
        for (String name : List.of("script.ts", "script.cts")) {
            check(ts.eval(literal(name, "this === globalThis")).asBoolean(), name);
        }
        for (var source : List.of(literal("empty.mts", ""), literal("forced.mts", "42"), literal("auto.ts", "export {}; 42"))) {
            var exports = ts.eval(source);
            check(exports.hasMembers() && exports.getMemberKeys().isEmpty(), source);
        }
        String code = """
                        /* 🚀 */ export { π as answer };
                        const π: number = 42;
                        export const top = this === undefined;
                        function strict() { return this === undefined; }
                        export const bare = strict();
                        export const captured = () => this === undefined;
                        export default function twice(n: number): number { return n * 2; }
                        """;
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", code, "unicode.ts").build();
        var types = OxcProgram.parse(source).types();
        check(!types.isEmpty() && types.equals(TypeScript.parse(code, TypeScript.Mode.TYPED, true).types()), types);
        var ns = ts.eval(literal("unicode.ts", code));
        check(ns.getMemberKeys().equals(Set.of("answer", "top", "bare", "captured", "default")), ns.getMemberKeys());
        check(ns.getMember("answer").asInt() == 42 && ns.getMember("default").execute(21).asInt() == 42, ns);
        check(ns.getMember("top").asBoolean(), "top");
        check(ns.getMember("bare").asBoolean(), "strict");
        check(ns.getMember("captured").execute().asBoolean(), "captured");
        check(ts.eval("js", "typeof π === 'undefined' && typeof twice === 'undefined'").asBoolean(), "module leaked into script scope");
        var anonymous = ts.eval(literal("anonymous.mts", "export default function (n: number): number { return n + 1; }"));
        check(anonymous.getMemberKeys().equals(Set.of("default")), anonymous);
        var increment = anonymous.getMember("default");
        check(increment.getMember("name").asString().equals("default") && increment.getMember("length").asInt() == 1, increment);
        check(increment.execute(41).asInt() == 42, increment);
        var named = ts.eval(literal("named.mts", """
                        export const answer = await double(21);
                        export default async function double(n: number): Promise<number> { return await Promise.resolve(n * 2); }
                        export { double as again };
                        """));
        check(named.getMember("answer").asInt() == 42 && named.getMember("default").equals(named.getMember("again")), named);
        check(named.getMember("default").getMember("name").asString().equals("double"), named);
        var erased = ts.eval(literal("type-only.mts", """
                        import type { Ghost } from './absent.ts';
                        export type { Ghost };
                        export default 42;
                        """));
        check(erased.getMemberKeys().equals(Set.of("default")) && erased.getMember("default").asInt() == 42, erased);

        var meta = ts.eval(literal("metadata.ts", "export const read = () => import.meta.url; export const same = import.meta === import /* comment */ .meta;"));
        check(meta.getMember("same").asBoolean() && meta.getMember("read").execute().asString().contains("metadata.ts"), meta);
        var forced = Source.newBuilder("ts", "globalThis.moduleThis = this;", "plain.ts").mimeType("application/typescript+module").buildLiteral();
        ts.eval(forced);
        check(ts.eval("js", "globalThis.moduleThis === undefined").asBoolean(), forced);
        var onlyTypes = ts.eval(literal("inline.mts", "import {type Ghost} from './missing.ts'; export {type Ghost}; export default (x: number) => x;"));
        check(onlyTypes.getMember("default").execute(42).asInt() == 42, onlyTypes);
        check(onlyTypes.getMember("default").getMember("name").asString().equals("default"), onlyTypes);
        var erasedModule = ts.eval(literal("erased.ts", "import type { T } from './missing'; globalThis.erased = this === undefined;"));
        check(erasedModule.getMemberKeys().isEmpty() && ts.eval("js", "globalThis.erased").asBoolean(), "type-only module lost strictness");
        check(ts.eval(literal("erased.cts", """
                        import { type A } from './absent.ts';
                        export type { A };
                        export { type B } from './also-absent.ts';
                        this === globalThis
                        """)).asBoolean(), "type-only declarations changed the script goal");
        reject(ts, literal("meta.cts", "import.meta.url"));
        reject(ts, literal("bad.cts", "export const value: number = 1;"));
        reject(ts, literal("import.cts", "import './absent.ts';"));
        for (String invalid : List.of("export { missing };", "export default 1; export default 2;",
                        "export const n = 1; export { n };", "import { x } from './dep.ts'; const x = 2;",
                        "export default function () {} export { default as default } from 'a';",
                        "export default function () {} export default function named() {}",
                        "import { '\\uD800' as x } from 'a';", "const x = 1; export { x as '\\uDC00' };",
                        "export const answer = 42 as ;", "export const broken: = 0;")) {
            reject(ts, literal("invalid.ts", invalid));
        }
        fails(ts, literal("strict.mts", "undeclaredValue = 42;"), "ReferenceError");
    }

    // These fixtures use only ': number' annotations. Build the JS oracle independently of strip mode.
    private static void pair(Path dir, String name, String code) throws IOException {
        Files.writeString(dir.resolve(name), code);
        Files.writeString(dir.resolve(jsName(name)), jsName(code).replace(": number", ""));
    }

    private static String jsName(String text) {
        return text.replace(".mts", ".mjs").replace(".ts", ".mjs");
    }

    private static void fixtures(Path dir) throws IOException {
        pair(dir, "initialize.ts", """
                        const seed: number = 20;
                        globalThis.moduleSeed = this === undefined ? seed : 0;
                        globalThis.moduleRuns = (globalThis.moduleRuns || 0) + 1;
                        """);
        pair(dir, "counter.ts", """
                        import './initialize.ts';
                        export let count: number = globalThis.moduleSeed;
                        export function bump(n: number): number { return count = count + n; }
                        export default count;
                        """);
        pair(dir, "barrel.mts", """
                        export * from './counter.ts';
                        export { count as current, default as initial } from './counter.ts';
                        export * as counter from './counter.ts';
                        """);
        Files.writeString(dir.resolve("twice.mjs"), "export const twice = x => x * 2;");
        pair(dir, "entry.ts", """
                        import '././initialize.ts';
                        import original, { bump as add } from './counter.ts';
                        import * as data from './barrel.mts';
                        import { twice } from './twice.mjs';
                        export { add };
                        export const identity = add === data.bump && data.counter.bump === add;
                        export const noDefault = data.default === undefined;
                        export const runs = globalThis.moduleRuns;
                        export const read = () => data.current + data.counter.count;
                        export const snapshot = data.initial;
                        export default twice(original + 1);
                        """);
        pair(dir, "cycle.ts", """
                        import { read } from './reader.mts';
                        export function answer(): number { return 42; }
                        export const same = answer === read();
                        """);
        pair(dir, "reader.mts", "import { answer } from './cycle.ts'; export function read() { return answer; }");
        // The dependency calls the anonymous function before its exporting module starts evaluation.
        pair(dir, "hoisted.ts", """
                        import { first } from './invoke.mts';
                        export const answer = await first;
                        export default async function (n: number) { return await Promise.resolve(n + 1); }
                        """);
        pair(dir, "invoke.mts", "import next from './hoisted.ts'; export const first = next(41);");
    }

    private static List<Object> exercise(Context context, Source source) {
        Value ns = context.eval(source);
        check(ns.getMemberKeys().equals(Set.of("add", "identity", "noDefault", "runs", "read", "snapshot", "default")), ns.getMemberKeys());
        var read = ns.getMember("read");
        return List.of(ns.getMember("identity").asBoolean(), ns.getMember("noDefault").asBoolean(), ns.getMember("runs").asInt(),
                        ns.getMember("default").asInt(), read.execute().asInt(), ns.getMember("add").execute(1).asInt(),
                        read.execute().asInt(), ns.getMember("snapshot").asInt());
    }

    private static void compareGraphs(Path dir, boolean bci) throws IOException {
        var files = IOAccess.newBuilder().allowHostFileAccess(true).build();
        try (var js = context(bci).allowIO(files).build(); var ts = context(bci).allowIO(files).build()) {
            var expected = exercise(js, file(dir.resolve("entry.mjs")));
            var actual = exercise(ts, file(dir.resolve("entry.ts")));
            check(expected.equals(List.of(true, true, 1, 42, 40, 21, 42, 20)), expected);
            check(actual.equals(expected), "TS module graph " + actual + " expected " + expected);
            for (String extension : List.of(".mjs", ".ts")) {
                var context = extension.equals(".mjs") ? js : ts;
                var value = context.eval(file(dir.resolve("cycle" + extension)));
                check(value.getMember("same").asBoolean(), "cycle loaded a second instance of cycle" + extension);
                var hoisted = context.eval(file(dir.resolve("hoisted" + extension)));
                check(hoisted.getMember("answer").asInt() == 42 && hoisted.getMember("default").getMember("name").asString().equals("default"), hoisted);
            }

            var renamed = Files.writeString(dir.resolve("renamed.mts"), "globalThis.renamed = this === undefined;");
            var display = Source.newBuilder("ts", renamed.toFile()).name("display.ts").mimeType(TYPESCRIPT).build();
            ts.eval(display);
            check(ts.eval("js", "globalThis.renamed").asBoolean(), "actual .mts path must win over display name");
            var mixed = Files.writeString(dir.resolve("mixed.ts"), """
                            /* 🚀 */ import { type Ignored, unused as π, count as value } from './counter.ts';
                            export { type Ignored, value };
                            export { type Ghost, bump } from './counter.ts';
                            """);
            var mixedNs = ts.eval(file(mixed));
            check(mixedNs.getMemberKeys().equals(Set.of("value", "bump")) && mixedNs.getMember("value").asInt() == 21, mixedNs);
            Files.writeString(dir.resolve("a.ts"), "const n = 42; export { n as 'v\\x61lue', n as '\\uD83D\\uDE80' };");
            var escaped = Files.writeString(dir.resolve("escaped.mts"), """
                            import { 'v\\x61lue' as answer, '\\u{1F680}' as rocket } from './\\x61.ts';
                            export { answer as 'a\\x6eswer' };
                            export { 'v\\x61lue' as copy } from './a.ts';
                            export * as 'n\\x73' from './a.ts';
                            export default rocket;
                            """);
            var cooked = ts.eval(file(escaped));
            check(cooked.getMember("answer").asInt() == 42 && cooked.getMember("copy").asInt() == 42, cooked);
            check(cooked.getMember("default").asInt() == 42 && cooked.getMember("ns").getMember("🚀").asInt() == 42, cooked);
            var missing = Files.writeString(dir.resolve("missing.ts"), "import './absent.ts';");
            fails(ts, file(missing), "absent.ts");
            var broken = Files.writeString(dir.resolve("broken.ts"), "import { missing } from './counter.ts'; globalThis.ran = missing;");
            fails(ts, file(broken), "missing");
            check(ts.eval("js", "globalThis.ran === undefined").asBoolean(), "module ran after failed linking");
        }
    }

    static void run(boolean bci) throws IOException {
        Path dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-modules-");
        try {
            fixtures(dir);
            try (var denied = context(bci).allowIO(IOAccess.NONE).build()) {
                standalone(denied);
                var source = file(dir.resolve("entry.ts"));
                denied.parse(source);
                fails(denied, source, "allowed");
            }
            compareGraphs(dir, bci);
        } finally {
            try (var files = Files.list(dir)) {
                for (var file : files.toList()) {
                    Files.delete(file);
                }
            }
            Files.delete(dir);
        }
        System.out.println("PASS Oxc modules, hoisted default functions, namespace exports, graph identity, cycles, live bindings and load errors, js.bci=" + bci);
    }
}
