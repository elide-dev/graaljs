package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

/** Translate a checked, borrowed Oxc script straight into the existing GraalJS parser IR. */
final class OxcScript {
    private static final int MAX_DEPTH = 128;
    private static final class Unsupported extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unsupported() {
            super(null, null, false, false);
        }
    }

    private static final Unsupported UNSUPPORTED = new Unsupported();

    static RuntimeException unsupported() {
        return UNSUPPORTED;
    }

    final Source input;
    final String text;
    final com.oracle.js.parser.Source source;
    final OxcMemory memory;
    private final TypeScript.Offsets offsets;
    private final HashMap<String, TruffleString> names = new HashMap<>();

    private OxcScript(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory) {
        this.input = input;
        this.text = text;
        this.offsets = offsets;
        this.memory = memory;
        this.source = com.oracle.js.parser.Source.sourceFor(input.getName(), text);
    }

    static DirectIR translate(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory, long root, MemorySegment facts, boolean verbatim) {
        memory.check(root, Program.SIZE, Program.ALIGN);
        var script = new OxcScript(input, text, offsets, memory);
        try {
            var scope = Scope.createGlobal();
            var body = script.statements(scope, root + Program.body, 0);
            long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
            var block = new Block(token, text.length(), Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY, scope, body.items);
            int flags = FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS | body.functionFlags();
            var fn = new FunctionNode(script.source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                            null, Strings.EMPTY_STRING, 0, 0, List.of(), flags, block, null, null, Strings.fromJavaString(input.getName()));
            return new DirectIR(fn, OxcStrip.types(offsets, facts), false, false, verbatim);
        } catch (Unsupported missing) {
            return null;
        }
    }

    int start(long span) {
        return offsets.index(memory.i32(span + Span.start));
    }

    int end(long span) {
        return offsets.index(memory.i32(span + Span.end));
    }

    private TruffleString name(int start, int end) {
        require(start < end);
        if (text.indexOf('\\', start, end) >= 0) {
            throw unsupported();
        }
        return names.computeIfAbsent(text.substring(start, end), Strings::fromJavaString);
    }

    IdentNode identifier(long node) {
        return identifier(start(node), end(node));
    }

    private IdentNode identifier(int start, int end) {
        var name = name(start, end);
        if (text.startsWith("arguments", start) && end - start == 9 || text.startsWith("eval", start) && end - start == 4) {
            throw unsupported();
        }
        return new IdentNode(Token.toDesc(TokenType.IDENT, start, end - start), end, name);
    }

    IRDecoder.Statements statements(Scope scope, long vec, int depth) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        var body = new IRDecoder.Statements();
        int length = memory.length(vec);
        long entry = memory.elements(vec, Statement.SIZE, Statement.ALIGN);
        for (int i = 0; i < length; i++, entry += Statement.SIZE) {
            long node = memory.i64(entry + Statement.PAYLOAD);
            int tag = memory.u8(entry);
            switch (tag) {
                case Statement.TSTypeAliasDeclaration, Statement.TSInterfaceDeclaration -> {
                    // Already retained by the same Oxc visitor as typed stripping.
                }
                case Statement.VariableDeclaration -> body.items.add(binding(scope, node, depth));
                case Statement.FunctionDeclaration -> body.declare(OxcFunctions.declaration(this, scope, node, depth));
                case Statement.ExpressionStatement -> {
                    var expr = expression(scope, node + ExpressionStatement.expression, depth);
                    int start = start(node);
                    int end = end(node);
                    require(expr.getStart() == start && expr.getFinish() <= end);
                    long token = Token.toDesc(Token.descType(expr.getToken()), start, end - start);
                    body.items.add(new com.oracle.js.parser.ir.ExpressionStatement(input.getLineNumber(start), token, end, expr));
                }
                case Statement.ReturnStatement -> {
                    if (depth == 0) {
                        throw unsupported();
                    }
                    long argument = node + ReturnStatement.argument;
                    int start = start(node);
                    var value = memory.u8(argument) == OxcLayout.Expression.NONE ? null : expression(scope, argument, depth);
                    body.items.add(new ReturnNode(input.getLineNumber(start), Token.toDesc(TokenType.RETURN, start, 6), end(node), value));
                }
                default -> throw unsupported();
            }
        }
        scope.close();
        body.finish();
        return body;
    }

    private VarNode binding(Scope scope, long node, int depth) {
        int kind = memory.u8(node + VariableDeclaration.kind);
        boolean constant = kind == VariableDeclarationKind.Const;
        long declarations = node + VariableDeclaration.declarations;
        if ((!constant && kind != VariableDeclarationKind.Let) || memory.u8(node + VariableDeclaration.declare) != 0 || memory.length(declarations) != 1) {
            throw unsupported();
        }
        long declaration = memory.elements(declarations, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
        long pattern = declaration + VariableDeclarator.id;
        if (memory.u8(declaration + VariableDeclarator.definite) != 0 || memory.u8(pattern) != BindingPattern.BindingIdentifier) {
            throw unsupported();
        }
        var name = identifier(memory.i64(pattern + BindingPattern.PAYLOAD));
        long init = declaration + VariableDeclarator.init;
        var value = memory.u8(init) == OxcLayout.Expression.NONE ? null : expression(scope, init, depth);
        require(!constant || value != null);
        IRDecoder.declare(scope, name, constant ? Symbol.IS_CONST : Symbol.IS_LET);
        int start = start(node);
        long token = Token.toDesc(constant ? TokenType.CONST : TokenType.LET, start, constant ? 5 : 3);
        return new VarNode(input.getLineNumber(start), token, end(node), name.setIsDeclaredHere(), IRExpressions.inferName(name, value), constant ? VarNode.IS_CONST : VarNode.IS_LET);
    }

    Expression expression(Scope scope, long expr, int depth) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        int tag = memory.u8(expr);
        if (tag == OxcLayout.Expression.NONE || tag >= Argument.SpreadElement) {
            throw unsupported();
        }
        long node = memory.i64(expr + OxcLayout.Expression.PAYLOAD);
        // Every boxed Expression starts with an aligned little-endian Span.
        long span = memory.i64(node);
        int start = offsets.index((int) span);
        int end = offsets.index((int) (span >>> 32));
        require(start < end);
        return switch (tag) {
            case OxcLayout.Expression.NumericLiteral -> IRExpressions.number(start, end, memory.f64(node + NumericLiteral.value));
            case OxcLayout.Expression.Identifier -> reference(scope, identifier(start, end));
            case OxcLayout.Expression.BooleanLiteral -> IRExpressions.literal(text, start, end, 1 + memory.u8(node + BooleanLiteral.value));
            case OxcLayout.Expression.NullLiteral -> IRExpressions.literal(text, start, end, 0);
            case OxcLayout.Expression.StringLiteral -> {
                if (text.indexOf('\\', start, end) >= 0) {
                    throw unsupported();
                }
                yield IRExpressions.literal(text, start, end, 3);
            }
            case OxcLayout.Expression.ParenthesizedExpression, OxcLayout.Expression.TSAsExpression, OxcLayout.Expression.TSSatisfiesExpression,
                            OxcLayout.Expression.TSNonNullExpression, OxcLayout.Expression.TSTypeAssertion -> {
                int inner = switch (tag) {
                    case OxcLayout.Expression.ParenthesizedExpression -> ParenthesizedExpression.expression;
                    case OxcLayout.Expression.TSAsExpression -> TSAsExpression.expression;
                    case OxcLayout.Expression.TSSatisfiesExpression -> TSSatisfiesExpression.expression;
                    case OxcLayout.Expression.TSNonNullExpression -> TSNonNullExpression.expression;
                    default -> TSTypeAssertion.expression;
                };
                var value = expression(scope, node + inner, depth + 1);
                require(start <= value.getStart() && value.getFinish() <= end);
                value.makeParenthesized(start, end);
                yield value;
            }
            case OxcLayout.Expression.BinaryExpression -> binary(binaryOperator(memory.u8(node + BinaryExpression.operator)), expression(scope, node + BinaryExpression.left, depth + 1),
                            expression(scope, node + BinaryExpression.right, depth + 1));
            case OxcLayout.Expression.LogicalExpression -> binary(switch (memory.u8(node + LogicalExpression.operator)) {
                case LogicalOperator.Or -> TokenType.OR;
                case LogicalOperator.And -> TokenType.AND;
                case LogicalOperator.Coalesce -> TokenType.NULLISHCOALESC;
                default -> throw OxcMemory.malformed();
            }, expression(scope, node + LogicalExpression.left, depth + 1),
                            expression(scope, node + LogicalExpression.right, depth + 1));
            case OxcLayout.Expression.AssignmentExpression -> {
                long left = node + AssignmentExpression.left;
                if (memory.u8(node + AssignmentExpression.operator) != AssignmentOperator.Assign || memory.u8(left) != AssignmentTarget.AssignmentTargetIdentifier) {
                    throw unsupported();
                }
                yield binary(TokenType.ASSIGN, reference(scope, identifier(memory.i64(left + AssignmentTarget.PAYLOAD))), expression(scope, node + AssignmentExpression.right, depth + 1));
            }
            case OxcLayout.Expression.UnaryExpression -> {
                var value = expression(scope, node + UnaryExpression.argument, depth + 1);
                TokenType type = switch (memory.u8(node + UnaryExpression.operator)) {
                    case UnaryOperator.UnaryPlus -> TokenType.ADD;
                    case UnaryOperator.UnaryNegation -> TokenType.SUB;
                    case UnaryOperator.LogicalNot -> TokenType.NOT;
                    case UnaryOperator.BitwiseNot -> TokenType.BIT_NOT;
                    case UnaryOperator.Typeof -> TokenType.TYPEOF;
                    case UnaryOperator.Void -> TokenType.VOID;
                    default -> throw unsupported();
                };
                require(text.startsWith(type.getName(), start));
                yield new UnaryNode(Token.toDesc(type, start, type.getLength()), value);
            }
            case OxcLayout.Expression.StaticMemberExpression -> {
                if (memory.u8(node + StaticMemberExpression.optional) != 0) {
                    throw unsupported();
                }
                var base = expression(scope, node + StaticMemberExpression.object, depth + 1);
                yield new AccessNode(base.getToken(), end, base, name(start(node + StaticMemberExpression.property), end));
            }
            case OxcLayout.Expression.ComputedMemberExpression -> {
                if (memory.u8(node + ComputedMemberExpression.optional) != 0) {
                    throw unsupported();
                }
                var base = expression(scope, node + ComputedMemberExpression.object, depth + 1);
                yield new IndexNode(base.getToken(), end, base, expression(scope, node + ComputedMemberExpression.expression, depth + 1));
            }
            case OxcLayout.Expression.CallExpression -> {
                if (memory.u8(node + CallExpression.optional) != 0) {
                    throw unsupported();
                }
                var callee = expression(scope, node + CallExpression.callee, depth + 1);
                var args = expressions(scope, node + CallExpression.arguments, Argument.SIZE, Argument.ALIGN, depth);
                yield CallNode.forCall(input.getLineNumber(start), callee.getToken(), start, end, callee, args);
            }
            case OxcLayout.Expression.ArrayExpression -> {
                var values = expressions(scope, node + ArrayExpression.elements, ArrayExpressionElement.SIZE, ArrayExpressionElement.ALIGN, depth);
                yield LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, start, 1), end, values);
            }
            case OxcLayout.Expression.ObjectExpression -> object(scope, node, depth);
            default -> throw unsupported();
        };
    }

    private static IdentNode reference(Scope scope, IdentNode name) {
        scope.addIdentifierReference(name.getName());
        return name;
    }

    private static TokenType binaryOperator(int op) {
        return switch (op) {
            case BinaryOperator.Addition -> TokenType.ADD;
            case BinaryOperator.Subtraction -> TokenType.SUB;
            case BinaryOperator.Multiplication -> TokenType.MUL;
            case BinaryOperator.Division -> TokenType.DIV;
            case BinaryOperator.Remainder -> TokenType.MOD;
            case BinaryOperator.Exponential -> TokenType.EXP;
            case BinaryOperator.Equality -> TokenType.EQ;
            case BinaryOperator.Inequality -> TokenType.NE;
            case BinaryOperator.StrictEquality -> TokenType.EQ_STRICT;
            case BinaryOperator.StrictInequality -> TokenType.NE_STRICT;
            case BinaryOperator.LessThan -> TokenType.LT;
            case BinaryOperator.LessEqualThan -> TokenType.LE;
            case BinaryOperator.GreaterThan -> TokenType.GT;
            case BinaryOperator.GreaterEqualThan -> TokenType.GE;
            case BinaryOperator.ShiftLeft -> TokenType.SHL;
            case BinaryOperator.ShiftRight -> TokenType.SAR;
            case BinaryOperator.ShiftRightZeroFill -> TokenType.SHR;
            case BinaryOperator.BitwiseOR -> TokenType.BIT_OR;
            case BinaryOperator.BitwiseXOR -> TokenType.BIT_XOR;
            case BinaryOperator.BitwiseAnd -> TokenType.BIT_AND;
            case BinaryOperator.In -> TokenType.IN;
            case BinaryOperator.Instanceof -> TokenType.INSTANCEOF;
            default -> throw OxcMemory.malformed();
        };
    }

    private Expression binary(TokenType op, Expression left, Expression right) {
        int pos = left.getFinish();
        int limit = right.getStart();
        while (pos < limit) {
            char c = text.charAt(pos);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff) {
                pos++;
            } else if (text.startsWith("/*", pos)) {
                int close = text.indexOf("*/", pos + 2, limit);
                require(close >= 0);
                pos = close + 2;
            } else if (text.startsWith("//", pos)) {
                while (pos < limit && "\r\n\u2028\u2029".indexOf(text.charAt(pos)) < 0) {
                    pos++;
                }
            } else {
                break;
            }
        }
        require(pos + op.getLength() <= limit && text.startsWith(op.getName(), pos));
        return IRExpressions.binary(op, pos, left, right);
    }

    private List<Expression> expressions(Scope scope, long vec, int size, int alignment, int depth) {
        long entry = memory.elements(vec, size, alignment);
        var values = new Expression[memory.length(vec)];
        for (int i = 0; i < values.length; i++, entry += size) {
            values[i] = expression(scope, entry, depth + 1);
        }
        return Arrays.asList(values);
    }

    private ObjectNode object(Scope scope, long node, int depth) {
        long vec = node + ObjectExpression.properties;
        long entry = memory.elements(vec, ObjectPropertyKind.SIZE, ObjectPropertyKind.ALIGN);
        var fields = new PropertyNode[memory.length(vec)];
        for (int i = 0; i < fields.length; i++, entry += ObjectPropertyKind.SIZE) {
            if (memory.u8(entry) != ObjectPropertyKind.ObjectProperty) {
                throw unsupported();
            }
            long prop = memory.i64(entry + ObjectPropertyKind.PAYLOAD);
            long key = prop + ObjectProperty.key;
            if (memory.u8(key) != PropertyKey.StaticIdentifier) {
                throw unsupported();
            }
            var id = identifier(memory.i64(key + PropertyKey.PAYLOAD)).setIsPropertyName();
            if ("__proto__".equals(id.getName())) {
                throw unsupported();
            }
            var value = expression(scope, prop + ObjectProperty.value, depth + 1);
            fields[i] = new PropertyNode(id.getToken(), value.getFinish(), id, IRExpressions.inferName(id, value), null, null, false, false, false, false);
        }
        return new ObjectNode(Token.toDesc(TokenType.LBRACE, start(node), 1), end(node), Arrays.asList(fields), false);
    }
}
