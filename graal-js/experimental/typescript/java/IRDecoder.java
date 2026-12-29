package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import com.oracle.js.parser.IdentUtils;
import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.BreakNode;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ContinueNode;
import com.oracle.js.parser.ir.EmptyNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.ForNode;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IfNode;
import com.oracle.js.parser.ir.IndexNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.LiteralNode;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.ObjectNode;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.ThrowNode;
import com.oracle.js.parser.ir.UnaryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.js.parser.ir.WhileNode;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.parser.GraalJSParserHelper;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.IRTypeTree.Kind;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** One synchronous reader per native lease. The cursor never escapes into parser IR. */
final class IRDecoder {
    private static final TruffleString IMPORT_META_NAME = Strings.constant("import.meta");
    private static final TruffleString ARROW_NAME = Strings.constant(":=>");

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
    private static final int LITERAL = 19;
    private static final int UNARY = 20;
    private static final int PROPERTY = 21;
    private static final int INDEX = 22;
    private static final int CHOICE = 23;
    private static final int ARROW = 24;
    private static final int CONCISE = 25;
    private static final int EXPR_END = 26;
    private static final int IF = 27;
    private static final int WHILE = 28;
    private static final int FOR = 29;
    private static final int BREAK = 30;
    private static final int CONTINUE = 31;
    private static final int DO = 32;
    private static final int EMPTY = 33;
    private static final int THROW = 34;
    private static final int ARRAY = 35;
    private static final int KEY = 36;
    private static final int OBJECT = 37;
    private static final int MODULE = 38;
    private static final int REQUEST = 39;
    private static final int IMPORT = 40;
    private static final int EXPORT = 41;
    private static final int DEFAULT = 42;
    private static final int IMPORT_META = 43;
    private static final int AWAIT = 44;
    private static final int DYNAMIC_IMPORT = 45;
    private static final int ASYNC_FUNCTION = 46;
    private static final int ASYNC_ARROW = 47;
    private static final int PROMISE_ARGUMENT = 48;
    private static final int ATTRIBUTE = 49;
    private static final int TYPE_PARAMETERS = 50;
    private static final int TYPE_ARGUMENTS = 51;
    private static final int TYPE_NODE = 52;
    private static final int TYPE_ALIAS = 53;
    private static final int INTERFACE = 54;
    private static final int TYPE_EXPORT = 55;
    private static final int AS = 56;
    private static final int SATISFIES = 57;
    private static final int ANGLE = 58;
    private static final int NON_NULL = 59;
    private static final int END_ANGLE = 60;
    private static final int NEW = 61;
    private static final int NEW_TYPE_ARGUMENTS = 62;
    private static final int THIS_PARAMETER = 63;
    private static final int CONST_OBJECT = 64;
    private static final int LET_OBJECT = 65;
    private static final int OBJECT_BINDING = 66;
    private static final int TEMPLATE_PART = 67;
    private static final int TEMPLATE = 68;
    private static final int FUNCTION_EXPRESSION = 69;
    private static final int ASYNC_FUNCTION_EXPRESSION = 70;
    private static final int EOF = 0;

    private final Source input;
    private final String text;
    private final com.oracle.js.parser.Source source;
    private final TypeScript.Offsets offsets;
    private final MemorySegment ops;
    private final HashMap<String, TruffleString> names = new HashMap<>();
    private final ArrayList<TypeNode> types = new ArrayList<>();
    private IRTypeTree typeTree;
    // Arrows can appear in the middle of an expression. Each function needs
    // its own operand stack and loop context, including concise arrows.
    private static final class Frame {
        final ArrayDeque<Expression> stack = new ArrayDeque<>(4);
        int flags;
        int loopDepth;
        IdentNode self;

        Frame(int flags) {
            this.flags = flags;
        }
    }

    private Frame frame = new Frame(FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS);

