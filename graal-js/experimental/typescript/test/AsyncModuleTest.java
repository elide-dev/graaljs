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
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.js.nodes.bytecode.JSBytecodeRootNode;
import com.oracle.truffle.js.parser.GraalJSEvaluator;
import com.oracle.truffle.js.runtime.JSRealm;

/** All asynchronous work settles through the guest promise queue without timers or host polling. */
final class AsyncModuleTest {
    private static final String OXC = "application/typescript";
    private static final String ORDER = "start/ready/bridge/entry/queued/done,42,true,true,1,1,17";
    private static final String FAILURES = "true,true,23,23,1,false";

    private static Context.Builder context(boolean bci, boolean commonJS) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                        .option("js.commonjs-require", Boolean.toString(commonJS))
                        .option("js.esm-eval-returns-exports", "true").option("js.bci", Boolean.toString(bci));
    }

    private static Source file(Path dir, String name) throws IOException {
        return Source.newBuilder("ts", dir.resolve(name).toFile()).mimeType(OXC).build();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void fixtures(Path dir) throws IOException {
        Files.writeString(dir.resolve("shared.ts"), """
                        globalThis.loads = (globalThis.loads || 0) + 1;
                        globalThis.trace = ['start'];
                        export const base: number = await Promise.resolve(20);
                        globalThis.trace.push('ready');
                        """);
        // This importer has no await of its own and must wait for shared.ts before reading base.
        Files.writeString(dir.resolve("bridge.mts"), """
                        import { base } from './shared.ts';
                        globalThis.trace.push('bridge');
                        export const value: number = base + 1;
                        """);
        Files.writeString(dir.resolve("main.ts"), """
                        import { value } from './bridge.mts';
                        import * as shared from './shared.ts';
                        globalThis.trace.push('entry');
                        let calls: number = 0;
                        function path(name: string) { calls++; return './' + name; }
                        const pending = Promise.all([import(path('shared.ts')), import('././shared.ts')]);
                        globalThis.trace.push('queued');
                        const modules = await pending;
                        async function twice(n: number): Promise<number> {
                            const double = async (x: number): Promise<number> => await Promise.resolve(x * 2);
                            const saved = await Promise.resolve(n);
                            return await double(saved);
                        }
                        const answer = await twice(value);
                        const fail = async (code: number) => { await 0; throw code; };
                        const caught = await fail(17).then(() => 0, reason => reason);
                        globalThis.trace.push('done');
                        export default [globalThis.trace.join('/'), answer, modules[0] === shared,
                            modules[1] === shared, calls, globalThis.loads, caught].join(',');
                        """);

        Files.writeString(dir.resolve("data.json"), "{\"answer\":42}");
        Files.writeString(dir.resolve("options.mts"), """
                        let order = '';
                        function specifier() { order = order + 's'; return './data.json'; }
                        function options() { order = order + 'o'; return { with: { type: 'json' } }; }
                        const data = await import(specifier(), options());
                        const invalid = await import('./data.json', { with: { type: 1 } }).then(() => 'loaded', e => e.name);
                        export default [order, data.default.answer, invalid].join(',');
                        """);

        Files.writeString(dir.resolve("invalid.mjs"), "export const = 1;");
        Files.writeString(dir.resolve("invalid.ts"), "export const bad: = 1;");
        Files.writeString(dir.resolve("fail.ts"), """
                        globalThis.attempts = (globalThis.attempts || 0) + 1;
                        await Promise.reject(23);
                        export const unreachable = 0;
                        """);
        Files.writeString(dir.resolve("blocked.mts"), """
                        import './fail.ts';
                        globalThis.ranAfterFailure = true;
                        """);
        Files.writeString(dir.resolve("failures.mts"), """
                        const missing = await import('./missing.ts').then(() => false, e => true);
                        const syntax = (path: string) => import(path).then(() => false, e => e.name === 'SyntaxError');
                        const invalid = await syntax('./invalid.ts') && await syntax('./invalid.mjs');
                        const rejected = async () => import('./blocked.mts').then(() => 0, e => e);
                        const first = await rejected();
                        const second = await rejected();
                        export default [missing, invalid, first, second, globalThis.attempts,
                            !!globalThis.ranAfterFailure].join(',');
                        """);

        Files.writeString(dir.resolve("promote.cts"), """
                        const localAnswer: number = await Promise.resolve(42);
                        globalThis.promotedAnswer = localAnswer;
                        globalThis.promotedThis = this;
                        """);
        // Import a distinct .cts file so an earlier entry evaluation cannot satisfy the request.
        Files.writeString(dir.resolve("dependency.cts"), """
                        globalThis.promotedLoads = (globalThis.promotedLoads || 0) + 1;
                        const childValue: number = await Promise.resolve(42);
                        globalThis.childValue = this === undefined ? childValue : 0;
                        """);
        Files.writeString(dir.resolve("promoted-graph.mts"), """
                        import './dependency.cts';
                        const before = globalThis.childValue;
                        await import('./dependency.cts');
                        export default [before, globalThis.promotedLoads].join(',');
                        """);
        Files.writeString(dir.resolve("static-import.cts"), "import './shared.ts';");
        Files.writeString(dir.resolve("static-export.cts"), "export const n: number = 42;");
        Files.createDirectory(dir.resolve("nested"));
        Files.writeString(dir.resolve("mixed.ts"), """
                        import { read } from './nested/bridge.mjs';
                        export default await read('target.ts');
                        """);
        Files.writeString(dir.resolve("nested/bridge.mjs"), """
                        export async function read(name) {
                            const { default: answer } = await import('./' + name);
                            return answer;
                        }
                        """);
        Files.writeString(dir.resolve("nested/target.ts"), """
                        const value: number = await Promise.resolve(42);
                        export default value;
                        """);
        Files.writeString(dir.resolve("nested/lazy.ts"), """
                        globalThis.lazyLoads = (globalThis.lazyLoads || 0) + 1;
                        const n: number = await Promise.resolve(42);
                        export default n;
                        """);
        Files.writeString(dir.resolve("script.ts"), """
                        globalThis.scriptThis = this === globalThis;
                        const part: string = 'lazy';
                        import('./nested/' + part + '.ts').then(ns => globalThis.scriptAnswer = ns.default);
                        """);
        // The function runs after its CJS wrapper has returned. Its own file is still the referrer.
        Files.writeString(dir.resolve("nested/entry.cts"), """
                        module.exports = async (name: string) => {
                            const ns = await import('./' + name);
                            return ns.default;
                        };
                        """);
    }

    private static void reject(Context context, Source source) {
        try {
            context.parse(source);
            throw new AssertionError("Expected syntax error in " + source.getCharacters());
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    private static Source literal(String code) {
        return Source.newBuilder("ts", code, "syntax.mts").mimeType(OXC).buildLiteral();
    }

    private static void disabledOptions(boolean bci, Path dir) throws IOException {
        try (var ts = context(bci, false).option("js.top-level-await", "false").build()) {
            reject(ts, file(dir, "shared.ts"));
            reject(ts, file(dir, "promote.cts"));
            reject(ts, literal("if (true) { await 1; }"));
            ts.parse(literal("export async function f(): Promise<number> { return await 42; }"));
        }
        try (var ts = context(bci, false).option("js.import-attributes", "false").build()) {
            reject(ts, file(dir, "options.mts"));
            reject(ts, literal("const load = () => import('./shared.ts', {});"));
            reject(ts, literal("import('./shared.ts',);"));
            ts.parse(literal("import('./shared.ts' /* , */);"));
        }
    }

    private static void promotion(Context ts, Path dir) throws IOException {
        ts.eval(file(dir, "promote.cts"));
        check(ts.eval("js", "globalThis.promotedAnswer === 42 && globalThis.promotedThis === undefined && typeof localAnswer === 'undefined'").asBoolean(),
                        "top-level await must promote a .cts entry to module scope");
        var child = ts.eval(file(dir, "promoted-graph.mts")).getMember("default").asString();
        check(child.equals("42,1"), "static and dynamic import of promoted .cts expected 42,1 got " + child);
        ts.parse(Source.newBuilder("ts", "await(42)", "explicit.cts").mimeType("application/typescript+module").buildLiteral());
        reject(ts, Source.newBuilder("ts", "42", "explicit.cts").mimeType("application/typescript+module").buildLiteral());
        reject(ts, file(dir, "static-import.cts"));
        reject(ts, file(dir, "static-export.cts"));
    }

    private static void modules(Path dir, boolean bci) throws IOException {
        try (var ts = context(bci, false).option("js.import-attributes", "true").option("js.json-modules", "true").build()) {
            promotion(ts, dir);
            String attributes = ts.eval(file(dir, "options.mts")).getMember("default").asString();
            check(attributes.equals("so,42,TypeError"), "dynamic import arguments expected so,42,TypeError got " + attributes);
            check(ts.eval(file(dir, "mixed.ts")).getMember("default").asInt() == 42, "JS bridge lost the TS resolver");
            Value main = ts.eval(file(dir, "main.ts"));
            String order = main.getMember("default").asString();
            check(ORDER.equals(order), "Async graph expected " + ORDER + " got " + order);
            String failures = ts.eval(file(dir, "failures.mts")).getMember("default").asString();
            check(FAILURES.equals(failures), "Import rejections expected " + FAILURES + " got " + failures);
            // Dynamic import alone does not make a script an ES module.
            ts.eval(file(dir, "script.ts"));
            check(ts.eval("js", "globalThis.scriptThis && globalThis.scriptAnswer === 42 && globalThis.lazyLoads === 1").asBoolean(), "script import");
            for (String invalid : new String[]{"function f() { await 1; }", "const f = () => await 1;"}) {
                reject(ts, literal(invalid));
            }
        }
    }

    private static void commonJS(Path dir, boolean bci) throws IOException {
        try (var ts = context(bci, true).build()) {
            promotion(ts, dir);
            Value load = ts.eval(file(dir, "nested/entry.cts"));
            // Attach both handlers in the same guest turn, including for missing files.
            var observe = ts.eval("js", """
                            (load, name) => {
                                const state = { status: 'pending' };
                                load(name).then(value => { state.status = 'done'; state.value = value; },
                                    error => { state.status = 'rejected'; state.error = String(error); });
                                return state;
                            }
                            """);
            for (int i = 0; i < 2; i++) {
                var result = observe.execute(load, "lazy.ts");
                check(result.getMember("status").asString().equals("done") && result.getMember("value").asInt() == 42, result);
            }
            check(ts.eval("js", "globalThis.lazyLoads === 1").asBoolean(), "CJS import evaluated twice");
            var failed = observe.execute(load, "missing.ts");
            check(failed.getMember("status").asString().equals("rejected") && failed.getMember("error").asString().contains("missing.ts"), failed);
        }
    }

    private static void sharedSource(Path dir, boolean bci) throws IOException {
        Files.writeString(dir.resolve("per-realm.mts"), """
                        globalThis.count = (globalThis.count || 0) + 1;
                        export const main = import.meta.main;
                        export let value: number = 40;
                        export function inc(): number { return ++value; }
                        """);
        Files.writeString(dir.resolve("lazy-meta.mts"), "export const main = import.meta.main;");
        Files.writeString(dir.resolve("cached.mts"), """
                        const required = require('./per-realm.mts');
                        const imported = await import('./per-realm.mts');
                        const dynamic = await import('./lazy-meta.mts');
                        if (import.meta.main !== true || required.main !== false || dynamic.main !== false) throw new Error("wrong import.meta.main");
                        export default [required === imported, required.inc(), imported.value, globalThis.count].join(',');
                        """);
        Source source = file(dir, "cached.mts");
        try (var engine = Engine.create("js", "ts");
                        var first = context(bci, true).engine(engine).build();
                        var second = context(bci, true).engine(engine).build()) {
            for (var ts : new Context[]{first, second}) {
                String actual = ts.eval(source).getMember("default").asString();
                check(actual.equals("true,41,41,1"), "shared source leaked a realm or evaluated twice " + actual);
            }
        }
    }

    // Rebuild the bytecode after the parse arena is gone. The async closure must retain both
    // its original module bindings and its file as the dynamic import referrer.
    private static void bytecodeUpdate(Path dir) throws IOException {
        var path = Files.writeString(dir.resolve("nested/update.mts"), """
                        const offset: number = await Promise.resolve(1);
                        globalThis.loadUpdated = async (): Promise<number> => {
                            const ns = await import('./target.ts');
                            return ns.default + offset;
                        };
                        """);
        try (var ts = context(true, false).build()) {
            ts.initialize("js");
            ts.enter();
            JSBytecodeRootNode root;
            try {
                var realm = JSRealm.get(null);
                var input = com.oracle.truffle.api.source.Source.newBuilder("ts", realm.getEnv().getPublicTruffleFile(path.toString())).build();
                var ir = OxcProgram.parse(input);
                var data = ir.translateModule(realm.getContext(), input);
                root = (JSBytecodeRootNode) data.getFunctionData().getRootNode();
                var types = ir.types();
                GraalJSEvaluator.createModuleScript(data, (module, loader) -> TypeScriptModuleRecord.entry(module, loader, types)).run(realm);
            } finally {
                ts.leave();
            }
            // A guest turn drains the jobs queued by the initial top-level await.
            ts.eval("js", "0");
            check(ts.eval("js", "typeof loadUpdated === 'function'").asBoolean(), "async closure missing before update");
            check(Objects.requireNonNull(root).getRootNodes().update(BytecodeConfig.COMPLETE), "expected a bytecode update");
            ts.eval("js", "loadUpdated().then(result => globalThis.updated = result)");
            check(ts.eval("js", "updated").asInt() == 43, "lost closure or referrer on bytecode update");
        }
    }

    static void run(boolean bci) throws IOException {
        var dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-async-");
        try {
            fixtures(dir);
            disabledOptions(bci, dir);
            modules(dir, bci);
            commonJS(dir, bci);
            sharedSource(dir, bci);
            if (bci) {
                bytecodeUpdate(dir);
            } else {
                ResolutionTest.reference(dir, "TS_BUN", "main.ts", ORDER);
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS async functions, top-level await and dynamic imports in modules, scripts and CommonJS, js.bci=" + bci);
    }
}
