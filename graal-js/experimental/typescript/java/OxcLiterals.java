package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.Arrays;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.TemplateLiteralNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.api.strings.TruffleStringBuilder;
import com.oracle.truffle.js.runtime.Strings;

/** Oxc already cooked the escapes. Only copy values which must outlive the parse. */
final class OxcLiterals {
    private OxcLiterals() {
    }

    // Only borrow immutable source storage. Avoid keeping a large file alive
    // after a small literal escapes from its module.
    static TruffleString slice(String source, int start, int end) {
        int length = end - start;
        boolean copy = source.length() > 64 * 1024 && length < source.length() / 8;
        return TruffleString.fromJavaStringUncached(source, start, length, TruffleString.Encoding.UTF_16, copy);
    }

    static Expression string(OxcScript script, long node, int start, int end) {
        int from = start + 1;
        int to = end - 1;
        require(from <= to && script.text.charAt(start) == script.text.charAt(to));
        boolean escaped = script.text.indexOf('\\', from, to) >= 0;
        var value = escaped ? cooked(script, node + StringLiteral.value, to - from) : slice(script.text, from, to);
        return LiteralNode.newInstance(Token.toDesc(escaped ? TokenType.ESCSTRING : TokenType.STRING, from, to - from), value);
    }

    static Expression template(OxcScript script, Scope scope, long node, int depth) {
        var memory = script.memory;
        long expressions = node + TemplateLiteral.expressions;
        long quasis = node + TemplateLiteral.quasis;
        int count = memory.length(expressions);
        // GraalJS folds the alternating list into a left-associated concatenation.
        if (count > OxcScript.MAX_DEPTH) {
            throw OxcScript.unsupported();
        }
        require(memory.length(quasis) == count + 1);
        long quasi = memory.elements(quasis, count + 1, TemplateElement.SIZE, TemplateElement.ALIGN);
        long expr = memory.elements(expressions, count, OxcLayout.Expression.SIZE, OxcLayout.Expression.ALIGN);
        var parts = new Expression[2 * count + 1];
        long head = 0;
        for (int i = 0; i <= count; i++, quasi += TemplateElement.SIZE) {
            int from = script.start(quasi);
            int to = script.end(quasi);
            require(from > 0 && from <= to && to < script.text.length());
            require((memory.u8(quasi + TemplateElement.tail) != 0) == (i == count));
            var type = i == 0 ? (count == 0 ? TokenType.TEMPLATE : TokenType.TEMPLATE_HEAD) : (i == count ? TokenType.TEMPLATE_TAIL : TokenType.TEMPLATE_MIDDLE);
            var value = cooked(script, quasi + TemplateElement.value + TemplateElementValue.cooked, to - from);
            long token = Token.toDesc(type, from, to - from);
            if (i == 0) {
                head = token;
            }
            parts[2 * i] = LiteralNode.newInstance(token, value);
            if (i < count) {
                parts[2 * i + 1] = script.expression(scope, expr, depth + 1);
                expr += OxcLayout.Expression.SIZE;
            }
        }
        return count == 0 ? parts[0] : TemplateLiteralNode.newUntagged(head, script.end(node), Arrays.asList(parts));
    }

    // JSStr uses WTF-8 so JS literals can contain isolated UTF-16 surrogates.
    // StandardCharsets.UTF_8 would replace them. Enforce canonical byte lengths
    // before appending each scalar or surrogate directly to a Truffle string.
    static TruffleString cooked(OxcScript script, long value, int maxUnits) {
        var memory = script.memory;
        long ptr = memory.i64(value + JSStr.ptr);
        if (ptr == 0) {
            throw OxcScript.unsupported();
        }
        int size = memory.i32(value + JSStr.len);
        int flags = memory.i32(value + JSStr.flags);
        require(size >= 0 && size <= 3L * maxUnits && (flags == 0 || flags == 1));
        if (size == 0) {
            return Strings.EMPTY_STRING;
        }
        // Oxc borrows input bytes for identity escapes and unmodified template parts.
        // Only the original UTF-16 characters are needed. Do not add the whole input
        // to the AST region table or take the multi-chunk path for every AST read.
        long offset = ptr - script.code.address();
        if (offset >= 0 && offset <= script.code.byteSize() - 1 - size) {
            int from = script.offsets.index((int) offset);
            int to = script.offsets.index((int) offset + size);
            require(to - from <= maxUnits && flags == 0);
            return slice(script.text, from, to);
        }
        memory.check(ptr, size, 1);
        long end = ptr + size;
        var string = Strings.builderCreate(Math.min(size, maxUnits));
        while (ptr < end) {
            int code = memory.u8(ptr++);
            if (code >= 0x80) {
                require(code >= 0xc2 && code <= 0xf4);
                int extra = code < 0xe0 ? 1 : code < 0xf0 ? 2 : 3;
                require(end - ptr >= extra);
                code &= 0x3f >> extra;
                for (int i = 0; i < extra; i++) {
                    int next = memory.u8(ptr++);
                    require((next & 0xc0) == 0x80);
                    code = (code << 6) | (next & 0x3f);
                }
                require(extra == 1 || (extra == 2 ? code >= 0x800 : code >= 0x10000 && code <= Character.MAX_CODE_POINT));
                require(flags == 1 || code < 0xd800 || code > 0xdfff);
            }
            string.appendCodePointUncached(code, 1, true);
        }
        require(Strings.builderLength(string) <= maxUnits);
        return TruffleStringBuilder.ToStringNode.getUncached().execute(string, true);
    }
}
