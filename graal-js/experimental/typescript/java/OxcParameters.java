package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IdentNode.ParameterHint;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ParameterNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.js.typescript.OxcLayout.BindingIdentifier;
import com.oracle.truffle.js.typescript.OxcLayout.BindingPattern;
import com.oracle.truffle.js.typescript.OxcLayout.BindingRestElement;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameter;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameterKind;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameterRest;
import com.oracle.truffle.js.typescript.OxcLayout.FormalParameters;
import com.oracle.truffle.js.typescript.OxcLayout.TSAccessibility;
import com.oracle.truffle.js.typescript.OxcLayout.TSType;
import com.oracle.truffle.js.typescript.OxcLayout.TSTypeAnnotation;

/** Use GraalJS's parameter block convention for defaults and binding patterns. */
record OxcParameters(Scope bodyScope, int length, int count, List<IdentNode> names, List<Statement> initializers) {
    static OxcParameters read(OxcScript script, Scope parent, long node, int lower, int upper, int depth) {
        var memory = script.memory;
        memory.check(node, FormalParameters.SIZE, FormalParameters.ALIGN);
        int kind = memory.u8(node + FormalParameters.kind);
        int flags = script.frame.flags;
        if ((flags & FunctionNode.IS_ARROW) != 0 ? kind != FormalParameterKind.ArrowFormalParameters
                        : kind != FormalParameterKind.FormalParameter && kind != FormalParameterKind.UniqueFormalParameters) {
            throw OxcScript.unsupported();
        }

        long items = node + FormalParameters.items;
        int ordinary = memory.length(items);
        require(ordinary <= upper - lower);
        long first = memory.elements(items, ordinary, FormalParameter.SIZE, FormalParameter.ALIGN);
        long rest = memory.i64(node + FormalParameters.rest);
        int count = ordinary + (rest == 0 ? 0 : 1);
        int length = ordinary;
        int firstExpression = count;
        if (rest != 0) {
            memory.check(rest, FormalParameterRest.SIZE, FormalParameterRest.ALIGN);
            if (memory.length(rest + FormalParameterRest.decorators) != 0) {
                throw OxcScript.unsupported();
            }
            if (memory.u8(rest + FormalParameterRest.rest + BindingRestElement.argument) != BindingPattern.BindingIdentifier) {
                firstExpression = ordinary;
            }
        }
        // The first initializer ends Function.length. Destructuring alone still counts.
        // Every parameter shares one outer scope if any of them contain expressions.
        long item = first;
        for (int i = 0; i < ordinary; i++, item += FormalParameter.SIZE) {
            if (memory.length(item + FormalParameter.decorators) != 0 ||
                            ((flags & FunctionNode.IS_CLASS_CONSTRUCTOR) == 0 && (memory.u8(item + FormalParameter.accessibility) != TSAccessibility.NONE ||
                                            memory.u8(item + FormalParameter.readonly) != 0 || memory.u8(item + FormalParameter.override) != 0))) {
                throw OxcScript.unsupported();
            }
            if (memory.i64(item + FormalParameter.initializer) != 0) {
                firstExpression = Math.min(firstExpression, i);
                length = Math.min(length, i);
            } else if (memory.u8(item + FormalParameter.pattern) != BindingPattern.BindingIdentifier) {
                firstExpression = Math.min(firstExpression, i);
            }
        }
        boolean hasExpressions = firstExpression < count;
        if (hasExpressions || rest != 0) {
            script.frame.flags |= FunctionNode.HAS_NON_SIMPLE_PARAMETER_LIST;
        }
        var scope = hasExpressions ? Scope.createFunctionParameter(parent, flags) : Scope.createFunctionBody(parent, flags, true);
        List<IdentNode> names = hasExpressions || count == 0 ? List.of() : new ArrayList<>(count);
        List<Statement> initializers = hasExpressions ? new ArrayList<>(count + 1) : null;
        item = first;
        for (int i = 0; i < count; i++, item += FormalParameter.SIZE) {
            boolean isRest = i == ordinary;
            long pattern = isRest ? rest + FormalParameterRest.rest + BindingRestElement.argument : item + FormalParameter.pattern;
            long initializer = isRest ? 0 : memory.i64(item + FormalParameter.initializer);
            int start = script.start(isRest ? rest : item);
            int end = script.end(isRest ? rest : item);
            require(lower <= start && start < end && end < upper);
            lower = end + 1;
            if (memory.u8(pattern) == BindingPattern.BindingIdentifier) {
                var id = script.identifier(memory.check(memory.i64(pattern + BindingPattern.PAYLOAD), BindingIdentifier.SIZE, BindingIdentifier.ALIGN));
                require(start <= id.getStart() && id.getFinish() <= end);
                if (isRest) {
                    id = id.setIsRestParameter();
                } else if (!hasExpressions && script.options.typeHints() && memory.u8(item + FormalParameter.optional) == 0) {
                    id = hint(memory, item, id);
                }
                if (hasExpressions) {
                    OxcScript.declare(scope, id, Symbol.IS_PARAM | Symbol.IS_LET | (i < firstExpression ? Symbol.HAS_BEEN_DECLARED : 0));
                    long token = id.getToken();
                    int finish = initializer == 0 ? id.getFinish() : end;
                    var value = value(script, scope, token, finish, i, isRest, initializer, id, depth);
                    initializers.add(new VarNode(script.input.getLineNumber(start), Token.recast(token, TokenType.LET), finish, id, value, VarNode.IS_LET));
                } else {
                    OxcScript.declare(scope, id, Symbol.IS_PARAM | Symbol.IS_VAR);
                    names.add(id);
                }
            } else {
                int line = script.input.getLineNumber(start);
                var target = OxcPatterns.read(script, scope, pattern, depth, id -> {
                    OxcScript.declare(scope, id, Symbol.IS_PARAM | Symbol.IS_LET);
                    initializers.add(new VarNode(line, Token.recast(id.getToken(), TokenType.LET), id.getFinish(), id, null, VarNode.IS_LET | VarNode.IS_DESTRUCTURING));
                });
                require(start <= target.getStart() && target.getFinish() <= end);
                long token = target.getToken();
                var value = value(script, scope, token, end, i, isRest, initializer, null, depth);
                var assignment = new BinaryNode(Token.recast(token, TokenType.ASSIGN_INIT), target, value);
                initializers.add(new ExpressionStatement(line, assignment.getToken(), end, assignment));
            }
        }
        var body = hasExpressions ? Scope.createFunctionBody(scope, script.frame.flags, false) : scope;
        return new OxcParameters(body, length, count, names, initializers);
    }

