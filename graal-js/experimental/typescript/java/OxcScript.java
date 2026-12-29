package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.AccessNode;
import com.oracle.js.parser.ir.BinaryNode;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.EmptyNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ExpressionStatement;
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
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.parser.GraalJSParserHelper;
import com.oracle.truffle.js.runtime.Strings;

/** Translate a checked, borrowed Oxc script straight into the existing GraalJS parser IR. */
final class OxcScript {
    private static final TruffleString IMPORT_META_NAME = Strings.constant("import.meta");
    static final int MAX_DEPTH = 128;

    static TypeScriptSyntaxError unsupported() {
        return new TypeScriptSyntaxError("Unsupported TypeScript syntax");
    }

    static final class Frame {
        int flags;
        int loopDepth;
        IdentNode self;

        Frame(int flags) {
            this.flags = flags;
        }
    }

    Frame frame = new Frame(FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS);
    private OxcModules module;
    boolean needsImportAttributes;

    final Source input;
    final String text;
    final com.oracle.js.parser.Source source;
    final OxcMemory memory;
    final MemorySegment code;
    final TypeScript.Offsets offsets;
    private final OxcNames names;

    OxcScript(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory, MemorySegment code) {
        this(input, text, offsets, memory, code, new OxcNames());
    }

    OxcScript(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory, MemorySegment code, OxcNames names) {
        this.names = names;
        this.input = input;
        this.text = text;
        this.offsets = offsets;
        this.memory = memory;
        this.code = code;
        this.source = com.oracle.js.parser.Source.sourceFor(input.getName(), text);
    }

    OxcProgram program(long root, MemorySegment facts, MemorySegment unused, boolean esm, boolean commonJS, boolean verbatim) {
        memory.check(root, Program.SIZE, Program.ALIGN);
        if (memory.length(root + Program.directives) != 0) {
            throw unsupported();
        }
        long statements = root + Program.body;
        var scope = esm ? Scope.createModule() : Scope.createGlobal();
        if (esm) {
            frame.flags = FunctionNode.IS_MODULE | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS | FunctionNode.IS_STRICT | FunctionNode.IS_GENERATOR;
            module = new OxcModules(this, unused);
        }
        long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
        boolean wrap = commonJS && !esm;
        var body = wrap ? commonJSBody(scope, token, statements) : statements(scope, statements, 0);
        int flags = Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY | (esm ? Block.IS_MODULE_BODY : 0);
        var block = new Block(token, text.length(), flags, scope, body.items);
        var function = new FunctionNode(source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                        null, Strings.EMPTY_STRING, 0, 0, List.of(), frame.flags | body.functionFlags(), block, null,
                        esm ? module.finish(scope) : null, Strings.fromJavaString(esm ? GraalJSParserHelper.COLON_MODULE : input.getName()));
        return new OxcProgram(function, OxcTypes.detach(offsets, facts), wrap, needsImportAttributes, verbatim);
    }

