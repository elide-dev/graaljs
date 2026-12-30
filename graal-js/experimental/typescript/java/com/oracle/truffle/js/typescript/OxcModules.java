package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.OxcScript.unsupported;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.strings.TruffleString;

/** Read static module entries before translating references, then execute declarations in source order. */
final class OxcModules {
    // Avoid initializing parser IR and Truffle strings when tools only inspect import syntax.
    private static final class Empty {
        static final Module MODULE = new Module(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    private final OxcScript script;
    private final OxcMemory memory;
    private final MemorySegment unused;
    private @Nullable ModuleEntries entries;
    private final Scope moduleScope;
    private final java.util.Set<String> declarations = new java.util.HashSet<>();
    private long cursor;
    private long erasedDefault;

    OxcModules(OxcScript script, MemorySegment unused, Scope moduleScope) {
        this.moduleScope = moduleScope;
        this.script = script;
        this.memory = script.memory;
        this.unused = unused;
        require(unused.byteSize() % JAVA_INT.byteSize() == 0);
    }

    void jsxImport(TruffleString local, TruffleString imported, TruffleString source) {
        if (!moduleScope.hasSymbol(local.toJavaStringUncached())) {
            if (entries == null) {
                entries = new ModuleEntries();
            }
            var request = ModuleRequest.create(source);
            entries.request(request);
            entries.addImport(moduleScope, request, local, imported);
        }
    }

    void header(Scope scope, long stmt, int length) {
        for (int i = 0; i < length; i++, stmt += Statement.SIZE) {
            int tag = memory.u8(stmt);
            if (tag == Statement.TSImportEqualsDeclaration) {
                consumeUnused(memory.i64(stmt + Statement.PAYLOAD) + TSImportEqualsDeclaration.id + BindingIdentifier.span);
                continue;
            }
            if (tag < Statement.ImportDeclaration) {
                continue;
            }
            long node = memory.i64(stmt + Statement.PAYLOAD);
            if (erased(script, tag, node)) {
                continue;
            }
            if (entries == null) {
                entries = new ModuleEntries();
            }
            switch (tag) {
                case Statement.ImportDeclaration -> imports(scope, node, entries);
                case Statement.ExportNamedDeclaration -> exports(node + ExportNamedDeclaration.specifiers, null, entries);
                case Statement.ExportFromDeclaration -> {
                    var request = request(node + ExportFromDeclaration.source, memory.i64(node + ExportFromDeclaration.with_clause));
                    entries.request(request);
                    exports(node + ExportFromDeclaration.specifiers, request, entries);
                }
                case Statement.ExportAllDeclaration -> {
                    var request = request(node + ExportAllDeclaration.source, memory.i64(node + ExportAllDeclaration.with_clause));
                    entries.request(request);
                    long exported = node + ExportAllDeclaration.exported;
                    entries.indirect(request, Module.STAR_NAME, memory.u8(exported) == ModuleExportName.NONE ? null : external(exported));
                }
                case Statement.ExportDeclaration -> declaration(node + ExportDeclaration.declaration, entries);
                case Statement.ExportDefaultDeclaration -> {
                    if (consumeUnused(node + ExportDefaultDeclaration.span)) {
                        erasedDefault = node;
                        continue;
                    }
                    long value = node + ExportDefaultDeclaration.declaration;
                    long decl = memory.i64(value + ExportDefaultDeclarationKind.PAYLOAD);
                    entries.defaultExport(switch (memory.u8(value)) {
                        case ExportDefaultDeclarationKind.FunctionDeclaration -> functionName(decl, true);
                        case ExportDefaultDeclarationKind.ClassDeclaration -> className(decl);
                        default -> Module.DEFAULT_EXPORT_BINDING_NAME;
                    });
                }
            }
        }
        require(cursor == unused.byteSize());
    }

    Module finish(Scope scope) {
        return entries == null ? Empty.MODULE : entries.finish(scope);
    }

    // A script can also contain type-only imports and exports. Empty lists still request evaluation.
    static boolean typeOnly(OxcMemory memory, int tag, long node) {
        return switch (tag) {
            case Statement.ImportDeclaration -> memory.u8(node + ImportDeclaration.import_kind) == ImportOrExportKind.Type ||
                            typeImports(memory, node + ImportDeclaration.specifiers);
            case Statement.ExportAllDeclaration -> memory.u8(node + ExportAllDeclaration.export_kind) == ImportOrExportKind.Type;
            case Statement.ExportFromDeclaration -> memory.u8(node + ExportFromDeclaration.export_kind) == ImportOrExportKind.Type ||
                            typeExports(memory, node + ExportFromDeclaration.specifiers);
            case Statement.ExportNamedDeclaration -> memory.u8(node + ExportNamedDeclaration.export_kind) == ImportOrExportKind.Type ||
                            typeExports(memory, node + ExportNamedDeclaration.specifiers);
            default -> false;
        };
    }

    static boolean erased(OxcScript script, int tag, long node) {
        var memory = script.memory;
        return switch (tag) {
            case Statement.ExportDefaultDeclaration -> {
                long value = node + ExportDefaultDeclaration.declaration;
                yield memory.u8(value) == ExportDefaultDeclarationKind.TSInterfaceDeclaration ||
                                (memory.u8(value) == ExportDefaultDeclarationKind.FunctionDeclaration &&
                                                memory.i64(memory.i64(value + ExportDefaultDeclarationKind.PAYLOAD) + Function.body) == 0);
            }
            case Statement.ExportDeclaration -> {
                int kind = memory.u8(node + ExportDeclaration.declaration);
                yield script.erased(kind, memory.i64(node + ExportDeclaration.declaration + Declaration.PAYLOAD));
            }
            default -> typeOnly(memory, tag, node);
        };
    }

    private static boolean typeImports(OxcMemory memory, long specs) {
        // For a bare import Option<Vec<_>> has a null pointer and no initialized length.
        if (memory.i64(specs + Vec.ptr) == 0) {
            return false;
        }
        int count = memory.length(specs);
        long entry = memory.elements(specs, count, ImportDeclarationSpecifier.SIZE, ImportDeclarationSpecifier.ALIGN);
        for (int i = 0; i < count; i++, entry += ImportDeclarationSpecifier.SIZE) {
            if (memory.u8(entry) != ImportDeclarationSpecifier.ImportSpecifier ||
                            memory.u8(memory.i64(entry + ImportDeclarationSpecifier.PAYLOAD) + ImportSpecifier.import_kind) != ImportOrExportKind.Type) {
                return false;
            }
        }
        return count != 0;
    }

    private static boolean typeExports(OxcMemory memory, long specs) {
        int count = memory.length(specs);
        long entry = memory.elements(specs, count, ExportSpecifier.SIZE, ExportSpecifier.ALIGN);
        for (int i = 0; i < count; i++, entry += ExportSpecifier.SIZE) {
            if (memory.u8(entry + ExportSpecifier.export_kind) != ImportOrExportKind.Type) {
                return false;
            }
        }
        return count != 0;
    }

    // Oxc lists erased import bindings and local exports in source order as UTF-8 byte offsets.
    private boolean consumeUnused(long span) {
        if (cursor < unused.byteSize() && unused.get(JAVA_INT, cursor) == memory.i32(span + Span.start)) {
            cursor += JAVA_INT.byteSize();
            return true;
        }
        return false;
    }

    private void imports(Scope scope, long node, ModuleEntries entries) {
        if (memory.u8(node + ImportDeclaration.phase) != ImportPhase.NONE) {
            throw unsupported();
        }
        // Check the attributes even if Oxc found no value uses for any local binding.
        var request = request(node + ImportDeclaration.source, memory.i64(node + ImportDeclaration.with_clause));
        long specs = node + ImportDeclaration.specifiers;
        int count = memory.i64(specs + Vec.ptr) == 0 ? 0 : memory.length(specs);
        if (count == 0) {
            entries.request(request);
            return;
        }
        long entry = memory.elements(specs, count, ImportDeclarationSpecifier.SIZE, ImportDeclarationSpecifier.ALIGN);
        boolean retained = false;
        for (int i = 0; i < count; i++, entry += ImportDeclarationSpecifier.SIZE) {
            long spec = memory.i64(entry + ImportDeclarationSpecifier.PAYLOAD);
            long local;
            TruffleString imported;
            switch (memory.u8(entry)) {
                case ImportDeclarationSpecifier.ImportSpecifier -> {
                    if (memory.u8(spec + ImportSpecifier.import_kind) == ImportOrExportKind.Type) {
                        continue;
                    }
                    local = spec + ImportSpecifier.local;
                    imported = external(spec + ImportSpecifier.imported);
                }
                case ImportDeclarationSpecifier.ImportDefaultSpecifier -> {
                    local = spec + ImportDefaultSpecifier.local;
                    imported = Module.DEFAULT_NAME;
                }
                case ImportDeclarationSpecifier.ImportNamespaceSpecifier -> {
                    local = spec + ImportNamespaceSpecifier.local;
                    imported = Module.STAR_NAME;
                }
                default -> throw OxcMemory.malformed();
            }
            var binding = name(local);
            if (consumeUnused(local + BindingIdentifier.span)) {
                continue;
            }
            entries.addImport(scope, request, binding, imported);
            retained = true;
        }
        if (retained) {
            entries.request(request);
        }
    }

    private void exports(long specs, @Nullable ModuleRequest request, ModuleEntries entries) {
        int count = memory.length(specs);
        long spec = memory.elements(specs, count, ExportSpecifier.SIZE, ExportSpecifier.ALIGN);
        for (int i = 0; i < count; i++, spec += ExportSpecifier.SIZE) {
            if (memory.u8(spec + ExportSpecifier.export_kind) == ImportOrExportKind.Type || (request == null && consumeUnused(spec + ExportSpecifier.span))) {
                continue;
            }
            long local = spec + ExportSpecifier.local;
            var exported = external(spec + ExportSpecifier.exported);
            if (request == null) {
                if (memory.u8(local) == ModuleExportName.StringLiteral) {
                    throw unsupported();
                }
                entries.local(external(local), exported);
            } else {
                entries.indirect(request, external(local), exported);
            }
        }
    }

    private ModuleRequest request(long source, long clause) {
        var specifier = string(source);
        if (clause == 0) {
            return ModuleRequest.create(specifier);
        }
        if (memory.u8(clause + WithClause.keyword) != WithClauseKeyword.With) {
            throw unsupported();
        }
        script.needsImportAttributes = true;
        long attributes = clause + WithClause.with_entries;
        int count = memory.length(attributes);
        if (count == 0) {
            return ModuleRequest.create(specifier);
        }
        long entry = memory.elements(attributes, count, ImportAttribute.SIZE, ImportAttribute.ALIGN);
        var values = new LinkedHashMap<TruffleString, TruffleString>();
        for (int i = 0; i < count; i++, entry += ImportAttribute.SIZE) {
            long key = entry + ImportAttribute.key;
            var attribute = switch (memory.u8(key)) {
                case ImportAttributeKey.Identifier -> name(key + ImportAttributeKey.PAYLOAD);
                case ImportAttributeKey.StringLiteral -> string(key + ImportAttributeKey.PAYLOAD);
                default -> throw OxcMemory.malformed();
            };
            if (values.putIfAbsent(attribute, string(entry + ImportAttribute.value)) != null) {
                throw new TypeScriptSyntaxError("Duplicate import attribute " + attribute.toJavaStringUncached(), script.start(entry));
            }
        }
        return ModuleRequest.create(specifier, values);
    }

    private TruffleString external(long field) {
        long value = field + ModuleExportName.PAYLOAD;
        return switch (memory.u8(field)) {
            case ModuleExportName.IdentifierName, ModuleExportName.IdentifierReference -> name(value);
            case ModuleExportName.StringLiteral -> {
                var exported = string(value);
                if (!TruffleString.IsValidNode.getUncached().execute(exported, TruffleString.Encoding.UTF_16)) {
                    throw new TypeScriptSyntaxError("Malformed export name", script.start(value));
                }
                yield exported;
            }
            default -> throw OxcMemory.malformed();
        };
    }

    private TruffleString name(long node) {
        return script.name(node);
    }

    private TruffleString string(long node) {
        int start = script.start(node);
        int end = script.end(node);
        require(end - start >= 2);
        char quote = script.text.charAt(start);
        require((quote == '\'' || quote == '"') && script.text.charAt(end - 1) == quote);
        if (script.text.indexOf('\\', start, end) >= 0) {
            return OxcLiterals.cooked(script, node + StringLiteral.value, end - start - 2);
        }
        return OxcLiterals.slice(script.text, start + 1, end - 1);
    }

    private TruffleString functionName(long function, boolean allowAnonymous) {
        long id = function + Function.id;
        if (memory.i64(id + BindingIdentifier.name) == 0) {
            require(allowAnonymous);
            return Module.DEFAULT_EXPORT_BINDING_NAME;
        }
        return name(id);
    }

    private TruffleString className(long node) {
        long id = node + OxcLayout.Class.id;
        return memory.i64(id + BindingIdentifier.name) == 0 ? Module.DEFAULT_EXPORT_BINDING_NAME : name(id);
    }

    private void declaration(long declaration, ModuleEntries entries) {
        long node = memory.i64(declaration + Declaration.PAYLOAD);
        switch (memory.u8(declaration)) {
            case Declaration.TSEnumDeclaration, Declaration.TSNamespaceDeclaration -> {
                var binding = name(node + (memory.u8(declaration) == Declaration.TSEnumDeclaration ? TSEnumDeclaration.id : TSNamespaceDeclaration.id));
                // An enum or namespace can reopen its own declaration or augment a function or class.
                if (declarations.add(binding.toJavaStringUncached())) {
                    entries.local(binding, binding);
                }
            }
            case Declaration.TSImportEqualsDeclaration -> {
                var binding = name(node + TSImportEqualsDeclaration.id);
                entries.local(binding, binding);
            }
            case Declaration.ClassDeclaration -> {
                var binding = className(node);
                declarations.add(binding.toJavaStringUncached());
                entries.local(binding, binding);
            }
            case Declaration.FunctionDeclaration -> {
                var binding = functionName(node, false);
                declarations.add(binding.toJavaStringUncached());
                entries.local(binding, binding);
            }
            case Declaration.VariableDeclaration -> {
                long declarations = node + VariableDeclaration.declarations;
                int count = memory.length(declarations);
                long item = memory.elements(declarations, count, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
                for (int i = 0; i < count; i++, item += VariableDeclarator.SIZE) {
                    long pattern = item + VariableDeclarator.id;
                    OxcPatterns.names(script, pattern, 0, id -> entries.local(id.getNameTS(), id.getNameTS()));
                }
            }
            default -> throw unsupported();
        }
    }

    boolean statement(Scope scope, int tag, long node, int depth, OxcScript.Statements result) {
        if ((tag == Statement.ExportDefaultDeclaration && node == erasedDefault) || erased(script, tag, node)) {
            return true;
        }
        switch (tag) {
            case Statement.ImportDeclaration, Statement.ExportAllDeclaration, Statement.ExportNamedDeclaration, Statement.ExportFromDeclaration -> {
                // The header pass registered these entries.
            }
            case Statement.ExportDeclaration -> {
                long declaration = node + ExportDeclaration.declaration;
                script.statement(scope, memory.u8(declaration), memory.i64(declaration + Declaration.PAYLOAD), depth, result);
            }
            case Statement.ExportDefaultDeclaration -> {
                long value = node + ExportDefaultDeclaration.declaration;
                if (memory.u8(value) == ExportDefaultDeclarationKind.FunctionDeclaration) {
                    result.declare(OxcFunctions.declaration(script, scope, memory.i64(value + ExportDefaultDeclarationKind.PAYLOAD), depth, true));
                } else if (memory.u8(value) == ExportDefaultDeclarationKind.ClassDeclaration) {
                    result.items.add(OxcClasses.declaration(script, scope, memory.i64(value + ExportDefaultDeclarationKind.PAYLOAD), depth, true));
                } else {
                    defaultExpression(scope, node, value, depth, result);
                }
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void defaultExpression(Scope scope, long node, long value, int depth, OxcScript.Statements result) {
        var expression = script.expression(scope, value, depth);
        int start = script.start(node);
        int end = script.end(node);
        require(start < expression.getStart() && expression.getFinish() <= end);
        long token = expression.getToken();
        var name = new IdentNode(Token.recast(token, TokenType.IDENT), end, Module.DEFAULT_EXPORT_BINDING_NAME);
        OxcScript.declare(scope, name, Symbol.IS_LET);
        var init = OxcExpressions.inferName(Module.DEFAULT_NAME, expression);
        result.items.add(new VarNode(script.input.getLineNumber(start), Token.recast(token, TokenType.LET), end, name, init, VarNode.IS_LET | VarNode.IS_EXPORT));
    }
}
