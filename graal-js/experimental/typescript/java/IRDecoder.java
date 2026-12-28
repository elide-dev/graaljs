package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** One synchronous reader per native lease. The cursor never escapes into parser IR. */
final class IRDecoder {
    // Wire tags shared with direct.rs. See typescript.seam.
    private static final int NUMBER = 1;
    private static final int REFERENCE = 2;
    private static final int PARENS = 3;
    private static final int BINARY = 4;
    private static final int EXPRESSION = 5;
    private static final int ANNOTATION = 6;
    private static final int CONST = 7;

    private static final int FUNCTION = 8;
    private static final int PARAMETER = 9;
    private static final int PARAMETER_TYPE = 10;
    private static final int RETURN_TYPE = 11;
    private static final int BODY = 12;
    private static final int CLOSE = 13;
    private static final int BLOCK = 14;
    private static final int CALL = 15;
    private static final int RETURN = 16;
    private static final int LET = 17;
    private static final int EMPTY_LET = 18;
    private static final int EOF = 0;

    private final Source input;
    private final String text;
    private final com.oracle.js.parser.Source source;
    private final TypeScript.Offsets offsets;
    private final MemorySegment ops;
    private final ArrayList<TypeNode> types = new ArrayList<>();
    private final ArrayDeque<Expression> stack = new ArrayDeque<>();

    private long cursor;
    private int tag;
    private int keywordKind;
    private int start;
    private int end;
    private int aux;
    private long bits;

    IRDecoder(Source input, String text, TypeScript.Offsets offsets, MemorySegment ops) {
        require(ops.byteSize() % IrOp_LAYOUT.byteSize() == 0);
        this.input = input;
        this.text = text;
        this.source = com.oracle.js.parser.Source.sourceFor(input.getName(), text);
        this.offsets = offsets;
        this.ops = ops;
        advance();
    }

    private void advance() {
        if (cursor == ops.byteSize()) {
            tag = EOF;
            return;
        }
        int opcode = ops.get(JAVA_INT, cursor + IrOp_tag_OFFSET);
        tag = opcode & 0xff;
        keywordKind = opcode >>> 8;
        require(keywordKind == 0 || tag == ANNOTATION || tag == PARAMETER_TYPE || tag == RETURN_TYPE);
        start = offsets.index(ops.get(JAVA_INT, cursor + IrOp_start_OFFSET));
        end = offsets.index(ops.get(JAVA_INT, cursor + IrOp_finish_OFFSET));
        aux = ops.get(JAVA_INT, cursor + IrOp_aux_OFFSET);
        bits = ops.get(JAVA_LONG, cursor + IrOp_bits_OFFSET);
        require(tag != EOF && start < end);
        cursor += IrOp_LAYOUT.byteSize();
    }

    DirectIR script() {
        var scope = Scope.createGlobal();
        var body = statements(scope, 0, false, 0, text.length());
        require(tag == EOF);
        long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
        var block = new Block(token, text.length(), Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY, scope, body.items);
        var script = new FunctionNode(source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                        null, Strings.EMPTY_STRING, 0, 0, List.of(), FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM |
                                        FunctionNode.IS_ANONYMOUS | body.functionFlags(), block, null, null, Strings.fromJavaString(input.getName()));
        return new DirectIR(script, List.copyOf(types));
    }

    /** GraalJS expects declarations first, with a marker on the last hoisted function. */
    private static final class Statements {
        final ArrayList<Statement> items = new ArrayList<>();
        private ArrayList<VarNode> hoisted;

        void declare(VarNode declaration) {
            if (hoisted == null) {
                hoisted = new ArrayList<>();
            }
            hoisted.add(declaration);
        }

        void finish() {
            if (hoisted != null) {
                hoisted.set(hoisted.size() - 1, hoisted.getLast().setFlag(VarNode.IS_LAST_FUNCTION_DECLARATION));
                items.addAll(0, hoisted);
            }
        }

        int functionFlags() {
            return hoisted == null ? 0 : FunctionNode.HAS_FUNCTION_DECLARATIONS | FunctionNode.HAS_CLOSURES;
        }
    }

