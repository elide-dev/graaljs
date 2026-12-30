package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.ClassNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.TernaryNode;

/** Expression construction shared by statements, loop headers and concise arrows. */
final class OxcExpressions {
    private OxcExpressions() {
    }

    static Expression inferName(IdentNode name, Expression value) {
        return inferName(name.getNameTS(), value);
    }

    static Expression inferName(TruffleString name, Expression value) {
        if (value instanceof FunctionNode fn && fn.isAnonymous()) {
            return fn.setName(null, name);
        }
        if (value instanceof ClassNode clazz && clazz.isAnonymous()) {
            var constructor = clazz.getConstructor();
            var fn = (FunctionNode) constructor.getValue();
            assert fn != null;
            return clazz.setConstructor(constructor.setValue(fn.setName(null, name)));
        }
        return value;
    }

    static Expression number(int start, int end, double value) {
        Number number;
        if (value == (int) value) {
            number = Integer.valueOf((int) value);
        } else {
            number = Double.valueOf(value);
        }
        return LiteralNode.newInstance(Token.toDesc(TokenType.DECIMAL, start, end - start), end, number);
    }

    static TokenType assignment(int op) {
        return switch (op) {
            case OxcLayout.AssignmentOperator.Assign -> TokenType.ASSIGN;
            case OxcLayout.AssignmentOperator.Addition -> TokenType.ASSIGN_ADD;
            case OxcLayout.AssignmentOperator.Subtraction -> TokenType.ASSIGN_SUB;
            case OxcLayout.AssignmentOperator.Multiplication -> TokenType.ASSIGN_MUL;
            case OxcLayout.AssignmentOperator.Division -> TokenType.ASSIGN_DIV;
            case OxcLayout.AssignmentOperator.Remainder -> TokenType.ASSIGN_MOD;
            case OxcLayout.AssignmentOperator.Exponential -> TokenType.ASSIGN_EXP;
            case OxcLayout.AssignmentOperator.ShiftLeft -> TokenType.ASSIGN_SHL;
            case OxcLayout.AssignmentOperator.ShiftRight -> TokenType.ASSIGN_SAR;
            case OxcLayout.AssignmentOperator.ShiftRightZeroFill -> TokenType.ASSIGN_SHR;
            case OxcLayout.AssignmentOperator.BitwiseOR -> TokenType.ASSIGN_BIT_OR;
            case OxcLayout.AssignmentOperator.BitwiseXOR -> TokenType.ASSIGN_BIT_XOR;
            case OxcLayout.AssignmentOperator.BitwiseAnd -> TokenType.ASSIGN_BIT_AND;
            case OxcLayout.AssignmentOperator.LogicalOr -> TokenType.ASSIGN_OR;
            case OxcLayout.AssignmentOperator.LogicalAnd -> TokenType.ASSIGN_AND;
            case OxcLayout.AssignmentOperator.LogicalNullish -> TokenType.ASSIGN_NULLCOAL;
            default -> throw OxcMemory.malformed();
        };
    }

    static Expression binary(TokenType type, int start, Expression left, Expression right) {
        long token = Token.toDesc(type, start, type.getLength());
        return switch (type) {
            case COMMARIGHT, ASSIGN_ADD, ASSIGN_SUB, ASSIGN_MUL, ASSIGN_DIV, ASSIGN_MOD, ASSIGN_EXP, ASSIGN_SHL, ASSIGN_SAR, ASSIGN_SHR,
                            ASSIGN_BIT_OR, ASSIGN_BIT_XOR, ASSIGN_BIT_AND,
                            ADD, SUB, MUL, DIV, MOD, EXP, LT, LE, GT, GE, EQ, NE, EQ_STRICT, NE_STRICT, SHL, SAR, SHR, BIT_AND, BIT_XOR, BIT_OR, IN, INSTANCEOF ->
                new BinaryNode(token, left, right);
            case AND, OR, NULLISHCOALESC -> new BinaryNode(token, new JoinPredecessorExpression(left), new JoinPredecessorExpression(right));
            case ASSIGN, ASSIGN_OR, ASSIGN_AND, ASSIGN_NULLCOAL -> {
                require(left instanceof IdentNode || left instanceof AccessNode || left instanceof IndexNode || left instanceof ObjectNode || left instanceof LiteralNode.ArrayLiteralNode);
                yield new BinaryNode(token, left, left instanceof IdentNode id ? inferName(id, right) : right);
            }
            default -> throw new IllegalStateException("Invalid binary operator");
        };
    }

    static Expression conditional(int start, Expression test, Expression yes, Expression no) {
        return new TernaryNode(Token.toDesc(TokenType.TERNARY, start, 1), test,
                        new JoinPredecessorExpression(yes), new JoinPredecessorExpression(no));
    }
}
