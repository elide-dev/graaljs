package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

/** Exercise the direct parser through the same module loads and calls as ordinary GraalJS. */
final class ModuleTest {
    private static final String DIRECT = "application/typescript+ir";
    private static final String MODULE = "application/javascript+module";

    private static Context.Builder context(boolean bci) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true");
    }

    private static Source direct(String name, String code) {
        return Source.newBuilder("ts", code, name).mimeType(DIRECT).buildLiteral();
    }

    private static Source file(Path path) throws IOException {
        boolean js = path.toString().endsWith(".mjs");
        return Source.newBuilder(js ? "js" : "ts", path.toFile()).mimeType(js ? MODULE : DIRECT).build();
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
            check(e.isGuestException() && !e.isInternalError() && e.getMessage().contains(detail), e);
        }
    }

    private static void standalone(Context ts) {
        for (String name : List.of("script.ts", "script.cts")) {
            check(ts.eval(direct(name, "this === globalThis")).asBoolean(), name);
        }
        for (var source : List.of(direct("empty.mts", ""), direct("forced.mts", "42"), direct("auto.ts", "export {}; 42"))) {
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
        var types = DirectIR.parse(source).types();
        check(!types.isEmpty() && types.equals(TypeScript.parse(code, TypeScript.Mode.TYPED, true).types()), types);
        var ns = ts.eval(direct("unicode.ts", code));
        check(ns.getMemberKeys().equals(Set.of("answer", "top", "bare", "captured", "default")), ns.getMemberKeys());
        check(ns.getMember("answer").asInt() == 42 && ns.getMember("default").execute(21).asInt() == 42, ns);
        check(ns.getMember("top").asBoolean(), "top");
        check(ns.getMember("bare").asBoolean(), "strict");
        check(ns.getMember("captured").execute().asBoolean(), "captured");
        check(ts.eval("js", "typeof π === 'undefined' && typeof twice === 'undefined'").asBoolean(), "module leaked into script scope");
        var erased = ts.eval(direct("type-only.mts", """
                        import type { Ghost } from './absent.ts';
                        export type { Ghost };
                        export default 42;
                        """));
        check(erased.getMemberKeys().equals(Set.of("default")) && erased.getMember("default").asInt() == 42, erased);

        var meta = ts.eval(direct("metadata.ts", "export const read = () => import.meta.url; export const same = import.meta === import /* comment */ .meta;"));
        check(meta.getMember("same").asBoolean() && meta.getMember("read").execute().asString().contains("metadata.ts"), meta);
        var forced = Source.newBuilder("ts", "globalThis.moduleThis = this;", "plain.ts").mimeType("application/typescript+module").buildLiteral();
        ts.eval(forced);
        check(ts.eval("js", "globalThis.moduleThis === undefined").asBoolean(), forced);
        var onlyTypes = ts.eval(direct("inline.mts", "import {type Ghost} from './missing.ts'; export {type Ghost}; export default (x: number) => x;"));
        check(onlyTypes.getMember("default").execute(42).asInt() == 42, onlyTypes);
        check(onlyTypes.getMember("default").getMember("name").asString().equals("default"), onlyTypes);
        var erasedModule = ts.eval(direct("erased.ts", "import type { T } from './missing'; globalThis.erased = this === undefined;"));
        check(erasedModule.getMemberKeys().isEmpty() && ts.eval("js", "globalThis.erased").asBoolean(), "type-only module lost strictness");
        reject(ts, direct("meta.cts", "import.meta.url"));
        reject(ts, direct("bad.cts", "export const value: number = 1;"));
        reject(ts, direct("import.cts", "import './absent.ts';"));
        for (String invalid : List.of("export { missing };", "export default 1; export default 2;",
                        "export const n = 1; export { n };", "import { x } from './dep.ts'; const x = 2;",
                        "export const answer = 42 as number;", "export const broken: = 0;")) {
            reject(ts, direct("invalid.ts", invalid));
        }
        fails(ts, direct("strict.mts", "undeclaredValue = 42;"), "ReferenceError");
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
            for (String name : List.of("cycle.mjs", "cycle.ts")) {
                var value = (name.endsWith(".mjs") ? js : ts).eval(file(dir.resolve(name)));
                check(value.getMember("same").asBoolean(), "cycle loaded a second instance of " + name);
            }

            var renamed = Files.writeString(dir.resolve("renamed.mts"), "globalThis.renamed = this === undefined;");
            var display = Source.newBuilder("ts", renamed.toFile()).name("display.ts").mimeType(DIRECT).build();
            ts.eval(display);
            check(ts.eval("js", "globalThis.renamed").asBoolean(), "actual .mts path must win over display name");
            var mixed = Files.writeString(dir.resolve("mixed.ts"), """
                            import { type Ignored, count as value } from './counter.ts';
                            export { type Ignored, value };
                            export { type Ghost, bump } from './counter.ts';
                            """);
            var mixedNs = ts.eval(file(mixed));
            check(mixedNs.getMemberKeys().equals(Set.of("value", "bump")) && mixedNs.getMember("value").asInt() == 21, mixedNs);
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
        System.out.println("PASS direct modules, namespace exports, graph identity, cycles, live bindings and load errors, js.bci=" + bci);
    }
}
