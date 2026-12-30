package com.oracle.truffle.js.typescript;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.typescript.TypeScriptConfig.CompilerOptions;

/** Resolve Oxc compiler options through the embedding filesystem, including in CommonJS. */
final class TypeScriptPaths {
    private static final List<String> EXTENSIONS = List.of(".mts", ".ts", ".tsx", ".jsx", ".mjs", ".js");
    private static final List<String> REQUIRE_EXTENSIONS = List.of(".mts", ".ts", ".tsx", ".jsx", ".mjs", ".js", ".cts", ".cjs");
    static final TypeScriptPaths DEFAULT = new TypeScriptPaths(TypeScriptConfig.DEFAULT.compilerOptions(), ".");

    private final CompilerOptions options;
    private final String directory;

    TypeScriptPaths(CompilerOptions options, String directory) {
        this.options = options;
        this.directory = directory;
    }

    CompilerOptions options() {
        return options;
    }

    @Nullable TruffleFile mapped(String specifier, boolean require) {
        // Explicit URLs, builtins and relative requests stay with their normal loaders.
        String baseUrl = options.baseUrl();
        if ((baseUrl == null && options.paths().isEmpty()) || specifier.isEmpty() ||
                        specifier.indexOf(':') >= 0 || specifier.startsWith("/") || specifier.startsWith("./") ||
                        specifier.startsWith("../") || specifier.equals(".") || specifier.equals("..")) {
            return null;
        }
        // TruffleFile identity includes its language filesystem context. Use exactly
        // the environment that owns the GraalJS require cache for aliases and literals.
        var env = JavaScriptLanguage.getCurrentEnv();
        if (!env.isFileIOAllowed()) {
            return null;
        }
        var root = env.getPublicTruffleFile(directory).getAbsoluteFile().normalize();
        var base = baseUrl == null ? root : expand(root, root, baseUrl);
        var targets = options.paths().get(specifier);
        String capture = null;
        if (targets == null) {
            // Prefer the longest literal prefix. Equal prefixes retain declaration order.
            int best = -1;
            for (var entry : options.paths().entrySet()) {
                String pattern = entry.getKey();
                int star = pattern.indexOf('*');
                if (star > best && specifier.length() >= pattern.length() - 1 &&
                                specifier.regionMatches(0, pattern, 0, star) && specifier.endsWith(pattern.substring(star + 1))) {
                    best = star;
                    targets = entry.getValue();
                    capture = specifier.substring(star, specifier.length() - (pattern.length() - star - 1));
                }
            }
        }
        if (targets != null) {
            for (String target : targets) {
                String value = capture == null ? target : target.replace("*", capture);
                var candidate = find(expand(root, base, value), value, require);
                if (candidate != null) {
                    return candidate;
                }
            }
        }
        return baseUrl == null ? null : find(base.resolve(specifier).normalize(), specifier, require);
    }

    private static TruffleFile expand(TruffleFile root, TruffleFile base, String path) {
        String template = "${configDir}/";
        if (path.startsWith(template)) {
            return root.resolve(path.substring(template.length())).normalize();
        }
        return path.equals("${configDir}") ? root : base.resolve(path).normalize();
    }

    TruffleFile local(TruffleFile file, String specifier, boolean require) {
        var candidate = find(file, specifier, require);
        if (candidate != null) {
            return candidate;
        }
        // CommonJS retries missing paths as unsuffixed files and directory indexes.
        // A project that omits the empty suffix explicitly excludes those candidates.
        if (!options.moduleSuffixes().contains("")) {
            throw Errors.createError("Cannot find module '" + specifier + "' with the configured moduleSuffixes");
        }
        return file;
    }

    private @Nullable TruffleFile find(TruffleFile file, String specifier, boolean require) {
        String name = file.getName();
        if (name == null) {
            return null;
        }
        boolean directoryOnly = specifier.endsWith("/") || specifier.endsWith("/.") || specifier.endsWith("/..");
        if (!directoryOnly) {
            int dot = name.lastIndexOf('.');
            String extension = dot < 0 ? "" : name.substring(dot);
            boolean known = REQUIRE_EXTENSIONS.contains(extension) || extension.equals(".json");
            if (!known || options.moduleSuffixes().equals(List.of(""))) {
                if (file.isRegularFile()) {
                    return file;
                }
            } else {
                var explicit = withSuffix(file, name.substring(0, dot), extension);
                if (explicit != null) {
                    return explicit;
                }
            }
            var sibling = withExtension(file, require);
            if (sibling != null) {
                return sibling;
            }
            if (extension.equals(".js") || extension.equals(".mjs") || extension.equals(".jsx")) {
                String stem = name.substring(0, dot);
                var mapped = extension.equals(".js") ? withSuffix(file, stem, ".ts") : null;
                if (mapped == null && !extension.equals(".mjs")) {
                    mapped = withSuffix(file, stem, ".tsx");
                }
                if (mapped == null && !extension.equals(".jsx")) {
                    mapped = withSuffix(file, stem, ".mts");
                }
                if (mapped != null) {
                    return mapped;
                }
            } else if (require && extension.equals(".cjs")) {
                var cts = withSuffix(file, name.substring(0, dot), ".cts");
                if (cts != null) {
                    return cts;
                }
            }
        }
        return file.isDirectory() ? withExtension(file.resolve("index"), require) : null;
    }

    private @Nullable TruffleFile withExtension(TruffleFile file, boolean require) {
        for (String extension : require ? REQUIRE_EXTENSIONS : EXTENSIONS) {
            var candidate = withSuffix(file, file.getName(), extension);
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    private @Nullable TruffleFile withSuffix(TruffleFile file, String stem, String extension) {
        for (String suffix : options.moduleSuffixes()) {
            var candidate = file.resolveSibling(stem + suffix + extension);
            if (candidate.isRegularFile()) {
                return candidate;
            }
        }
        return null;
    }
}
