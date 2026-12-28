package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

/** Synchronous CommonJS access to the realm's ES module graph. */
final class RequireModuleTest {
    private static Source file(Path dir, String name) throws IOException {
        return Source.newBuilder("ts", dir.resolve(name).toFile()).mimeType("application/typescript+ir").build();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Value expectError(Runnable action, String code) {
        try {
            action.run();
            throw new AssertionError("Expected " + code);
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isInternalError() && !e.isSyntaxError(), e);
            Value error = e.getGuestObject();
            check(error != null && error.hasMember("code") && code.equals(error.getMember("code").asString()), e);
            return error;
        }
    }

    private static void namespaces(Context context, Path dir, Value load) throws IOException {
        Files.writeString(dir.resolve("counter.mts"), """
                        globalThis.runs = (globalThis.runs || 0) + 1;
                        export let value: number = 40;
                        export { value as default };
                        export function next() { return ++value; }
                        """);
        Files.writeString(dir.resolve("named.ts"), "export const answer: number = 42;");
        Files.writeString(dir.resolve("plain.mjs"), "export default function read() { return 42; }");
        Files.writeString(dir.resolve("explicit.mts"), "export const __esModule = false; export default 42;");
        Files.writeString(dir.resolve("observe.mts"), """
                        export const counter = await import('./counter.mts');
                        export const named = await import('./named.ts');
                        export const plain = await import('./plain.mjs');
                        """);
        Files.createSymbolicLink(dir.resolve("alias.mts"), Path.of("counter.mts"));
        Value verifyMarker = context.eval("js", """
                        (ns, marked) => {
                            const key = '__esModule';
                            const expected = marked ? true : undefined;
                            return ns.__esModule === expected && Reflect.get(ns, key) === expected &&
                                ('__esModule' in ns) === marked && Reflect.has(ns, key) === marked &&
                                !Object.hasOwn(ns, key) && Object.getOwnPropertyDescriptor(ns, key) === undefined &&
                                !Reflect.ownKeys(ns).includes(key) && !Object.keys(ns).includes(key) &&
                                Object.getPrototypeOf(ns) === null && !Object.isExtensible(ns) && !Reflect.set(ns, key, false);
                        }
                        """);
        Value counter = load.execute("./counter.mjs");
        check(verifyMarker.execute(counter, true).asBoolean(), "required namespace marker");
        check(counter.equals(load.execute("./alias.mts")), "symlink did not reuse canonical record");
        check(counter.equals(load.execute("./counter")) && counter.equals(load.execute("././counter.mts")), "require aliases");
        check(counter.getMember("default").asInt() == 40 && counter.invokeMember("next").asInt() == 41, "initial exports");
        Value plain = load.execute("./plain.mjs");
        Value observed = context.eval(file(dir, "observe.mts"));
        Value imported = observed.getMember("counter");
        check(counter.equals(imported), "require then import namespace identity");
        check(verifyMarker.execute(imported, true).asBoolean(), "import lost required namespace marker");
        check(imported.getMember("default").asInt() == 41 && imported.invokeMember("next").asInt() == 42, "live imported binding");
        check(counter.getMember("value").asInt() == 42 && counter.getMember("default").asInt() == 42, "live required binding");
        check(context.eval("js", "globalThis.runs").asInt() == 1, "duplicate module evaluation");
        check(plain.equals(observed.getMember("plain")) && plain.invokeMember("default").asInt() == 42, "JavaScript module");
        check(verifyMarker.execute(plain, true).asBoolean(), "required JavaScript namespace marker");
        Value importedNamed = observed.getMember("named");
        check(verifyMarker.execute(importedNamed, false).asBoolean(), "import must not synthesize a marker");
        Value named = load.execute("./named.js");
        check(named.equals(importedNamed) && named.getMember("answer").asInt() == 42, "import then require namespace identity");
        check(verifyMarker.execute(importedNamed, true).asBoolean(), "cached miss after require");
        Value explicit = load.execute("./explicit.mts");
        check(context.eval("js", "ns => ns.__esModule === false && Object.keys(ns).includes('__esModule')").execute(explicit).asBoolean(), "explicit marker export");
    }

    private static void interop(Context context, Path dir, Value load) throws IOException {
        Files.writeString(dir.resolve("generic.cts"), """
                        type Box<T> = { value: T };
                        function unbox<T>(box: Box<T>): T { return box.value; }
                        module.exports = unbox<number>({value: 42});
                        """);
        check(load.execute("./generic.cts").asInt() == 42, "generics in a CommonJS wrapper");
        Files.writeString(dir.resolve("override.mts"), """
                        let answer: number = 41;
                        export { answer as 'module.exports' };
                        export function inc() { return ++answer; }
                        """);
        Files.writeString(dir.resolve("consumer.mts"), """
                        import { 'module.exports' as current, inc } from './override.mts';
                        inc();
                        export default current;
                        """);
        check(load.execute("./override.mts").asInt() == 41, "custom module.exports");
        check(context.eval(file(dir, "consumer.mts")).getMember("default").asInt() == 42, "live exported name");
        check(load.execute("./override").asInt() == 41, "require must cache the selected export");
        Files.createDirectory(dir.resolve("nested"));
        Files.writeString(dir.resolve("nested/read.mts"), """
                        export const ns = require('../counter.mts');
                        export const path = require.resolve('../counter');
                        export function read() { return require('../counter'); }
                        """);
        Value read = context.eval(file(dir, "nested/read.mts"));
        Value counter = load.execute("./counter");
        check(read.getMember("ns").equals(counter) && read.invokeMember("read").equals(counter), "require from ES module");
        check(read.getMember("path").asString().equals(dir.resolve("counter.mts").toString()), "require.resolve from ES module");
    }

