package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.OxcScript.unsupported;
import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.js.runtime.Strings;

/** TypeScript namespace declarations share an object but each body gets a fresh lexical environment. */
final class OxcNamespaces {
    private final OxcScript script;
    private final OxcMemory memory;
    private final IdentNode receiver;
    final Scope scope;
    private final @Nullable OxcNamespaces outer;

    private OxcNamespaces(OxcScript script, Scope scope, long node) {
        this.script = script;
        this.memory = script.memory;
        this.scope = scope;
        this.outer = script.namespace;
        int start = script.start(node + TSNamespaceDeclaration.id);
        // A source identifier must never shadow the synthetic receiver.
        this.receiver = new IdentNode(Token.toDesc(TokenType.IDENT, start, 0), start, Strings.fromJavaString(":namespace@" + start));
        OxcScript.declare(scope, receiver, Symbol.IS_PARAM | Symbol.IS_VAR);
    }

    static boolean erased(OxcScript script, long node, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw unsupported();
        }
        var memory = script.memory;
        if (memory.u8(node + TSNamespaceDeclaration.declare) != 0) {
            return true;
        }
        long body = node + TSNamespaceDeclaration.body;
        long child = memory.i64(body + TSNamespaceDeclarationBody.PAYLOAD);
        if (memory.u8(body) == TSNamespaceDeclarationBody.TSNamespaceDeclaration) {
            return erased(script, child, depth + 1);
        }
        if (memory.length(child + TSModuleBlock.directives) != 0) {
            return false;
        }
        long vec = child + TSModuleBlock.body;
        int count = memory.length(vec);
        long entry = memory.elements(vec, count, Statement.SIZE, Statement.ALIGN);
        for (int i = 0; i < count; i++, entry += Statement.SIZE) {
            int tag = memory.u8(entry);
            long item = memory.i64(entry + Statement.PAYLOAD);
            // A private import alias alone does not instantiate the namespace.
            if (tag == Statement.TSImportEqualsDeclaration || tag == Statement.EmptyStatement) {
                continue;
            }
            if (tag == Statement.ExportDeclaration) {
                long declaration = item + ExportDeclaration.declaration;
                tag = memory.u8(declaration);
                item = memory.i64(declaration + Declaration.PAYLOAD);
            }
            if (tag == Statement.TSNamespaceDeclaration ? !erased(script, item, depth + 1) : !script.erased(tag, item)) {
                return false;
            }
        }
        return true;
    }

    static void declaration(OxcScript script, Scope parent, long node, int depth, OxcScript.Statements body, @Nullable OxcNamespaces container) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw unsupported();
        }
        var memory = script.memory;
        var id = script.identifier(node + TSNamespaceDeclaration.id);
        int start = script.start(node);
        int end = script.end(node);
        int line = script.input.getLineNumber(start);
        long token = Token.toDesc(TokenType.FUNCTION, start, 0);
        if (!parent.hasSymbol(id.getName())) {
            boolean lexical = !parent.isFunctionBodyScope();
            OxcScript.declare(parent, id, lexical ? Symbol.IS_LET : Symbol.IS_VAR | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
            body.items.add(new VarNode(line, Token.toDesc(lexical ? TokenType.LET : TokenType.VAR, start, 0), end, id.setIsDeclaredHere(), null, lexical ? VarNode.IS_LET : 0));
        }
        Expression target = container == null ? OxcScript.reference(parent, id) : container.property(parent, id);
        Expression init = new BinaryNode(Token.recast(token, TokenType.ASSIGN), target,
                        new ObjectNode(Token.recast(token, TokenType.LBRACE), end, List.of(), false));
        Expression argument = OxcExpressions.binary(TokenType.OR, start, target, init);
        if (container != null) {
            argument = new BinaryNode(Token.recast(token, TokenType.ASSIGN), OxcScript.reference(parent, id), argument);
        }
        long child = node + TSNamespaceDeclaration.body;
        long block = memory.i64(child + TSNamespaceDeclarationBody.PAYLOAD);
        var frame = script.frame;
        var local = new OxcScript.Frame(FunctionNode.IS_ANONYMOUS | (frame.flags & FunctionNode.IS_STRICT));
        var scope = Scope.createFunctionBody(parent, local.flags, true);
        var ns = new OxcNamespaces(script, scope, node);
        script.namespace = ns;
        script.frame = local;
        OxcScript.Statements statements;
        try {
            if (memory.u8(child) == TSNamespaceDeclarationBody.TSNamespaceDeclaration) {
                statements = new OxcScript.Statements();
                if (!erased(script, block, depth + 1)) {
                    declaration(script, scope, block, depth + 1, statements, ns);
                }
                scope.close();
            } else {
                long directives = block + TSModuleBlock.directives;
                if (script.strict(directives)) {
                    local.flags |= FunctionNode.IS_STRICT;
                }
                long vec = block + TSModuleBlock.body;
                statements = script.statements(scope, vec, depth + 1, directives);
            }
        } finally {
            script.frame = frame;
            script.namespace = ns.outer;
        }
        frame.finishChild(local);
        var fn = new FunctionNode(script.source, line, token, end, token, Token.toDesc(TokenType.RBRACE, end - 1, 1), null, Strings.EMPTY_STRING, 1, 1,
                        List.of(ns.receiver), local.flags | statements.functionFlags(),
                        new Block(token, end, Block.IS_BODY | Block.IS_SYNTHETIC | statements.blockFlags, scope, statements.items), null, null, Strings.EMPTY_STRING);
        var call = CallNode.forCall(line, token, start, end, fn, List.of(argument));
        body.items.add(new ExpressionStatement(line, token, end, call));
    }

    // Publish each binding at the point it is initialized. GraalJS destructuring
    // assigns properties in order, so later defaults, computed keys and closures
    // can observe earlier writes even within a single pattern.
    private void variables(long node, int depth, OxcScript.Statements body) {
        long list = node + VariableDeclaration.declarations;
        int count = memory.length(list);
        long entry = memory.elements(list, count, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
        for (int i = 0; i < count; i++, entry += VariableDeclarator.SIZE) {
            long init = entry + VariableDeclarator.init;
            if (memory.u8(init) == OxcLayout.Expression.NONE) {
                // An uninitialized declaration creates no property or overwrite.
                continue;
            }
            var target = OxcPatterns.exported(script, scope, entry + VariableDeclarator.id, depth, id -> property(scope, id));
            var value = script.expression(scope, init, depth);
            long annotation = memory.i64(entry + VariableDeclarator.type_annotation);
            int from = annotation == 0 ? target.getFinish() : script.end(annotation);
            long token = Token.toDesc(TokenType.ASSIGN, script.operatorPosition(TokenType.ASSIGN, from, value), 1);
            var assignment = new BinaryNode(token, target, value);
            body.items.add(new ExpressionStatement(script.input.getLineNumber(target.getStart()), token, script.end(entry), assignment));
        }
    }

    private AccessNode property(Scope use, IdentNode id) {
        var alias = new IdentNode(id.getToken(), id.getFinish(), receiver.getName(), receiver.getNameTS());
        return new AccessNode(id.getToken(), id.getFinish(), OxcScript.reference(use, alias), id.getNameTS());
    }

    Expression reference(Scope use, long node, IdentNode id) {
        // The native resolver links a use to the exact lexical namespace receiver
        // even when another declaration introduced the exported value.
        MemorySegment links = script.links;
        int start = memory.i32(node + Span.start);
        long low = 0;
        long high = links.byteSize() / OxcLink_LAYOUT.byteSize();
        while (low < high) {
            long middle = (low + high) >>> 1;
            long offset = middle * OxcLink_LAYOUT.byteSize();
            int pos = links.get(JAVA_INT, offset + OxcLink_useStart_OFFSET);
            if (pos == start) {
                int binding = script.offsets.index(links.get(JAVA_INT, offset + OxcLink_bindingStart_OFFSET));
                for (var ns = this; ns != null; ns = ns.outer) {
                    if (ns.receiver.getStart() == binding) {
                        return ns.property(use, id);
                    }
                }
                throw OxcMemory.malformed();
            } else if (pos < start) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return OxcScript.reference(use, id);
    }

    void export(long node, int depth, OxcScript.Statements body) {
        long decl = node + ExportDeclaration.declaration;
        int tag = memory.u8(decl);
        long item = memory.i64(decl + Declaration.PAYLOAD);
        if (script.erased(tag, item)) {
            return;
        }
        if (tag == Declaration.TSNamespaceDeclaration) {
            declaration(script, scope, item, depth + 1, body, this);
            return;
        }
        if (tag == Declaration.VariableDeclaration) {
            variables(item, depth + 1, body);
            return;
        }
        script.statement(scope, tag, item, depth + 1, body);
        switch (tag) {
            case Declaration.FunctionDeclaration -> publish(script.identifier(item + Function.id), body);
            case Declaration.ClassDeclaration -> publish(script.identifier(item + OxcLayout.Class.id), body);
            case Declaration.TSEnumDeclaration -> publish(script.identifier(item + TSEnumDeclaration.id), body);
            case Declaration.TSImportEqualsDeclaration -> publish(script.identifier(item + TSImportEqualsDeclaration.id), body);
            default -> throw unsupported();
        }
    }

    private void publish(IdentNode id, OxcScript.Statements body) {
        var token = Token.recast(id.getToken(), TokenType.ASSIGN);
        var value = new BinaryNode(token, property(scope, id), OxcScript.reference(scope, id));
        body.items.add(new ExpressionStatement(script.input.getLineNumber(id.getStart()), token, id.getFinish(), value));
    }
}
