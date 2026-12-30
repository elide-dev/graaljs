package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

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
import com.oracle.truffle.js.typescript.OxcLayout.Function;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionBody;
import com.oracle.truffle.js.typescript.OxcLayout.FunctionType;

/** Function declarations, expressions and arrows share GraalJS's function scope and parameter rules. */
final class OxcFunctions {
    private static final TruffleString ARROW_NAME = Strings.constant(":=>");

    private OxcFunctions() {}

    record BlockFunction(Scope block, IdentNode id) {}

    static void statement(OxcScript script, Scope scope, long node, int depth, OxcScript.Statements body) {
        var declaration = declaration(script, scope, node, depth, false);
        if (scope.isFunctionBodyScope()) {
            body.declare(declaration);
        } else {
            // GraalJS hoists the block binding and transfers it to the outer var
            // only at the declaration's original statement position (Annex B.3.2).
            body.items.add(declaration);
            if (script.options.annexB() && (script.frame.flags & FunctionNode.IS_STRICT) == 0 && declaration.isFunctionDeclaration()) {
                if (script.frame.blockFunctions == null) {
                    script.frame.blockFunctions = new ArrayList<>();
                }
                script.frame.blockFunctions.add(new BlockFunction(scope, declaration.getName()));
            }
        }
    }

