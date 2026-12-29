package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.OxcLayout.ArrowFunctionBody;
import com.oracle.truffle.js.typescript.OxcLayout.ArrowFunctionExpression;
import com.oracle.truffle.js.typescript.OxcLayout.BindingIdentifier;
import com.oracle.truffle.js.typescript.OxcLayout.BindingPattern;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameter;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameterKind;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameters;
import com.oracle.truffle.js.typescript.OxcLayout.Function;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionBody;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionType;
import com.oracle.truffle.js.typescript.OxcLayout.TSAccessibility;

/** Function declarations, expressions and arrows share GraalJS's function scope and parameter rules. */
final class OxcFunctions {
    private static final TruffleString ARROW_NAME = Strings.constant(":=>");

    private OxcFunctions() {}

    static VarNode declaration(OxcScript script, Scope parent, long node, int depth, boolean defaultFunction) {
        if (!parent.isFunctionBodyScope()) {
            throw OxcScript.unsupported();
        }
        var name = functionName(script, node, FunctionType.FunctionDeclaration);
        if (name == null && !defaultFunction) {
            throw OxcScript.unsupported();
        }
        // A default export can be anonymous. Its synthetic module binding is not a local function name.
        var binding = name != null ? name : new IdentNode(Token.toDesc(TokenType.IDENT, script.start(node), 0),
                        script.end(node), Module.DEFAULT_EXPORT_BINDING_NAME);
        boolean lexical = parent.isModuleScope() && !defaultFunction;
        OxcScript.declare(parent, binding, lexical ? Symbol.IS_LET | Symbol.IS_BLOCK_FUNCTION_DECLARATION
                        : Symbol.IS_VAR | Symbol.IS_HOISTABLE_DECLARATION | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
        int flags = FunctionNode.IS_DECLARED | (defaultFunction ? 0 : FunctionNode.IS_STATEMENT);
        var fn = function(script, parent, node, depth, name, flags);
        if (name == null) {
            fn = fn.setName(null, Module.DEFAULT_NAME);
        }
        return new VarNode(fn.getLineNumber(), fn.getFirstToken(), fn.getFinish(), binding, fn, lexical ? VarNode.IS_LET : defaultFunction ? VarNode.IS_EXPORT : 0);
    }

    static FunctionNode expression(OxcScript script, Scope parent, long node, int depth, boolean arrow) {
        if (arrow) {
            script.memory.check(node, ArrowFunctionExpression.SIZE, ArrowFunctionExpression.ALIGN);
            return function(script, parent, node, depth, null, FunctionNode.IS_ARROW);
        }
        return function(script, parent, node, depth, functionName(script, node, FunctionType.FunctionExpression), 0);
    }

    private static IdentNode functionName(OxcScript script, long node, int type) {
        var memory = script.memory;
        memory.check(node, Function.SIZE, Function.ALIGN);
        if (memory.u8(node + Function.type) != type || memory.u8(node + Function.generator) != 0 || memory.u8(node + Function.declare) != 0) {
            throw OxcScript.unsupported();
        }
        // Oxc stores Option<BindingIdentifier> inline. Its Ident pointer is null for None.
        long id = node + Function.id;
        return memory.i64(id + BindingIdentifier.name) == 0 ? null : script.identifier(id);
    }

    private static FunctionNode function(OxcScript script, Scope parent, long node, int depth, IdentNode name, int kind) {
        var memory = script.memory;
        boolean arrow = (kind & FunctionNode.IS_ARROW) != 0;
        boolean async = memory.u8(node + (arrow ? ArrowFunctionExpression.async : Function.async)) != 0;
        int begin = script.start(node);
        int finish = script.end(node);
        int line = script.input.getLineNumber(begin);
        int prefix = async ? TokenType.ASYNC.getLength() : arrow ? 1 : TokenType.FUNCTION.getLength();
        long first = Token.toDesc(arrow ? TokenType.ARROW : TokenType.FUNCTION, begin, prefix);
        long params = memory.i64(node + (arrow ? ArrowFunctionExpression.params : Function.params));
        long body = node + (arrow ? ArrowFunctionExpression.body : Function.body);
        // An arrow's body is an inline enum inheriting all Expression variants plus a boxed FunctionBody.
        boolean concise = arrow && memory.u8(body) != ArrowFunctionBody.FunctionBody;
        if (!concise) {
            body = memory.i64(body + (arrow ? ArrowFunctionBody.PAYLOAD : 0));
            if (body == 0) {
                throw OxcScript.unsupported();
            }
            memory.check(body, FunctionBody.SIZE, FunctionBody.ALIGN);
            if (memory.length(body + FunctionBody.directives) != 0) {
                throw OxcScript.unsupported();
            }
        }
        var outer = script.frame;
        var frame = new OxcScript.Frame(kind | (outer.flags & FunctionNode.IS_STRICT) |
                        (name == null ? FunctionNode.IS_ANONYMOUS : 0) | (async ? FunctionNode.IS_ASYNC : 0));
        frame.self = (kind & FunctionNode.IS_DECLARED) == 0 ? name : null;
        var scope = Scope.createFunctionBody(parent, frame.flags, true);
        // Oxc stores TypeScript's erased 'this' receiver separately from the runtime parameters.
        int lower = name == null ? begin : name.getFinish();
        int upper = concise ? finish : script.start(body);
        var parameters = parameters(script, scope, params, arrow, lower, upper);
        Block block;
        long last;
        script.frame = frame;
        try {
            if (concise) {
                var value = script.expression(scope, body, depth + 1);
                require(value.getStart() > begin && value.getFinish() == finish);
                scope.close();
                var ret = new ReturnNode(line, value.getToken(), finish, value);
                block = new Block(Token.toDesc(TokenType.ARROW, value.getStart(), finish - value.getStart()), finish, Block.IS_BODY, scope, List.of(ret));
                last = Token.toDesc(TokenType.EOF, finish, 0);
            } else {
                int open = upper;
                require(script.end(body) == finish && open + 2 <= finish && script.text.charAt(open) == '{' && script.text.charAt(finish - 1) == '}');
                var inner = script.statements(scope, body + FunctionBody.statements, depth + 1);
                block = new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, Block.IS_BODY, scope, inner.items);
                frame.flags |= inner.functionFlags();
                last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
            }
        } finally {
            script.frame = outer;
        }
        outer.flags |= FunctionNode.HAS_CLOSURES;
        if (arrow) {
            outer.flags |= frame.flags & FunctionNode.USES_THIS;
        }
        return new FunctionNode(script.source, line, block.getToken(), finish, first, last, name, name == null ? Strings.EMPTY_STRING : name.getNameTS(),
                        parameters.size(), parameters.size(), parameters, frame.flags, block, null, null, arrow ? ARROW_NAME : null);
    }

    private static List<IdentNode> parameters(OxcScript script, Scope scope, long node, boolean arrow, int lower, int upper) {
        var memory = script.memory;
        memory.check(node, FormalParameters.SIZE, FormalParameters.ALIGN);
        int kind = arrow ? FormalParameterKind.ArrowFormalParameters : FormalParameterKind.FormalParameter;
        if (memory.u8(node + FormalParameters.kind) != kind || memory.i64(node + FormalParameters.rest) != 0) {
            throw OxcScript.unsupported();
        }
        long items = node + FormalParameters.items;
        int count = memory.length(items);
        if (count == 0) {
            return List.of();
        }
        long item = memory.elements(items, count, FormalParameter.SIZE, FormalParameter.ALIGN);
        require(count <= upper - lower);
        var parameters = count == 1 ? null : new ArrayList<IdentNode>(count);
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
            require(lower <= name.getStart() && name.getStart() == script.start(item) && name.getFinish() <= end && end < upper);
            OxcScript.declare(scope, name, Symbol.IS_PARAM | Symbol.IS_VAR);
            if (parameters == null) {
                return List.of(name);
            }
            parameters.add(name);
            lower = end + 1;
        }
        return parameters;
    }
}
