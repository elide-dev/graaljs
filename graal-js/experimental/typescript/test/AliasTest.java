package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Qualified aliases, CommonJS imports and export assignments share the ordinary module graph. */
final class AliasTest {
    private static final String EXPECTED = "42,1,1,true,true,42";

    private static void check(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static Source source(Path dir, String name, String text) throws IOException {
        return Source.newBuilder("ts", Files.writeString(dir.resolve(name), text).toFile()).mimeType("application/typescript").build();
    }

    private static Context.Builder context(Path dir, boolean bci) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true")
                        .option("ts.config-directory", dir.toString());
    }

    private static void rejected(Context ts, String name, String code) {
        try {
            ts.parse(Source.newBuilder("ts", code, name).mimeType("application/typescript").buildLiteral());
            throw new AssertionError("Accepted " + code);
        } catch (PolyglotException error) {
            check(error.isSyntaxError() && !error.isInternalError(), error);
        }
    }

    private static void qualified(Path dir, boolean bci) throws IOException {
        var module = source(dir, "aliases.mts", """
                        /* 🚀 */ import type Ghost = require('./type-only.cts');
                        import * as Missing from './absent.ts';
                        import Dead = Missing.sub;
                        import Unused = Dead.Type;
                        type T = Unused;
                        import { unused } from './unused.mts';
                        const Root = { π: { nested: { n: 42 } } };
                        import R = Root;
                        import Item = R.π.nested;
                        export import Value = Item.n;
                        export { Item as item };
                        export function later() { return () => Item.n; }
                        export function shadow(Item: number) { return Item; }
                        """);
        var elision = source(dir, "elision.ts", """
                        let reads = 0;
                        const obj = { get prop() { return ++reads; } };
                        import Drop = obj.prop;
                        function shadow(Drop: number) { return Drop; }
                        reads + shadow(41);
                        """);
        try (var ts = context(dir, bci).build()) {
            var exports = ts.eval(module);
            check(exports.getMember("Value").asInt() == 42 && exports.getMember("item").getMember("n").asInt() == 42, exports);
            check(exports.invokeMember("later").execute().asInt() == 42 && exports.invokeMember("shadow", 1).asInt() == 1, exports);
            check(ts.eval(elision).asInt() == 41, "unused alias evaluated");
            var ns = source(dir, "namespace.ts", """
                            namespace RootNS { export namespace Nested { export const n = 42; } }
                            namespace N {
                                import Local = RootNS.Nested;
                                export import Public = Local;
                                export function read() { return Local.n; }
                            }
                            N.read() === 42 && N.Public === RootNS.Nested && !('Local' in N);
                            """);
            check(ts.eval(ns).asBoolean(), ns);
            rejected(ts, "no-host.cts", "export = 42;");
            for (String code : List.of("import X = require(42);", "import X = require(name);", "import type X = Root.Nested;",
                            "namespace N { export = 1 }", "namespace N { import X = require('x'); }", "export = 1;")) {
                rejected(ts, "invalid.mts", code);
            }
        }
        try (var ts = context(dir, bci).option("ts.config", "{\"compilerOptions\":{\"verbatimModuleSyntax\":true}}").build()) {
            check(ts.eval(elision).asInt() == 42, "verbatim import alias dropped");
        }
    }

    private static void commonJS(Path dir, boolean bci) throws IOException {
        Files.writeString(dir.resolve("effect.cts"), "globalThis.effects = (globalThis.effects || 0) + 1;");
        Files.writeString(dir.resolve("dep.cts"), """
                        globalThis.loads = (globalThis.loads || 0) + 1;
                        const n: number = 42;
                        export = { nested: { n }, value: n };
                        exports.late = true;
                        """);
        var entry = source(dir, "entry.ts", """
                        import Effect = require('./effect.cts');
                        import Dep = require('./dep.cts');
                        import Nested = Dep.nested;
                        const again = require('./dep.cts');
                        export = [Nested.n, globalThis.loads, globalThis.effects, Dep === again, this === exports, Dep.value].join(',');
                        """);
        try (var ts = context(dir, bci).option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString()).build()) {
            check(ts.eval(entry).asString().equals(EXPECTED), entry);
            var wrapper = source(dir, "wrapper.ts", "import Dep = require('./dep.cts'); exports.value = Dep.value; return;");
            check(ts.eval(wrapper).getMember("value").asInt() == 42, wrapper);
            Files.createDirectory(dir.resolve("nested"));
            var mixed = source(dir, "nested/mixed.mts", """
                            export import Dep = require('../dep.cts');
                            import Nested = Dep.nested;
                            export default [Nested.n, globalThis.loads, Dep === require('../dep.cts'), 'late' in Dep].join(',');
                            """);
            var result = ts.eval(mixed);
            check(result.getMember("default").asString().equals("42,1,true,false") && result.hasMember("Dep"), result);
            var callable = source(dir, "callable.cts", "import type T = require('./absent.cts'); const x = 41; export = (n: number) => n + x;");
            check(ts.eval(callable).execute(1).asInt() == 42, callable);
            Files.writeString(dir.resolve("async.mts"), "globalThis.ran = true; export const n = await 42;");
            var blocked = source(dir, "blocked.cts", "import A = require('./async.mts'); export = A.n;");
            try {
                ts.eval(blocked);
                throw new AssertionError("Synchronous alias loaded an asynchronous graph");
            } catch (PolyglotException error) {
                check(error.isGuestException() && !error.isInternalError(), error);
                var guest = error.getGuestObject();
                check(guest != null && guest.hasMember("code") && guest.getMember("code").asString().equals("ERR_REQUIRE_ASYNC_MODULE"), error);
                check(ts.eval("js", "!globalThis.ran").asBoolean(), "partial execution");
            }
            rejected(ts, "invalid.ts", "export const n = 42; export = n;");
            rejected(ts, "invalid.ts", "export = await 42;");
            rejected(ts, "invalid.mts", "export = 42;");
        }
        if (!bci) {
            ResolutionTest.reference(dir, "TS_BUN", "entry.ts", EXPECTED);
        }
    }

    static void run(boolean bci) throws IOException {
        Path dir = Files.createTempDirectory("graaljs-ts-aliases-");
        try {
            qualified(dir, bci);
            commonJS(dir, bci);
        } finally {
            try (var files = Files.walk(dir)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
        System.out.println("PASS import aliases, erased dependencies, export assignments and require cache, js.bci=" + bci);
    }
}