    static void hoistBlockFunctions(List<BlockFunction> blockFunctions, Scope body) {
        // Wait for the complete body so that later lexical declarations can veto hoisting.
        next: for (var candidate : blockFunctions) {
            var id = candidate.id();
            String name = id.getName();
            for (var scope = candidate.block().getParent(); scope != body; scope = scope.getParent()) {
                assert scope != null;
                var symbol = scope.getExistingSymbol(name);
                if (symbol != null && symbol.isBlockScoped() && !symbol.isCatchParameter()) {
                    continue next;
                }
            }
            var existing = body.getExistingSymbol(name);
            if ((existing != null && (existing.isBlockScoped() || existing.isParam())) ||
                            (!body.isFunctionTopScope() && Objects.requireNonNull(body.getParent()).hasSymbol(name))) {
                continue;
            }
            if (existing == null) {
                OxcScript.declare(body, id, Symbol.IS_VAR | (body.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
            }
            candidate.block().requireExistingSymbol(name).setHoistedBlockFunctionDeclaration();
        }
    }

    static VarNode declaration(OxcScript script, Scope parent, long node, int depth, boolean defaultFunction) {
        var name = functionName(script, node, FunctionType.FunctionDeclaration);
        if (name == null && !defaultFunction) {
            throw OxcScript.unsupported();
        }
        // A default export can be anonymous. Its synthetic module binding is not a local function name.
        var binding = name != null ? name : new IdentNode(Token.toDesc(TokenType.IDENT, script.start(node), 0),
                        script.end(node), Module.DEFAULT_EXPORT_BINDING_NAME);
        boolean lexical = !parent.isFunctionBodyScope() || (parent.isModuleScope() && !defaultFunction);
        var existing = parent.getExistingSymbol(binding.getName());
        if (!lexical || !script.options.annexB() || (script.frame.flags & FunctionNode.IS_STRICT) != 0 || existing == null || !existing.isBlockFunctionDeclaration()) {
            OxcScript.declare(parent, binding, lexical ? Symbol.IS_LET | Symbol.IS_BLOCK_FUNCTION_DECLARATION
                            : Symbol.IS_VAR | Symbol.IS_HOISTABLE_DECLARATION | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
        }
        int flags = FunctionNode.IS_DECLARED | (defaultFunction ? 0 : FunctionNode.IS_STATEMENT);
        var fn = function(script, parent, node, depth, name, null, flags, script.start(node), null);
        if (name == null) {
            fn = fn.setName(null, Module.DEFAULT_NAME);
        }
        return new VarNode(fn.getLineNumber(), fn.getFirstToken(), fn.getFinish(), binding, fn, lexical ? VarNode.IS_LET : defaultFunction ? VarNode.IS_EXPORT : 0);
    }

    static FunctionNode expression(OxcScript script, Scope parent, long node, int depth, boolean arrow) {
        if (arrow) {
            script.memory.check(node, ArrowFunctionExpression.SIZE, ArrowFunctionExpression.ALIGN);
            return function(script, parent, node, depth, null, null, FunctionNode.IS_ARROW, script.start(node), null);
        }
        return function(script, parent, node, depth, functionName(script, node, FunctionType.FunctionExpression), null, 0, script.start(node), null);
    }

    static FunctionNode method(OxcScript script, Scope parent, long node, int depth, @Nullable TruffleString name, int kind, int methodStart) {
        return method(script, parent, node, depth, name, kind, methodStart, null);
    }

    static FunctionNode method(OxcScript script, Scope parent, long node, int depth, @Nullable TruffleString name, int kind, int methodStart, @Nullable OxcClasses constructorOwner) {
        if (functionName(script, node, FunctionType.FunctionExpression) != null) {
            throw OxcScript.unsupported();
        }
        // Computed names are assigned by GraalJS once the key has been evaluated.
        if (name != null && (kind & (FunctionNode.IS_GETTER | FunctionNode.IS_SETTER)) != 0) {
            name = Strings.concat((kind & FunctionNode.IS_GETTER) != 0 ? Strings.GET_SPC : Strings.SET_SPC, name);
        }
        return function(script, parent, node, depth, null, name, kind | FunctionNode.IS_METHOD, methodStart, constructorOwner);
    }

    private static @Nullable IdentNode functionName(OxcScript script, long node, int type) {
        var memory = script.memory;
        memory.check(node, Function.SIZE, Function.ALIGN);
        if (memory.u8(node + Function.type) != type || memory.u8(node + Function.declare) != 0) {
            throw OxcScript.unsupported();
        }
        // Oxc stores Option<BindingIdentifier> inline. Its Ident pointer is null for None.
        long id = node + Function.id;
        return memory.i64(id + BindingIdentifier.name) == 0 ? null : script.identifier(id);
    }

    private static FunctionNode function(OxcScript script, Scope parent, long node, int depth, @Nullable IdentNode name, @Nullable TruffleString methodName,
                    int kind, int begin, @Nullable OxcClasses constructorOwner) {
        var memory = script.memory;
        boolean arrow = (kind & FunctionNode.IS_ARROW) != 0;
        boolean async = memory.u8(node + (arrow ? ArrowFunctionExpression.async : Function.async)) != 0;
        if (!arrow && memory.u8(node + Function.generator) != 0) {
            kind |= FunctionNode.IS_GENERATOR;
        }
        int finish = script.end(node);
        int line = script.input.getLineNumber(begin);
        int prefix = (kind & FunctionNode.IS_METHOD) != 0 ? Math.max(1, script.start(node) - begin) : async ? TokenType.ASYNC.getLength() : arrow ? 1 : TokenType.FUNCTION.getLength();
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
            if (script.strict(body + FunctionBody.directives)) {
                kind |= FunctionNode.IS_STRICT;
            }
        }
        var outer = script.frame;
        var frame = new OxcScript.Frame(kind | (outer.flags & FunctionNode.IS_STRICT) |
                        (name == null && methodName == null ? FunctionNode.IS_ANONYMOUS : 0) | (async ? FunctionNode.IS_ASYNC : 0));
        if (arrow) {
            frame.nonArrow = outer.nonArrow;
        }
        // Async and generator annotations describe the promise or iterator returned to the caller.
        if (script.options.typeHints() && (frame.flags & (FunctionNode.IS_ASYNC | FunctionNode.IS_GENERATOR | FunctionNode.IS_CLASS_CONSTRUCTOR)) == 0) {
            frame.returnHint = OxcTypes.hint(memory, node + (arrow ? ArrowFunctionExpression.return_type : Function.return_type));
        }
        frame.self = (frame.flags & FunctionNode.NO_FUNCTION_SELF) == 0 ? name : null;
        // Oxc stores TypeScript's erased 'this' receiver separately from the runtime parameters.
        int lower = name == null ? begin : name.getFinish();
        int upper = concise ? finish : script.start(body);
        OxcParameters parameters;
        Block block;
        long last;
        script.frame = frame;
        try {
            // Defaults can themselves contain arrows, calls, and references to this function.
            parameters = OxcParameters.read(script, parent, params, lower, upper, depth + 1);
            var scope = parameters.bodyScope();
            if (constructorOwner != null) {
                constructorOwner.parameterProperties(scope, params);
            }
            if (concise) {
                var value = script.expression(scope, body, depth + 1);
                require(value.getStart() > begin && value.getFinish() == finish);
                scope.close();
                var ret = new ReturnNode(line, value.getToken(), finish, value, frame.returnHint);
                block = new Block(Token.toDesc(TokenType.ARROW, value.getStart(), finish - value.getStart()), finish, Block.IS_BODY, scope, List.of(ret));
                last = Token.toDesc(TokenType.EOF, finish, 0);
            } else {
                int open = upper;
                require(script.end(body) == finish && open + 2 <= finish && script.text.charAt(open) == '{' && script.text.charAt(finish - 1) == '}');
                var inner = script.statements(scope, body + FunctionBody.statements, depth + 1, body + FunctionBody.directives);
                block = new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, Block.IS_BODY | inner.blockFlags, scope, inner.items);
                frame.flags |= inner.functionFlags();
                last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
            }
            block = parameters.wrap(script, first, block);
        } finally {
            script.frame = outer;
        }
        outer.finishChild(frame);
        var functionName = methodName != null ? methodName : name == null ? Strings.EMPTY_STRING : name.getNameTS();
        return new FunctionNode(script.source, line, block.getToken(), finish, first, last, name, functionName,
                        parameters.length(), parameters.count(), parameters.names(), frame.flags, block, null, null, arrow ? ARROW_NAME : null);
    }
}