    // Bounds cover only the interior of a block. Expressions are postfix and
    // share a single stack, which must be empty at each statement boundary.
    private Statements statements(Scope scope, int depth, boolean inFunction, int lower, int upper) {
        require(depth <= 128 && stack.isEmpty());
        var body = new Statements();
        while (tag != EOF && tag != CLOSE) {
            require(start >= lower && end <= upper);
            if (operand(scope)) {
                advance();
                continue;
            }
            if (tag == ANNOTATION) {
                var owner = annotation("VariableDeclarator");
                require(owner.start() >= lower && owner.start() < start);
                if (stack.isEmpty()) {
                    require(owner.end() == end);
                } else {
                    require(stack.size() == 1 && end <= stack.element().getStart() && owner.end() == stack.element().getFinish());
                }
                advance();
                require(tag == CONST || tag == LET || tag == EMPTY_LET);
                require(start >= lower && end <= upper && owner.start() == offsets.index(aux) && owner.end() <= end);
                require(nameEnd() <= types.getLast().span().start());
            }
            int finish = end;
            switch (tag) {
                case FUNCTION -> {
                    require(stack.isEmpty() && !scope.isBlockScope());
                    body.declare(function(scope, depth));
                }
                case BLOCK -> {
                    int open = start;
                    checkBraces();
                    advance();
                    var child = Scope.createBlock(scope);
                    var inner = statements(child, depth + 1, inFunction, open + 1, finish - 1);
                    var block = new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, 0, child, inner.items);
                    body.items.add(new BlockStatement(input.getLineNumber(open), block));
                }
                case RETURN -> {
                    require(inFunction && (aux == 0 || aux == 1) && stack.size() == aux && end - start >= 6);
                    var value = stack.poll();
                    require(value == null || (value.getStart() >= start + 6 && value.getFinish() <= end));
                    body.items.add(new ReturnNode(input.getLineNumber(start), Token.toDesc(TokenType.RETURN, start, 6), end, value));
                }
                case EXPRESSION -> {
                    require(stack.size() == 1 && stack.element().getStart() == start && stack.element().getFinish() <= end);
                    var expr = stack.pop();
                    long first = Token.toDesc(Token.descType(expr.getToken()), start, end - start);
                    body.items.add(new ExpressionStatement(input.getLineNumber(start), first, end, expr));
                }
                case CONST, LET, EMPTY_LET -> body.items.add(binding(scope));
                default -> throw new IllegalStateException("Unexpected statement record " + tag);
            }
            require(stack.isEmpty());
            lower = finish;
            advance();
        }
        require(stack.isEmpty() && (depth == 0 ? tag == EOF : tag == CLOSE && start == upper && end == upper + 1));
        // References from child functions must propagate before their parent's scope closes.
        scope.close();
        body.finish();
        return body;
    }

    private void checkBraces() {
        require(end >= start + 2 && text.charAt(start) == '{' && text.charAt(end - 1) == '}');
    }

    private IdentNode identifier(int begin, int finish) {
        require(begin < finish);
        return new IdentNode(Token.toDesc(TokenType.IDENT, begin, finish - begin), finish, Strings.fromJavaString(text.substring(begin, finish)));
    }

    private static void declare(Scope scope, IdentNode id, int flags) {
        if (scope.hasSymbol(id.getName())) {
            throw new TypeScriptSyntaxError("Duplicate declaration of " + id.getName());
        }
        scope.putSymbol(new Symbol(id.getNameTS(), flags));
    }

    private int nameEnd() {
        require(bits >= 0 && bits <= Integer.MAX_VALUE);
        return offsets.index((int) bits);
    }

    private VarNode binding(Scope scope) {
        boolean constant = tag == CONST;
        int pos = offsets.index(aux);
        int finish = nameEnd();
        require(start < pos && pos < finish && finish <= end);
        require(tag == EMPTY_LET ? stack.isEmpty() : stack.size() == 1 && finish < stack.element().getStart() && stack.element().getFinish() <= end);
        var name = identifier(pos, finish);
        declare(scope, name, constant ? Symbol.IS_CONST : Symbol.IS_LET);
        long token = Token.toDesc(constant ? TokenType.CONST : TokenType.LET, start, constant ? 5 : 3);
        return new VarNode(input.getLineNumber(start), token, end, name.setIsDeclaredHere(), stack.poll(), constant ? VarNode.IS_CONST : VarNode.IS_LET);
    }

    private Range annotation(String kind) {
        var owner = new Range(offsets.index((int) (bits >>> 32)), offsets.index((int) bits));
        int keyword = offsets.index(aux);
        require(owner.start() <= start && owner.end() >= end && start < keyword && keyword < end);
        int parent = types.size();
        types.add(new TypeNode("TSTypeAnnotation", new Range(start, end), kind, owner, -1));
        String keywordName = switch (keywordKind) {
            case 0 -> "TSNumberKeyword";
            case 1 -> "TSStringKeyword";
            case 2 -> "TSBooleanKeyword";
            case 3 -> "TSVoidKeyword";
            default -> throw new IllegalStateException("Unknown annotation kind");
        };
        types.add(new TypeNode(keywordName, new Range(keyword, end), kind, owner, parent));
        return owner;
    }

    // Consume the header and body, leaving the cursor on the matching CLOSE.
    private VarNode function(Scope parent, int depth) {
        int begin = start;
        int finish = end;
        int line = input.getLineNumber(begin);
        long first = Token.toDesc(TokenType.FUNCTION, begin, 8);
        var name = identifier(offsets.index(aux), nameEnd());
        require(begin + 8 <= name.getStart() && name.getFinish() < finish);
        declare(parent, name, Symbol.IS_VAR | Symbol.IS_HOISTABLE_DECLARATION | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
        int flags = FunctionNode.IS_DECLARED | FunctionNode.IS_STATEMENT;
        var scope = Scope.createFunctionBody(parent, flags, true);
        var parameters = new ArrayList<IdentNode>();
        int previous = name.getFinish();
        advance();
        while (tag == PARAMETER) {
            int paramStart = start;
            int paramEnd = end;
            var id = identifier(start, offsets.index(aux));
            require(start > previous && id.getFinish() <= end && end < finish);
            declare(scope, id, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(id);
            advance();
            if (tag == PARAMETER_TYPE) {
                var owner = annotation("FormalParameter");
                require(owner.start() == paramStart && owner.end() == paramEnd && id.getFinish() <= start && paramEnd == end);
                advance();
            } else {
                require(id.getFinish() == paramEnd);
            }
            previous = paramEnd;
        }
        if (tag == RETURN_TYPE) {
            var owner = annotation("Function");
            require(owner.start() == begin && owner.end() == finish && start > previous);
            previous = end;
            advance();
        }
        require(tag == BODY && start >= previous && end == finish && aux == parameters.size());
        checkBraces();
        int open = start;
        advance();
        var inner = statements(scope, depth + 1, true, open + 1, finish - 1);
        long token = Token.toDesc(TokenType.LBRACE, open, 1);
        var body = new Block(token, finish, Block.IS_BODY, scope, inner.items);
        long last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
        var fn = new FunctionNode(source, line, token, finish, first, last, name, name.getNameTS(), parameters.size(), parameters.size(),
                        parameters, flags | inner.functionFlags(), body, null, null, null);
        return new VarNode(line, first, finish, name, fn, 0);
    }

    private boolean operand(Scope scope) {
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
                var id = identifier(start, end);
                scope.addIdentifierReference(id.getName());
                stack.push(id);
            }
            case PARENS -> {
                require(!stack.isEmpty() && start < stack.element().getStart() && stack.element().getFinish() < end);
                stack.element().makeParenthesized(start, end);
            }
            case BINARY -> {
                TokenType op = switch (aux) {
                    case '=' -> TokenType.ASSIGN;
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
                require(op != TokenType.ASSIGN || stack.element() instanceof IdentNode && !stack.element().isParenthesized());
                stack.push(new BinaryNode(Token.toDesc(op, start, 1), stack.pop(), right));
            }
            case CALL -> call();
            default -> {
                return false;
            }
        }
        return true;
    }

    private void call() {
        require(aux >= 0 && aux < stack.size() && text.charAt(end - 1) == ')');
        var args = new Expression[aux];
        int next = end - 1;
        for (int i = aux - 1; i >= 0; i--) {
            var arg = stack.pop();
            require(arg.getFinish() <= next);
            next = arg.getStart();
            args[i] = arg;
        }
        var callee = stack.pop();
        require(callee.getStart() == start && callee.getFinish() < next);
        stack.push(CallNode.forCall(input.getLineNumber(start), callee.getToken(), start, end, callee, Arrays.asList(args)));
    }
}
