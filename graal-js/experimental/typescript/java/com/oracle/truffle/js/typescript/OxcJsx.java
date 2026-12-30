package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.OxcScript.unsupported;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.truffle.js.runtime.Strings;

/** Lower Oxc JSX nodes directly to calls and properties in the GraalJS parser tree. */
final class OxcJsx {
    private final OxcScript script;
    private final OxcMemory memory;
    private final OxcModules module;
    private final Scope scope;

    OxcJsx(OxcScript script, @Nullable OxcModules module, Scope scope) {
        if (module == null || script.options.jsxImportSource() == null) {
            throw OxcMemory.malformed();
        }
        this.script = script;
        this.memory = script.memory;
        this.module = module;
        this.scope = scope;
    }

    private IdentNode helper(String name, int start) {
        String source = script.options.jsxImportSource() + ("createElement".equals(name) ? "" : "/jsx-runtime");
        var local = Strings.fromJavaString(":tsx@" + name);
        module.jsxImport(local, Strings.fromJavaString(name), Strings.fromJavaString(source));
        return OxcScript.reference(scope, new IdentNode(Token.toDesc(TokenType.IDENT, start, 0), start, local));
    }

    Expression element(long node, boolean fragment, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw unsupported();
        }
        int start = script.start(node);
        int end = script.end(node);
        Expression tag;
        Expression key = null;
        boolean classic = false;
        var properties = new ArrayList<PropertyNode>();
        if (fragment) {
            tag = helper("Fragment", start);
        } else {
            long opening = memory.i64(node + JSXElement.opening_element);
            long name = opening + JSXOpeningElement.name;
            long id = memory.i64(name + JSXElementName.PAYLOAD);
            tag = switch (memory.u8(name)) {
                case JSXElementName.Identifier, JSXElementName.NamespacedName -> string(id, raw(id));
                case JSXElementName.IdentifierReference -> script.use(scope, id, script.identifier(id));
                case JSXElementName.MemberExpression -> member(id, depth + 1);
                case JSXElementName.ThisExpression -> script.thisExpression(scope, script.start(id), script.end(id));
                default -> throw OxcMemory.malformed();
            };
            long attributes = opening + JSXOpeningElement.attributes;
            int size = memory.length(attributes);
            long item = memory.elements(attributes, size, JSXAttributeItem.SIZE, JSXAttributeItem.ALIGN);
            boolean spread = false;
            for (int i = 0; i < size; i++, item += JSXAttributeItem.SIZE) {
                long attr = memory.i64(item + JSXAttributeItem.PAYLOAD);
                if (memory.u8(item) == JSXAttributeItem.SpreadAttribute) {
                    spread = true;
                    long token = Token.toDesc(TokenType.SPREAD_OBJECT, script.start(attr), 3);
                    var value = new UnaryNode(token, script.expression(scope, attr + JSXSpreadAttribute.argument, depth + 1));
                    properties.add(new PropertyNode(token, script.end(attr), value, null, null, null, false, false, false, false));
                    continue;
                }
                require(memory.u8(item) == JSXAttributeItem.Attribute);
                long prop = memory.i64(attr + JSXAttribute.name + JSXAttributeName.PAYLOAD);
                String field = raw(prop);
                Expression value = attribute(attr, depth + 1);
                if ("key".equals(field)) {
                    if (key != null || classic || memory.u8(attr + JSXAttribute.value) == JSXAttributeValue.NONE) {
                        throw new TypeScriptSyntaxError("Expected a single JSX key with a value", script.start(attr));
                    }
                    // A spread can itself provide a key. Preserve last-write order by
                    // using the runtime's createElement when the explicit key comes last.
                    if (!spread) {
                        key = value;
                        continue;
                    }
                    classic = true;
                }
                properties.add(property(field, value, script.start(prop), script.end(attr)));
            }
        }
        long vec = node + (fragment ? JSXFragment.children : JSXElement.children);
        int count = memory.length(vec);
        long child = memory.elements(vec, count, JSXChild.SIZE, JSXChild.ALIGN);
        var children = new ArrayList<Expression>(count);
        boolean spread = false;
        for (int i = 0; i < count; i++, child += JSXChild.SIZE) {
            long entry = memory.i64(child + JSXChild.PAYLOAD);
            Expression value = switch (memory.u8(child)) {
                case JSXChild.Text -> {
                    String text = whitespace(raw(entry));
                    yield text.isEmpty() ? null : string(entry, decode(text));
                }
                case JSXChild.Element -> element(entry, false, depth + 1);
                case JSXChild.Fragment -> element(entry, true, depth + 1);
                case JSXChild.ExpressionContainer -> container(entry, depth + 1);
                case JSXChild.Spread -> {
                    spread = true;
                    var expression = script.expression(scope, entry + JSXSpreadChild.expression, depth + 1);
                    var type = classic ? TokenType.SPREAD_ARGUMENT : TokenType.SPREAD_ARRAY;
                    yield new UnaryNode(Token.toDesc(type, script.start(entry), 3), expression);
                }
                default -> throw OxcMemory.malformed();
            };
            if (value != null) {
                children.add(value);
            }
        }
        boolean multiple = spread || children.size() > 1;
        if (!classic && !children.isEmpty()) {
            var value = multiple ? LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, start, 0), end, new ArrayList<@Nullable Expression>(children), spread, false) : children.getFirst();
            properties.add(property("children", value, start, end));
        }
        var props = new ObjectNode(Token.toDesc(TokenType.LBRACE, start, 0), end, properties, false);
        var factory = helper(classic ? "createElement" : multiple ? "jsxs" : "jsx", start);
        List<Expression> args;
        if (classic) {
            args = new ArrayList<>(children.size() + 2);
            args.add(tag);
            args.add(props);
            args.addAll(children);
        } else {
            args = key == null ? List.of(tag, props) : List.of(tag, props, key);
        }
        return CallNode.forCall(script.input.getLineNumber(start), factory.getToken(), start, end, factory, args);
    }

    private Expression member(long node, int depth) {
        if (depth > OxcScript.MAX_DEPTH) {
            throw unsupported();
        }
        long object = node + JSXMemberExpression.object;
        long base = memory.i64(object + JSXMemberExpressionObject.PAYLOAD);
        var receiver = switch (memory.u8(object)) {
            case JSXMemberExpressionObject.IdentifierReference -> script.use(scope, base, script.identifier(base));
            case JSXMemberExpressionObject.MemberExpression -> member(base, depth + 1);
            case JSXMemberExpressionObject.ThisExpression -> script.thisExpression(scope, script.start(base), script.end(base));
            default -> throw OxcMemory.malformed();
        };
        return new AccessNode(receiver.getToken(), script.end(node), receiver, Strings.fromJavaString(raw(node + JSXMemberExpression.property)));
    }

    private Expression attribute(long node, int depth) {
        long value = node + JSXAttribute.value;
        int kind = memory.u8(value);
        if (kind == JSXAttributeValue.NONE) {
            return LiteralNode.newInstance(Token.toDesc(TokenType.TRUE, script.start(node), 0), script.end(node), true);
        }
        long child = memory.i64(value + JSXAttributeValue.PAYLOAD);
        return switch (kind) {
            case JSXAttributeValue.StringLiteral -> string(child, decode(script.text.substring(script.start(child) + 1, script.end(child) - 1)));
            case JSXAttributeValue.ExpressionContainer -> {
                var expression = container(child, depth);
                if (expression == null) {
                    throw new TypeScriptSyntaxError("Empty JSX attribute expression", script.start(child));
                }
                yield expression;
            }
            case JSXAttributeValue.Element -> element(child, false, depth);
            case JSXAttributeValue.Fragment -> element(child, true, depth);
            default -> throw OxcMemory.malformed();
        };
    }

    private @Nullable Expression container(long node, int depth) {
        long expr = node + JSXExpressionContainer.expression;
        return memory.u8(expr) == JSXExpression.EmptyExpression ? null : script.expression(scope, expr, depth);
    }

    private String raw(long node) {
        return script.text.substring(script.start(node), script.end(node));
    }

    private Expression string(long node, String text) {
        int start = script.start(node);
        int end = script.end(node);
        return LiteralNode.newInstance(Token.toDesc(TokenType.IDENT, start, end - start), Strings.fromJavaString(text));
    }

    private static PropertyNode property(String name, Expression value, int start, int end) {
        long token = Token.toDesc(TokenType.IDENT, start, 0);
        var key = LiteralNode.newInstance(token, Strings.fromJavaString(name));
        return new PropertyNode(token, end, key, value, null, null, false, false, false, false);
    }

    // Keep leading space on the first line, trailing space on the last,
    // and a single separator between nonempty lines. Decode entities afterwards.
    private static String whitespace(String text) {
        if (text.indexOf('\n') < 0 && text.indexOf('\r') < 0 && text.indexOf('\t') < 0) {
            return text;
        }
        String[] lines = text.replace('\t', ' ').split("\\r\\n?|\\n", -1);
        var result = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int from = 0;
            int to = line.length();
            while (i > 0 && from < to && line.charAt(from) == ' ') {
                from++;
            }
            while (i + 1 < lines.length && to > from && line.charAt(to - 1) == ' ') {
                to--;
            }
            if (from < to) {
                if (!result.isEmpty()) {
                    result.append(' ');
                }
                result.append(line, from, to);
            }
        }
        return result.toString();
    }

    private static String decode(String text) {
        int amp = text.indexOf('&');
        if (amp < 0) {
            return text;
        }
        var result = new StringBuilder(text.length());
        int from = 0;
        while (amp >= 0) {
            int i = amp + 1;
            while (i < text.length() && text.charAt(i) != ';' && text.charAt(i) != '&') {
                i++;
            }
            if (i < text.length() && text.charAt(i) == ';') {
                String name = text.substring(amp + 1, i);
                int code = name.startsWith("#") ? numeric(name) : OxcLayout.jsxEntity(name);
                if (code >= 0) {
                    result.append(text, from, amp).appendCodePoint(code);
                    from = i + 1;
                }
            }
            amp = text.indexOf('&', i);
        }
        return result.append(text, from, text.length()).toString();
    }

    private static int numeric(String name) {
        int base = name.startsWith("#x") ? 16 : 10;
        int from = base == 16 ? 2 : 1;
        int value = 0;
        for (int i = from; i < name.length(); i++) {
            char c = name.charAt(i);
            int digit = Character.digit(c, base);
            value = value * base + digit;
            if (c > 127 || digit < 0 || value > Character.MAX_CODE_POINT) {
                return -1;
            }
        }
        return name.length() == from ? -1 : value;
    }
}
