package com.oracle.truffle.js.typescript;

import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.nodes.ScriptNode;
import com.oracle.truffle.js.runtime.JSRealm;

/** The existing CommonJS loader owns execution and the per-realm require cache. */
enum TypeScriptCommonJS implements CommonJSRequireBuiltin.ModuleParser {
    INSTANCE;

    @Override
    public TruffleFile resolveSourceFile(TruffleFile file, String specifier) {
        return TypeScriptModuleRecord.resolve(file, specifier, true);
    }

    @Override
    public ScriptNode parse(JSRealm realm, Source source) {
        String path = DirectIR.fileName(source);
        if (!path.endsWith(".ts") && !path.endsWith(".cts") && !path.endsWith(".mts")) {
            return null;
        }
        var result = DirectIR.parse(source, true);
        if (!result.commonJS()) {
            throw new TypeScriptSyntaxError("Use import to load ES module " + path);
        }
        return result.translateScript(realm.getContext(), source);
    }
}
