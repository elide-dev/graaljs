package com.oracle.truffle.js.typescript;

import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin.ParsedModule;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSRealm;

/** The existing CommonJS loader owns execution and the per-realm require cache. */
enum TypeScriptCommonJS implements CommonJSRequireBuiltin.ModuleParser {
    INSTANCE;

    @Override
    public TruffleFile resolveBareSpecifier(String specifier) {
        return TypeScriptLanguage.paths().mapped(specifier, true);
    }

    @Override
    public TruffleFile resolveSourceFile(TruffleFile file, String specifier) {
        return TypeScriptLanguage.paths().local(file, specifier, true);
    }

    @Override
    public ParsedModule parse(JSRealm realm, Source source) {
        String path = OxcProgram.fileName(source);
        if (path.endsWith(".mjs")) {
            return ParsedModule.esm(TypeScriptResolver.javaScriptModule(realm.getContext(), source, realm.getModuleLoader(), null));
        }
        if (!path.endsWith(".ts") && !OxcProgram.isJSX(source) && !path.endsWith(".cts") && !path.endsWith(".mts")) {
            return null;
        }
        try {
            var result = OxcProgram.parse(source, true, TypeScriptLanguage.paths().options().verbatimModuleSyntax());
            if (!result.commonJS()) {
                var data = result.translateModule(realm.getContext(), source);
                return ParsedModule.esm(new TypeScriptModuleRecord(data, realm.getModuleLoader(), null, result.types()));
            }
            return ParsedModule.commonJS(result.translateScript(realm.getContext(), source));
        } catch (TypeScriptSyntaxError error) {
            throw Errors.createSyntaxError(error.getMessage(), error, error.section(), false);
        }
    }
}
