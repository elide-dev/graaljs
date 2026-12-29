package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Opt-in CommonJS file entries use the same wrapper bindings and module cache as require(). */
final class CommonJSTest {
    private static final String OXC = "application/typescript";
    private static final String EXPECTED = "true,true,true,true,1,42";

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Source file(Path dir, String name) throws IOException {
        return Source.newBuilder("ts", dir.resolve(name).toFile()).mimeType(OXC).build();
    }

    private static void fixtures(Path dir) throws IOException {
        Files.writeString(dir.resolve("broken.ts"), "const ok: number = 1;\nconst bad: = ok;\n");
        Files.writeString(dir.resolve("catch.cts"), """
                        try { require('./broken.ts'); }
                        catch (e) { module.exports = e instanceof SyntaxError && e.message.includes('broken.ts:2:11 Unexpected token'); }
                        """);
        Files.writeString(dir.resolve("entry.ts"), """
                        const privateValue: number = 2;
                        const first = require('./dep.ts');
                        const second = require('././dep.ts');
                        const nested = require('./nested/reader.cts');
                        const twice = require('./plain.js');
                        module.exports = [this === exports, exports === module.exports,
                            first === second, first === nested(), globalThis.loads,
                            twice(first.base) + privateValue].join(',');
                        """);
        Files.writeString(dir.resolve("dep.ts"), """
                        const privateValue: number = 20;
                        globalThis.loads = (globalThis.loads || 0) + 1;
                        exports.base = privateValue;
                        """);
        Files.writeString(dir.resolve("target.cts"), """
                        const get = () => new.target;
                        module.exports = new.target === undefined && get() === undefined && eval("new.target") === undefined;
                        """);
        Files.writeString(dir.resolve("read-target.cts"), "module.exports = require('./target.cts');");
        Files.createDirectory(dir.resolve("nested"));
        Files.writeString(dir.resolve("nested/path.cts"), "module.exports = require.resolve;");
        Files.writeString(dir.resolve("nested/dep.ts"), "module.exports = 42;");
        Files.writeString(dir.resolve("nested.ts"), "module.exports = 0;");
        Files.writeString(dir.resolve("nested/index.ts"), "module.exports = 42;");
        Files.writeString(dir.resolve("suffix.cts"), "module.exports = [require('./nested/'), require('./nested')].join(',');");
        Files.writeString(dir.resolve("nested/reader.cts"), """
                        const privateValue: number = 1;
                        module.exports = () => require('../dep.ts');
                        """);
        // Ordinary JS syntax outside the oxc grammar must keep using the JS parser.
        Files.writeString(dir.resolve("plain.js"), "module.exports = function (x = 0) { return x * 2; };");
        Files.writeString(dir.resolve("replace.cts"), """
                        const privateValue: number = 42;
                        function privateFn() { return privateValue; }
                        exports.old = true;
                        module.exports = { answer: privateFn(), filename: __filename, dirname: __dirname,
                            sameFile: module.filename === __filename, loading: !module.loaded,
                            loaded: () => module.loaded, oldReceiver: this === exports };
                        exports.late = true;
                        """);
        Files.writeString(dir.resolve("alias.ts"), """
                        exports.value = 42;
                        exports = { value: 0 };
                        exports.extra = true;
                        """);
        Files.writeString(dir.resolve("cycle.cts"), """
                        exports.phase = 'start';
                        const peer = require('./peer.ts');
                        exports.phase = 'done';
                        exports.observed = peer.phase;
                        exports.same = peer.owner === module.exports;
                        """);
        Files.writeString(dir.resolve("peer.ts"), """
                        const owner = require('./cycle.cts');
                        module.exports = { phase: owner.phase, owner };
                        """);
        Files.writeString(dir.resolve("retry.ts"), "module.exports = require('./unstable.cts');");
        Files.writeString(dir.resolve("unstable.cts"), """
                        globalThis.attempts = (globalThis.attempts || 0) + 1;
                        exports.partial = true;
                        if (globalThis.attempts === 1) throw 17;
                        module.exports = 42;
                        """);
        Files.writeString(dir.resolve("esm.ts"), "export const answer: number = 42;");
        Files.writeString(dir.resolve("delayed.ts"), "module.exports = require('./bridge.cjs');");
        Files.writeString(dir.resolve("bridge.cjs"), "module.exports = function () { return require('./nested/dep'); };");
        Files.writeString(dir.resolve("early.cts"), "#!/usr/bin/env elide\nexports.answer = 42; return; exports.answer = 0;");
        Files.writeString(dir.resolve("shared.cts"), """
                        globalThis.sharedLoads = (globalThis.sharedLoads || 0) + 1;
                        const n: number = 42;
                        module.exports = { n };
                        """);
        Files.writeString(dir.resolve("mixed.mts"), """
                        import shared, { n } from './shared.cts';
                        import output from './shared.cjs';
                        import { answer } from './esm.js';
                        export const same = shared === output && n === answer;
                        export { shared };
                        """);
        Files.writeString(dir.resolve("require-shared.ts"), "module.exports = require('./shared.cts');");
    }

