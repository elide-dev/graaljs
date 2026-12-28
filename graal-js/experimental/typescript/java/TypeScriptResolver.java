package com.oracle.truffle.js.typescript;

import java.util.List;

import com.oracle.js.parser.ParserException;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.builtins.commonjs.NpmCompatibleESModuleLoader;
import com.oracle.truffle.js.nodes.NodeFactory;
import com.oracle.truffle.js.parser.GraalJSParserHelper;
import com.oracle.truffle.js.parser.JavaScriptTranslator;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.runtime.objects.JSModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSModuleRecord;
import com.oracle.truffle.js.runtime.objects.ScriptOrModule;

/**
 * Static import uses a realm's module record. Dynamic import uses the script or module data
 * captured by the translator. Shared data must never retain a realm or its loader.
 */
interface TypeScriptResolver extends NpmCompatibleESModuleLoader.ModuleFormatResolver {
    final class Script extends ScriptOrModule implements TypeScriptResolver {
        Script(JSContext context, Source source) {
            super(context, source);
        }
    }

    final class ModuleData extends JSModuleData implements TypeScriptResolver {
        ModuleData(Module module, JSContext context, Source source) {
            super(module, context, source);
        }
    }

    JSContext getContext();

    List<String> EXTENSIONS = List.of(".mts", ".ts", ".mjs", ".js");
    List<String> REQUIRE_EXTENSIONS = List.of(".mts", ".ts", ".mjs", ".js", ".cts", ".cjs");

    @Override
    default CommonJSRequireBuiltin.ModuleParser requireParser() {
        return TypeScriptCommonJS.INSTANCE;
    }

    @Override
    default CommonJSRequireBuiltin.ModuleParser commonJSParser(TruffleFile file) {
        String name = file.getName();
        return name != null && (name.endsWith(".cts") || name.endsWith(".cjs")) ? TypeScriptCommonJS.INSTANCE : null;
    }

    @Override
    default TruffleFile resolveSourceFile(TruffleFile file, ModuleRequest request) {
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
    default JSModuleRecord createImportedModule(JSRealm realm, JSModuleLoader loader, Source source, String url) {
        var context = realm.getContext();
        String path = DirectIR.fileName(source);
        if (path.endsWith(".ts") || path.endsWith(".mts") || path.endsWith(".cts")) {
            try {
                var direct = path.endsWith(".cts") ? DirectIR.parse(source) : DirectIR.parseDependency(source);
                if (!direct.root().isModule()) {
                    throw new TypeScriptSyntaxError("CommonJS requires a host loader for " + path);
                }
                return new TypeScriptModuleRecord(direct.translateModule(context, source), loader, url, direct.types());
            } catch (TypeScriptSyntaxError error) {
                // import() must reject with a guest SyntaxError that JavaScript can inspect.
                throw Errors.createSyntaxError(error.getMessage(), error, null);
            }
        }
        return javaScriptModule(context, source, loader, url);
    }

    static JSModuleRecord javaScriptModule(JSContext context, Source source, JSModuleLoader loader, String url) {
        try {
            var tree = GraalJSParserHelper.parseModule(context, source, context.getParserOptions().withStrict(true));
            var data = new ModuleData(tree.getModule(), context, source);
            JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, tree, null);
            return new TypeScriptModuleRecord(data, loader, url, List.of());
        } catch (ParserException error) {
            throw Errors.createSyntaxError(error, context);
        }
    }
}
