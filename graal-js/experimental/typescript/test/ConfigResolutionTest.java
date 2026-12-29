package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Embedded project settings must follow the importing frontend and respect the host filesystem. */
final class ConfigResolutionTest {
    private static final String CONFIG = """
                    {
                      // The project root is neither the entry directory nor the require cwd.
                      "compilerOptions": {
                        "baseUrl": "./src",
                        "paths": {
                          "@lib/*": ["./absent/*", "./fallback/*"],
                          "@lib/nested/*": ["./specific/*"],
                          "@lib/state": ["./state.ts"],
                          "@dynamic": ["./state.js"],
                          "@data": ["./settings.json"],
                          "@common": ["./service.cts"],
                        },
                        "moduleSuffixes": [".native", ""],
                      },
                    }
                    """;

    private static Context.Builder context(boolean bci, Path dir, String config) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true")
                        .option("ts.config", config).option("ts.config-directory", dir.toString())
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build());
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

    private static void rejected(Context ts, Source source) {
        ts.parse(source);
        try {
            ts.eval(source);
            throw new AssertionError("Unexpectedly resolved " + source.getCharacters());
        } catch (PolyglotException error) {
            check(error.isGuestException() && !error.isInternalError() && !error.isSyntaxError(), error);
        }
    }

    private static void fixtures(Path dir) throws IOException {
        var src = Files.createDirectory(dir.resolve("src"));
        Files.createDirectory(dir.resolve("entry"));
        Files.createDirectories(src.resolve("fallback/nested"));
        Files.createDirectory(src.resolve("specific"));
        Files.writeString(src.resolve("settings.native.json"), "{\"value\":42}");
        Files.writeString(src.resolve("settings.json"), "{\"value\":0}");
        Files.writeString(src.resolve("unsuffixed.js"), "module.exports = 0;");
        Files.writeString(Files.createDirectory(src.resolve("unsuffixed-dir")).resolve("index.js"), "module.exports = 0;");
        Files.writeString(src.resolve("state.native.ts"), """
                        globalThis.loads = (globalThis.loads || 0) + 1;
                        export const value: number = 42;
                        """);
        Files.writeString(src.resolve("state.ts"), "export const value = 0;");
        Files.writeString(src.resolve("fallback/state.ts"), "export const value = -1;");
        Files.writeString(src.resolve("fallback/nested/item.ts"), "export default 'wrong wildcard';");
        Files.writeString(src.resolve("specific/item.ts"), "export default 'specific';");
        Files.writeString(src.resolve("fallback/other.ts"), "export default 'fallback';");
        Files.writeString(src.resolve("order.native.mts"), "export default 'mts';");
        Files.writeString(src.resolve("order.native.ts"), "export default 'ts';");
        Files.writeString(src.resolve("order.native.js"), "export default 'js';");
        Files.writeString(src.resolve("view.native.jsx"), "export default 'jsx';");
        Files.writeString(src.resolve("view.jsx"), "export default 'unsuffixed';");
        Files.writeString(src.resolve("view.js"), "export default 'js';");
        Files.writeString(src.resolve("plain.ts"), "export default 'plain';");
        Files.writeString(src.resolve("service.native.cts"), "module.exports = { value: 42 };");
        Files.writeString(src.resolve("service.cts"), "module.exports = { value: 0 };");
    }

    private static void imports(Path dir, boolean bci) throws IOException {
        var entry = source(dir, "entry/main.mts", """
                        import * as state from '@lib/state';
                        import * as actual from '../src/state.native.ts';
                        import * as mapped from '../src/state.js';
                        import * as inferred from '../src/state';
                        import order from 'order';
                        import other from '@lib/other';
                        import nested from '@lib/nested/item';
                        import plain from 'plain';
                        import * as view from '../src/view';
                        import * as named from '../src/view.jsx';
                        const dynamic = await import('@dynamic');
                        export const jsx = view === named && named.default === 'jsx';
                        export default [state.value, actual === state, mapped === state, inferred === state,
                            dynamic === state, globalThis.loads, order, other, nested, plain].join(',');
                        """);
        // The ordinary ES loader must support mappings without enabling CommonJS.
        try (var ts = context(bci, dir, CONFIG).build()) {
            var exports = ts.eval(entry);
            check(exports.getMember("jsx").asBoolean(), "JSX suffix and extensionless identity");
            var result = exports.getMember("default").asString();
            check(result.equals("42,true,true,true,true,1,mts,fallback,specific,plain"), result);
        }
        var alias = source(dir, "entry/access.mts", "import '@lib/state';");
        try (var denied = context(bci, dir, CONFIG).allowIO(IOAccess.NONE).build()) {
            rejected(denied, alias);
        }
        var suffixOnly = """
                        { "compilerOptions": { "moduleSuffixes": [".native"] } }
                        """;
        try (var ts = context(bci, dir, suffixOnly).build()) {
            var selected = source(dir, "entry/selected.mts", "export { value } from '../src/state.ts';");
            check(ts.eval(selected).getMember("value").asInt() == 42, "explicit TS suffix");
            rejected(ts, source(dir, "entry/absent.mts", "import '../src/plain.ts';"));
        }
    }

    private static void attributedImports(Path dir, boolean bci) throws IOException {
        var entry = source(dir, "entry/attributes.mts", """
                        import data from '@data' with { type: 'json' };
                        import local from '../src/settings.json' with { type: 'json' };
                        const dynamic = await import('@data', { with: { type: 'json' } });
                        export default data.value === 42 && data === dynamic.default && data === local;
                        """);
        for (boolean require : new boolean[]{false, true}) {
            var builder = context(bci, dir, CONFIG).option("js.import-attributes", "true").option("js.json-modules", "true");
            if (require) {
                builder.option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString());
            }
            try (var ts = builder.build()) {
                check(ts.eval(entry).getMember("default").asBoolean(), "JSON alias identity, commonjs=" + require);
                rejected(ts, source(dir, "entry/bad-type.mts", "import '@common' with { type: 'json' };"));
            }
        }
    }

    private static void commonJS(Path dir, boolean bci) throws IOException {
        var entry = source(dir, "entry/require.cts", """
                        const service = require('@common');
                        const state = require('@lib/state');
                        module.exports = {
                            value: service.value, same: service === require('../src/service.native.cts'),
                            path: require.resolve('@common'), output: require.resolve('@dynamic'),
                            view: require('../src/view').default === 'jsx' && require('../src/view') === require('../src/view.jsx'),
                            state: state, sameState: state === require('../src/state.js')
                        };
                        """);
        try (var ts = context(bci, dir, CONFIG).option("js.commonjs-require", "true")
                        .option("js.commonjs-require-cwd", dir.resolve("entry").toString()).build()) {
            var result = ts.eval(entry);
            check(result.getMember("view").asBoolean(), "JSX require suffix and extensionless identity");
            check(result.getMember("value").asInt() == 42 && result.getMember("same").asBoolean(), "CommonJS alias identity " + result);
            check(result.getMember("path").asString().equals(dir.resolve("src/service.native.cts").toString()), "require.resolve alias");
            check(result.getMember("output").asString().equals(dir.resolve("src/state.native.ts").toString()), "require.resolve output");
            var imported = ts.eval(source(dir, "entry/import.mts", "export const state = await import('@dynamic');")).getMember("state");
            check(result.getMember("sameState").asBoolean() && result.getMember("state").equals(imported), "require/import cache identity");
            check(imported.getMember("value").asInt() == 42 && ts.eval("js", "globalThis.loads").asInt() == 1, "duplicated mapped module");
        }
        String strict = "{\"compilerOptions\":{\"moduleSuffixes\":[\".native\"]}}";
        try (var ts = context(bci, dir, strict).option("js.commonjs-require", "true")
                        .option("js.commonjs-require-cwd", dir.resolve("entry").toString()).build()) {
            int n = 0;
            for (String path : new String[]{"unsuffixed", "unsuffixed-dir", "unsuffixed.js", "plain.ts"}) {
                for (String method : new String[]{"require", "require.resolve"}) {
                    rejected(ts, source(dir, "entry/reject" + n++ + ".cts", method + "('../src/" + path + "');"));
                }
            }
        }
    }

    private static void sharedSource(Path dir, boolean bci) throws IOException {
        var entry = source(dir, "entry/shared.mts", """
                        import { value } from '@lib/state';
                        const loaded = await import('@lib/state');
                        export default value + loaded.value;
                        """);
        var alternate = CONFIG.replace("./state.ts", "./fallback/state.ts");
        try (var engine = Engine.create("js", "ts");
                        var first = context(bci, dir, CONFIG).engine(engine).build();
                        var second = context(bci, dir, alternate).engine(engine).build()) {
            check(first.eval(entry).getMember("default").asInt() == 84, "first project");
            check(second.eval(entry).getMember("default").asInt() == -2, "shared source leaked project settings");
        }
    }

    static void run(boolean bci) throws IOException {
        var dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-config-");
        try {
            fixtures(dir);
            imports(dir, bci);
            attributedImports(dir, bci);
            commonJS(dir, bci);
            sharedSource(dir, bci);
        } finally {
            try (var files = Files.walk(dir)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS TypeScript project aliases, module suffixes, IO and context isolation, js.bci=" + bci);
    }
}