    private static void wrappers(Context context, Path dir) throws IOException {
        for (int i = 0; i < 2; ++i) {
            var literal = Source.newBuilder("ts", "module.exports = " + i, "literal.cts").mimeType("application/typescript").buildLiteral();
            check(context.eval(literal).asInt() == i, "reused a different in-memory module with the same display name");
        }
        check(context.eval(file(dir, "catch.cts")).asBoolean(), "require() syntax error");
        check(context.eval(file(dir, "read-target.cts")).asBoolean(), "required wrapper new.target");
        var target = Source.newBuilder("ts", "module.exports = new.target === undefined", "entry.cts").mimeType(OXC).buildLiteral();
        check(context.eval(target).asBoolean(), "entry wrapper new.target");
        var empty = Source.newBuilder("ts", "", "empty.cts").mimeType("application/typescript").buildLiteral();
        check(context.eval(empty).getMemberKeys().isEmpty(), "empty CommonJS exports");
        var exported = context.eval(file(dir, "replace.cts"));
        check(exported.getMember("answer").asInt() == 42, exported);
        check(!exported.hasMember("old") && !exported.hasMember("late"), "stale exports alias");
        check(exported.getMember("oldReceiver").asBoolean(), "replacing module.exports changed this");
        check(exported.getMember("sameFile").asBoolean(), "module.filename differs from __filename");
        check(exported.getMember("filename").asString().equals(dir.resolve("replace.cts").toString()), "__filename");
        check(exported.getMember("dirname").asString().equals(dir.toString()), "__dirname");
        check(exported.getMember("loading").asBoolean() && exported.getMember("loaded").execute().asBoolean(), "module.loaded lifecycle");
        var alias = context.eval(file(dir, "alias.ts"));
        check(alias.getMember("value").asInt() == 42 && !alias.hasMember("extra"), "rebinding exports replaced module.exports");
        check(context.eval("js", "typeof privateValue === 'undefined' && typeof privateFn === 'undefined'").asBoolean(), "leaked CommonJS locals");
        // A file with explicit ESM syntax must keep its module goal even with require enabled.
        check(context.eval(file(dir, "esm.ts")).getMember("answer").asInt() == 42, "ESM entry");
    }

    private static void graph(Context context, Path dir) throws IOException {
        var actual = context.eval(file(dir, "entry.ts")).asString();
        check(EXPECTED.equals(actual), "CommonJS graph expected " + EXPECTED + " got " + actual);
        var resolve = context.eval(file(dir, "nested/path.cts"));
        String resolved = dir.resolve("nested/dep.ts").toString();
        check(resolve.execute("./dep").asString().equals(resolved), "detached require.resolve base");
        check(resolve.execute("./dep.js").asString().equals(resolved), "output path fallback in require.resolve");
        check(context.eval(file(dir, "suffix.cts")).asString().equals("42,0"), "explicit directory vs sibling");
        var cycle = context.eval(file(dir, "cycle.cts"));
        check(cycle.getMember("same").asBoolean(), "cycle reloaded the root");
        check(cycle.getMember("observed").asString().equals("start") && cycle.getMember("phase").asString().equals("done"), "partial exports");
        check(context.eval(file(dir, "delayed.ts")).execute().asInt() == 42, "frontend was lost across plain JavaScript");
        check(context.eval(file(dir, "early.cts")).getMember("answer").asInt() == 42, "hashbang and early return");
        var mixed = context.eval(file(dir, "mixed.mts"));
        check(mixed.getMember("same").asBoolean(), "ESM imports did not share the CommonJS record");
        var shared = context.eval(file(dir, "require-shared.ts"));
        check(shared.equals(mixed.getMember("shared")) && context.eval("js", "globalThis.sharedLoads").asInt() == 1, "CJS/ESM cache identity");
        // Both the entry and its dependency must leave the cache when evaluation throws.
        var retry = file(dir, "retry.ts");
        try {
            context.eval(retry);
            throw new AssertionError("Missing dependency exception");
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isInternalError() && e.getGuestObject().fitsInInt() && e.getGuestObject().asInt() == 17, e);
        }
        check(context.eval(retry).asInt() == 42 && context.eval("js", "globalThis.attempts").asInt() == 2, "cached partially evaluated module");
    }

    static void run(boolean bci) throws IOException {
        var dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-commonjs-");
        try {
            fixtures(dir);
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                            .option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString())
                            .option("js.esm-eval-returns-exports", "true").option("js.bci", Boolean.toString(bci)).build()) {
                wrappers(context, dir);
                graph(context, dir);
            }
            if (!bci) {
                ResolutionTest.reference(dir, "TS_BUN", "entry.ts", EXPECTED);
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS CommonJS wrappers, nested require, cache, cycles and failure cleanup, js.bci=" + bci);
    }
}
