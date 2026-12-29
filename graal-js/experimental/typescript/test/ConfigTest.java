package com.oracle.truffle.js.typescript;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.truffle.js.typescript.TypeScriptConfig.CompilerOptions;

final class ConfigTest {
    private static void check(boolean result, Object detail) {
        if (!result) {
            throw new AssertionError(detail);
        }
    }

    private static void reject(Class<? extends RuntimeException> type, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Expected " + type);
        } catch (RuntimeException e) {
            check(type.isInstance(e), e);
        }
    }

    private static void models() {
        var config = TypeScriptConfig.parse("""
                        \uFEFF{
                          // A host may pass the text of its effective tsconfig without removing comments.
                          "compilerOptions": {
                            "verbatimModuleSyntax": true, "strict": true, "target": "ESNext",
                            "baseUrl": "π", "moduleSuffixes": [".web", ""],
                            "jsxImportSource": "@example/π",
                            "paths": {"z/*": ["🪶/*", "./fallback/*"], "a": ["./file.ts"]},
                          },
                        }""");
        var opts = config.compilerOptions();
        check(opts.verbatimModuleSyntax() && opts.baseUrl().equals("π"), opts);
        check(opts.jsxImportSource().equals("@example/π"), opts);
        check(opts.moduleSuffixes().equals(List.of(".web", "")), opts);
        check(opts.paths().get("z/*").getFirst().equals("🪶/*"), opts);
        check(List.copyOf(opts.paths().keySet()).equals(List.of("z/*", "a")), opts);
        check(TypeScriptConfig.parse("{\"compilerOptions\":{\"moduleSuffixes\":[]}}").equals(TypeScriptConfig.DEFAULT), "empty suffix list");
        var ordered = new LinkedHashMap<String, List<String>>();
        ordered.put("a*", List.of("first"));
        ordered.put("a*x", List.of("second"));
        check(!new CompilerOptions(false, null, ordered, List.of()).equals(new CompilerOptions(false, null, ordered.reversed(), List.of())), "alias tie order");
        check(TypeScriptConfig.parse("{}").equals(TypeScriptConfig.DEFAULT), "empty options");
        check(TypeScriptConfig.DEFAULT.compilerOptions().jsxImportSource().equals("react"), "default JSX source");
        check(!new CompilerOptions(false, null, Map.of(), List.of(), "preact").equals(TypeScriptConfig.DEFAULT.compilerOptions()), "JSX source equality");
        check(TypeScriptConfig.parse(config.options("dir").get("ts.config")).equals(config), "config round trip");

        var paths = new LinkedHashMap<String, List<String>>();
        var targets = new ArrayList<>(List.of("./a/\"π\"/file", "./back\\slash"));
        paths.put("@a", targets);
        var typed = new TypeScriptConfig(new CompilerOptions(true, "source", paths, List.of("")));
        paths.clear();
        targets.clear();
        check(typed.compilerOptions().paths().get("@a").size() == 2, "mutable replacement list");
        reject(UnsupportedOperationException.class, () -> typed.compilerOptions().paths().clear());
        reject(UnsupportedOperationException.class, () -> typed.compilerOptions().paths().get("@a").clear());
        check(TypeScriptConfig.parse(typed.options(".").get("ts.config")).equals(typed), "escaped paths");
        try (var context = Context.newBuilder("ts", "js").options(typed.options(".")).build()) {
            check(context.eval("ts", "const value: number = 42; value").asInt() == 42, "embedded options");
        }

        for (String invalid : List.of("{", "{\"extends\":\"./base.json\"}", "{\"references\":[{\"path\":\".\"}]}",
                        "{\"compilerOptions\":{\"paths\":{\"a**\":[\"x\"]}}}",
                        "{\"compilerOptions\":{\"paths\":{\"a\":[]}}}",
                        "{\"compilerOptions\":{\"moduleSuffixes\":[\"../path\"]}}",
                        "{\"compilerOptions\":{\"jsxImportSource\":\"\"}}",
                        "{\"compilerOptions\":{\"jsxImportSource\":\"a\\u0000b\"}}",
                        "{\"compilerOptions\":{\"jsxImportSource\":true}}",
                        "{\"compilerOptions\":{\"verbatimModuleSyntax\":1}}")) {
            reject(IllegalArgumentException.class, () -> TypeScriptConfig.parse(invalid));
            reject(IllegalArgumentException.class, () -> {
                try (var ignored = Context.newBuilder("ts", "js").option("ts.config", invalid).build()) {
                    throw new AssertionError("Invalid tsconfig was accepted");
                }
            });
        }
        reject(IllegalArgumentException.class, () -> new CompilerOptions(false, "\uD800", Map.of(), List.of("")));
        reject(NullPointerException.class, () -> new CompilerOptions(false, null, Map.of(), List.of(""), null));
        for (String source : List.of("", "a\0b", "\uD800")) {
            reject(IllegalArgumentException.class, () -> new CompilerOptions(false, null, Map.of(), List.of(""), source));
        }
        for (int[] invalid : new int[][]{{}, {2}, {0, -2}, {0, -1, Integer.MAX_VALUE}, {0, -1, 0, -2},
                        {0, -1, 0, 1, Integer.MAX_VALUE}, {0, -1, 0, 0}, {0, -1, 0, 0, 0}, {0, -1, 0, 0, -1},
                        {0, -1, 0, 0, Integer.MAX_VALUE}, {0, -1, 0, 0, 4, 0}, {0, 1, 255}}) {
            var bytes = ByteBuffer.allocate(invalid.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int word : invalid) {
                bytes.putInt(word);
            }
            reject(IllegalStateException.class, () -> TypeScriptConfig.decode(bytes.flip()));
        }
    }

    private static void modes() {
        var spread = Source.newBuilder("ts", "Math.max(...[42, 1])", "spread.ts").buildLiteral();
        var nativeOnly = Source.newBuilder("ts", "function f(){return <number>\n42;} f()", "assert.ts").mimeType("application/typescript").buildLiteral();
        var parsed = Source.newBuilder("ts", "import.source('./unsupported.wasm')", "explicit.ts").mimeType("application/typescript").buildLiteral();
        try (var defaults = Context.newBuilder("js", "ts").build();
                        var typed = Context.newBuilder("js", "ts").option("ts.mode", "typed").build()) {
            check(defaults.eval(spread).asInt() == 42, "plain ts must use stripping");
            check(typed.eval(spread).asInt() == 42, "plain ts with typed mode");
            // Spread is now accepted by all modes. A runtime enum still distinguishes erasure.
            String declaration = "enum Answer { Value = 42 } Answer.Value";
            var plain = Source.newBuilder("ts", declaration, "enum.ts").buildLiteral();
            for (var context : List.of(defaults, typed)) {
                try {
                    context.parse(plain);
                    throw new AssertionError("Plain ts silently switched from erasure to the AST reader");
                } catch (PolyglotException error) {
                    check(error.isSyntaxError() && !error.isInternalError(), error);
                }
                var explicit = Source.newBuilder("ts", declaration, "enum.ts").mimeType("application/typescript").buildLiteral();
                check(context.eval(explicit).asInt() == 42, "explicit Oxc mode");
            }
            check(defaults.eval(nativeOnly).asInt() == 42, "standard TypeScript source uses the Oxc AST");
            check(typed.eval(nativeOnly).asInt() == 42, "explicit MIME overrides erasure settings");
            try {
                defaults.parse(parsed);
                throw new AssertionError("Unsupported syntax silently retried with erasure");
            } catch (PolyglotException error) {
                check(error.isSyntaxError() && !error.isInternalError(), error);
            }
            reject(IllegalArgumentException.class, () -> defaults.parse(Source.newBuilder("ts", "1", "old.ts").mimeType("application/typescript+ir").buildLiteral()));
        }
        reject(IllegalArgumentException.class, () -> {
            try (var ignored = Context.newBuilder("js", "ts").option("ts.mode", "direct").build()) {
                throw new AssertionError("Removed mode accepted");
            }
        });
    }

    static void run() {
        models();
        modes();
        System.out.println("PASS Oxc JSONC, immutable embedder options, mode selection and malformed options");
    }
}
