package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.truffle.js.runtime.JSRuntime;

/**
 * Translate Oxc's binding and assignment patterns into the same destructuring nodes used by
 * the JS parser. GraalJS handles iteration, iterator close, property order and rest exclusion.
 */
final class OxcPatterns {
    private final OxcScript script;
    private final OxcMemory memory;
    private final Scope scope;
    private final @Nullable Function<IdentNode, Expression> declare;

    private OxcPatterns(OxcScript script, Scope scope, @Nullable Function<IdentNode, Expression> declare) {
        this.script = script;
        this.memory = script.memory;
        this.scope = scope;
        this.declare = declare;
    }

    static Expression read(OxcScript script, Scope scope, long pattern, int depth, Consumer<IdentNode> declare) {
        return new OxcPatterns(script, scope, id -> {
            declare.accept(id);
            return id;
        }).binding(pattern, depth);
    }

    static Expression exported(OxcScript script, Scope scope, long pattern, int depth, Function<IdentNode, Expression> property) {
        return new OxcPatterns(script, scope, property).binding(pattern, depth);
    }

    /** Module headers only need bound names. Do not translate computed keys or defaults twice. */
    static void names(OxcScript script, long pattern, int depth, Consumer<IdentNode> consume) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw OxcScript.unsupported();
        }
        var memory = script.memory;
        long node = memory.i64(pattern + BindingPattern.PAYLOAD);
        int tag = memory.u8(pattern);
        switch (tag) {
            case BindingPattern.BindingIdentifier -> consume.accept(script.identifier(node));
            case BindingPattern.AssignmentPattern -> names(script, node + AssignmentPattern.left, depth + 1, consume);
            case BindingPattern.ArrayPattern, BindingPattern.ObjectPattern -> {
                boolean array = tag == BindingPattern.ArrayPattern;
                long elements = node + (array ? ArrayPattern.elements : ObjectPattern.properties);
                int size = array ? ArrayPatternElement.SIZE : BindingProperty.SIZE;
                int count = memory.length(elements);
                long entry = memory.elements(elements, count, size, array ? ArrayPatternElement.ALIGN : BindingProperty.ALIGN);
                for (int i = 0; i < count; i++, entry += size) {
                    if (!array || memory.u8(entry) != ArrayPatternElement.Elision) {
                        names(script, array ? entry : entry + BindingProperty.value, depth + 1, consume);
                    }
                }
                long rest = memory.i64(node + (array ? ArrayPattern.rest : ObjectPattern.rest));
                if (rest != 0) {
                    names(script, rest + BindingRestElement.argument, depth + 1, consume);
                }
            }
            default -> throw OxcScript.unsupported();
        }
    }

    static Expression assignment(OxcScript script, Scope scope, long target, int depth) {
        return new OxcPatterns(script, scope, null).target(target, depth);
    }

    private Expression binding(long pattern, int depth) {
        if (declare == null || depth > OxcScript.MAX_DEPTH) {
            throw OxcScript.unsupported();
        }
        long node = memory.i64(pattern + BindingPattern.PAYLOAD);
        return switch (memory.u8(pattern)) {
            case BindingPattern.BindingIdentifier -> declare.apply(script.identifier(node));
            case BindingPattern.ArrayPattern -> array(node, node + ArrayPattern.elements, memory.i64(node + ArrayPattern.rest), depth);
            case BindingPattern.ObjectPattern -> object(node, node + ObjectPattern.properties, memory.i64(node + ObjectPattern.rest), depth);
            case BindingPattern.AssignmentPattern -> initializer(binding(node + AssignmentPattern.left, depth + 1), node + AssignmentPattern.right, depth);
            default -> throw OxcScript.unsupported();
        };
    }

    private Expression target(long target, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw OxcScript.unsupported();
        }
        int tag = memory.u8(target);
        long node = memory.i64(target + AssignmentTarget.PAYLOAD);
        return switch (tag) {
            case AssignmentTarget.AssignmentTargetIdentifier -> script.use(scope, node, script.identifier(node));
            case AssignmentTarget.ArrayAssignmentTarget -> array(node, node + ArrayAssignmentTarget.elements, memory.i64(node + ArrayAssignmentTarget.rest), depth);
            case AssignmentTarget.ObjectAssignmentTarget -> object(node, node + ObjectAssignmentTarget.properties, memory.i64(node + ObjectAssignmentTarget.rest), depth);
            case AssignmentTargetMaybeDefault.AssignmentTargetWithDefault ->
                initializer(target(node + AssignmentTargetWithDefault.binding, depth + 1), node + AssignmentTargetWithDefault.init, depth);
            // Member tags are inherited from Expression. The TypeScript wrapper tags differ.
            case AssignmentTarget.StaticMemberExpression, AssignmentTarget.ComputedMemberExpression, AssignmentTarget.PrivateFieldExpression -> script.expression(scope, target, depth);
            case AssignmentTarget.TSAsExpression, AssignmentTarget.TSSatisfiesExpression, AssignmentTarget.TSNonNullExpression, AssignmentTarget.TSTypeAssertion -> {
                int inner = switch (tag) {
                    case AssignmentTarget.TSAsExpression -> TSAsExpression.expression;
                    case AssignmentTarget.TSSatisfiesExpression -> TSSatisfiesExpression.expression;
                    case AssignmentTarget.TSNonNullExpression -> TSNonNullExpression.expression;
                    default -> TSTypeAssertion.expression;
                };
                var value = script.expression(scope, node + inner, depth + 1);
                if (!(value instanceof IdentNode || value instanceof AccessNode || value instanceof IndexNode)) {
                    throw OxcScript.unsupported();
                }
                value.makeParenthesized(script.start(node), script.end(node));
                yield value;
            }
            default -> throw OxcScript.unsupported();
        };
    }

    private Expression initializer(Expression left, long init, int depth) {
        var right = script.expression(scope, init, depth + 1);
        int pos = script.operatorPosition(TokenType.ASSIGN, left, right);
        return new BinaryNode(Token.toDesc(TokenType.ASSIGN, pos, 1), left, left instanceof IdentNode id ? OxcExpressions.inferName(id, right) : right);
    }

    private UnaryNode rest(long node, int depth, TokenType op) {
        var value = declare == null ? target(node + AssignmentTargetRest.target, depth + 1) : binding(node + BindingRestElement.argument, depth + 1);
        int start = script.start(node);
        require(script.text.startsWith("...", start));
        return new UnaryNode(Token.toDesc(op, start, 3), value);
    }

    private Expression array(long node, long elements, long rest, int depth) {
        int size = declare == null ? ArrayAssignmentTargetElement.SIZE : ArrayPatternElement.SIZE;
        int align = declare == null ? ArrayAssignmentTargetElement.ALIGN : ArrayPatternElement.ALIGN;
        int hole = declare == null ? ArrayAssignmentTargetElement.Elision : ArrayPatternElement.Elision;
        int count = memory.length(elements);
        long entry = memory.elements(elements, count, size, align);
        var items = new ArrayList<@Nullable Expression>(count + (rest == 0 ? 0 : 1));
        for (int i = 0; i < count; i++, entry += size) {
            Expression value = null;
            if (memory.u8(entry) != hole) {
                value = declare == null ? target(entry, depth + 1) : binding(entry, depth + 1);
            }
            items.add(value);
        }
        if (rest != 0) {
            items.add(rest(rest, depth, TokenType.SPREAD_ARRAY));
        }
        return LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, script.start(node), 1), script.end(node), items, rest != 0, false);
    }

    private Expression object(long node, long properties, long rest, int depth) {
        int size = declare == null ? AssignmentTargetProperty.SIZE : BindingProperty.SIZE;
        int align = declare == null ? AssignmentTargetProperty.ALIGN : BindingProperty.ALIGN;
        int count = memory.length(properties);
        long entry = memory.elements(properties, count, size, align);
        var items = new ArrayList<PropertyNode>(count + (rest == 0 ? 0 : 1));
        for (int i = 0; i < count; i++, entry += size) {
            if (declare == null) {
                items.add(assignmentProperty(entry, depth));
            } else {
                items.add(property(entry + BindingProperty.key, entry + BindingProperty.value, depth));
            }
        }
        if (rest != 0) {
            var tail = rest(rest, depth, TokenType.SPREAD_OBJECT);
            items.add(new PropertyNode(Token.recast(tail.getToken(), TokenType.ELLIPSIS), tail.getFinish(), tail, null, null, null, false, false, false, false));
        }
        return new ObjectNode(Token.toDesc(TokenType.LBRACE, script.start(node), 1), script.end(node), items, false);
    }

    private PropertyNode assignmentProperty(long entry, int depth) {
        long node = memory.i64(entry + AssignmentTargetProperty.PAYLOAD);
        return switch (memory.u8(entry)) {
            case AssignmentTargetProperty.AssignmentTargetPropertyIdentifier -> {
                long binding = node + AssignmentTargetPropertyIdentifier.binding;
                var id = script.identifier(binding);
                var target = script.use(scope, binding, id);
                long init = node + AssignmentTargetPropertyIdentifier.init;
                var value = memory.u8(init) == OxcLayout.Expression.NONE ? target : initializer(target, init, depth);
                yield new PropertyNode(id.getToken(), value.getFinish(), id.setIsPropertyName(), value, null, null, false, false, false, false);
            }
            case AssignmentTargetProperty.AssignmentTargetPropertyProperty ->
                property(node + AssignmentTargetPropertyProperty.name, node + AssignmentTargetPropertyProperty.binding, depth);
            default -> throw OxcScript.unsupported();
        };
    }

    private PropertyNode property(long entry, long pattern, int depth) {
        var key = key(script, scope, entry, depth);
        var value = declare == null ? target(pattern, depth + 1) : binding(pattern, depth + 1);
        return new PropertyNode(key.getToken(), value.getFinish(), key, value, null, null, false, computed(memory.u8(entry)), false, false);
    }

    static boolean computed(int tag) {
        return switch (tag) {
            case PropertyKey.StaticIdentifier, PropertyKey.StaticStringLiteral, PropertyKey.StaticNumericLiteral, PropertyKey.StaticBigIntLiteral -> false;
            default -> true;
        };
    }

    static Expression key(OxcScript script, Scope scope, long key, int depth) {
        long node = script.memory.i64(key + PropertyKey.PAYLOAD);
        return switch (script.memory.u8(key)) {
            case PropertyKey.StaticIdentifier -> script.propertyIdentifier(node);
            case PropertyKey.StaticStringLiteral -> OxcLiterals.string(script, node, script.start(node), script.end(node));
            case PropertyKey.StaticNumericLiteral -> {
                int start = script.start(node);
                int end = script.end(node);
                // Property names use ECMAScript numeric spelling even for large exponents.
                yield LiteralNode.newInstance(Token.toDesc(TokenType.DECIMAL, start, end - start), end,
                                script.memory.f64(node + NumericLiteral.value), JSRuntime::numberToString);
            }
            case PropertyKey.StaticBigIntLiteral -> OxcLiterals.bigint(script, node);
            case PropertyKey.PrivateIdentifier -> throw OxcScript.unsupported();
            default -> script.expression(scope, key, depth + 1);
        };
    }
}
