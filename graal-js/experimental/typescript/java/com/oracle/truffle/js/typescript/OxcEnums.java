package com.oracle.truffle.js.typescript;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.oracle.js.parser.IdentUtils;
import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.TemplateLiteralNode;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.OxcLayout.TSEnumBody;
import com.oracle.truffle.js.typescript.OxcLayout.TSEnumDeclaration;
import com.oracle.truffle.js.typescript.OxcLayout.TSEnumMember;
import com.oracle.truffle.js.typescript.OxcLayout.TSEnumMemberName;

/** TypeScript enums become ordinary GraalJS bindings and ordered property writes. */
final class OxcEnums {
    private static final TruffleString RECEIVER = Strings.constant(":enum");

    // Only the syntax of a value affects reverse mapping and implicit numbering.
    // Arithmetic and all side effects are evaluated by GraalJS, once, in source order.
    private enum Kind {
        NUMBER, STRING, DYNAMIC
    }

    private static final class Members {
        final Map<String, Kind> kinds = new LinkedHashMap<>();
    }

    private final IdentityHashMap<Scope, Map<String, Members>> declarations = new IdentityHashMap<>();

    static void declaration(OxcScript script, Scope scope, long node, int depth, OxcScript.Statements body) {
        script.memory.check(node, TSEnumDeclaration.SIZE, TSEnumDeclaration.ALIGN);
        if (script.memory.u8(node + TSEnumDeclaration.declare) != 0) {
            return;
        }
        if (script.enums == null) {
            script.enums = new OxcEnums();
        }
        script.enums.emit(script, scope, node, depth, body);
    }

