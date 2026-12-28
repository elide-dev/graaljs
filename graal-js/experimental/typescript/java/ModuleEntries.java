package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ExportEntry;
import com.oracle.js.parser.ir.Module.ImportEntry;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

/** One module's static requests and bindings. Resolve local exports only after all declarations. */
final class ModuleEntries {
    private final LinkedHashSet<ModuleRequest> requests = new LinkedHashSet<>();
    private final LinkedHashMap<String, ImportEntry> imports = new LinkedHashMap<>();
    private final ArrayList<ExportEntry> exports = new ArrayList<>();
    private final HashSet<String> names = new HashSet<>();
    private ModuleRequest request;
    private int defaultFunction = -1;

    void request(String specifier) {
        request(specifier, Map.of());
    }

    void request(String specifier, Map<TruffleString, TruffleString> attributes) {
        request = ModuleRequest.create(Strings.fromJavaString(specifier), attributes);
        requests.add(request);
    }

    void erasedRequest() {
        // A malformed import after a pruned group cannot reuse the previous request.
        request = null;
    }

    void addImport(Scope scope, TruffleString local, TruffleString imported) {
        require(request != null);
        String key = local.toJavaStringUncached();
        if (scope.hasSymbol(key)) {
            throw new TypeScriptSyntaxError("Duplicate import binding " + key);
        }
        int flags = Symbol.IS_CONST | Symbol.HAS_BEEN_DECLARED;
        if (!Module.STAR_NAME.equals(imported)) {
            flags |= Symbol.IS_IMPORT_BINDING;
        }
        scope.putSymbol(new Symbol(local, flags));
        imports.put(key, ImportEntry.importSpecifier(imported, local).withFrom(request));
    }

    private void add(ExportEntry entry) {
        var name = entry.getExportName();
        if (name != null && !names.add(name.toJavaStringUncached())) {
            throw new TypeScriptSyntaxError("Duplicate export " + name.toJavaStringUncached());
        }
        exports.add(entry);
    }

    void local(TruffleString local, TruffleString exported) {
        add(ExportEntry.exportSpecifier(exported, local));
    }

    void indirect(TruffleString imported, TruffleString exported) {
        require(request != null);
        add(exported == null ? ExportEntry.exportStarFrom(request) : ExportEntry.exportIndirect(exported, request, imported));
    }

    void defaultExport(TruffleString local, int functionStart) {
        add(ExportEntry.exportDefault(local));
        defaultFunction = functionStart;
    }

    boolean isDefaultFunction(int nameStart) {
        return nameStart == defaultFunction;
    }

    Module finish(Scope scope) {
        var local = new ArrayList<ExportEntry>();
        var indirect = new ArrayList<ExportEntry>();
        var stars = new ArrayList<ExportEntry>();
        for (var entry : exports) {
            if (entry.getExportName() == null) {
                stars.add(entry);
            } else if (entry.getModuleRequest() != null) {
                indirect.add(entry);
            } else {
                String name = entry.getLocalName().toJavaStringUncached();
                if (!scope.hasSymbol(name)) {
                    throw new TypeScriptSyntaxError("Export is not defined " + name);
                }
                var imported = imports.get(name);
                if (imported == null) {
                    local.add(entry);
                } else {
                    indirect.add(ExportEntry.exportIndirect(entry.getExportName(), imported.getModuleRequest(), imported.getImportName()));
                }
            }
        }
        return new Module(requests, List.copyOf(imports.values()), local, indirect, stars, List.of(), List.of());
    }
}