    // Only literal primitive keywords on required parameters predict an argument's representation.
    // Use Oxc's checked discriminant directly while its arena is live. No type tree or strings escape.
    private static IdentNode hint(OxcMemory memory, long item, IdentNode id) {
        long annotation = memory.i64(item + FormalParameter.type_annotation);
        if (annotation == 0) {
            return id;
        }
        memory.check(annotation, TSTypeAnnotation.SIZE, TSTypeAnnotation.ALIGN);
        return switch (memory.u8(annotation + TSTypeAnnotation.type_annotation)) {
            case TSType.TSNumberKeyword -> id.withParameterHint(ParameterHint.NUMBER);
            case TSType.TSStringKeyword -> id.withParameterHint(ParameterHint.STRING);
            case TSType.TSBooleanKeyword -> id.withParameterHint(ParameterHint.BOOLEAN);
            case TSType.TSBigIntKeyword -> id.withParameterHint(ParameterHint.BIGINT);
            default -> id;
        };
    }

    private static Expression value(OxcScript script, Scope scope, long token, int end, int index, boolean rest, long initializer, IdentNode id, int depth) {
        var argument = new ParameterNode(token, end, index, rest);
        if (initializer == 0) {
            return argument;
        }
        var fallback = script.expression(scope, initializer, depth);
        var undefined = new UnaryNode(Token.recast(token, TokenType.VOID), LiteralNode.newInstance(token, end, 0));
        var missing = new BinaryNode(Token.recast(token, TokenType.EQ_STRICT), argument, undefined);
        return OxcExpressions.conditional(argument.getStart(), missing, id == null ? fallback : OxcExpressions.inferName(id, fallback), argument);
    }

    Block wrap(OxcScript script, long token, Block body) {
        if (initializers == null) {
            return body;
        }
        // Defaults see the parameter scope, including later bindings in their TDZ,
        // while the inner body is free to introduce its own local variables.
        var scope = bodyScope.getParent();
        script.finishFunctionScope(scope);
        scope.close();
        initializers.add(new BlockStatement(body.getFirstStatementLineNumber(), body));
        return new Block(token, body.getFinish(), Block.IS_PARAMETER_BLOCK | Block.IS_SYNTHETIC, scope, initializers);
    }
}
