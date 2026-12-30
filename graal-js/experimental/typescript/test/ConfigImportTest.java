package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Value import preservation is opt-in and must apply to the entire TypeScript graph. */
final class ConfigImportTest {
    private static Context.Builder context(boolean bci, Path dir) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true")
                        .option("js.import-attributes", "true").option("js.json-modules", "true")
                        .option("ts.config-directory", dir.toString());
    }

    private static String config(boolean enabled) {
        return """
                        { "compilerOptions": { "verbatimModuleSyntax": %s } }
                        """.formatted(enabled);
    }

    private static Source source(Path dir, String name, String code) throws IOException {
        var path = Files.writeString(dir.resolve(name), code);
        return Source.newBuilder("ts", path.toFile()).mimeType("application/typescript").build();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void fails(Context ts, Source input, String detail) {
        ts.parse(input);
        try {
            ts.eval(input);
            throw new AssertionError("Expected " + detail + " for " + input.getName());
        } catch (PolyglotException error) {
            check(error.isGuestException() && !error.isInternalError() && Objects.requireNonNull(error.getMessage()).contains(detail), error);
        }
    }

    private static void sharedSources(boolean bci, Path dir) throws IOException {
        Files.writeString(dir.resolve("named.ts"), "globalThis.trace.push('named'); export const unused: number = 1;");
        Files.writeString(dir.resolve("default.ts"), "globalThis.trace.push('default'); export default 2;");
        Files.writeString(dir.resolve("space.ts"), "globalThis.trace.push('space'); export const item = 3;");
        Files.writeString(dir.resolve("effect.ts"), "globalThis.trace.push('effect');");
        Files.writeString(dir.resolve("mixed.ts"), "globalThis.trace.push('mixed'); export const answer: number = 42;");
        var entry = source(dir, "entry.mts", """
                        import type { Absent } from './no-types.ts';
                        import { type Missing } from './no-inline.ts';
                        export type { Gone } from './no-exports.ts';
                        import { type Ghost, unused } from './named.ts';
                        import unusedDefault from './default.ts';
                        import * as unusedNamespace from './space.ts';
                        import {} from './effect.ts';
                        import { type Unavailable, answer } from './mixed.ts';
                        export default answer;
                        """);
        Files.writeString(dir.resolve("link.ts"), "globalThis.linkRan = true; export const present = 42;");
        var link = source(dir, "link-check.mts", """
                        import { present, notExported, type Missing } from './link.ts';
                        export default present;
                        """);
        Files.writeString(dir.resolve("wrong.mjs"), "globalThis.wrongRan = true; export default 1;");
        var attributes = source(dir, "attributes.mts", """
                        import type { Absent } from './no-types.json' with {type: 'json'};
                        import unused from './wrong.mjs' with {type: 'json'};
                        export default 42;
                        """);
        // Reuse each cached Source and the Engine, including an explicit opt-out after opt-in.
        try (var engine = Engine.create("js", "ts");
                        var defaults = context(bci, dir).engine(engine).build();
                        var enabled = context(bci, dir).engine(engine).option("ts.config", config(true)).build();
                        var disabled = context(bci, dir).engine(engine).option("ts.config", config(false)).build()) {
            for (var ts : new Context[]{defaults, enabled, disabled}) {
                ts.eval("js", "globalThis.trace = [];");
                check(ts.eval(entry).getMember("default").asInt() == 42, "used value was elided");
                var trace = ts.eval("js", "globalThis.trace.join(',')").asString();
                if (ts == enabled) {
                    check(trace.equals("named,default,space,effect,mixed"), trace);
                    fails(ts, link, "notExported");
                    check(ts.eval("js", "!globalThis.linkRan").asBoolean(), "failed link executed a dependency");
                    fails(ts, attributes, "TypeError");
                } else {
                    check(trace.equals("effect,mixed"), trace);
                    check(ts.eval(link).getMember("default").asInt() == 42, "unused binding was linked");
                    check(ts.eval(attributes).getMember("default").asInt() == 42, "unused attributed import was loaded");
                }
                check(ts.eval("js", "!globalThis.wrongRan").asBoolean(), "wrong module type was evaluated");
            }
        }
    }

    private static void requireGraph(boolean bci, Path dir) throws IOException {
        var loader = source(dir, "loader.cts", "module.exports = (file: string) => require(file);");
        Files.writeString(dir.resolve("sync.ts"), "globalThis.syncRan = true; export const item: number = 1;");
        Files.writeString(dir.resolve("sync-entry.mts"), "import { item } from './sync.ts'; export default 42;");
        Files.writeString(dir.resolve("early.cts"), "globalThis.earlyRan = true; module.exports = 1;");
        Files.writeString(dir.resolve("async.ts"), """
                        globalThis.asyncRan = true;
                        export const unused: number = await Promise.resolve(1);
                        """);
        Files.writeString(dir.resolve("bridge.ts"), "import { unused } from './async.ts'; export const answer = 42;");
        Files.writeString(dir.resolve("parent.mts"), "import './early.cts'; export { answer } from './bridge.ts';");
        var dynamic = source(dir, "dynamic.mts", "export const loaded = await import('./parent.mts');");
        for (boolean enabled : new boolean[]{false, true}) {
            try (var ts = context(bci, dir).option("ts.config", config(enabled))
                            .option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString()).build()) {
                var load = ts.eval(loader);
                check(load.execute("./sync-entry.mts").getMember("default").asInt() == 42, "synchronous require");
                check(ts.eval("js", "!!globalThis.syncRan").asBoolean() == enabled, "require ignored import policy");
                if (enabled) {
                    try {
                        load.execute("./parent.mts");
                        throw new AssertionError("require missed the transitive await");
                    } catch (PolyglotException error) {
                        check(error.isGuestException() && !error.isInternalError(), error);
                        var guest = error.getGuestObject();
                        check(guest != null && guest.hasMember("code") && guest.getMember("code").asString().equals("ERR_REQUIRE_ASYNC_MODULE"), error);
                    }
                    check(ts.eval("js", "!globalThis.earlyRan && !globalThis.asyncRan").asBoolean(), "preflight executed a dependency");
                } else {
                    check(load.execute("./parent.mts").getMember("answer").asInt() == 42, "elided await blocked require");
                }
                check(ts.eval(dynamic).getMember("loaded").getMember("answer").asInt() == 42, "async import after require");
                check(ts.eval("js", "!!globalThis.asyncRan").asBoolean() == enabled, "transitive import ignored import policy");
                check(ts.eval("js", "globalThis.earlyRan").asBoolean(), "import skipped the side-effect request");
            }
        }
    }

    static void run(boolean bci) throws IOException {
        var dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-import-config-");
        try {
            sharedSources(bci, dir);
            requireGraph(bci, dir);
        } finally {
            try (var files = Files.walk(dir)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS configured value imports, link checks and async graph preflight, js.bci=" + bci);
    }
}
