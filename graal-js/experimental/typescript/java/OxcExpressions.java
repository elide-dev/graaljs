package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.TernaryNode;

/** Expression construction shared by statements, loop headers and concise arrows. */
final class OxcExpressions {
    private OxcExpressions() {
    }

    static Expression inferName(IdentNode name, Expression value) {
        if (value instanceof FunctionNode fn && fn.isAnonymous()) {
            return fn.setName(null, name.getNameTS());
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

    static Expression binary(TokenType type, int start, Expression left, Expression right) {
        long token = Token.toDesc(type, start, type.getLength());
        return switch (type) {
            case ADD, SUB, MUL, DIV, MOD, EXP, LT, LE, GT, GE, EQ, NE, EQ_STRICT, NE_STRICT, SHL, SAR, SHR, BIT_AND, BIT_XOR, BIT_OR, IN, INSTANCEOF ->
                new BinaryNode(token, left, right);
            case AND, OR, NULLISHCOALESC -> new BinaryNode(token, new JoinPredecessorExpression(left), new JoinPredecessorExpression(right));
            case ASSIGN -> {
                require(!left.isParenthesized() && (left instanceof IdentNode || left instanceof AccessNode || left instanceof IndexNode));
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
