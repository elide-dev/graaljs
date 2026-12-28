package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.*;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.NodeFactory;
import com.oracle.truffle.js.parser.JavaScriptTranslator;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Direct Oxc to GraalJS parser IR. No native references escape parse(). */
record DirectIR(FunctionNode script, List<TypeNode> types) {
    // Wire tags shared with direct.rs. See typescript.seam.
    private static final int NUMBER = 1;
    private static final int REFERENCE = 2;
    private static final int PARENS = 3;
    private static final int BINARY = 4;
    private static final int EXPRESSION = 5;
    private static final int ANNOTATION = 6;
    private static final int BINDING = 7;

    CallTarget translate(Source input) {
        var language = JavaScriptLanguage.getCurrentLanguage();
        var context = language.getJSContext();
        if (context.getParserOptions().strict()) {
            throw new TypeScriptSyntaxError("Direct IR does not support forced strict mode");
        }
        if (context.getEcmaScriptVersion() < JSConfig.ECMAScript2021 || context.getParserOptions().constAsVar()) {
            throw new TypeScriptSyntaxError("Direct IR requires ES2021 or later with lexical const");
        }
        var program = JavaScriptTranslator.translateFunction(NodeFactory.getInstance(context), context, null, input, false, script);
        return language.createParsedProgram(context, program);
    }

