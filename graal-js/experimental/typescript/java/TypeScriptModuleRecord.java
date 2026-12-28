package com.oracle.truffle.js.typescript;

import java.util.List;

import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.runtime.objects.JSModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSModuleRecord;

/** Carry the source parser through a mixed graph. The realm still owns its module map. */
final class TypeScriptModuleRecord extends JSModuleRecord implements TypeScriptResolver {
    private final List<TypeScript.TypeNode> types;

    TypeScriptModuleRecord(JSModuleData module, JSModuleLoader loader, String url, List<TypeScript.TypeNode> types) {
        super(module, loader, null, url);
        this.types = types;
    }

    List<TypeScript.TypeNode> types() {
        return types;
    }
}
