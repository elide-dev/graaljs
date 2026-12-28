package com.oracle.truffle.js.typescript;

import java.util.List;

import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.builtins.commonjs.NpmCompatibleESModuleLoader;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.runtime.objects.JSModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSModuleRecord;

/** Carry the source parser through a mixed graph. The realm still owns its module map. */
final class TypeScriptModuleRecord extends JSModuleRecord implements NpmCompatibleESModuleLoader.ModuleFormatResolver {
    private static final List<String> EXTENSIONS = List.of(".mts", ".ts", ".mjs", ".js");
    private static final List<String> REQUIRE_EXTENSIONS = List.of(".mts", ".ts", ".mjs", ".js", ".cts", ".cjs");

    private final List<TypeScript.TypeNode> types;

    TypeScriptModuleRecord(JSModuleData module, JSModuleLoader loader, String url, List<TypeScript.TypeNode> types) {
        super(module, loader, null, url);
        this.types = types;
    }

    List<TypeScript.TypeNode> types() {
        return types;
    }

    @Override
    public CommonJSRequireBuiltin.ModuleParser commonJSParser(TruffleFile file) {
        String name = file.getName();
        return name != null && (name.endsWith(".cts") || name.endsWith(".cjs")) ? TypeScriptCommonJS.INSTANCE : null;
    }

    @Override
    public TruffleFile resolveSourceFile(TruffleFile file, ModuleRequest request) {
        String specifier = request.specifier().toJavaStringUncached();
        // Package names, URL resolution and custom mappings belong to the host loader.
        if (!(specifier.startsWith("./") || specifier.startsWith("../") || specifier.startsWith("/"))) {
            return file;
        }
        return resolve(file, specifier, getContext().getLanguageOptions().commonJSRequire());
    }

    static TruffleFile resolve(TruffleFile file, String specifier, boolean require) {
        boolean directoryOnly = specifier.endsWith("/") || specifier.endsWith("/.") || specifier.endsWith("/..");
        String name = file.getName();
        if (name == null || file.isRegularFile()) {
            return file;
        }
        if (!directoryOnly) {
            var sibling = withExtension(file, require);
            if (sibling != null) {
                return sibling;
            }
        }
        if (!directoryOnly && (name.endsWith(".js") || name.endsWith(".mjs"))) {
            // Prefer real build output. Bun also accepts .mts for an absent .js after .ts.
            String stem = name.substring(0, name.lastIndexOf('.'));
            if (name.endsWith(".js")) {
                var ts = file.resolveSibling(stem + ".ts");
                if (ts.isRegularFile()) {
                    return ts;
                }
            }
            var mts = file.resolveSibling(stem + ".mts");
            if (mts.isRegularFile()) {
                return mts;
            }
        }
        if (require && !directoryOnly && name.endsWith(".cjs")) {
            var cts = file.resolveSibling(name.substring(0, name.length() - 4) + ".cts");
            if (cts.isRegularFile()) {
                return cts;
            }
        }
        if (file.isDirectory()) {
            var index = withExtension(file.resolve("index"), require);
            if (index != null) {
                return index;
            }
        }
        return file;
    }

    private static TruffleFile withExtension(TruffleFile file, boolean require) {
        for (String suffix : require ? REQUIRE_EXTENSIONS : EXTENSIONS) {
            var candidate = file.resolveSibling(file.getName() + suffix);
            if (candidate.isRegularFile()) {
                return candidate;
            }
        }
        return null;
    }

    @Override
    public JSModuleRecord createImportedModule(JSRealm realm, JSModuleLoader loader, Source source, String url) {
        var context = realm.getContext();
        String path = DirectIR.fileName(source);
        if (path.endsWith(".ts") || path.endsWith(".mts")) {
            var direct = DirectIR.parseDependency(source);
            return new TypeScriptModuleRecord(direct.translateModule(context, source), loader, url, direct.types());
        }
        if (path.endsWith(".cts")) {
            throw new TypeScriptSyntaxError("CommonJS requires a host loader for " + path);
        }
        return new TypeScriptModuleRecord(context.getEvaluator().envParseModule(realm, source), loader, url, List.of());
    }
}
