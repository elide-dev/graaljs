package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.js.runtime.Strings;

/** Import aliases are ordinary constants. External aliases and export assignments use the host's CommonJS bindings. */
final class OxcAliases {
    private OxcAliases() {
    }

    static boolean erased(OxcScript script, long node) {
        var memory = script.memory;
        if (memory.u8(node + TSImportEqualsDeclaration.import_kind) == ImportOrExportKind.Type) {
            return true;
        }
        // The module header and the executable statements use the same list of
        // UTF-8 binding offsets. Script goals have no module header.
        var unused = script.unusedImports;
        long high = unused.byteSize() / JAVA_INT.byteSize();
        if (high == 0) {
            return false;
        }
        int binding = memory.i32(node + TSImportEqualsDeclaration.id + BindingIdentifier.span + Span.start);
        long low = 0;
        while (low < high) {
            long mid = (low + high) >>> 1;
            int offset = unused.getAtIndex(JAVA_INT, mid);
            if (offset == binding) {
                return true;
            } else if (offset < binding) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return false;
    }

    static VarNode declaration(OxcScript script, Scope scope, long node, int depth) {
        var memory = script.memory;
        memory.check(node, TSImportEqualsDeclaration.SIZE, TSImportEqualsDeclaration.ALIGN);
        int start = script.start(node);
        var id = script.identifier(node + TSImportEqualsDeclaration.id);
        OxcScript.declare(scope, id, Symbol.IS_CONST);
        long reference = node + TSImportEqualsDeclaration.module_reference;
        long target = memory.i64(reference + TSModuleReference.PAYLOAD);
        Expression value = switch (memory.u8(reference)) {
            case TSModuleReference.ExternalModuleReference -> requireCall(script, scope, target);
            case TSModuleReference.IdentifierReference -> script.use(scope, target, script.identifier(target));
            case TSModuleReference.QualifiedName -> qualified(script, scope, target, depth + 1);
            default -> throw OxcMemory.malformed();
        };
        return new VarNode(script.input.getLineNumber(start), Token.toDesc(TokenType.CONST, start, 6), script.end(node), id.setIsDeclaredHere(), value, VarNode.IS_CONST);
    }

    private static Expression qualified(OxcScript script, Scope scope, long node, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw OxcScript.unsupported();
        }
        var memory = script.memory;
        memory.check(node, TSQualifiedName.SIZE, TSQualifiedName.ALIGN);
        long left = node + TSQualifiedName.left;
        long target = memory.i64(left + TSTypeName.PAYLOAD);
        Expression base = switch (memory.u8(left)) {
            case TSTypeName.IdentifierReference -> script.use(scope, target, script.identifier(target));
            case TSTypeName.QualifiedName -> qualified(script, scope, target, depth + 1);
            default -> throw OxcScript.unsupported();
        };
        return new AccessNode(base.getToken(), script.end(node), base, script.name(node + TSQualifiedName.right));
    }

    private static Expression requireCall(OxcScript script, Scope scope, long node) {
        script.memory.check(node, TSExternalModuleReference.SIZE, TSExternalModuleReference.ALIGN);
        int start = script.start(node);
        long specifier = node + TSExternalModuleReference.expression;
        var path = OxcLiterals.string(script, specifier, script.start(specifier), script.end(specifier));
        long token = Token.toDesc(TokenType.IDENT, start, 7);
        var require = OxcScript.reference(scope, new IdentNode(token, start + 7, Strings.REQUIRE_PROPERTY_NAME));
        return CallNode.forCall(script.input.getLineNumber(start), token, start, script.end(node), require, List.of(path));
    }

    static ExpressionStatement exportAssignment(OxcScript script, Scope scope, long node, int depth) {
        script.memory.check(node, TSExportAssignment.SIZE, TSExportAssignment.ALIGN);
        int start = script.start(node);
        int end = script.end(node);
        long token = Token.toDesc(TokenType.IDENT, start, 6);
        var module = OxcScript.reference(scope, new IdentNode(token, start + 6, Strings.MODULE));
        var exports = new AccessNode(token, start + 6, module, Strings.EXPORTS_PROPERTY_NAME);
        var value = script.expression(scope, node + TSExportAssignment.expression, depth + 1);
        var write = new BinaryNode(Token.recast(token, TokenType.ASSIGN), exports, value);
        return new ExpressionStatement(script.input.getLineNumber(start), write.getToken(), end, write);
    }
}
