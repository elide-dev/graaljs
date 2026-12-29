package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.js.typescript.OxcLayout.BindingIdentifier;
import com.oracle.truffle.js.typescript.OxcLayout.BindingPattern;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameter;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameterKind;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameters;
import com.oracle.truffle.js.typescript.OxcLayout.Function;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionBody;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionType;
import com.oracle.truffle.js.typescript.OxcLayout.TSAccessibility;

/** Ordinary declarations in scripts and function bodies. Oxc's type facts are detached separately. */
final class OxcFunctions {
    private OxcFunctions() {}

    static VarNode declaration(OxcScript script, Scope parent, long node, int depth) {
        var memory = script.memory;
        memory.check(node, Function.SIZE, Function.ALIGN);
        if (!parent.isFunctionBodyScope() || parent.isModuleScope() || memory.u8(node + Function.type) != FunctionType.FunctionDeclaration ||
                        memory.u8(node + Function.generator) != 0 || memory.u8(node + Function.async) != 0 || memory.u8(node + Function.declare) != 0 ||
                        memory.i64(node + Function.this_param) != 0) {
            throw OxcScript.unsupported();
        }

        // Oxc stores Option<BindingIdentifier> inline. Its Ident pointer is null for None.
        long id = node + Function.id;
        long body = memory.i64(node + Function.body);
        if (memory.i64(id + BindingIdentifier.name) == 0 || body == 0) {
            throw OxcScript.unsupported();
        }
        memory.check(body, FunctionBody.SIZE, FunctionBody.ALIGN);
        if (memory.length(body + FunctionBody.directives) != 0) {
            throw OxcScript.unsupported();
        }

        int begin = script.start(node);
        int finish = script.end(node);
        int open = script.start(body);
        var name = script.identifier(id);
        require(begin + TokenType.FUNCTION.getLength() < name.getStart() && name.getFinish() < open);
        require(script.end(body) == finish && open + 2 <= finish && script.text.charAt(open) == '{' && script.text.charAt(finish - 1) == '}');
        // Declare before walking the child scope so recursive references resolve in the enclosing scope.
        IRDecoder.declare(parent, name, Symbol.IS_VAR | Symbol.IS_HOISTABLE_DECLARATION | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
        int flags = FunctionNode.IS_DECLARED | FunctionNode.IS_STATEMENT;
        var scope = Scope.createFunctionBody(parent, flags, true);
        var parameters = parameters(script, scope, memory.i64(node + Function.params), name.getFinish(), open);
        var inner = script.statements(scope, body + FunctionBody.statements, depth + 1);
        var block = new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, Block.IS_BODY, scope, inner.items);
        int line = script.input.getLineNumber(begin);
        long first = Token.toDesc(TokenType.FUNCTION, begin, TokenType.FUNCTION.getLength());
        long last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
        var function = new FunctionNode(script.source, line, block.getToken(), finish, first, last, name, name.getNameTS(),
                        parameters.size(), parameters.size(), parameters, flags | inner.functionFlags(), block, null, null, null);
        return new VarNode(line, first, finish, name, function, 0);
    }

    private static List<IdentNode> parameters(OxcScript script, Scope scope, long node, int previous, int open) {
        var memory = script.memory;
        memory.check(node, FormalParameters.SIZE, FormalParameters.ALIGN);
        if (memory.u8(node + FormalParameters.kind) != FormalParameterKind.FormalParameter || memory.i64(node + FormalParameters.rest) != 0) {
            throw OxcScript.unsupported();
        }
        long items = node + FormalParameters.items;
        int count = memory.length(items);
        if (count == 0) {
            return List.of();
        }
        long item = memory.elements(items, FormalParameter.SIZE, FormalParameter.ALIGN);
        require(count <= open - previous);
        var parameters = new ArrayList<IdentNode>(count);
        for (int i = 0; i < count; i++, item += FormalParameter.SIZE) {
            long pattern = item + FormalParameter.pattern;
            if (memory.u8(pattern) != BindingPattern.BindingIdentifier || memory.i64(item + FormalParameter.initializer) != 0 ||
                            memory.length(item + FormalParameter.decorators) != 0 || memory.u8(item + FormalParameter.accessibility) != TSAccessibility.NONE ||
                            memory.u8(item + FormalParameter.readonly) != 0 || memory.u8(item + FormalParameter.override) != 0) {
                throw OxcScript.unsupported();
            }
            // Optional markers and type annotations never change the name's span or runtime arity.
            var name = script.identifier(memory.check(memory.i64(pattern + BindingPattern.PAYLOAD), BindingIdentifier.SIZE, BindingIdentifier.ALIGN));
            int end = script.end(item);
            require(previous < name.getStart() && name.getStart() == script.start(item) && name.getFinish() <= end && end < open);
            IRDecoder.declare(scope, name, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(name);
            previous = end;
        }
        return parameters;
    }
}