    /** Synthesize the CommonJS wrapper in IR. Guest spans stay relative to the original file. */
    private Statements commonJSBody(Scope parent, long token, long vec) {
        var outer = frame;
        frame = new Frame(FunctionNode.IS_ANONYMOUS);
        var scope = Scope.createFunctionBody(parent, frame.flags, true);
        var parameters = new ArrayList<IdentNode>(CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS.size());
        for (String key : CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS) {
            var param = new IdentNode(Token.toDesc(TokenType.IDENT, 0, 0), 0, key, Strings.fromJavaString(key));
            declare(scope, param, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(param);
        }
        int finish = text.length();
        var statements = statements(scope, vec, 0);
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

    int start(long span) {
        return offsets.index(memory.i32(span + Span.start));
    }

    int end(long span) {
        return offsets.index(memory.i32(span + Span.end));
    }

    // The generator checks the common span and name offsets of IdentifierName,
    // BindingIdentifier and IdentifierReference against the selected Oxc fork.
    private int intern(long node, int start, int end) {
        return names.intern(text, start, end, memory.i32(node + IdentifierName.name + Ident.hash));
    }

    TruffleString name(long node) {
        long span = memory.i64(node);
        return names.value(intern(node, offsets.index((int) span), offsets.index((int) (span >>> 32))));
    }

    IdentNode identifier(long node) {
        long span = memory.i64(node);
        return identifier(node, offsets.index((int) span), offsets.index((int) (span >>> 32)));
    }

    private IdentNode identifier(long node, int start, int end) {
        int slot = intern(node, start, end);
        String name = names.spelling(slot);
        if ("arguments".equals(name) || "eval".equals(name)) {
            throw unsupported();
        }
        return new IdentNode(Token.toDesc(TokenType.IDENT, start, end - start), end, name, names.value(slot));
    }

    static final class Statements {
        final ArrayList<com.oracle.js.parser.ir.Statement> items = new ArrayList<>();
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

    static void declare(Scope scope, IdentNode id, int flags) {
        if (scope.hasSymbol(id.getName())) {
            throw new TypeScriptSyntaxError("Duplicate declaration of " + id.getName());
        }
        scope.putSymbol(Symbol.forIdentifier(id, flags));
    }

    Statements statements(Scope scope, long vec, int depth) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        var body = new Statements();
        int length = memory.length(vec);
        long entry = memory.elements(vec, length, Statement.SIZE, Statement.ALIGN);
        if (scope.isModuleScope()) {
            module.header(scope, entry, length);
        }
        for (int i = 0; i < length; i++, entry += Statement.SIZE) {
            statement(scope, memory.u8(entry), memory.i64(entry + Statement.PAYLOAD), depth, body);
        }
        if (scope.isFunctionBodyScope() && (frame.flags & (FunctionNode.IS_PROGRAM | FunctionNode.IS_ARROW | FunctionNode.USES_THIS)) == FunctionNode.USES_THIS) {
            scope.putSymbol(new Symbol(TokenType.THIS.getNameTS(), Symbol.IS_VAR | Symbol.IS_THIS | Symbol.HAS_BEEN_DECLARED));
        }
        // A named function expression binds its own name only inside the function.
        // Parameters and local declarations can shadow it, just as in ParserContextFunctionNode.
        if (scope.isFunctionBodyScope() && frame.self != null && !scope.hasSymbol(frame.self.getName())) {
            scope.putSymbol(Symbol.forIdentifier(frame.self, Symbol.IS_VAR | Symbol.IS_FUNCTION_SELF | Symbol.HAS_BEEN_DECLARED));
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

    void statement(Scope scope, int tag, long node, int depth, Statements body) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        switch (tag) {
            case Statement.TSTypeAliasDeclaration, Statement.TSInterfaceDeclaration -> {
                // Retained by the same Oxc visitor as typed stripping.
            }
            case Statement.VariableDeclaration -> binding(scope, node, depth, body);
            case Statement.FunctionDeclaration -> body.declare(OxcFunctions.declaration(this, scope, node, depth, false));
            case Statement.EmptyStatement -> {
                int start = start(node);
                body.items.add(new EmptyNode(input.getLineNumber(start), Token.toDesc(TokenType.SEMICOLON, start, 1), end(node)));
            }
            case Statement.ExpressionStatement -> {
                var expr = expression(scope, node + OxcLayout.ExpressionStatement.expression, depth);
                int start = start(node);
                int end = end(node);
                require(expr.getStart() == start && expr.getFinish() <= end);
                long token = Token.toDesc(Token.descType(expr.getToken()), start, end - start);
                body.items.add(new ExpressionStatement(input.getLineNumber(start), token, end, expr));
            }
            case Statement.ReturnStatement -> {
                if ((frame.flags & FunctionNode.IS_PROGRAM) != 0) {
                    throw unsupported();
                }
                long argument = node + ReturnStatement.argument;
                int start = start(node);
                var value = memory.u8(argument) == OxcLayout.Expression.NONE ? null : expression(scope, argument, depth);
                body.items.add(new ReturnNode(input.getLineNumber(start), Token.toDesc(TokenType.RETURN, start, 6), end(node), value));
            }
            default -> {
                if (tag >= Statement.ImportDeclaration && (scope.isModuleScope() && module.statement(scope, tag, node, depth, body) ||
                                module == null && OxcModules.erased(this, tag, node))) {
                    return;
                }
                body.items.add(OxcFlow.statement(this, scope, tag, node, depth));
            }
        }
    }

    VarNode binding(Scope scope, long node, int depth) {
        return binding(scope, node, depth, null);
    }

    private VarNode binding(Scope scope, long node, int depth, Statements body) {
        int kind = memory.u8(node + VariableDeclaration.kind);
        boolean constant = kind == VariableDeclarationKind.Const;
        long declarations = node + VariableDeclaration.declarations;
        if ((!constant && kind != VariableDeclarationKind.Let) || memory.u8(node + VariableDeclaration.declare) != 0 || memory.length(declarations) != 1) {
            throw unsupported();
        }
        long declaration = memory.elements(declarations, 1, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
        long pattern = declaration + VariableDeclarator.id;
        if (memory.u8(declaration + VariableDeclarator.definite) != 0) {
            throw unsupported();
        }
        long init = declaration + VariableDeclarator.init;
        var value = memory.u8(init) == OxcLayout.Expression.NONE ? null : expression(scope, init, depth);
        require(!constant || value != null);
        int start = start(node);
        long token = Token.toDesc(constant ? TokenType.CONST : TokenType.LET, start, constant ? 5 : 3);
        int line = input.getLineNumber(start);
        long binding = memory.i64(pattern + BindingPattern.PAYLOAD);
        int symbol = constant ? Symbol.IS_CONST : Symbol.IS_LET;
        int flags = constant ? VarNode.IS_CONST : VarNode.IS_LET;
        if (memory.u8(pattern) == BindingPattern.BindingIdentifier) {
            var name = identifier(binding);
            declare(scope, name, symbol);
            var variable = new VarNode(line, token, end(node), name.setIsDeclaredHere(), OxcExpressions.inferName(name, value), flags);
            if (body != null) {
                body.items.add(variable);
            }
            return variable;
        }
        if (body == null || memory.u8(pattern) != BindingPattern.ObjectPattern || memory.i64(binding + ObjectPattern.rest) != 0 || value == null) {
            throw unsupported();
        }
        long properties = binding + ObjectPattern.properties;
        int count = memory.length(properties);
        if (count == 0) {
            throw unsupported();
        }
        long entry = memory.elements(properties, count, BindingProperty.SIZE, BindingProperty.ALIGN);
        var fields = new PropertyNode[count];
        for (int i = 0; i < fields.length; i++, entry += BindingProperty.SIZE) {
            long key = entry + BindingProperty.key;
            long local = entry + BindingProperty.value;
            if (memory.u8(key) != PropertyKey.StaticIdentifier || memory.u8(local) != BindingPattern.BindingIdentifier) {
                throw unsupported();
            }
            var property = identifier(memory.i64(key + PropertyKey.PAYLOAD)).setIsPropertyName();
            var id = identifier(memory.i64(local + BindingPattern.PAYLOAD));
            declare(scope, id, symbol);
            body.items.add(new VarNode(line, token, id.getFinish(), id.setIsDeclaredHere(), null, flags | VarNode.IS_DESTRUCTURING));
            fields[i] = new PropertyNode(property.getToken(), id.getFinish(), property, id, null, null, false, false, false, false);
        }
        var object = new ObjectNode(Token.toDesc(TokenType.LBRACE, start(binding), 1), end(binding), Arrays.asList(fields), false);
        var assignment = new BinaryNode(Token.recast(token, TokenType.ASSIGN_INIT), object, value);
        body.items.add(new ExpressionStatement(line, assignment.getToken(), end(node), assignment));
        return null;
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
            case OxcLayout.Expression.NumericLiteral -> OxcExpressions.number(start, end, memory.f64(node + NumericLiteral.value));
            case OxcLayout.Expression.Identifier -> reference(scope, identifier(node, start, end));
            case OxcLayout.Expression.BooleanLiteral -> {
                boolean value = memory.u8(node + BooleanLiteral.value) != 0;
                yield LiteralNode.newInstance(Token.toDesc(value ? TokenType.TRUE : TokenType.FALSE, start, end - start), end, value);
            }
            case OxcLayout.Expression.NullLiteral -> LiteralNode.newInstance(Token.toDesc(TokenType.NULL, start, 4), end);
            case OxcLayout.Expression.StringLiteral -> OxcLiterals.string(this, node, start, end);
            case OxcLayout.Expression.TemplateLiteral -> OxcLiterals.template(this, scope, node, depth);
            case OxcLayout.Expression.ThisExpression -> {
                frame.flags |= FunctionNode.USES_THIS;
                scope.addIdentifierReference("this");
                yield new IdentNode(Token.toDesc(TokenType.THIS, start, 4), end, TokenType.THIS.getNameTS()).setIsThis();
            }
            case OxcLayout.Expression.FunctionExpression, OxcLayout.Expression.ArrowFunctionExpression ->
                OxcFunctions.expression(this, scope, node, depth, tag == OxcLayout.Expression.ArrowFunctionExpression);
            case OxcLayout.Expression.ConditionalExpression -> {
                var test = expression(scope, node + ConditionalExpression.test, depth + 1);
                var yes = expression(scope, node + ConditionalExpression.consequent, depth + 1);
                var no = expression(scope, node + ConditionalExpression.alternate, depth + 1);
                yield OxcExpressions.conditional(operatorPosition(TokenType.TERNARY, test, yes), test, yes, no);
            }
            case OxcLayout.Expression.AwaitExpression -> {
                if ((frame.flags & FunctionNode.IS_MODULE) != 0) {
                    frame.flags |= FunctionNode.IS_ASYNC;
                }
                if ((frame.flags & FunctionNode.IS_ASYNC) == 0) {
                    throw unsupported();
                }
                yield new UnaryNode(Token.toDesc(TokenType.AWAIT, start, 5), expression(scope, node + AwaitExpression.argument, depth + 1));
            }
            case OxcLayout.Expression.ImportMeta -> {
                if (module == null) {
                    throw unsupported();
                }
                yield new IdentNode(Token.toDesc(TokenType.IMPORT, start, 6), end, IMPORT_META_NAME).setIsImportMeta();
            }
            case OxcLayout.Expression.ImportExpression -> {
                if (memory.u8(node + ImportExpression.phase) != ImportPhase.NONE) {
                    throw unsupported();
                }
                var specifier = expression(scope, node + ImportExpression.source, depth + 1);
                long options = node + ImportExpression.options;
                boolean attributes = memory.u8(options) != OxcLayout.Expression.NONE;
                needsImportAttributes |= attributes || trailingImportComma(specifier.getFinish(), end);
                var args = attributes ? List.of(specifier, expression(scope, options, depth + 1)) : List.of(specifier);
                long token = Token.toDesc(TokenType.IMPORT, start, 6);
                var callee = new IdentNode(token, start + 6, TokenType.IMPORT.getNameTS());
                yield CallNode.forImport(input.getLineNumber(start), token, start, end, callee, args, com.oracle.js.parser.ir.Module.ImportPhase.Evaluation);
            }
            case OxcLayout.Expression.NewExpression -> {
                var callee = expression(scope, node + NewExpression.callee, depth + 1);
                var args = arguments(scope, node + NewExpression.arguments, depth);
                long token = Token.toDesc(TokenType.NEW, start, 3);
                var call = CallNode.forNew(input.getLineNumber(callee.getStart()), token, start, end, callee, args);
                yield new UnaryNode(token, call);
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
                if (memory.u8(node + AssignmentExpression.operator) != AssignmentOperator.Assign) {
                    throw unsupported();
                }
                var target = switch (memory.u8(left)) {
                    case AssignmentTarget.AssignmentTargetIdentifier -> reference(scope, identifier(memory.i64(left + AssignmentTarget.PAYLOAD)));
                    // Oxc inherits the member variants from Expression with their original discriminants.
                    case AssignmentTarget.StaticMemberExpression, AssignmentTarget.ComputedMemberExpression -> expression(scope, left, depth + 1);
                    default -> throw unsupported();
                };
                yield binary(TokenType.ASSIGN, target, expression(scope, node + AssignmentExpression.right, depth + 1));
            }
            case OxcLayout.Expression.UpdateExpression -> {
                long argument = node + UpdateExpression.argument;
                if (memory.u8(argument) != SimpleAssignmentTarget.AssignmentTargetIdentifier) {
                    throw unsupported();
                }
                var id = reference(scope, identifier(memory.i64(argument + SimpleAssignmentTarget.PAYLOAD)));
                boolean prefix = memory.u8(node + UpdateExpression.prefix) != 0;
                var op = switch (memory.u8(node + UpdateExpression.operator)) {
                    case UpdateOperator.Increment -> prefix ? TokenType.INCPREFIX : TokenType.INCPOSTFIX;
                    case UpdateOperator.Decrement -> prefix ? TokenType.DECPREFIX : TokenType.DECPOSTFIX;
                    default -> throw OxcMemory.malformed();
                };
                yield new UnaryNode(Token.toDesc(op, prefix ? start : end - 2, 2), start, end, id);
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
                yield new AccessNode(base.getToken(), end, base, name(node + StaticMemberExpression.property));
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
                var args = arguments(scope, node + CallExpression.arguments, depth);
                yield CallNode.forCall(input.getLineNumber(start), callee.getToken(), start, end, callee, args);
            }
            case OxcLayout.Expression.ArrayExpression -> {
                long vec = node + ArrayExpression.elements;
                int count = memory.length(vec);
                long entry = memory.elements(vec, count, ArrayExpressionElement.SIZE, ArrayExpressionElement.ALIGN);
                var values = expressions(scope, entry, count, ArrayExpressionElement.SIZE, depth);
                yield LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, start, 1), end, values);
            }
            case OxcLayout.Expression.ObjectExpression -> object(scope, node, start, end, depth);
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
        return OxcExpressions.binary(op, operatorPosition(op, left, right), left, right);
    }

    private int operatorPosition(TokenType op, Expression left, Expression right) {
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
        return pos;
    }

    private List<Expression> arguments(Scope scope, long vec, int depth) {
        int count = memory.length(vec);
        long entry = memory.elements(vec, count, Argument.SIZE, Argument.ALIGN);
        return switch (count) {
            case 0 -> List.of();
            case 1 -> List.of(expression(scope, entry, depth + 1));
            case 2 -> List.of(expression(scope, entry, depth + 1), expression(scope, entry + Argument.SIZE, depth + 1));
            default -> List.of(expressions(scope, entry, count, Argument.SIZE, depth));
        };
    }

    private Expression[] expressions(Scope scope, long entry, int count, int size, int depth) {
        var values = new Expression[count];
        for (int i = 0; i < values.length; i++, entry += size) {
            values[i] = expression(scope, entry, depth + 1);
        }
        return values;
    }

    private ObjectNode object(Scope scope, long node, int start, int end, int depth) {
        long vec = node + ObjectExpression.properties;
        int count = memory.length(vec);
        long entry = memory.elements(vec, count, ObjectPropertyKind.SIZE, ObjectPropertyKind.ALIGN);
        List<PropertyNode> fields;
        if (count == 0) {
            fields = List.of();
        } else if (count == 1) {
            fields = List.of(property(scope, entry, depth));
        } else {
            fields = new ArrayList<>(count);
            for (int i = 0; i < count; i++, entry += ObjectPropertyKind.SIZE) {
                fields.add(property(scope, entry, depth));
            }
        }
        return new ObjectNode(Token.toDesc(TokenType.LBRACE, start, 1), end, fields, false);
    }

    private PropertyNode property(Scope scope, long entry, int depth) {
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
        return new PropertyNode(id.getToken(), value.getFinish(), id, OxcExpressions.inferName(id, value), null, null, false, false, false, false);
    }

    // With import attributes disabled, GraalJS also rejects a trailing comma after one
    // argument. Oxc omits that token from its AST. Ignore commas within comments.
    private boolean trailingImportComma(int from, int end) {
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