    static DirectIR parse(Source input) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        TypeScript.Native.load();
        try (var scope = Arena.ofConfined()) {
            TypeScript.validate(text);
            var code = scope.allocateFrom(text);
            int bytes = Math.toIntExact(code.byteSize() - 1);
            var owner = scope.allocate(ADDRESS);
            var data = scope.allocate(ADDRESS);
            var length = scope.allocate(JAVA_LONG);
            int status = lower(code, bytes, owner, data, length);
            if (status != 0 && status != 1 && status != 2) {
                throw new IllegalStateException("Native TypeScript failure " + status);
            }
            if (status != 0) {
                throw new TypeScriptSyntaxError(input.getName() + (status == 1 ? " invalid TypeScript" : " unsupported direct IR syntax"));
            }
            var handle = owner.get(ADDRESS, 0);
            require(!handle.equals(MemorySegment.NULL));
            try {
                long count = length.get(JAVA_LONG, 0);
                // This grammar emits at most one operand and one terminator per byte.
                require(count >= 0 && count <= 2L * bytes && !data.get(ADDRESS, 0).equals(MemorySegment.NULL));
                long size = Math.multiplyExact(count, IrOp_LAYOUT.byteSize());
                var ops = data.get(ADDRESS, 0).reinterpret(size, scope, null);
                return decode(input, text, new TypeScript.Offsets(text, bytes), ops);
            } finally {
                release(handle);
            }
        } catch (IllegalArgumentException ex) {
            throw new TypeScriptSyntaxError(ex.getMessage());
        } catch (RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalStateException(ex);
        }
    }

    static DirectIR decode(Source input, String text, TypeScript.Offsets offsets, MemorySegment ops) {
        require(ops.byteSize() % IrOp_LAYOUT.byteSize() == 0);
        boolean annotated = false;
        int priorEnd = 0;
        var scope = Scope.createGlobal();
        var statements = new ArrayList<Statement>();
        var stack = new ArrayDeque<Expression>();
        var types = new ArrayList<TypeNode>();
        for (long i = 0; i < ops.byteSize(); i += IrOp_LAYOUT.byteSize()) {
            int start = offsets.index(ops.get(JAVA_INT, i + IrOp_start_OFFSET));
            int end = offsets.index(ops.get(JAVA_INT, i + IrOp_finish_OFFSET));
            int aux = ops.get(JAVA_INT, i + IrOp_aux_OFFSET);
            long bits = ops.get(JAVA_LONG, i + IrOp_bits_OFFSET);
            int tag = ops.get(JAVA_INT, i + IrOp_tag_OFFSET);
            require(start >= priorEnd && end > start && (!annotated || tag == BINDING));
            switch (tag) {
                case NUMBER -> {
                    double value = Double.longBitsToDouble(bits);
                    Number number;
                    if (value == (int) value) {
                        number = Integer.valueOf((int) value);
                    } else {
                        number = Double.valueOf(value);
                    }
                    stack.push(LiteralNode.newInstance(Token.toDesc(TokenType.DECIMAL, start, end - start), end, number));
                }
                case REFERENCE -> {
                    var name = text.substring(start, end);
                    scope.addIdentifierReference(name);
                    stack.push(new IdentNode(Token.toDesc(TokenType.IDENT, start, end - start), end, Strings.fromJavaString(name)));
                }
                case PARENS -> {
                    require(!stack.isEmpty() && start < stack.element().getStart() && stack.element().getFinish() < end);
                    stack.element().makeParenthesized(start, end);
                }
                case BINARY -> {
                    TokenType op = switch (aux) {
                        case '+' -> TokenType.ADD;
                        case '-' -> TokenType.SUB;
                        case '*' -> TokenType.MUL;
                        case '/' -> TokenType.DIV;
                        case '%' -> TokenType.MOD;
                        default -> throw new IllegalStateException("Bad operator");
                    };
                    require(stack.size() >= 2 && end == start + 1 && text.charAt(start) == aux);
                    var right = stack.pop();
                    require(stack.element().getFinish() <= start && right.getStart() >= end);
                    stack.push(new BinaryNode(Token.toDesc(op, start, 1), stack.pop(), right));
                }
                case EXPRESSION -> {
                    require(stack.size() == 1 && stack.element().getStart() == start && stack.element().getFinish() <= end);
                    priorEnd = end;
                    var expr = stack.pop();
                    long first = Token.toDesc(Token.descType(expr.getToken()), start, end - start);
                    statements.add(new ExpressionStatement(input.getLineNumber(start), first, end, expr));
                }
                case ANNOTATION -> {
                    var owner = new Range(offsets.index((int) (bits >>> 32)), offsets.index((int) bits));
                    require(stack.size() == 1 && owner.start() >= priorEnd && owner.start() < start && end <= stack.element().getStart()
                                    && owner.end() >= stack.element().getFinish() && offsets.index(aux) > start && offsets.index(aux) < end);
                    annotated = true;
                    int parent = types.size();
                    types.add(new TypeNode("TSTypeAnnotation", new Range(start, end), "VariableDeclarator", owner, -1));
                    types.add(new TypeNode("TSNumberKeyword", new Range(offsets.index(aux), end), "VariableDeclarator", owner, parent));
                }
                case BINDING -> {
                    int pos = offsets.index(aux);
                    int finish = offsets.index((int) bits);
                    require(stack.size() == 1 && start < pos && pos < finish && finish < stack.element().getStart() && stack.element().getFinish() <= end);
                    if (annotated) {
                        var annotation = types.getLast();
                        require(annotation.owner().start() == pos && annotation.owner().end() <= end && finish <= annotation.span().start());
                    }
                    annotated = false;
                    priorEnd = end;
                    var name = Strings.fromJavaString(text.substring(pos, finish));
                    if (scope.putSymbol(new Symbol(name, Symbol.IS_CONST)) != null) {
                        throw new TypeScriptSyntaxError("Duplicate declaration of " + name);
                    }
                    var id = new IdentNode(Token.toDesc(TokenType.IDENT, pos, finish - pos), finish, name);
                    statements.add(new VarNode(input.getLineNumber(start), Token.toDesc(TokenType.CONST, start, 5),
                                    end, id.setIsDeclaredHere(), stack.pop(), VarNode.IS_CONST));
                }
                default -> throw new IllegalStateException("Unknown IR operation");
            }
        }
        require(stack.isEmpty() && !annotated);
        scope.close();
        long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
        var body = new Block(token, text.length(), Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY, scope, statements);
        var source = com.oracle.js.parser.Source.sourceFor(input.getName(), text);
        var script = new FunctionNode(source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                        null, Strings.EMPTY_STRING, 0, 0, List.of(), FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS,
                        body, null, null, Strings.fromJavaString(input.getName()));
        return new DirectIR(script, List.copyOf(types));
    }
}
