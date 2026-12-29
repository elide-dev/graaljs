package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

import com.oracle.truffle.js.runtime.JSRuntime;

/**
 * Runtime projection of Oxc's TsConfig. The host supplies effective options and the configuration
 * directory separately. Neither decoding this record nor constructing it opens any files.
 */
public record TypeScriptConfig(CompilerOptions compilerOptions) {
    public static final TypeScriptConfig DEFAULT = new TypeScriptConfig(new CompilerOptions(false, null, Map.of(), List.of("")));

    public TypeScriptConfig {
        Objects.requireNonNull(compilerOptions);
    }

    /** Paths preserve declaration order. A null baseUrl disables bare lookups outside paths. */
    public record CompilerOptions(boolean verbatimModuleSyntax, String baseUrl, Map<String, List<String>> paths, List<String> moduleSuffixes, String jsxImportSource) {
        public CompilerOptions(boolean verbatimModuleSyntax, String baseUrl, Map<String, List<String>> paths, List<String> moduleSuffixes) {
            this(verbatimModuleSyntax, baseUrl, paths, moduleSuffixes, "react");
        }

        public CompilerOptions {
            validate(Objects.requireNonNull(jsxImportSource, "jsxImportSource"), false);
            if (jsxImportSource.isEmpty()) {
                throw new IllegalArgumentException("Expected a nonempty jsxImportSource");
            }
            if (baseUrl != null) {
                validate(baseUrl, false);
            }
            var copy = new LinkedHashMap<String, List<String>>();
            paths.forEach((pattern, targets) -> {
                validate(pattern, true);
                if (pattern.isEmpty() || targets.isEmpty()) {
                    throw new IllegalArgumentException("Expected a nonempty paths pattern and replacement list");
                }
                targets.forEach(target -> validate(target, true));
                copy.put(pattern, List.copyOf(targets));
            });
            paths = Collections.unmodifiableMap(copy);
            moduleSuffixes = moduleSuffixes.isEmpty() ? List.of("") : List.copyOf(moduleSuffixes);
            for (String suffix : moduleSuffixes) {
                validate(suffix, false);
                if (suffix.indexOf('/') >= 0 || suffix.indexOf('\\') >= 0) {
                    throw new IllegalArgumentException("Module suffix cannot contain a path separator");
                }
            }
        }

        // Map equality alone would lose declaration order, which breaks wildcard ties.
        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof CompilerOptions o && verbatimModuleSyntax == o.verbatimModuleSyntax &&
                            Objects.equals(baseUrl, o.baseUrl) && moduleSuffixes.equals(o.moduleSuffixes) && jsxImportSource.equals(o.jsxImportSource) &&
                            List.copyOf(paths.entrySet()).equals(List.copyOf(o.paths.entrySet()));
        }

        @Override
        public int hashCode() {
            return Objects.hash(verbatimModuleSyntax, baseUrl, List.copyOf(paths.entrySet()), moduleSuffixes, jsxImportSource);
        }

        private static void validate(String value, boolean pattern) {
            TypeScript.validate(value);
            if (value.indexOf('\0') >= 0 || pattern && value.indexOf('*') != value.lastIndexOf('*')) {
                throw new IllegalArgumentException("Invalid path or wildcard in compilerOptions");
            }
        }
    }

    /** Parse a caller-provided tsconfig.json document using oxc_resolver, including JSONC syntax. */
    public static TypeScriptConfig parse(String jsonc) {
        return TypeScript.read(jsonc, TypeScript.Native.BINDINGS::config, (length, buffer) -> decode(buffer));
    }

    /** Options for Context.Builder.options. The directory uses the embedding context's filesystem. */
    public Map<String, String> options(String directory) {
        var paths = new StringJoiner(",", "{", "}");
        compilerOptions.paths.forEach((key, targets) -> paths.add(JSRuntime.quote(key) + ":" + strings(targets)));
        String base = compilerOptions.baseUrl == null ? "null" : JSRuntime.quote(compilerOptions.baseUrl);
        String json = "{\"compilerOptions\":{\"verbatimModuleSyntax\":" + compilerOptions.verbatimModuleSyntax +
                        ",\"baseUrl\":" + base + ",\"paths\":" + paths + ",\"moduleSuffixes\":" + strings(compilerOptions.moduleSuffixes) +
                        ",\"jsxImportSource\":" + JSRuntime.quote(compilerOptions.jsxImportSource) + "}}";
        return Map.of("ts.config", json, "ts.config-directory", directory);
    }

    private static String strings(List<String> values) {
        var json = new StringJoiner(",", "[", "]");
        values.forEach(value -> json.add(JSRuntime.quote(value)));
        return json.toString();
    }

    static TypeScriptConfig decode(ByteBuffer buffer) {
        int verbatim = word(buffer);
        require(verbatim == 0 || verbatim == 1);
        int length = word(buffer);
        String base = length == -1 ? null : string(buffer, length);
        int count = word(buffer);
        require(count >= 0 && count <= buffer.remaining() / (2 * Integer.BYTES));
        var paths = new LinkedHashMap<String, List<String>>();
        for (int i = 0; i < count; i++) {
            String pattern = string(buffer, word(buffer));
            require(paths.put(pattern, strings(buffer, word(buffer))) == null);
        }
        int suffixCount = word(buffer);
        var suffixes = suffixCount == -1 ? List.of("") : strings(buffer, suffixCount);
        var jsxImportSource = string(buffer, word(buffer));
        require(!jsxImportSource.isEmpty() && jsxImportSource.indexOf('\0') < 0 && !buffer.hasRemaining());
        return new TypeScriptConfig(new CompilerOptions(verbatim == 1, base, paths, suffixes, jsxImportSource));
    }

    private static int word(ByteBuffer buffer) {
        require(buffer.remaining() >= Integer.BYTES);
        return buffer.getInt();
    }

    private static List<String> strings(ByteBuffer buffer, int count) {
        require(count >= 0 && count <= buffer.remaining() / Integer.BYTES);
        var result = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            result.add(string(buffer, word(buffer)));
        }
        return result;
    }

    private static String string(ByteBuffer buffer, int length) {
        require(length >= 0 && length <= buffer.remaining());
        try {
            var text = StandardCharsets.UTF_8.newDecoder().decode(buffer.slice(buffer.position(), length));
            buffer.position(buffer.position() + length);
            return text.toString();
        } catch (CharacterCodingException ex) {
            throw new IllegalStateException("Malformed native tsconfig string", ex);
        }
    }
}
