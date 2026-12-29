package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.LongSupplier;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.TemplateLiteralNode;
import com.oracle.truffle.js.runtime.Strings;

/** Decode untagged templates and the Oxc-cooked values of escaped strings. */
final class IRTemplates {
    private IRTemplates() {
    }

    static Expression part(String text, int start, int end, int kind, long size, LongSupplier payload) {
        TokenType type = switch (kind) {
            case 0 -> TokenType.TEMPLATE;
            case 1 -> TokenType.TEMPLATE_HEAD;
            case 2 -> TokenType.TEMPLATE_MIDDLE;
            case 3 -> TokenType.TEMPLATE_TAIL;
            case 5 -> TokenType.ESCSTRING;
            default -> throw new IllegalStateException("Invalid template part");
        };
        boolean quoted = type == TokenType.ESCSTRING;
        boolean last = kind == 0 || kind == 3 || quoted;
        int from = start + 1;
        int to = end - (last ? 1 : 2);
        require(from <= to);
        char first = text.charAt(start);
        if (quoted) {
            require(size != 0 && (first == '\'' || first == '"') && text.charAt(to) == first);
        } else {
            require(first == (kind < 2 ? '`' : '}'));
            require(last ? text.charAt(to) == '`' : text.startsWith("${", to));
        }
        boolean cooked = false;
        for (int i = from; i < to; i++) {
            char ch = text.charAt(i);
            if (ch == '\\') {
                cooked = true;
                i++;
                require(i < to);
                if (text.charAt(i) == '\r' && i + 1 < to && text.charAt(i + 1) == '\n') {
                    i++;
                }
            } else if (quoted) {
                require(ch != first && ch != '\r' && ch != '\n');
            } else {
                cooked |= ch == '\r';
                require(ch != '`' && !(ch == '$' && text.charAt(i + 1) == '{'));
            }
        }
        require(size >= 0 && size <= to - from + 1 && cooked == (size != 0));
        String value = cooked ? readCooked((int) size - 1, payload) : text.substring(from, to);
        return LiteralNode.newInstance(Token.toDesc(type, from, to - from), Strings.fromJavaString(value));
    }

    // Oxc supplies the cooked UTF-16 units, including any escaped lone surrogate.
    private static String readCooked(int length, LongSupplier payload) {
        char[] units = new char[length];
        int offset = 0;
        while (offset < length) {
            long word = payload.getAsLong();
            for (int i = 0; i < 4 && offset < length; i++) {
                units[offset++] = (char) word;
                word >>>= 16;
            }
            require(word == 0);
        }
        return new String(units);
    }

    static Expression template(String text, int start, int end, int count, long bits, ArrayDeque<Expression> stack) {
        require(bits == 0 && count > 0 && count <= 128 && stack.size() > 2 * count);
        var parts = new Expression[2 * count + 1];
        int next = end;
        for (int i = parts.length - 1; i >= 0; i--) {
            var part = stack.pop();
            int left = part.getStart();
            int right = part.getFinish();
            require(start <= left && left < right && right <= next);
            if ((i & 1) == 0) {
                require(part instanceof LiteralNode<?> literal && literal.isString() && !part.isParenthesized());
                require(text.charAt(left) == (i == 0 ? '`' : '}'));
                if (i == parts.length - 1) {
                    require(right == end && text.charAt(right - 1) == '`');
                } else {
                    require(right - left >= 3 && text.startsWith("${", right - 2));
                }
            }
            parts[i] = part;
            next = left;
        }
        require(next == start);
        long head = Token.toDesc(TokenType.TEMPLATE_HEAD, start + 1, parts[0].getFinish() - start - 3);
        return TemplateLiteralNode.newUntagged(head, end, Arrays.asList(parts));
    }
}