    private static void asyncGraph(Context context, Path dir, Value load) throws IOException {
        Files.writeString(dir.resolve("leaf.ts"), """
                        globalThis.leafRuns = (globalThis.leafRuns || 0) + 1;
                        export const n: number = await Promise.resolve(42);
                        """);
        Files.writeString(dir.resolve("side.mts"), "globalThis.sideRan = true;");
        Files.writeString(dir.resolve("early.cts"), "globalThis.earlyRuns = (globalThis.earlyRuns || 0) + 1; module.exports = 42;");
        Files.writeString(dir.resolve("parent.mts"), "import './early.cts'; import './side.mts'; export { n } from './leaf.ts';");
        Files.writeString(dir.resolve("promoted.cts"), "globalThis.promoted = await Promise.resolve(1);");
        Files.writeString(dir.resolve("promoted-parent.mts"), "import './early.cts'; import './promoted.cts';");
        Files.writeString(dir.resolve("sync-mixed.mts"), "import value from './other.cts'; export default value;");
        Files.writeString(dir.resolve("other.cts"), "module.exports = 42;");
        Files.writeString(dir.resolve("async-entry.mts"), "export const ns = await import('./parent.mts');");
        String code = "ERR_REQUIRE_ASYNC_MODULE";
        check(load.execute("./sync-mixed.mts").getMember("default").asInt() == 42, "deferred CommonJS did not execute");
        expectError(() -> load.execute("./leaf.ts"), code);
        expectError(() -> load.execute("./parent.mts"), code);
        expectError(() -> load.execute("./promoted.cts"), code);
        expectError(() -> load.execute("./promoted-parent.mts"), code);
        check(context.eval("js", "!globalThis.earlyRuns && !globalThis.promoted").asBoolean(), "preflight ran CommonJS or a promoted entry");
        check(context.eval("js", "!globalThis.leafRuns && !globalThis.sideRan").asBoolean(), "require ran part of an async graph");
        Value namespace = context.eval(file(dir, "async-entry.mts")).getMember("ns");
        check(namespace.getMember("n").asInt() == 42, "rejected require poisoned import");
        // An already settled graph still contains top-level await.
        expectError(() -> load.execute("./parent.mts"), code);
        expectError(() -> load.execute("./leaf.ts"), code);
        check(context.eval("js", "ns => ns.__esModule === undefined && !('__esModule' in ns)").execute(namespace).asBoolean(), "rejected require marked namespace");
        check(context.eval("js", "globalThis.leafRuns === 1 && globalThis.sideRan && globalThis.earlyRuns === 1").asBoolean(), "async graph reran");
    }

    private static void cycles(Context context, Path dir, Value load) throws IOException {
        Files.writeString(dir.resolve("cycle.mts"), "import './peer.cts'; export const x = 1;");
        Files.writeString(dir.resolve("peer.cts"), "module.exports = require('./cycle.mts');");
        expectError(() -> load.execute("./cycle.mts"), "ERR_REQUIRE_CYCLE_MODULE");
        // An ESM entry can still be loading its dependencies when CommonJS requires it back.
        Files.writeString(dir.resolve("root.mts"), "import './middle.mts'; export const x = 1;");
        Files.writeString(dir.resolve("middle.mts"), "import './back.cjs';");
        Files.writeString(dir.resolve("back.cjs"), "module.exports = require('./root.mts');");
        Source root = file(dir, "root.mts");
        expectError(() -> context.eval(root), "ERR_REQUIRE_CYCLE_MODULE");
        Files.writeString(dir.resolve("a.mts"), "import { twice } from './b.ts'; export function base() { return 21; } export const n = twice();");
        Files.writeString(dir.resolve("b.ts"), "import { base } from './a.mts'; export function twice() { return base() * 2; }");
        check(load.execute("./a.mts").getMember("n").asInt() == 42, "ordinary ES module cycle");
    }

    private static void failure(Context context, Path dir, Value load) throws IOException {
        Files.writeString(dir.resolve("broken.mts"), """
                        globalThis.attempts = (globalThis.attempts || 0) + 1;
                        export const n = 0;
                        throw { code: 'E_BROKEN' };
                        """);
        Value first = expectError(() -> load.execute("./broken.mts"), "E_BROKEN");
        Value second = expectError(() -> load.execute("./broken"), "E_BROKEN");
        check(first.equals(second) && context.eval("js", "globalThis.attempts").asInt() == 1, "lost cached ESM evaluation error");
    }

    static void run(boolean bci) throws IOException {
        var dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-require-esm-");
        try {
            Files.writeString(dir.resolve("entry.cts"), "module.exports = (name: string) => require(name);");
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                            .option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString())
                            .option("js.esm-eval-returns-exports", "true").option("js.bci", Boolean.toString(bci)).build()) {
                Value load = context.eval(file(dir, "entry.cts"));
                namespaces(context, dir, load);
                asyncGraph(context, dir, load);
                cycles(context, dir, load);
                failure(context, dir, load);
                interop(context, dir, load);
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS require(esm) live namespaces, async preflight, cycles and failure identity, js.bci=" + bci);
    }
}
