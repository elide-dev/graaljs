package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayDeque;
import java.util.Arrays;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenLookup;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.TernaryNode;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.Strings;

/** Expression construction shared by statements, loop headers and concise arrows. */
final class IRExpressions {
    private IRExpressions() {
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

    static Expression literal(String text, int start, int end, int kind) {
        if (kind == 3) {
            char quote = text.charAt(start);
            require(end >= start + 2 && (quote == '"' || quote == '\'') && text.charAt(end - 1) == quote);
            // GraalJS's string constructor adds the quotes to the token span.
            return LiteralNode.newInstance(Token.toDesc(TokenType.STRING, start + 1, end - start - 2),
                            Strings.fromJavaString(text.substring(start + 1, end - 1)));
        }
        TokenType type = switch (kind) {
            case 0 -> TokenType.NULL;
            case 1 -> TokenType.FALSE;
            case 2 -> TokenType.TRUE;
            case 4 -> TokenType.THIS;
            default -> throw new IllegalStateException("Invalid literal");
        };
        require(type.getLength() == end - start && text.startsWith(type.getName(), start));
        long token = Token.toDesc(type, start, end - start);
        if (kind == 4) {
            return new IdentNode(token, end, type.getNameTS()).setIsThis();
        }
        return kind == 0 ? LiteralNode.newInstance(token, end) : LiteralNode.newInstance(token, end, kind == 2);
    }

    static Expression object(String text, int start, int end, int count, ArrayDeque<Expression> stack) {
        require(count >= 0 && count <= stack.size() / 2 && text.charAt(start) == '{' && text.charAt(end - 1) == '}');
        var fields = new PropertyNode[count];
        int next = end - 1;
        for (int i = count - 1; i >= 0; i--) {
            var value = stack.pop();
            require(stack.element() instanceof IdentNode);
            var key = (IdentNode) stack.pop();
            require(key.isPropertyName() && start < key.getStart() && key.getStart() <= value.getStart() && value.getFinish() <= next);
            fields[i] = new PropertyNode(key.getToken(), value.getFinish(), key, inferName(key, value), null, null, false, false, false, false);
            next = key.getStart();
        }
        return new ObjectNode(Token.toDesc(TokenType.LBRACE, start, 1), end, Arrays.asList(fields), false);
    }

    static Expression array(String text, int start, int end, int count, ArrayDeque<Expression> stack) {
        require(count >= 0 && count <= stack.size() && text.charAt(start) == '[' && text.charAt(end - 1) == ']');
        var values = new Expression[count];
        int next = end - 1;
        for (int i = count - 1; i >= 0; i--) {
            var value = stack.pop();
            require(start < value.getStart() && value.getFinish() <= next);
            values[i] = value;
            next = value.getStart();
        }
        return LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, start, 1), end, Arrays.asList(values));
    }

    static Expression unary(String text, int start, int end, int op, long update, Expression value) {
        if (update != 0) {
            require((update == 1 || update == 2) && (op == '+' || op == '-') && value instanceof IdentNode && !value.isParenthesized());
            boolean postfix = update == 2;
            int position = postfix ? end - 2 : start;
            require(end - start >= 3 && text.charAt(position) == op && text.charAt(position + 1) == op);
            require(postfix ? value.getStart() == start && value.getFinish() <= position : value.getStart() >= start + 2 && value.getFinish() == end);
            TokenType type = postfix ? (op == '+' ? TokenType.INCPOSTFIX : TokenType.DECPOSTFIX)
                            : (op == '+' ? TokenType.INCPREFIX : TokenType.DECPREFIX);
            return new UnaryNode(Token.toDesc(type, position, 2), start, end, value);
        }
        require(text.charAt(start) == op && start < value.getStart() && end == value.getFinish());
        TokenType type = switch (op) {
            case '!' -> TokenType.NOT;
            case '-' -> TokenType.SUB;
            case '+' -> TokenType.ADD;
            case '~' -> TokenType.BIT_NOT;
            default -> throw new IllegalStateException("Invalid unary operator");
        };
        return new UnaryNode(Token.toDesc(type, start, 1), value);
    }

    static Expression binary(String text, int start, int end, int first, Expression left, Expression right) {
        int length = end - start;
        require(length <= 3 && text.charAt(start) == first && left.getFinish() <= start && right.getStart() >= end);
        TokenType type = TokenLookup.lookupOperator((char) first, length > 1 ? text.charAt(start + 1) : 0,
                        length > 2 ? text.charAt(start + 2) : 0, (char) 0, JSConfig.ECMAScript2021);
        require(type != null && type.getLength() == length);
        return binary(type, start, left, right);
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

    static Expression conditional(String text, int start, int end, ArrayDeque<Expression> stack) {
        require(stack.size() >= 3 && end == start + 1 && text.charAt(start) == '?');
        var no = stack.pop();
        var yes = stack.pop();
        var test = stack.pop();
        require(test.getFinish() <= start && end <= yes.getStart() && yes.getFinish() < no.getStart());
        return new TernaryNode(Token.toDesc(TokenType.TERNARY, start, 1), test,
                        new JoinPredecessorExpression(yes), new JoinPredecessorExpression(no));
    }
}