    private ModuleEntries module;
    private boolean needsImportAttributes;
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
        require(keywordKind == 0 || tag == ANNOTATION || tag == PARAMETER_TYPE || tag == RETURN_TYPE || tag == PROMISE_ARGUMENT || tag == TYPE_NODE ||
                        tag == AS || tag == SATISFIES || tag == ANGLE);
        start = offsets.index(ops.get(JAVA_INT, cursor + IrOp_start_OFFSET));
        end = offsets.index(ops.get(JAVA_INT, cursor + IrOp_finish_OFFSET));
        aux = ops.get(JAVA_INT, cursor + IrOp_aux_OFFSET);
        bits = ops.get(JAVA_LONG, cursor + IrOp_bits_OFFSET);
        require(tag != EOF && (start < end || tag == MODULE && text.isEmpty()));
        cursor += IrOp_LAYOUT.byteSize();
    }

    DirectIR program(boolean commonJS, boolean verbatim) {
        boolean esm = tag == MODULE;
        var scope = esm ? Scope.createModule() : Scope.createGlobal();
        if (esm) {
            require(start == 0 && end == text.length() && aux == 0 && bits == 0);
            frame.flags = FunctionNode.IS_MODULE | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS | FunctionNode.IS_STRICT | FunctionNode.IS_GENERATOR;
            module = new ModuleEntries();
            moduleHeader(scope);
        }
        long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
        boolean wrap = commonJS && !esm;
        var body = wrap ? commonJSBody(scope, token) : statements(scope, 0, 0, text.length(), false);
        require(tag == EOF);
        int flags = Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY | (esm ? Block.IS_MODULE_BODY : 0);
        var block = new Block(token, text.length(), flags, scope, body.items);
        var root = new FunctionNode(source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                        null, Strings.EMPTY_STRING, 0, 0, List.of(), frame.flags | body.functionFlags(), block, null,
                        esm ? module.finish(scope) : null, Strings.fromJavaString(esm ? GraalJSParserHelper.COLON_MODULE : input.getName()));
        return new DirectIR(root, List.copyOf(types), wrap, needsImportAttributes, verbatim);
    }

    /** Synthesize the CommonJS wrapper in IR. Guest spans stay relative to the original file. */
    private Statements commonJSBody(Scope parent, long token) {
        var outer = frame;
        frame = new Frame(FunctionNode.IS_ANONYMOUS);
        var scope = Scope.createFunctionBody(parent, frame.flags, true);
        var parameters = new ArrayList<IdentNode>(CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS.size());
        for (String key : CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS) {
            var param = new IdentNode(Token.toDesc(TokenType.IDENT, 0, 0), 0, Strings.fromJavaString(key));
            declare(scope, param, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(param);
        }
        int finish = text.length();
        var statements = statements(scope, 0, 0, finish, false);
        var block = new Block(token, finish, Block.IS_SYNTHETIC | Block.IS_BODY, scope, statements.items);
        var wrapper = new FunctionNode(source, 1, token, finish, token, Token.toDesc(TokenType.EOF, finish, 0), null, Strings.EMPTY_STRING,
                        parameters.size(), parameters.size(), parameters, frame.flags | statements.functionFlags(), block, null, null, Strings.EMPTY_STRING);
        frame = outer;
        frame.flags |= FunctionNode.HAS_CLOSURES;
        parent.close();
        var program = new Statements();
        program.items.add(new ExpressionStatement(1, token, finish, wrapper));
        return program;
    }

    private void moduleHeader(Scope scope) {
        advance();
        while (tag == REQUEST || tag == IMPORT || tag == EXPORT) {
            if (tag == REQUEST) {
                moduleRequest();
            } else if (tag == IMPORT) {
                require(aux == 0 || bits == 0);
                var imported = switch (aux) {
                    case 0 -> packedName();
                    case 1 -> Module.DEFAULT_NAME;
                    case 2 -> Module.STAR_NAME;
                    default -> throw new IllegalStateException("Invalid import kind");
                };
                module.addImport(scope, moduleIdentifier(start, end), imported);
            } else {
                require(aux < 2 || bits == 0);
                switch (aux) {
                    case 0 -> module.local(moduleIdentifier(start, end), packedName());
                    case 1 -> module.indirect(externalName(start, end), packedName());
                    case 2 -> module.indirect(Module.STAR_NAME, null);
                    case 3 -> module.defaultExport(moduleIdentifier(start, end), start);
                    case 4 -> module.indirect(Module.STAR_NAME, externalName(start, end));
                    default -> throw new IllegalStateException("Invalid export kind");
                }
            }
            advance();
        }
    }

    // Consume the request and its attributes together. The latest request
    // remains active for all following import bindings or indirect exports.
    private void moduleRequest() {
        String specifier = moduleString(start, end);
        if (bits == 0) {
            require(aux == 0);
            module.request(specifier);
            return;
        }
        int open = offsets.index((int) (bits >>> 32));
        int close = offsets.index((int) bits) - 1;
        require(open >= end + 4 && close > open && text.charAt(open) == '{' && text.charAt(close) == '}');
        require(text.indexOf("with", end, open) >= 0);
        needsImportAttributes = true;
        if (aux == -1) {
            module.erasedRequest();
            return;
        }
        int count = aux;
        require(count >= 0 && count <= (close - open - 1) / 4);
        if (count == 0) {
            module.request(specifier);
            return;
        }
        var attributes = new LinkedHashMap<TruffleString, TruffleString>();
        int previous = open;
        for (int i = 0; i < count; i++) {
            advance();
            require(tag == ATTRIBUTE && aux == 0 && start > previous && end < close);
            require(i == 0 || text.indexOf(',', previous, start) >= 0);
            int valueStart = offsets.index((int) (bits >>> 32));
            int valueEnd = offsets.index((int) bits);
            require(valueStart > end && valueEnd <= close && text.indexOf(':', end, valueStart) >= 0);
            var key = externalName(start, end);
            var value = Strings.fromJavaString(moduleString(valueStart, valueEnd));
            require(attributes.putIfAbsent(key, value) == null);
            previous = valueEnd;
        }
        module.request(specifier, attributes);
    }

    // An exported or imported name can be a string literal. Bindings in the
    // local scope must always be identifiers, including in a local export list.
    private TruffleString moduleIdentifier(int begin, int finish) {
        require(begin < finish);
        for (int i = begin; i < finish;) {
            int cp = text.codePointAt(i);
            require(i == begin ? IdentUtils.isIdentifierStart(cp) : IdentUtils.isIdentifierPart(cp));
            i += Character.charCount(cp);
        }
        return name(begin, finish);
    }

    private String moduleString(int begin, int finish) {
        require(finish - begin >= 2);
        char quote = text.charAt(begin);
        require((quote == '\'' || quote == '"') && text.charAt(finish - 1) == quote);
        for (int i = begin + 1; i < finish - 1; i++) {
            char c = text.charAt(i);
            require(c != quote && c != '\\' && c != '\r' && c != '\n');
        }
        return text.substring(begin + 1, finish - 1);
    }

    private TruffleString externalName(int begin, int finish) {
        require(begin < finish);
        char first = text.charAt(begin);
        if (first == '\'' || first == '"') {
            return Strings.fromJavaString(moduleString(begin, finish));
        }
        return moduleIdentifier(begin, finish);
    }

    private TruffleString packedName() {
        int begin = offsets.index((int) (bits >>> 32));
        int finish = offsets.index((int) bits);
        // Shorthand repeats the same span. Otherwise "as" separates the names.
        require((begin == start && finish == end) || (tag == IMPORT ? finish < start : begin > end));
        return externalName(begin, finish);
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

    private Statements statements(Scope scope, int depth, int lower, int upper, boolean synthetic) {
        require(depth <= 128 && frame.stack.isEmpty());
        int initial = lower;
        var stack = frame.stack;
        var body = new Statements();
        while (tag != EOF && tag != CLOSE) {
            require(start >= lower && end <= upper);
            if (operand(scope, depth)) {
                advance();
                continue;
            }
            bindingAnnotation(scope, depth, lower, upper);
            int finish = end;
            switch (tag) {
                case TYPE_ALIAS, INTERFACE, TYPE_EXPORT -> {
                    require(depth == 0 && stack.isEmpty());
                    Kind kind = tag == TYPE_ALIAS ? Kind.TSTypeAliasDeclaration : tag == INTERFACE ? Kind.TSInterfaceDeclaration : Kind.ExportDeclaration;
                    var owner = structured(kind, "Program");
                    require(owner.start() == 0 && owner.end() == text.length());
                }
                case FUNCTION, ASYNC_FUNCTION -> {
                    require(stack.isEmpty() && !scope.isBlockScope());
                    body.declare(function(scope, depth));
                }
                case BLOCK -> {
                    require(aux == 0);
                    body.items.add(new BlockStatement(input.getLineNumber(start), block(scope, depth)));
                }
                case IF, WHILE, FOR, DO -> body.items.add(control(scope, depth));
                case BREAK, CONTINUE -> {
                    require(frame.loopDepth > 0 && stack.isEmpty());
                    int line = input.getLineNumber(start);
                    body.items.add(tag == BREAK ? new BreakNode(line, keyword(TokenType.BREAK), end, null)
                                    : new ContinueNode(line, keyword(TokenType.CONTINUE), end, null));
                }
                case EMPTY -> body.items.add(new EmptyNode(input.getLineNumber(start), keyword(TokenType.SEMICOLON), end));
                case THROW -> {
                    require(stack.size() == 1 && stack.element().getStart() >= start + 5 && stack.element().getFinish() <= end);
                    body.items.add(new ThrowNode(input.getLineNumber(start), keyword(TokenType.THROW), end, stack.pop(), false));
                }
                case RETURN -> {
                    require((frame.flags & FunctionNode.IS_PROGRAM) == 0 && (aux == 0 || aux == 1) && stack.size() == aux && end - start >= 6);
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
                case DEFAULT -> {
                    require(scope.isModuleScope() && aux == 0 && bits == 0 && stack.size() == 1);
                    body.items.add(defaultExport(scope, stack.pop()));
                }
                case CONST, LET, EMPTY_LET -> body.items.add(binding(scope));
                case CONST_OBJECT, LET_OBJECT -> objectBinding(scope, body);
                default -> throw new IllegalStateException("Unexpected statement record " + tag);
            }
            require(stack.isEmpty());
            lower = finish;
            advance();
        }
        require(stack.isEmpty());
        if (synthetic) {
            require(tag == CLOSE && aux == 1 && start == initial && end == upper && body.items.size() == 1);
        } else {
            require(depth == 0 ? tag == EOF : tag == CLOSE && aux == 0 && start == upper && end == upper + 1);
        }
        if (scope.isFunctionBodyScope() && (frame.flags & (FunctionNode.IS_PROGRAM | FunctionNode.IS_ARROW | FunctionNode.USES_THIS)) == FunctionNode.USES_THIS) {
            scope.putSymbol(new Symbol(TokenType.THIS.getNameTS(), Symbol.IS_VAR | Symbol.IS_THIS | Symbol.HAS_BEEN_DECLARED));
        }
        // A named function expression binds its own name only inside the function.
        // Parameters and local declarations can shadow it, just as in ParserContextFunctionNode.
        if (scope.isFunctionBodyScope() && frame.self != null && !scope.hasSymbol(frame.self.getName())) {
            scope.putSymbol(new Symbol(frame.self.getNameTS(), Symbol.IS_VAR | Symbol.IS_FUNCTION_SELF | Symbol.HAS_BEEN_DECLARED));
        }
        // References from child functions must propagate before their parent's scope closes.
        scope.close();
        if (scope.isModuleScope()) {
            // Suspend after hoisting so the linker can initialize live bindings before evaluation.
            long yield = Token.toDesc(TokenType.YIELD, 0, 0);
            var undefined = new UnaryNode(Token.recast(yield, TokenType.VOID), LiteralNode.newInstance(yield, text.length(), 0));
            body.items.add(0, new ExpressionStatement(1, yield, 1, new UnaryNode(yield, undefined)));
        }
        body.finish();
        return body;
    }

    private void bindingAnnotation(Scope scope, int depth, int lower, int upper) {
        if (tag != ANNOTATION) {
            return;
        }
        var stack = frame.stack;
        int colon = start;
        int typeEnd = end;
        var owner = annotation("VariableDeclarator");
        require(stack.isEmpty() && owner.start() >= lower && owner.start() < colon);
        advance();
        operands(scope, depth, lower, upper);
        boolean pattern = tag == CONST_OBJECT || tag == LET_OBJECT;
        require(pattern || tag == CONST || tag == LET || tag == EMPTY_LET);
        require(start >= lower && end <= upper && owner.start() == offsets.index(pattern ? (int) (bits >>> 32) : aux) && owner.end() <= end);
        require((pattern ? offsets.index((int) bits) : nameEnd()) <= colon);
        if (stack.isEmpty()) {
            require(owner.end() == typeEnd);
        } else {
            require(stack.size() == 1 && typeEnd <= stack.element().getStart() && owner.end() == stack.element().getFinish());
        }
    }

    private long keyword(TokenType type) {
        require(start + type.getLength() <= end && text.startsWith(type.getName(), start));
        return Token.toDesc(type, start, type.getLength());
    }

    private Block block(Scope parent, int depth) {
        require(tag == BLOCK && (aux == 0 || aux == 1));
        boolean synthetic = aux == 1;
        int open = start;
        int finish = end;
        if (!synthetic) {
            checkBraces();
        }
        advance();
        var scope = Scope.createBlock(parent);
        var inner = statements(scope, depth + 1, synthetic ? open : open + 1, synthetic ? finish : finish - 1, synthetic);
        long first = synthetic ? Token.toDesc(Token.descType(inner.items.getFirst().getToken()), open, finish - open) : Token.toDesc(TokenType.LBRACE, open, 1);
        return new Block(first, finish, synthetic ? Block.IS_SYNTHETIC : 0, scope, inner.items);
    }

    private void operands(Scope scope, int depth, int lower, int upper) {
        require(depth <= 128);
        while (tag != EOF && tag != CLOSE && tag != EXPR_END && tag != BLOCK) {
            require(start >= lower && end <= upper);
            if (!operand(scope, depth)) {
                break;
            }
            advance();
        }
    }

    private Statement control(Scope scope, int depth) {
        int op = tag;
        int begin = start;
        int finish = end;
        int line = input.getLineNumber(begin);
        int flags = aux;
        var stack = frame.stack;
        if (op == FOR) {
            return forLoop(scope, depth);
        }
        long token = keyword(op == IF ? TokenType.IF : op == WHILE ? TokenType.WHILE : TokenType.DO);
        require(stack.size() == (op == DO ? 0 : 1));
        var test = stack.poll();
        advance();
        require(start > begin && end <= finish && (test == null || test.getStart() > begin && test.getFinish() < start));
        if (op == IF) {
            require(flags == 0 || flags == 1);
            var yes = block(scope, depth);
            Block no = null;
            if (flags == 1) {
                advance();
                require(start >= yes.getFinish() && end == finish);
                no = block(scope, depth);
            } else {
                require(yes.getFinish() == finish);
            }
            return new IfNode(line, token, finish, test, yes, no);
        }
        frame.loopDepth++;
        var body = block(scope, depth);
        frame.loopDepth--;
        if (op == DO) {
            advance();
            operands(scope, depth + 1, body.getFinish(), finish);
            require(tag == EXPR_END && stack.size() == 1);
            test = stack.pop();
            require(test.getStart() == start && test.getFinish() == end);
        } else {
            require(body.getFinish() == finish);
        }
        return new WhileNode(line, token, finish, op == DO, new JoinPredecessorExpression(test), body);
    }

    private Statement forLoop(Scope parent, int depth) {
        int begin = start;
        int finish = end;
        int line = input.getLineNumber(begin);
        long token = keyword(TokenType.FOR);
        int flags = aux;
        int initKind = flags & 3;
        var stack = frame.stack;
        require(stack.isEmpty() && initKind < 3 && (flags & ~15) == 0);
        var scope = Scope.createBlock(parent);
        var items = new ArrayList<Statement>(2);
        int loopFlags = 0;
        advance();
        operands(scope, depth + 1, begin + 3, finish);
        if (initKind == 1) {
            bindingAnnotation(scope, depth + 1, begin + 3, finish);
            require(tag == LET || tag == EMPTY_LET || tag == CONST);
            if (tag != CONST) {
                loopFlags = ForNode.PER_ITERATION_SCOPE;
            }
            items.add(binding(scope));
            int after = end;
            advance();
            operands(scope, depth + 1, after, finish);
        }
        require(stack.size() == Integer.bitCount(flags & 12) + (initKind == 2 ? 1 : 0));
        var update = (flags & 8) == 0 ? null : new JoinPredecessorExpression(stack.pop());
        var test = (flags & 4) == 0 ? null : new JoinPredecessorExpression(stack.pop());
        var init = stack.poll();
        require(tag == BLOCK && start > begin && end == finish);
        frame.loopDepth++;
        var body = block(scope, depth);
        frame.loopDepth--;
        scope.close();
        items.add(new ForNode(line, token, finish, body, loopFlags, init, test, update));
        return new BlockStatement(line, new Block(token, finish, 0, scope, items));
    }

    private void checkBraces() {
        require(end >= start + 2 && text.charAt(start) == '{' && text.charAt(end - 1) == '}');
    }

    // Like the JS lexer, share immutable names within one parse, never across contexts.
    private TruffleString name(int begin, int finish) {
        return names.computeIfAbsent(text.substring(begin, finish), Strings::fromJavaString);
    }

    private IdentNode identifier(int begin, int finish) {
        require(begin < finish);
        return new IdentNode(Token.toDesc(TokenType.IDENT, begin, finish - begin), finish, name(begin, finish));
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
        var stack = frame.stack;
        boolean constant = tag == CONST;
        int pos = offsets.index(aux);
        int finish = nameEnd();
        require(start < pos && pos < finish && finish <= end);
        require(tag == EMPTY_LET ? stack.isEmpty() : stack.size() == 1 && finish < stack.element().getStart() && stack.element().getFinish() <= end);
        var name = identifier(pos, finish);
        declare(scope, name, constant ? Symbol.IS_CONST : Symbol.IS_LET);
        long token = Token.toDesc(constant ? TokenType.CONST : TokenType.LET, start, constant ? 5 : 3);
        return new VarNode(input.getLineNumber(start), token, end, name.setIsDeclaredHere(), IRExpressions.inferName(name, stack.poll()), constant ? VarNode.IS_CONST : VarNode.IS_LET);
    }

    // Mirror Parser.variableStatement. Declare every local before ASSIGN_INIT so
    // GraalJS owns temporal dead zones, property coercion and evaluation order.
    private void objectBinding(Scope scope, Statements body) {
        boolean constant = tag == CONST_OBJECT;
        long token = keyword(constant ? TokenType.CONST : TokenType.LET);
        int line = input.getLineNumber(start);
        int finish = end;
        int open = offsets.index((int) (bits >>> 32));
        int close = offsets.index((int) bits);
        require(start + Token.descLength(token) <= open && open < close && close < finish);
        require(text.charAt(open) == '{' && text.charAt(close - 1) == '}');
        require(frame.stack.size() == 1 && aux > 0 && aux <= (ops.byteSize() - cursor) / IrOp_LAYOUT.byteSize());
        var value = frame.stack.pop();
        require(close < value.getStart() && value.getFinish() <= finish);
        var fields = new PropertyNode[aux];
        int previous = open;
        for (int i = 0; i < fields.length; i++) {
            advance();
            require(tag == OBJECT_BINDING && (aux == 0 || aux == 1) && previous < start && end < close);
            int local = offsets.index((int) (bits >>> 32));
            int localEnd = offsets.index((int) bits);
            require(local < localEnd && localEnd < close);
            require(aux == 1 ? local == start && localEnd == end : end < local && text.indexOf(':', end, local) >= 0);
            var key = identifier(start, end).setIsPropertyName();
            var id = identifier(local, localEnd);
            declare(scope, id, constant ? Symbol.IS_CONST : Symbol.IS_LET);
            int flags = VarNode.IS_DESTRUCTURING | (constant ? VarNode.IS_CONST : VarNode.IS_LET);
            body.items.add(new VarNode(line, token, localEnd, id.setIsDeclaredHere(), null, flags));
            fields[i] = new PropertyNode(key.getToken(), localEnd, key, id, null, null, false, false, false, false);
            previous = localEnd;
        }
        var pattern = new ObjectNode(Token.toDesc(TokenType.LBRACE, open, 1), close, Arrays.asList(fields), false);
        var init = new BinaryNode(Token.recast(token, TokenType.ASSIGN_INIT), pattern, value);
        body.items.add(new ExpressionStatement(line, init.getToken(), finish, init));
    }

    private VarNode defaultExport(Scope scope, Expression expression) {
        require(text.startsWith("export", start) && start < expression.getStart() && expression.getFinish() <= end);
        module.defaultExport(Module.DEFAULT_EXPORT_BINDING_NAME, -1);
        long token = expression.getToken();
        var name = new IdentNode(Token.recast(token, TokenType.IDENT), end, Module.DEFAULT_EXPORT_BINDING_NAME);
        declare(scope, name, Symbol.IS_LET);
        var value = expression instanceof FunctionNode fn && fn.isAnonymous() ? fn.setName(null, Module.DEFAULT_NAME) : expression;
        return new VarNode(input.getLineNumber(start), Token.recast(token, TokenType.LET), end, name, value, VarNode.IS_LET | VarNode.IS_EXPORT);
    }

    // Leaves the decoder on the last descendant. An ordinal is local to this
    // subtree, while published TypeNode.parent indices are program-wide.
    private Range structured(Kind root, String ownerKind) {
        int count = aux;
        require(count > 0 || count == 0 && (tag == AS || tag == SATISFIES || tag == ANGLE));
        require(count <= (ops.byteSize() - cursor) / IrOp_LAYOUT.byteSize());
        var owner = new Range(offsets.index((int) (bits >>> 32)), offsets.index((int) bits));
        require(owner.start() <= start && end <= owner.end());
        if (typeTree == null) {
            typeTree = new IRTypeTree(types, text);
        }
        typeTree.begin(root, new Range(start, end), ownerKind, owner, count);
        for (int i = 0; i < count; i++) {
            advance();
            require(tag == TYPE_NODE && bits == 0);
            typeTree.add(keywordKind, aux, new Range(start, end));
        }
        typeTree.finish();
        return owner;
    }

    private Range annotation(String kind) {
        if (keywordKind == 5) {
            require(text.charAt(start) == ':');
            return structured(Kind.TSTypeAnnotation, kind);
        }
        var owner = new Range(offsets.index((int) (bits >>> 32)), offsets.index((int) bits));
        int keyword = offsets.index(aux);
        require(owner.start() <= start && owner.end() >= end && start < keyword && keyword < end);
        int parent = types.size();
        types.add(new TypeNode("TSTypeAnnotation", new Range(start, end), kind, owner, -1));
        if (keywordKind == 4) {
            require(tag == RETURN_TYPE);
            promiseReturn(kind, owner, parent, keyword, end);
        } else {
            primitive(kind, owner, parent, new Range(keyword, end));
        }
        return owner;
    }

    // The second record supplies spans for the generic arguments and primitive type.
    // Keep the cursor on that record and preserve the typed visitor's preorder indices.
    private void promiseReturn(String kind, Range owner, int parent, int name, int finish) {
        advance();
        require(tag == PROMISE_ARGUMENT && end == finish && start + 2 < end);
        int nameEnd = offsets.index(aux);
        require(nameEnd == name + "Promise".length() && nameEnd <= start && text.startsWith("Promise", name));
        require(text.charAt(start) == '<' && text.charAt(end - 1) == '>');
        var argument = new Range(offsets.index((int) (bits >>> 32)), offsets.index((int) bits));
        require(start < argument.start() && argument.start() < argument.end() && argument.end() < end);
        int reference = types.size();
        types.add(new TypeNode("TSTypeReference", new Range(name, finish), kind, owner, parent));
        types.add(new TypeNode("IdentifierReference", new Range(name, nameEnd), kind, owner, reference));
        int arguments = types.size();
        types.add(new TypeNode("TSTypeParameterInstantiation", new Range(start, end), kind, owner, reference));
        primitive(kind, owner, arguments, argument);
    }

    private void primitive(String kind, Range owner, int parent, Range span) {
        String keywordName = switch (keywordKind) {
            case 0 -> "TSNumberKeyword";
            case 1 -> "TSStringKeyword";
            case 2 -> "TSBooleanKeyword";
            case 3 -> "TSVoidKeyword";
            default -> throw new IllegalStateException("Unknown annotation kind");
        };
        types.add(new TypeNode(keywordName, span, kind, owner, parent));
    }

    private long functionToken() {
        return tag == ASYNC_FUNCTION || tag == ASYNC_FUNCTION_EXPRESSION ? Token.recast(keyword(TokenType.ASYNC), TokenType.FUNCTION) : keyword(TokenType.FUNCTION);
    }

    private IdentNode functionName() {
        var name = identifier(offsets.index(aux), nameEnd());
        boolean async = tag == ASYNC_FUNCTION || tag == ASYNC_FUNCTION_EXPRESSION;
        int prefix = TokenType.FUNCTION.getLength() + (async ? TokenType.ASYNC.getLength() + 1 : 0);
        require(start + prefix < name.getStart() && name.getFinish() < end);
        return name;
    }

    // Consume the header and body, leaving the cursor on the matching CLOSE.
    private VarNode function(Scope parent, int depth) {
        int begin = start;
        int finish = end;
        int line = input.getLineNumber(begin);
        long first = functionToken();
        var name = functionName();
        boolean defaultFunction = parent.isModuleScope() && module.isDefaultFunction(name.getStart());
        boolean lexical = parent.isModuleScope() && !defaultFunction;
        declare(parent, name, lexical ? Symbol.IS_LET | Symbol.IS_BLOCK_FUNCTION_DECLARATION
                        : Symbol.IS_VAR | Symbol.IS_HOISTABLE_DECLARATION | (parent.isGlobalScope() ? Symbol.IS_GLOBAL : 0));
        var fn = functionBody(parent, depth, name, first, defaultFunction);
        return new VarNode(line, first, finish, name, fn, lexical ? VarNode.IS_LET : defaultFunction ? VarNode.IS_EXPORT : 0);
    }

    // Parameter spans include optional markers and annotations. Keep those
    // ranges in the metadata, and only the identifier in the executable IR.
    private int parameterEnd(String kind, int nameEnd, boolean optional) {
        int begin = start;
        int finish = end;
        advance();
        if (tag == PARAMETER_TYPE) {
            require(nameEnd <= start && finish == end && text.charAt(start) == ':');
            if (optional) {
                require(text.indexOf('?', nameEnd, start) >= 0);
            }
            var owner = annotation(kind);
            require(owner.start() == begin && owner.end() == finish);
            advance();
        } else {
            require(optional ? nameEnd < finish && text.charAt(finish - 1) == '?' : nameEnd == finish);
        }
        return finish;
    }

    private FunctionNode functionBody(Scope parent, int depth, IdentNode name, long first, boolean defaultFunction) {
        int begin = start;
        int finish = end;
        int line = input.getLineNumber(begin);
        boolean arrow = tag == ARROW || tag == ASYNC_ARROW;
        boolean expression = tag == FUNCTION_EXPRESSION || tag == ASYNC_FUNCTION_EXPRESSION;
        var outer = frame;
        int kind = name == null ? FunctionNode.IS_ANONYMOUS : 0;
        if (arrow) {
            kind |= FunctionNode.IS_ARROW;
        } else if (!expression) {
            kind |= FunctionNode.IS_DECLARED | (defaultFunction ? 0 : FunctionNode.IS_STATEMENT);
        }
        if (tag == ASYNC_FUNCTION || tag == ASYNC_ARROW || tag == ASYNC_FUNCTION_EXPRESSION) {
            kind |= FunctionNode.IS_ASYNC;
        }
        frame = new Frame(kind | (outer.flags & FunctionNode.IS_STRICT));
        var scope = Scope.createFunctionBody(parent, frame.flags, true);
        var parameters = new ArrayList<IdentNode>();
        frame.self = expression ? name : null;
        int previous = name == null ? begin + Token.descLength(first) : name.getFinish();
        if (arrow) {
            previous = begin - 1;
        }
        if (tag == ASYNC_ARROW) {
            previous = begin + TokenType.ASYNC.getLength() - 1;
        }
        advance();
        if (tag == TYPE_PARAMETERS) {
            require((arrow ? start > previous : start >= previous) && end < finish);
            previous = end;
            var owner = structured(Kind.TSTypeParameterDeclaration, arrow ? "ArrowFunctionExpression" : "Function");
            require(owner.start() == begin && owner.end() == finish);
            advance();
        }
        if (tag == THIS_PARAMETER) {
            require(!arrow && aux == 0 && bits == 0 && start > previous && end < finish);
            require(text.indexOf('(', previous, start) >= 0);
            int receiverEnd = start + Token.descLength(keyword(TokenType.THIS));
            previous = parameterEnd("TSThisParameter", receiverEnd, false);
        }
        while (tag == PARAMETER) {
            require(bits == 0 || bits == 1);
            var id = identifier(start, offsets.index(aux));
            require(start > previous && id.getFinish() <= end && end < finish);
            declare(scope, id, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(id);
            previous = parameterEnd("FormalParameter", id.getFinish(), bits == 1);
        }
        if (tag == RETURN_TYPE) {
            require(start > previous);
            previous = end;
            var owner = annotation(arrow ? "ArrowFunctionExpression" : "Function");
            require(owner.start() == begin && owner.end() == finish);
            advance();
        }
        require(start >= previous && end == finish && aux == parameters.size());
        int open = start;
        Block body;
        long last;
        if (arrow && tag == CONCISE) {
            advance();
            operands(scope, depth + 1, open, finish);
            require(tag == EXPR_END && start == open && end == finish && frame.stack.size() == 1);
            var expr = frame.stack.pop();
            require(expr.getStart() == open && expr.getFinish() == finish);
            scope.close();
            var ret = new ReturnNode(line, expr.getToken(), finish, expr);
            body = new Block(Token.toDesc(TokenType.ARROW, open, finish - open), finish, Block.IS_BODY, scope, List.of(ret));
            last = Token.toDesc(TokenType.EOF, finish, 0);
        } else {
            require(tag == BODY);
            checkBraces();
            advance();
            var inner = statements(scope, depth + 1, open + 1, finish - 1, false);
            body = new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, Block.IS_BODY, scope, inner.items);
            frame.flags |= inner.functionFlags();
            last = Token.toDesc(TokenType.RBRACE, finish - 1, 1);
        }
        int flags = frame.flags;
        frame = outer;
        frame.flags |= FunctionNode.HAS_CLOSURES;
        if (arrow) {
            frame.flags |= flags & FunctionNode.USES_THIS;
        }
        return new FunctionNode(source, line, body.getToken(), finish, first, last, name, name == null ? Strings.EMPTY_STRING : name.getNameTS(),
                        parameters.size(), parameters.size(), parameters, flags, body, null, null, arrow ? ARROW_NAME : null);
    }

    // Reuse the parser's transparent grouping range. Keeping the original
    // expression preserves reference identity for calls, including obj.f!(),
    // and leaves the inner source range available to function reflection.
    private void postfixAssertion() {
        var value = frame.stack.peek();
        require(value != null);
        if (tag == NON_NULL) {
            require(aux == 0 && bits == 0 && start == value.getStart() && value.getFinish() < end);
            require(text.charAt(end - 1) == '!');
            value.makeParenthesized(start, end);
            return;
        }
        boolean as = tag == AS;
        int typeStart = start;
        int typeEnd = end;
        var owner = structured(Kind.assertedType(keywordKind), as ? "TSAsExpression" : "TSSatisfiesExpression");
        require(owner.start() == value.getStart() && owner.end() == typeEnd && value.getFinish() < typeStart);
        require(text.indexOf(as ? "as" : "satisfies", value.getFinish(), typeStart) >= 0);
        value.makeParenthesized(owner.start(), typeEnd);
    }

    // Decode the type first, then consume exactly one expression up to the
    // matching end marker. This preserves Oxc preorder for <A>(x as B).
    private void angleAssertion(Scope scope, int depth) {
        require(depth < 128);
        int typeStart = start;
        int typeEnd = end;
        var owner = structured(Kind.assertedType(keywordKind), "TSTypeAssertion");
        require(owner.start() < typeStart && text.charAt(owner.start()) == '<' && typeEnd < owner.end());
        var stack = frame.stack;
        int size = stack.size();
        advance();
        while (tag != END_ANGLE) {
            require(start > typeEnd && end <= owner.end() && operand(scope, depth + 1));
            advance();
        }
        require(aux == 0 && bits == 0 && start == owner.start() && end == owner.end() && stack.size() == size + 1);
        var value = stack.element();
        require(value.getFinish() == end && typeEnd < value.getStart() && text.indexOf('>', typeEnd, value.getStart()) >= 0);
        value.makeParenthesized(start, end);
    }

    private boolean operand(Scope scope, int depth) {
        var stack = frame.stack;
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
            case AS, SATISFIES, NON_NULL -> postfixAssertion();
            case ANGLE -> angleAssertion(scope, depth);
            case AWAIT -> {
                require(aux == 0 && bits == 0 && !stack.isEmpty());
                var value = stack.pop();
                long token = keyword(TokenType.AWAIT);
                require(start + Token.descLength(token) <= value.getStart() && end == value.getFinish());
                // Only a module's own frame can acquire async status through await.
                if ((frame.flags & FunctionNode.IS_MODULE) != 0) {
                    frame.flags |= FunctionNode.IS_ASYNC;
                }
                require((frame.flags & FunctionNode.IS_ASYNC) != 0);
                stack.push(new UnaryNode(token, value));
            }
            case IMPORT_META -> {
                require(module != null && aux == 0 && bits == 0 && end - start >= 11 && text.startsWith("import", start) && text.startsWith("meta", end - 4));
                stack.push(new IdentNode(keyword(TokenType.IMPORT), end, IMPORT_META_NAME).setIsImportMeta());
            }
            case LITERAL -> {
                if (aux == 4) {
                    frame.flags |= FunctionNode.USES_THIS;
                    scope.addIdentifierReference("this");
                }
                stack.push(IRExpressions.literal(text, start, end, aux));
            }
            case BINARY -> {
                require(stack.size() >= 2);
                var right = stack.pop();
                stack.push(IRExpressions.binary(text, start, end, aux, stack.pop(), right));
            }
            case UNARY -> {
                require(!stack.isEmpty());
                stack.push(IRExpressions.unary(text, start, end, aux, bits, stack.pop()));
            }
            case CHOICE -> stack.push(IRExpressions.conditional(text, start, end, stack));
            case KEY -> stack.push(identifier(start, end).setIsPropertyName());
            case OBJECT -> stack.push(IRExpressions.object(text, start, end, aux, stack));
            case ARRAY -> stack.push(IRExpressions.array(text, start, end, aux, stack));
            case PROPERTY -> {
                int key = offsets.index(aux);
                require(!stack.isEmpty() && stack.element().getStart() == start && stack.element().getFinish() < key && key < end);
                var base = stack.pop();
                stack.push(new AccessNode(base.getToken(), end, base, name(key, end)));
            }
            case INDEX -> {
                require(stack.size() >= 2 && text.charAt(end - 1) == ']');
                var index = stack.pop();
                var base = stack.pop();
                require(base.getStart() == start && base.getFinish() < index.getStart() && index.getFinish() < end);
                stack.push(new IndexNode(base.getToken(), end, base, index));
            }
            case TEMPLATE_PART -> {
                int left = start;
                int right = end;
                stack.push(IRTemplates.part(text, left, right, aux, bits, () -> {
                    advance();
                    require(tag == TEMPLATE_PART && aux == 4 && start == left && end == right);
                    return bits;
                }));
            }
            case TEMPLATE -> stack.push(IRTemplates.template(text, start, end, aux, bits, stack));
            case FUNCTION_EXPRESSION, ASYNC_FUNCTION_EXPRESSION -> {
                long first = functionToken();
                var name = aux == 0 && bits == 0 ? null : functionName();
                stack.push(functionBody(scope, depth, name, first, false));
            }
            case ARROW, ASYNC_ARROW -> {
                require(aux == 0 && bits == 0);
                long first = tag == ASYNC_ARROW ? Token.recast(keyword(TokenType.ASYNC), TokenType.ARROW) : Token.toDesc(TokenType.ARROW, start, 1);
                stack.push(functionBody(scope, depth, null, first, false));
            }
            case TYPE_ARGUMENTS, NEW_TYPE_ARGUMENTS -> genericCall(scope, depth);
            case CALL, NEW, DYNAMIC_IMPORT -> call(-1);
            default -> {
                return false;
            }
        }
        return true;
    }

    // The type arguments occur after the callee and before the value arguments.
    // Consume through the owning CALL or NEW so a malformed record cannot associate
    // the types with a different invocation or leave a standalone instantiation.
    private void genericCall(Scope scope, int depth) {
        var stack = frame.stack;
        int size = stack.size();
        require(depth < 128 && size > 0 && stack.element().getFinish() <= start);
        var callee = stack.element();
        boolean constructor = tag == NEW_TYPE_ARGUMENTS;
        int invocation = constructor ? NEW : CALL;
        int argumentsEnd = end;
        var owner = structured(Kind.TSTypeParameterInstantiation, constructor ? "NewExpression" : "CallExpression");
        require(constructor ? owner.start() + TokenType.NEW.getLength() <= callee.getStart() : owner.start() == callee.getStart());
        advance();
        while (tag != invocation || start != owner.start() || end != owner.end()) {
            require(start >= argumentsEnd && end < owner.end() && operand(scope, depth + 1));
            advance();
        }
        require(aux == stack.size() - size);
        call(argumentsEnd);
    }

    private void call(int typeArgumentsEnd) {
        var stack = frame.stack;
        boolean dynamic = tag == DYNAMIC_IMPORT;
        require(bits == 0 && (!dynamic || text.charAt(end - 1) == ')'));
        require(dynamic ? (aux == 1 || aux == 2) && aux <= stack.size() : aux >= 0 && aux < stack.size());
        var args = new Expression[aux];
        int next = end - 1;
        for (int i = aux - 1; i >= 0; i--) {
            var arg = stack.pop();
            require(arg.getFinish() <= next);
            next = arg.getStart();
            args[i] = arg;
        }
        if (dynamic) {
            long token = keyword(TokenType.IMPORT);
            int nameEnd = start + Token.descLength(token);
            require(nameEnd < next);
            needsImportAttributes |= aux == 2 || trailingImportComma(args[0].getFinish());
            var callee = new IdentNode(token, nameEnd, TokenType.IMPORT.getNameTS());
            stack.push(CallNode.forImport(input.getLineNumber(start), token, start, end, callee, Arrays.asList(args), Module.ImportPhase.Evaluation));
        } else {
            var callee = stack.pop();
            int targetEnd = typeArgumentsEnd < 0 ? callee.getFinish() : typeArgumentsEnd;
            require(callee.getFinish() <= targetEnd);
            // Only a constructor may omit parentheses, including "new C<T>".
            if (tag != NEW || aux != 0 || targetEnd != end) {
                require(targetEnd < next && text.charAt(end - 1) == ')' && text.indexOf('(', targetEnd, next) >= 0);
            }
            if (tag == NEW) {
                long token = keyword(TokenType.NEW);
                int keywordEnd = start + Token.descLength(token);
                require(keywordEnd <= callee.getStart());
                require(keywordEnd < callee.getStart() || !IdentUtils.isIdentifierPart(text.codePointAt(keywordEnd)));
                // Match Parser.newExpression, including its line at the start of the constructor.
                var call = CallNode.forNew(input.getLineNumber(callee.getStart()), token, start, end, callee, Arrays.asList(args));
                stack.push(new UnaryNode(token, call));
            } else {
                require(callee.getStart() == start);
                stack.push(CallNode.forCall(input.getLineNumber(start), callee.getToken(), start, end, callee, Arrays.asList(args)));
            }
        }
    }

    // With import attributes disabled, GraalJS also rejects a trailing comma after one
    // argument. Oxc omits that token from its AST. Ignore commas within comments.
    private boolean trailingImportComma(int from) {
        for (int i = from; i < end - 1; i++) {
            if (text.charAt(i) == ',') {
                return true;
            }
            if (text.startsWith("/*", i)) {
                int close = text.indexOf("*/", i + 2);
                require(close >= 0 && close + 2 < end);
                i = close + 1;
            } else if (text.startsWith("//", i)) {
                while (i < end - 1 && "\r\n\u2028\u2029".indexOf(text.charAt(i)) < 0) {
                    i++;
                }
            }
        }
        return false;
    }
}
