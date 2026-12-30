package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.ParserException;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin.ModuleParser;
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

    @Override
    default ModuleParser requireParser() {
        return TypeScriptCommonJS.INSTANCE;
    }

    @Override
    default @Nullable ModuleParser commonJSParser(TruffleFile file) {
        String name = file.getName();
        return name != null && (name.endsWith(".cts") || name.endsWith(".cjs")) ? TypeScriptCommonJS.INSTANCE : null;
    }

    @Override
    default @Nullable TruffleFile resolveBareSpecifier(String specifier) {
        return TypeScriptLanguage.paths().mapped(specifier, getContext().getLanguageOptions().commonJSRequire());
    }

    @Override
    default TruffleFile resolveSourceFile(TruffleFile file, ModuleRequest request) {
        String specifier = request.specifier().toJavaStringUncached();
        if (specifier.startsWith("./") || specifier.startsWith("../") || specifier.startsWith("/")) {
            return TypeScriptLanguage.paths().local(file, specifier, getContext().getLanguageOptions().commonJSRequire());
        }
        var mapped = resolveBareSpecifier(specifier);
        return mapped == null ? file : mapped;
    }

    @Override
    default JSModuleRecord createImportedModule(JSRealm realm, JSModuleLoader loader, Source source, @Nullable String url) {
        var context = realm.getContext();
        String path = OxcProgram.fileName(source);
        if (path.endsWith(".ts") || OxcProgram.isJSX(source) || path.endsWith(".mts") || path.endsWith(".cts")) {
            try {
                boolean preserve = TypeScriptLanguage.paths().options().verbatimModuleSyntax();
                var program = path.endsWith(".cts") ? OxcProgram.parse(source, false, preserve) : OxcProgram.parseDependency(source, preserve);
                if (!program.root().isModule()) {
                    throw new TypeScriptSyntaxError("CommonJS requires a host loader for " + path);
                }
                return new TypeScriptModuleRecord(program.translateModule(context, source), loader, url, program.types());
            } catch (TypeScriptSyntaxError error) {
                // import() must reject with a guest SyntaxError that JavaScript can inspect.
                throw error.asJSException(source);
            }
        }
        return javaScriptModule(context, source, loader, url);
    }

    static JSModuleRecord javaScriptModule(JSContext context, Source source, JSModuleLoader loader, @Nullable String url) {
        try {
            var tree = GraalJSParserHelper.parseModule(context, source, context.getParserOptions().withStrict(true));
            var data = new ModuleData(Objects.requireNonNull(tree.getModule()), context, source);
            JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, tree, null);
            return new TypeScriptModuleRecord(data, loader, url, List.of());
        } catch (ParserException error) {
            throw Errors.createSyntaxError(error, context);
        }
    }
}
