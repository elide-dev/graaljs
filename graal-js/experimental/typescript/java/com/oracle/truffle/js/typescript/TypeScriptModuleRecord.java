package com.oracle.truffle.js.typescript;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.nodes.module.CreateImportMetaNode;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.JSAttributes;
import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.runtime.objects.JSModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSModuleRecord;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;

/** Carry the source parser through a mixed graph. The realm still owns its module map. */
final class TypeScriptModuleRecord extends JSModuleRecord implements TypeScriptResolver {
    private static final TruffleString MAIN = Strings.constant("main");
    private final List<TypeScript.TypeNode> types;
    private final boolean entry;

    // Imported and required modules can both have a null URL. Only program evaluation
    // creates an entry, and that distinction belongs to the realm's record, not shared data.
    TypeScriptModuleRecord(JSModuleData module, JSModuleLoader loader, @Nullable String url, List<TypeScript.TypeNode> types) {
        this(module, loader, url, types, false);
    }

    static TypeScriptModuleRecord entry(JSModuleData module, JSModuleLoader loader, List<TypeScript.TypeNode> types) {
        return new TypeScriptModuleRecord(module, loader, null, types, true);
    }

    private TypeScriptModuleRecord(JSModuleData module, JSModuleLoader loader, @Nullable String url, List<TypeScript.TypeNode> types, boolean entry) {
        super(module, loader, null, url);
        this.types = types;
        this.entry = entry;
    }

    @Override
    public JSObject getImportMeta(CreateImportMetaNode createImportMeta) {
        // Extend the default initializer only once. A host initializer owns the whole object.
        boolean initialize = getImportMetaOrNull() == null && !getContext().hasImportMetaInitializerBeenSet();
        JSObject meta = super.getImportMeta(createImportMeta);
        if (initialize) {
            JSObjectUtil.putDataProperty(meta, MAIN, entry, JSAttributes.getDefault());
        }
        return meta;
    }

    List<TypeScript.TypeNode> types() {
        return types;
    }
}
