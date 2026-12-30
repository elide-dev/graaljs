package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.truffle.js.runtime.Strings;

/** Static import attributes use ordinary GraalJS module requests and loader options. */
final class AttributeTest {
    private static final String OXC = "application/typescript";

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Context.Builder context(boolean bci, boolean enabled) {
        return Context.newBuilder("ts", "js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                        .option("js.import-attributes", Boolean.toString(enabled)).option("js.json-modules", "true")
                        .option("js.esm-eval-returns-exports", "true");
    }

    private static Source literal(String code) {
        return Source.newBuilder("ts", code, "attributes.mts").mimeType(OXC).buildLiteral();
    }

    private static Source file(Path dir, String name, String code) throws IOException {
        Path path = Files.writeString(dir.resolve(name), code);
        return Source.newBuilder("ts", path.toFile()).mimeType(OXC).build();
    }

    private static void reject(Context ts, String code) {
        try {
            ts.parse(literal(code));
            throw new AssertionError("Expected syntax error for " + code);
        } catch (PolyglotException error) {
            check(error.isSyntaxError() && !error.isInternalError(), error);
        }
    }

    private static void requests() {
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", """
                        import 'same' with {type: 'json', "π": '🚀',};
                        import 's\\x61me' with {'\\u03C0': "\\uD83D\\uDE80", "t\\u0079pe": "j\\x73on"};
                        export * from 'same' with {};
                        export { default as x } from 'other' with {type: 'json'};
                        """, "requests.mts").build();
        var parsed = OxcProgram.parse(source);
        var module = parsed.root().getModule();
        var requests = Objects.requireNonNull(module).getRequestedModules();
        check(parsed.needsImportAttributes() && requests.size() == 3, requests);
        var attributes = requests.getFirst().attributes();
        check(attributes.size() == 2 && "🚀".equals(Objects.requireNonNull(attributes.get(Strings.fromJavaString("π"))).toJavaStringUncached()), attributes);
        check(requests.get(1).attributes().isEmpty(), requests);
        check(Objects.requireNonNull(module.getStarExportEntries().getFirst().getModuleRequest()).equals(requests.get(1)), module);
        check(Objects.requireNonNull(module.getIndirectExportEntries().getFirst().getModuleRequest()).equals(requests.get(2)), module);
    }

    private static void options(boolean bci) {
        try (var ts = context(bci, false).build()) {
            for (var source : List.of("import 'a' with {};", "import unused from 'a' with {type: 'json'};",
                            "export { default } from 'a' with {type: 'json'};", "export * as ns from 'a' with {};")) {
                reject(ts, source);
            }
            ts.parse(literal("import type { T } from 'missing' with {type: 'json'};"));
            ts.parse(literal("export { type T } from 'missing' with {type: 'json'};"));
            ts.parse(literal("import 'with';"));
        }
        try (var ts = context(bci, true).build()) {
            for (var source : List.of("import 'a' with {type: 'json', 'type': 'json'};", "export * from 'a' with {type: 1};",
                            "import unused from 'a' with {key: '', key: ''};", "import 'a' assert {type: 'json'};", "import 'a' with {type: 'json', 't\\x79pe': 'json'};")) {
                reject(ts, source);
            }
            var erased = ts.eval(literal("""
                            import unused from 'not-loaded' with {type: 'json'};
                            import { type Ghost } from 'not-loaded' with {type: 'json'};
                            export type { Ghost } from 'not-loaded' with {type: 'json'};
                            export default 42;
                            """));
            check(erased.getMember("default").asInt() == 42, erased);
        }
    }

    private static void fails(Context ts, Source source, String expected) {
        try {
            ts.eval(source);
            throw new AssertionError("Expected " + expected + " for " + source.getCharacters());
        } catch (PolyglotException error) {
            check(error.isGuestException() && !error.isInternalError() && Objects.requireNonNull(error.getMessage()).contains(expected), error);
        }
    }

    private static void graph(boolean bci, Path dir) throws IOException {
        Files.writeString(dir.resolve("data.json"), "{\"value\":42}");
        Files.writeString(dir.resolve("invalid.json"), "{");
        Files.writeString(dir.resolve("js.mjs"), "globalThis.jsRan = true; export default 1;");
        Files.writeString(dir.resolve("bridge.ts"), """
                        export {default as alias} from './data.json' with {type: 'json'};
                        export * as ns from './d\\x61ta.json' with {'t\\u0079pe': "j\\x73on"};
                        """);
        try (var ts = context(bci, true).allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build()) {
            var result = ts.eval(file(dir, "entry.mts", """
                            import data from './data.json' with /* comment */ { "type": "json", };
                            import {alias, ns} from './bridge.ts' with {};
                            const value: number = data.value;
                            export default data === alias && alias === ns.default && value === 42;
                            """));
            check(result.getMember("default").asBoolean(), result);
            fails(ts, file(dir, "wrong.mts", "import './js.mjs' with {type: 'json'};"), "TypeError");
            fails(ts, file(dir, "empty.mts", "import {} from './js.mjs' with {type: 'json'};"), "TypeError");
            check(ts.eval("js", "globalThis.jsRan === undefined").asBoolean(), "module ran despite a type mismatch");
            fails(ts, file(dir, "missing.mts", "import './data.json';"), "TypeError");
            fails(ts, file(dir, "invalid.mts", "export {default} from './invalid.json' with {type: 'json'};"), "SyntaxError");
        }
        try (var disabled = context(bci, true).option("js.json-modules", "false").allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build()) {
            fails(disabled, file(dir, "disabled.mts", "import './data.json' with {type: 'json'};"), "TypeError");
        }
    }

    static void run(boolean bci) throws IOException {
        requests();
        options(bci);
        Path dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-attributes-");
        try {
            graph(bci, dir);
            HostImportTest.run(bci, dir);
        } finally {
            try (var files = Files.list(dir)) {
                for (var file : files.toList()) {
                    Files.delete(file);
                }
            }
            Files.delete(dir);
        }
        System.out.println("PASS static import attributes, JSON identity, erasure and option guards, js.bci=" + bci);
    }
}
