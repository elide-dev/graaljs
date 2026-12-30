package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.js.runtime.JSRuntime;

/**
 * Runtime projection of Oxc's TsConfig. The host supplies effective options and the configuration
 * directory separately. Neither decoding this record nor constructing it opens any files.
 */
public record TypeScriptConfig(CompilerOptions compilerOptions) {
    private static final MemoryLayout OUTPUTS = MemoryLayout.structLayout(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
    public static final TypeScriptConfig DEFAULT = new TypeScriptConfig(new CompilerOptions(false, null, Map.of(), List.of("")));

    public TypeScriptConfig {
        Objects.requireNonNull(compilerOptions);
    }

    /** Paths preserve declaration order. A null baseUrl disables bare lookups outside paths. */
    public record CompilerOptions(boolean verbatimModuleSyntax, @Nullable String baseUrl, Map<String, List<String>> paths, List<String> moduleSuffixes, String jsxImportSource) {
        public CompilerOptions(boolean verbatimModuleSyntax, @Nullable String baseUrl, Map<String, List<String>> paths, List<String> moduleSuffixes) {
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
        public boolean equals(@Nullable Object other) {
            return this == other || (other instanceof CompilerOptions o && verbatimModuleSyntax == o.verbatimModuleSyntax &&
                            Objects.equals(baseUrl, o.baseUrl) && moduleSuffixes.equals(o.moduleSuffixes) && jsxImportSource.equals(o.jsxImportSource) &&
                            List.copyOf(paths.entrySet()).equals(List.copyOf(o.paths.entrySet())));
        }

        @Override
        public int hashCode() {
            return Objects.hash(verbatimModuleSyntax, baseUrl, List.copyOf(paths.entrySet()), moduleSuffixes, jsxImportSource);
        }

        private static void validate(String value, boolean pattern) {
            TypeScript.validate(value);
            if (value.indexOf('\0') >= 0 || (pattern && value.indexOf('*') != value.lastIndexOf('*'))) {
                throw new IllegalArgumentException("Invalid path or wildcard in compilerOptions");
            }
        }
    }

    /** Parse a caller-provided tsconfig.json document using oxc_resolver, including JSONC syntax. */
    public static TypeScriptConfig parse(String jsonc) {
        int bytes = TypeScript.validate(jsonc);
        var bindings = OxcBindings.current();
        try (var arena = Arena.ofConfined()) {
            var storage = arena.allocate(OUTPUTS.byteSize() + bytes + 1L, OUTPUTS.byteAlignment());
            var data = storage.asSlice(0, OUTPUTS);
            var size = data.asSlice(ValueLayout.ADDRESS.byteSize(), ValueLayout.JAVA_LONG);
            var code = TypeScript.input(storage, OUTPUTS.byteSize(), jsonc);
            int status;
            try {
                status = bindings.config(code, bytes, data, size);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
            var output = data.get(ValueLayout.ADDRESS, 0);
            long length = size.get(ValueLayout.JAVA_LONG, 0);
            if (status < 0 || output.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("Native TypeScript failure " + status);
            }
            try (var buffer = new ConfigBuffer(bindings, output, length)) {
                require(length >= 0 && length <= Integer.MAX_VALUE);
                if (status != 0) {
                    var diagnostic = output.reinterpret(length, arena, null).asByteBuffer();
                    throw new IllegalArgumentException(StandardCharsets.UTF_8.decode(diagnostic).toString());
                }
                // The borrowed view and its cursors must not escape the native allocation.
                return decode(bindings.borrowConfig(buffer.output(), length, arena));
            } catch (TsConfigException ex) {
                throw new IllegalStateException("Malformed native tsconfig snapshot", ex);
            }
        }
    }

    private record ConfigBuffer(OxcBindings bindings, MemorySegment output, long length) implements AutoCloseable {
        @Override
        public void close() {
            try {
                bindings.free(output, length);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
        }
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

    static TypeScriptConfig decode(TsConfigSnapshot snapshot) {
        var options = snapshot.optionsCursor(snapshot.rootRow());
        var paths = new LinkedHashMap<String, List<String>>();
        var mapping = snapshot.mappingCursor();
        for (int i = 0; i < options.pathsCount(); i++) {
            mapping.seek(options.pathsAt(i));
            var targets = new ArrayList<String>(mapping.targetsCount());
            for (int j = 0; j < mapping.targetsCount(); j++) {
                targets.add(snapshot.text_value(mapping.targetsAt(j)));
            }
            require(paths.put(mapping.pattern(), targets) == null);
        }
        var suffixes = new ArrayList<String>(options.suffixesCount());
        for (int i = 0; i < options.suffixesCount(); i++) {
            suffixes.add(snapshot.text_value(options.suffixesAt(i)));
        }
        return new TypeScriptConfig(new CompilerOptions(options.verbatim(), options.baseUrl(), paths, suffixes, options.jsxImportSource()));
    }
}