    private void emit(OxcScript script, Scope parent, long node, int depth, OxcScript.Statements body) {
        var memory = script.memory;
        var name = script.identifier(node + TSEnumDeclaration.id);
        int line = script.input.getLineNumber(script.start(node));
        int start = script.start(node + TSEnumDeclaration.body);
        int end = script.end(node);
        long token = Token.toDesc(TokenType.LBRACE, start, 1);
        var local = declarations.computeIfAbsent(parent, _ -> new HashMap<>());
        var members = local.get(name.getName());
        // Bun materializes even const enums. A merged declaration reuses the object
        // but starts its implicit numbering at zero.
        if (members == null) {
            members = new Members();
            local.put(name.getName(), members);
            boolean lexical = !parent.isFunctionBodyScope();
            OxcScript.declare(parent, name, lexical ? Symbol.IS_LET : Symbol.IS_VAR | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
            long declaration = Token.toDesc(lexical ? TokenType.LET : TokenType.VAR, script.start(node), 0);
            var empty = new ObjectNode(token, end, List.of(), false);
            body.items.add(new VarNode(line, declaration, end, name.setIsDeclaredHere(), empty, lexical ? VarNode.IS_LET : 0));
        }

        // A member may have the same name as the enum itself. Resolve the receiver
        // outside the member scope so such a member never shadows the write target.
        var outer = Scope.createBlock(parent);
        var receiver = new IdentNode(name.getToken(), name.getFinish(), RECEIVER);
        OxcScript.declare(outer, receiver, Symbol.IS_CONST);
        var save = new VarNode(line, Token.recast(name.getToken(), TokenType.CONST), name.getFinish(), receiver.setIsDeclaredHere(),
                        OxcScript.reference(outer, name), VarNode.IS_CONST);
        var scope = Scope.createBlock(outer);
        OxcScript.reference(scope, receiver);
        var statements = new ArrayList<Statement>();
        long items = node + TSEnumDeclaration.body + TSEnumBody.members;
        int count = memory.length(items);
        long first = memory.elements(items, count, TSEnumMember.SIZE, TSEnumMember.ALIGN);
        var names = new LinkedHashMap<String, IdentNode>();
        for (int i = 0; i < count; i++) {
            var member = memberName(script, scope, first + (long) i * TSEnumMember.SIZE + TSEnumMember.id, depth);
            if (names.put(member.getName(), member) != null) {
                throw new TypeScriptSyntaxError("Duplicate enum member " + member.getName(), member.getStart());
            }
        }
        // The bindings are visible throughout the initializer list, including
        // inside closures. A forward read of a new member sees undefined.
        for (String previous : members.kinds.keySet()) {
            if (!names.containsKey(previous) && canBind(previous)) {
                var id = new IdentNode(name.getToken(), name.getFinish(), previous, Strings.fromJavaString(previous));
                alias(scope, receiver, id, true, statements, line);
            }
        }
        int previousCount = statements.size();
        for (IdentNode id : names.values()) {
            if (canBind(id.getName())) {
                alias(scope, receiver, id, members.kinds.containsKey(id.getName()), statements, line);
            }
        }

        IdentNode last = null;
        Kind kind = Kind.NUMBER;
        long item = first;
        for (IdentNode id : names.values()) {
            int finish = script.end(item);
            int memberLine = script.input.getLineNumber(id.getStart());
            long initializer = item + TSEnumMember.initializer;
            long assign = Token.recast(id.getToken(), TokenType.ASSIGN);
            Expression value;
            if (memory.u8(initializer) != OxcLayout.Expression.NONE) {
                value = script.expression(scope, initializer, depth + 1);
                kind = kind(value, members, parent);
            } else if (last == null) {
                value = LiteralNode.newInstance(id.getToken(), finish, 0);
            } else if (kind == Kind.NUMBER) {
                Expression previous = scope.hasSymbol(last.getName()) ? OxcScript.reference(scope, last) : property(receiver, last);
                value = new BinaryNode(Token.recast(assign, TokenType.ADD), previous, LiteralNode.newInstance(id.getToken(), finish, 1));
            } else {
                // Bun leaves a missing initializer after a non-constant value undefined.
                value = new UnaryNode(Token.recast(assign, TokenType.VOID), LiteralNode.newInstance(id.getToken(), finish, 0));
                kind = Kind.DYNAMIC;
            }
            members.kinds.put(id.getName(), kind);
            if (scope.hasSymbol(id.getName())) {
                value = new BinaryNode(assign, OxcScript.reference(scope, id), value);
            }
            Expression write = new BinaryNode(assign, property(receiver, id), value);
            if (kind != Kind.STRING) {
                var reverse = new IndexNode(id.getToken(), finish, receiver, write);
                write = new BinaryNode(assign, reverse, LiteralNode.newInstance(id.getToken(), id.getNameTS()));
            }
            statements.add(new ExpressionStatement(memberLine, Token.recast(assign, TokenType.ASSIGN_INIT), finish, write));
            last = id;
            item += TSEnumMember.SIZE;
        }
        scope.close();
        outer.close();
        // A prior member can have been replaced with a getter between declarations.
        // Only read it if the new initializer list actually references it.
        if (previousCount > 0) {
            statements.subList(0, previousCount).removeIf(stmt -> !scope.requireExistingSymbol(((VarNode) stmt).getName().getName()).isUsed());
        }
        var inner = new Block(token, end, Block.IS_SYNTHETIC, scope, statements);
        var block = new Block(token, end, Block.IS_SYNTHETIC, outer, List.of(save, new BlockStatement(line, inner)));
        body.items.add(new BlockStatement(line, block));
    }

    // Quoted keys can be arbitrary strings, including the internal receiver name.
    private static boolean canBind(String name) {
        if (name.isEmpty() || !IdentUtils.isIdentifierStart(name.codePointAt(0))) {
            return false;
        }
        for (int offset = Character.charCount(name.codePointAt(0)); offset < name.length();) {
            int codePoint = name.codePointAt(offset);
            if (!IdentUtils.isIdentifierPart(codePoint)) {
                return false;
            }
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    private static AccessNode property(IdentNode receiver, IdentNode id) {
        return new AccessNode(id.getToken(), id.getFinish(), receiver, id.getNameTS());
    }

    private static void alias(Scope scope, IdentNode receiver, IdentNode id, boolean existing, List<Statement> declarations, int line) {
        OxcScript.declare(scope, id, Symbol.IS_LET);
        declarations.add(new VarNode(line, Token.recast(id.getToken(), TokenType.LET), id.getFinish(), id.setIsDeclaredHere(),
                        existing ? property(receiver, id) : null, VarNode.IS_LET));
    }

    private static IdentNode memberName(OxcScript script, Scope scope, long entry, int depth) {
        long id = script.memory.i64(entry + TSEnumMemberName.PAYLOAD);
        int start = script.start(id);
        int finish = script.end(id);
        long token = Token.toDesc(TokenType.IDENT, start, finish - start);
        TruffleString name = switch (script.memory.u8(entry)) {
            case TSEnumMemberName.Identifier -> script.name(id);
            case TSEnumMemberName.String, TSEnumMemberName.ComputedString -> string(OxcLiterals.string(script, id, start, finish));
            case TSEnumMemberName.ComputedTemplateString -> string(OxcLiterals.template(script, scope, id, depth));
            default -> throw OxcScript.unsupported();
        };
        return new IdentNode(token, finish, name);
    }

    private static TruffleString string(Expression expression) {
        if (expression instanceof LiteralNode<?> literal && literal.getValue() instanceof TruffleString value) {
            return value;
        }
        throw OxcScript.unsupported();
    }

    private Kind kind(Expression expr, Members members, Scope scope) {
        if (expr instanceof LiteralNode<?> literal) {
            return literal.isString() ? Kind.STRING : literal.getValue() instanceof Number ? Kind.NUMBER : Kind.DYNAMIC;
        }
        if (expr instanceof TemplateLiteralNode) {
            return Kind.STRING;
        }
        if (expr instanceof IdentNode id) {
            return members.kinds.getOrDefault(id.getName(), Kind.DYNAMIC);
        }
        if (expr instanceof AccessNode access && access.getBase() instanceof IdentNode owner) {
            return qualified(scope, owner, access.getProperty());
        }
        if (expr instanceof IndexNode index && index.getBase() instanceof IdentNode owner &&
                        index.getIndex() instanceof LiteralNode<?> key && key.isString()) {
            return qualified(scope, owner, key.getString());
        }
        if (expr instanceof UnaryNode unary) {
            return switch (expr.tokenType()) {
                case ADD, SUB, BIT_NOT -> kind(unary.getExpression(), members, scope) == Kind.NUMBER ? Kind.NUMBER : Kind.DYNAMIC;
                default -> Kind.DYNAMIC;
            };
        }
        if (expr instanceof BinaryNode binary) {
            var left = kind(binary.getLhs(), members, scope);
            var right = kind(binary.getRhs(), members, scope);
            if (expr.tokenType() == TokenType.ADD && (left == Kind.STRING || right == Kind.STRING)) {
                return Kind.STRING;
            }
            return switch (expr.tokenType()) {
                case ADD, SUB, MUL, DIV, MOD, EXP, SHL, SAR, SHR, BIT_AND, BIT_OR, BIT_XOR -> left == Kind.NUMBER && right == Kind.NUMBER ? Kind.NUMBER : Kind.DYNAMIC;
                default -> Kind.DYNAMIC;
            };
        }
        return Kind.DYNAMIC;
    }

    private Kind qualified(Scope scope, IdentNode owner, String property) {
        for (var current = scope; current != null; current = current.getParent()) {
            if (current.hasSymbol(owner.getName())) {
                var local = declarations.get(current);
                var members = local == null ? null : local.get(owner.getName());
                return members == null ? Kind.DYNAMIC : members.kinds.getOrDefault(property, Kind.DYNAMIC);
            }
        }
        return Kind.DYNAMIC;
    }
}
