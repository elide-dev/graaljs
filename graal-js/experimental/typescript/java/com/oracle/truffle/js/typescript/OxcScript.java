package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Lexer.RegexToken;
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
import com.oracle.js.parser.ir.OptionalExpression;
import com.oracle.js.parser.ir.PropertyNode;
import com.oracle.js.parser.ir.ReturnNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.TypeHint;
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
        int switchDepth;
        Frame nonArrow = this;
        TypeHint returnHint = TypeHint.NONE;
        OxcClasses.@Nullable ParameterProperties properties;
        @Nullable IdentNode self;
        @Nullable ArrayList<OxcFunctions.BlockFunction> blockFunctions;

        Frame(int flags) {
            this.flags = flags;
        }

        // Match ParserContextFunctionNode.propagateFlagsToParent. Nested eval
        // keeps enclosing lexical environments available to the JS evaluator.
        void finishChild(Frame child) {
            flags |= FunctionNode.HAS_CLOSURES;
            if ((child.flags & (FunctionNode.HAS_EVAL | FunctionNode.HAS_NESTED_EVAL)) != 0) {
                flags |= FunctionNode.HAS_NESTED_EVAL | FunctionNode.HAS_SCOPE_BLOCK;
            }
            if ((child.flags & FunctionNode.IS_ARROW) != 0) {
                flags |= child.flags & (FunctionNode.USES_THIS | FunctionNode.USES_ARGUMENTS);
                if ((child.flags & (FunctionNode.HAS_EVAL | FunctionNode.HAS_ARROW_EVAL)) != 0) {
                    // Direct eval can be the only use of the enclosing arguments object.
                    // Keep it live through nested arrows as for a lexical identifier use.
                    flags |= FunctionNode.HAS_ARROW_EVAL | FunctionNode.USES_ARGUMENTS;
                }
            }
        }
    }

    Frame frame = new Frame(FunctionNode.IS_SCRIPT | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS);
    private @Nullable OxcModules module;
    @Nullable OxcEnums enums;
    @Nullable OxcNamespaces namespace;
    MemorySegment links = MemorySegment.NULL;
    MemorySegment unusedImports = MemorySegment.NULL;
    private @Nullable ArrayList<RegexToken> regexes;
    boolean needsImportAttributes;
    boolean needsExplicitResourceManagement;

    final Source input;
    final String text;
    final com.oracle.js.parser.Source source;
    final OxcMemory memory;
    final MemorySegment code;
    final TypeScript.Offsets offsets;
    final OxcProgram.Options options;
    private final OxcNames names;

    OxcScript(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory, MemorySegment code) {
        this(input, text, offsets, memory, code, new OxcNames(), new OxcProgram.Options(false, com.oracle.truffle.js.runtime.JSConfig.AnnexB, null, false));
    }

    OxcScript(Source input, String text, TypeScript.Offsets offsets, OxcMemory memory, MemorySegment code, OxcNames names, OxcProgram.Options options) {
        this.options = options;
        this.names = names;
        this.input = input;
        this.text = text;
        this.offsets = offsets;
        this.memory = memory;
        this.code = code;
        this.source = com.oracle.js.parser.Source.sourceFor(input.getName(), text);
    }

    OxcProgram program(long root, MemorySegment facts, MemorySegment unused, boolean esm, boolean commonJS) {
        memory.check(root, Program.SIZE, Program.ALIGN);
        unusedImports = unused;
        long directives = root + Program.directives;
        if (strict(directives)) {
            frame.flags |= FunctionNode.IS_STRICT;
        }
        long statements = root + Program.body;
        var scope = esm ? Scope.createModule() : Scope.createGlobal();
        if (esm) {
            frame.flags = FunctionNode.IS_MODULE | FunctionNode.IS_PROGRAM | FunctionNode.IS_ANONYMOUS | FunctionNode.IS_STRICT | FunctionNode.IS_GENERATOR;
            module = new OxcModules(this, unused, scope);
        }
        long token = Token.toDesc(TokenType.FUNCTION, 0, text.length());
        boolean wrap = commonJS && !esm;
        var body = wrap ? commonJSBody(scope, token, statements, directives) : statements(scope, statements, 0, directives);
        int flags = Block.NEEDS_SCOPE | Block.IS_SYNTHETIC | Block.IS_BODY | (esm ? Block.IS_MODULE_BODY : 0);
        var block = new Block(token, text.length(), flags | body.blockFlags, scope, body.items);
        var function = new FunctionNode(source, 1, token, text.length(), token, Token.toDesc(TokenType.EOF, text.length(), 0),
                        null, Strings.EMPTY_STRING, 0, 0, List.of(), frame.flags | body.functionFlags(), block, null,
                        module == null ? null : module.finish(scope), Strings.fromJavaString(esm ? GraalJSParserHelper.COLON_MODULE : input.getName()));
        return new OxcProgram(function, OxcTypes.detach(offsets, facts), wrap, needsImportAttributes, needsExplicitResourceManagement, options,
                        regexes == null ? List.of() : List.copyOf(regexes));
    }

    /** Synthesize the CommonJS wrapper in IR. Guest spans stay relative to the original file. */
    private Statements commonJSBody(Scope parent, long token, long vec, long directives) {
        var outer = frame;
        frame = new Frame(FunctionNode.IS_ANONYMOUS | (outer.flags & FunctionNode.IS_STRICT));
        var scope = Scope.createFunctionBody(parent, frame.flags, true);
        var parameters = new ArrayList<IdentNode>(CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS.size());
        for (String key : CommonJSRequireBuiltin.MODULE_FUNCTION_ARGS) {
            var param = new IdentNode(Token.toDesc(TokenType.IDENT, 0, 0), 0, key, Strings.fromJavaString(key));
            declare(scope, param, Symbol.IS_PARAM | Symbol.IS_VAR);
            parameters.add(param);
        }
        int finish = text.length();
        var statements = statements(scope, vec, 0, directives);
        var block = new Block(token, finish, Block.IS_SYNTHETIC | Block.IS_BODY | statements.blockFlags, scope, statements.items);
        var wrapper = new FunctionNode(source, 1, token, finish, token, Token.toDesc(TokenType.EOF, finish, 0), null, Strings.EMPTY_STRING,
                        parameters.size(), parameters.size(), parameters, frame.flags | statements.functionFlags(), block, null, null, Strings.EMPTY_STRING);
        outer.finishChild(frame);
        frame = outer;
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
        return names.intern(this, start, end, node + IdentifierName.name);
    }

    TruffleString name(long node) {
        long span = memory.i64(node);
        int slot = intern(node, offsets.index((int) span), offsets.index((int) (span >>> 32)));
        return Objects.requireNonNull(names.value(slot));
    }

    IdentNode propertyIdentifier(long node) {
        int start = start(node);
        int end = end(node);
        int slot = intern(node, start, end);
        return new IdentNode(Token.toDesc(TokenType.IDENT, start, end - start), end, Objects.requireNonNull(names.spelling(slot)), Objects.requireNonNull(names.value(slot))).setIsPropertyName();
    }

    IdentNode identifier(long node) {
        long span = memory.i64(node);
        return identifier(node, offsets.index((int) span), offsets.index((int) (span >>> 32)));
    }

    private IdentNode identifier(long node, int start, int end) {
        int slot = intern(node, start, end);
        String name = Objects.requireNonNull(names.spelling(slot));
        return new IdentNode(Token.toDesc(TokenType.IDENT, start, end - start), end, name, Objects.requireNonNull(names.value(slot)));
    }

    static final class Statements {
        int blockFlags;
        final ArrayList<com.oracle.js.parser.ir.Statement> items = new ArrayList<>();
        private @Nullable ArrayList<VarNode> hoisted;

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
        var existing = scope.getExistingSymbol(id.getName());
        if (existing != null) {
            if (existing.isVar() && (flags & Symbol.IS_HOISTABLE_DECLARATION) != 0) {
                return;
            }
            throw new TypeScriptSyntaxError("Duplicate declaration of " + id.getName(), id.getStart());
        }
        if ((flags & Symbol.IS_VAR) != 0 && scope.isFunctionBodyScope() && !scope.isFunctionTopScope() && Objects.requireNonNull(scope.getParent()).hasSymbol(id.getName())) {
            // The body starts with its own copy, leaving closures over the parameter intact.
            flags |= Symbol.IS_VAR_REDECLARED_HERE;
        }
        if (scope.isSwitchBlockScope() && (flags & (Symbol.IS_LET | Symbol.IS_CONST)) != 0) {
            flags |= Symbol.IS_DECLARED_IN_SWITCH_BLOCK;
        }
        scope.putSymbol(Symbol.forIdentifier(id, flags));
    }

    void declareVar(Scope scope, IdentNode name) {
        Scope target = scope;
        while (!target.isFunctionBodyScope()) {
            target = Objects.requireNonNull(target.getParent());
        }
        var existing = target.getExistingSymbol(name.getName());
        if (existing == null || !existing.isVar()) {
            int flags = Symbol.IS_VAR | (target.isGlobalScope() ? Symbol.IS_GLOBAL : 0);
            if ("arguments".equals(name.getName()) && (frame.flags & (FunctionNode.IS_PROGRAM | FunctionNode.IS_ARROW)) == 0) {
                frame.flags |= FunctionNode.USES_ARGUMENTS;
                flags |= target.isFunctionTopScope() ? Symbol.IS_ARGUMENTS : Symbol.IS_VAR_REDECLARED_HERE;
            }
            declare(target, name, flags);
        }
    }

    boolean strict(long directives) {
        int count = memory.length(directives);
        long d = memory.elements(directives, count, Directive.SIZE, Directive.ALIGN);
        for (int i = 0; i < count; i++, d += Directive.SIZE) {
            long literal = d + Directive.expression;
            if (end(literal) - start(literal) == 12 && text.startsWith("use strict", start(literal) + 1)) {
                return true;
            }
        }
        return false;
    }

    void finishFunctionScope(Scope scope) {
        if ((frame.flags & FunctionNode.IS_PROGRAM) != 0) {
            return;
        }
        int flags = (scope.isFunctionParameterScope() ? Symbol.IS_LET : Symbol.IS_VAR) | Symbol.HAS_BEEN_DECLARED;
        if ((frame.flags & FunctionNode.IS_ARROW) == 0) {
            boolean eval = (frame.flags & (FunctionNode.HAS_EVAL | FunctionNode.HAS_ARROW_EVAL)) != 0;
            if (eval || (frame.flags & (FunctionNode.USES_THIS | FunctionNode.USES_SUPER | FunctionNode.HAS_DIRECT_SUPER)) != 0) {
                scope.putSymbol(new Symbol(TokenType.THIS.requireNameTS(), flags | Symbol.IS_THIS));
            }
            if ((frame.flags & FunctionNode.USES_SUPER) != 0 || (eval && (frame.flags & FunctionNode.IS_METHOD) != 0)) {
                scope.putSymbol(new Symbol(TokenType.SUPER.requireNameTS(), flags | Symbol.IS_SUPER));
            }
            if (eval || (frame.flags & FunctionNode.USES_NEW_TARGET) != 0) {
                scope.putSymbol(new Symbol(Strings.constant("new.target"), flags | Symbol.IS_NEW_TARGET));
            }
            if ((frame.flags & (FunctionNode.USES_ARGUMENTS | FunctionNode.HAS_EVAL)) != 0 &&
                            (frame.flags & (FunctionNode.IS_CLASS_FIELD_INITIALIZER | FunctionNode.DEFINES_ARGUMENTS)) == 0) {
                var existing = scope.getExistingSymbol("arguments");
                if (existing == null) {
                    scope.putSymbol(new Symbol(Strings.constant("arguments"), flags | Symbol.IS_ARGUMENTS));
                } else if (!existing.isArguments()) {
                    frame.flags |= FunctionNode.DEFINES_ARGUMENTS;
                }
            }
        }
        if (frame.self != null && !scope.hasSymbol(frame.self.getName())) {
            scope.putSymbol(Symbol.forIdentifier(frame.self, flags | Symbol.IS_FUNCTION_SELF));
        }
    }

    Statements statements(Scope scope, long vec, int depth) {
        return statements(scope, vec, depth, 0);
    }

    Statements statements(Scope scope, long vec, int depth, long directives) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        var body = new Statements();
        if (directives != 0) {
            int count = memory.length(directives);
            long d = memory.elements(directives, count, Directive.SIZE, Directive.ALIGN);
            for (int i = 0; i < count; i++, d += Directive.SIZE) {
                long literal = d + Directive.expression;
                var value = OxcLiterals.string(this, literal, start(literal), end(literal));
                body.items.add(new ExpressionStatement(input.getLineNumber(start(d)), value.getToken(), end(d), value));
            }
        }
        int length = memory.length(vec);
        long entry = memory.elements(vec, length, Statement.SIZE, Statement.ALIGN);
        if (scope.isModuleScope()) {
            Objects.requireNonNull(module).header(scope, entry, length);
        }
        for (int i = 0; i < length; i++, entry += Statement.SIZE) {
            statement(scope, memory.u8(entry), memory.i64(entry + Statement.PAYLOAD), depth, body);
        }
        if (scope.isFunctionBodyScope()) {
            if (frame.properties != null) {
                frame.properties.prepend(this, body);
            }
            if (frame.blockFunctions != null) {
                OxcFunctions.hoistBlockFunctions(frame.blockFunctions, scope);
            }
            if (scope.isFunctionTopScope()) {
                finishFunctionScope(scope);
            }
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
        if (erased(tag, node)) {
            return;
        }
        switch (tag) {
            case Statement.TSImportEqualsDeclaration -> body.items.add(OxcAliases.declaration(this, scope, node, depth));
            case Statement.TSExportAssignment -> body.items.add(OxcAliases.exportAssignment(this, scope, node, depth));
            case Statement.TSNamespaceDeclaration -> OxcNamespaces.declaration(this, scope, node, depth, body, null);
            case Statement.TSEnumDeclaration -> OxcEnums.declaration(this, scope, node, depth, body);
            case Statement.ClassDeclaration -> body.items.add(OxcClasses.declaration(this, scope, node, depth, false));
            case Statement.VariableDeclaration -> bindings(scope, node, depth, body);
            case Statement.FunctionDeclaration -> OxcFunctions.statement(this, scope, node, depth, body);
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
                body.items.add(new ReturnNode(input.getLineNumber(start), Token.toDesc(TokenType.RETURN, start, 6), end(node), value, frame.returnHint));
            }
            default -> {
                if (namespace != null && scope == namespace.scope && tag == Statement.ExportDeclaration) {
                    namespace.export(node, depth, body);
                    return;
                }
                if (tag >= Statement.ImportDeclaration && (module == null ? OxcModules.erased(this, tag, node) :
                                scope.isModuleScope() && module.statement(scope, tag, node, depth, body))) {
                    return;
                }
                body.items.add(OxcFlow.statement(this, scope, tag, node, depth));
            }
        }
    }

    boolean erased(int tag, long node) {
        return switch (tag) {
            case Statement.TSTypeAliasDeclaration, Statement.TSInterfaceDeclaration, Statement.TSExternalModuleDeclaration,
                            Statement.TSGlobalDeclaration, Statement.TSNamespaceExportDeclaration -> true;
            case Statement.VariableDeclaration -> memory.u8(node + VariableDeclaration.declare) != 0;
            case Statement.FunctionDeclaration -> memory.i64(node + Function.body) == 0;
            case Statement.ClassDeclaration -> memory.u8(node + OxcLayout.Class.declare) != 0;
            case Statement.TSImportEqualsDeclaration -> OxcAliases.erased(this, node);
            case Statement.TSNamespaceDeclaration -> OxcNamespaces.erased(this, node, 0);
            case Statement.TSEnumDeclaration -> memory.u8(node + TSEnumDeclaration.declare) != 0;
            default -> false;
        };
    }

    void bindings(Scope scope, long node, int depth, Statements body) {
        int kind = memory.u8(node + VariableDeclaration.kind);
        boolean using = kind == VariableDeclarationKind.Using || kind == VariableDeclarationKind.AwaitUsing;
        boolean awaitUsing = kind == VariableDeclarationKind.AwaitUsing;
        boolean constant = using || kind == VariableDeclarationKind.Const;
        if (using) {
            OxcFlow.markUsing(this, scope, awaitUsing);
            body.blockFlags |= Block.HAS_DIRECT_USING_DECLARATIONS | (awaitUsing ? Block.HAS_DIRECT_AWAIT_USING_DECLARATIONS : 0);
        }
        boolean var = kind == VariableDeclarationKind.Var;
        if (!constant && !var && kind != VariableDeclarationKind.Let) {
            throw unsupported();
        }
        long declarations = node + VariableDeclaration.declarations;
        int count = memory.length(declarations);
        long declaration = memory.elements(declarations, count, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
        int start = start(node);
        var type = constant ? TokenType.CONST : var ? TokenType.VAR : TokenType.LET;
        long token = Token.toDesc(type, start, type.getLength());
        int line = input.getLineNumber(start);
        int flags = constant ? VarNode.IS_CONST : var ? 0 : VarNode.IS_LET;
        for (int i = 0; i < count; i++, declaration += VariableDeclarator.SIZE) {
            long pattern = declaration + VariableDeclarator.id;
            long init = declaration + VariableDeclarator.init;
            var value = memory.u8(init) == OxcLayout.Expression.NONE ? null : expression(scope, init, depth);
            boolean simple = memory.u8(pattern) == BindingPattern.BindingIdentifier;
            if (((constant || !simple) && value == null) || (using && !simple)) {
                throw unsupported();
            }
            int finish = i + 1 == count ? end(node) : end(declaration);
            var binding = OxcPatterns.read(this, scope, pattern, depth, id -> {
                if (var) {
                    declareVar(scope, id);
                } else {
                    declare(scope, id, constant ? Symbol.IS_CONST : Symbol.IS_LET);
                }
                if (!simple) {
                    body.items.add(new VarNode(line, token, id.getFinish(), id.setIsDeclaredHere(), null, flags | VarNode.IS_DESTRUCTURING));
                }
            });
            if (binding instanceof IdentNode name) {
                var initial = value == null ? null : OxcExpressions.inferName(name, value);
                if (using) {
                    if ("let".equals(name.getName())) {
                        throw unsupported();
                    }
                    int usingFlags = flags | VarNode.IS_USING | (awaitUsing ? VarNode.IS_AWAIT_USING : 0);
                    long usingToken = Token.recast(name.getToken(), TokenType.USING);
                    body.items.add(new VarNode(input.getLineNumber(name.getStart()), usingToken, -1, start, finish, name.setIsDeclaredHere(), initial, usingFlags));
                } else {
                    if (initial != null && options.typeHints()) {
                        name = name.withTypeHint(OxcTypes.hint(memory, declaration + VariableDeclarator.type_annotation));
                    }
                    body.items.add(new VarNode(line, token, finish, name.setIsDeclaredHere(), initial, flags));
                }
            } else {
                assert value != null; // Destructuring declarations require an initializer.
                var assignment = new BinaryNode(Token.recast(token, TokenType.ASSIGN_INIT), binding, value);
                body.items.add(new ExpressionStatement(line, assignment.getToken(), finish, assignment));
            }
        }
    }

    IdentNode thisExpression(Scope scope, int start, int end) {
        frame.flags |= FunctionNode.USES_THIS;
        scope.addIdentifierReference("this");
        return new IdentNode(Token.toDesc(TokenType.THIS, start, 4), end, TokenType.THIS.requireNameTS()).setIsThis();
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
            case OxcLayout.Expression.Identifier -> use(scope, node, identifier(node, start, end));
            case OxcLayout.Expression.BigIntLiteral -> OxcLiterals.bigint(this, node);
            case OxcLayout.Expression.BooleanLiteral -> {
                boolean value = memory.u8(node + BooleanLiteral.value) != 0;
                yield LiteralNode.newInstance(Token.toDesc(value ? TokenType.TRUE : TokenType.FALSE, start, end - start), end, value);
            }
            case OxcLayout.Expression.NullLiteral -> LiteralNode.newInstance(Token.toDesc(TokenType.NULL, start, 4), end);
            case OxcLayout.Expression.StringLiteral -> OxcLiterals.string(this, node, start, end);
            case OxcLayout.Expression.TemplateLiteral -> OxcLiterals.template(this, scope, node, depth);
            case OxcLayout.Expression.ClassExpression -> OxcClasses.expression(this, scope, node, depth);
            case OxcLayout.Expression.TaggedTemplateExpression -> OxcLiterals.tagged(this, scope, node, depth);
            case OxcLayout.Expression.PrivateInExpression -> {
                var id = OxcClasses.privateName(this, node + PrivateInExpression.left).setIsPrivateInCheck();
                yield binary(TokenType.IN, reference(scope, id), expression(scope, node + PrivateInExpression.right, depth + 1));
            }
            case OxcLayout.Expression.RegExpLiteral -> {
                // Oxc has already scanned escapes and character classes. Its span ends after the flags.
                int slash = text.lastIndexOf('/', end - 1);
                require(slash > start && text.charAt(start) == '/');
                var regex = new RegexToken(OxcLiterals.slice(text, start + 1, slash), OxcLiterals.slice(text, slash + 1, end));
                if (regexes == null) {
                    regexes = new ArrayList<>();
                }
                regexes.add(regex);
                yield LiteralNode.newInstance(Token.toDesc(TokenType.REGEX, start, end - start), end, regex);
            }
            case OxcLayout.Expression.NewTarget -> {
                frame.nonArrow.flags |= FunctionNode.USES_NEW_TARGET;
                scope.addIdentifierReference("new.target");
                yield new IdentNode(Token.toDesc(TokenType.NEW, start, 3), end, Strings.constant("new.target")).setIsNewTarget();
            }
            case OxcLayout.Expression.Super -> {
                scope.addIdentifierReference("this");
                yield new IdentNode(Token.toDesc(TokenType.SUPER, start, 5), end, TokenType.SUPER.requireNameTS()).setIsSuper();
            }
            case OxcLayout.Expression.SequenceExpression -> {
                long vec = node + SequenceExpression.expressions;
                int count = memory.length(vec);
                require(count >= 2);
                long element = memory.elements(vec, count, OxcLayout.Expression.SIZE, OxcLayout.Expression.ALIGN);
                Expression result = expression(scope, element, depth + 1);
                for (int i = 1; i < count; i++) {
                    element += OxcLayout.Expression.SIZE;
                    result = binary(TokenType.COMMARIGHT, result, expression(scope, element, depth + 1));
                }
                yield result;
            }
            case OxcLayout.Expression.YieldExpression -> {
                if ((frame.flags & FunctionNode.IS_GENERATOR) == 0) {
                    throw unsupported();
                }
                long argument = node + YieldExpression.argument;
                long token = Token.toDesc(memory.u8(node + YieldExpression.delegate) != 0 ? TokenType.YIELD_STAR : TokenType.YIELD, start, 5);
                var value = memory.u8(argument) == OxcLayout.Expression.NONE
                                ? new UnaryNode(Token.recast(token, TokenType.VOID), LiteralNode.newInstance(token, end, 0))
                                : expression(scope, argument, depth + 1);
                yield new UnaryNode(token, value);
            }
            case OxcLayout.Expression.ThisExpression -> thisExpression(scope, start, end);
            case OxcLayout.Expression.JSXElement, OxcLayout.Expression.JSXFragment ->
                new OxcJsx(this, module, scope).element(node, tag == OxcLayout.Expression.JSXFragment, depth);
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
                var callee = new IdentNode(token, start + 6, TokenType.IMPORT.requireNameTS());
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
                            OxcLayout.Expression.TSNonNullExpression, OxcLayout.Expression.TSTypeAssertion, OxcLayout.Expression.TSInstantiationExpression -> {
                int inner = switch (tag) {
                    case OxcLayout.Expression.ParenthesizedExpression -> ParenthesizedExpression.expression;
                    case OxcLayout.Expression.TSAsExpression -> TSAsExpression.expression;
                    case OxcLayout.Expression.TSSatisfiesExpression -> TSSatisfiesExpression.expression;
                    case OxcLayout.Expression.TSNonNullExpression -> TSNonNullExpression.expression;
                    case OxcLayout.Expression.TSInstantiationExpression -> TSInstantiationExpression.expression;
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
                var target = OxcPatterns.assignment(this, scope, node + AssignmentExpression.left, depth + 1);
                var op = OxcExpressions.assignment(memory.u8(node + AssignmentExpression.operator));
                var assignment = binary(op, target, expression(scope, node + AssignmentExpression.right, depth + 1));
                // Oxc removes parentheses around assignment targets from the left operand.
                if (start < assignment.getStart()) {
                    assignment.makeParenthesized(start, end);
                }
                yield assignment;
            }
            case OxcLayout.Expression.UpdateExpression -> {
                var id = OxcPatterns.assignment(this, scope, node + UpdateExpression.argument, depth + 1);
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
                    case UnaryOperator.Delete -> TokenType.DELETE;
                    default -> throw unsupported();
                };
                require(text.startsWith(type.getName(), start));
                yield new UnaryNode(Token.toDesc(type, start, type.getLength()), value);
            }
            case OxcLayout.Expression.ChainExpression -> {
                // ChainElement has its own tags for calls and assertions. The rest inherit MemberExpression.
                long entry = node + ChainExpression.expression;
                long child = memory.i64(entry + ChainElement.PAYLOAD);
                int kind = switch (memory.u8(entry)) {
                    case ChainElement.CallExpression -> OxcLayout.Expression.CallExpression;
                    case ChainElement.TSNonNullExpression -> OxcLayout.Expression.TSNonNullExpression;
                    default -> memory.u8(entry);
                };
                yield member(scope, kind, child, depth + 1);
            }
            case OxcLayout.Expression.StaticMemberExpression, OxcLayout.Expression.ComputedMemberExpression, OxcLayout.Expression.PrivateFieldExpression,
                            OxcLayout.Expression.CallExpression -> member(scope, tag, node, depth);
            case OxcLayout.Expression.ArrayExpression -> {
                long vec = node + ArrayExpression.elements;
                int count = memory.length(vec);
                long entry = memory.elements(vec, count, ArrayExpressionElement.SIZE, ArrayExpressionElement.ALIGN);
                @Nullable Expression[] values = new Expression[count];
                boolean spread = false;
                for (int i = 0; i < count; i++, entry += ArrayExpressionElement.SIZE) {
                    int kind = memory.u8(entry);
                    if (kind != ArrayExpressionElement.Elision) {
                        spread |= kind == ArrayExpressionElement.SpreadElement;
                        values[i] = argument(scope, entry, depth, TokenType.SPREAD_ARRAY);
                    }
                }
                yield LiteralNode.newInstance(Token.toDesc(TokenType.LBRACKET, start, 1), end, Arrays.asList(values), spread, false);
            }
            case OxcLayout.Expression.ObjectExpression -> object(scope, node, start, end, depth);
            default -> throw unsupported();
        };
    }

    Expression use(Scope scope, long node, IdentNode id) {
        // Even a write-only reference must resolve to the function's arguments binding.
        if ("arguments".equals(id.getName())) {
            frame.flags |= FunctionNode.USES_ARGUMENTS;
            return reference(scope, id.setIsArguments());
        }
        return namespace == null ? reference(scope, id) : namespace.reference(scope, node, id);
    }

    static IdentNode reference(Scope scope, IdentNode name) {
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

    int operatorPosition(TokenType op, Expression left, Expression right) {
        return operatorPosition(op, left.getFinish(), right);
    }

    int operatorPosition(TokenType op, int pos, Expression right) {
        int limit = right.getStart();
        while (pos < limit) {
            char c = text.charAt(pos);
            if ((c == ')' && op.isAssignment()) || Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0xfeff) {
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

    // Postfix type syntax cannot break an optional chain. In particular, the bytecode
    // translator treats parenthesized callees as chain boundaries. Keep real parentheses.
    private Expression memberBase(Scope scope, long entry, int depth) {
        while (depth <= MAX_DEPTH) {
            int tag = memory.u8(entry);
            if (tag != OxcLayout.Expression.TSNonNullExpression && tag != OxcLayout.Expression.TSInstantiationExpression) {
                return expression(scope, entry, depth);
            }
            long wrapper = memory.i64(entry + OxcLayout.Expression.PAYLOAD);
            entry = wrapper + (tag == OxcLayout.Expression.TSNonNullExpression ? TSNonNullExpression.expression : TSInstantiationExpression.expression);
            depth++;
        }
        throw unsupported();
    }

    private static boolean continuesChain(Expression base) {
        return base instanceof OptionalExpression expression && expression.isOptionalChain() && !expression.isParenthesized();
    }

    private Expression member(Scope scope, int tag, long node, int depth) {
        if (depth > MAX_DEPTH) {
            throw unsupported();
        }
        if (tag == OxcLayout.Expression.TSNonNullExpression) {
            var value = expression(scope, node + TSNonNullExpression.expression, depth + 1);
            value.makeParenthesized(start(node), end(node));
            return value;
        }
        if (tag == OxcLayout.Expression.PrivateFieldExpression) {
            var object = memberBase(scope, node + PrivateFieldExpression.object, depth + 1);
            var field = reference(scope, OxcClasses.privateName(this, node + PrivateFieldExpression.field));
            boolean optional = memory.u8(node + PrivateFieldExpression.optional) != 0;
            boolean chain = optional || continuesChain(object);
            return new AccessNode(object.getToken(), end(node), object, field.getNameTS(), false, true, optional, chain);
        }
        boolean call = tag == OxcLayout.Expression.CallExpression;
        boolean computed = tag == OxcLayout.Expression.ComputedMemberExpression;
        if (!call && !computed && tag != OxcLayout.Expression.StaticMemberExpression) {
            throw unsupported();
        }
        long object = node + (call ? CallExpression.callee : computed ? ComputedMemberExpression.object : StaticMemberExpression.object);
        boolean optional = memory.u8(node + (call ? CallExpression.optional : computed ? ComputedMemberExpression.optional : StaticMemberExpression.optional)) != 0;
        Expression base = memberBase(scope, object, depth + 1);
        boolean isSuper = base instanceof IdentNode id && id.isSuper();
        boolean chain = optional || continuesChain(base);
        if (call) {
            if (isSuper) {
                if ((frame.nonArrow.flags & FunctionNode.IS_DERIVED_CONSTRUCTOR) == 0) {
                    throw unsupported();
                }
                frame.nonArrow.flags |= FunctionNode.HAS_DIRECT_SUPER;
                base = ((IdentNode) base).setIsDirectSuper();
            }
            boolean eval = !chain && base instanceof IdentNode callee && "eval".equals(callee.getName());
            if (eval) {
                frame.flags |= FunctionNode.HAS_EVAL | FunctionNode.HAS_SCOPE_BLOCK;
                scope.setHasEval();
            }
            var result = CallNode.forCall(input.getLineNumber(start(node)), base.getToken(), start(node), end(node), base,
                            arguments(scope, node + CallExpression.arguments, depth), optional, chain, eval, false, false, false);
            return isSuper && frame.nonArrow.properties != null ? frame.nonArrow.properties.afterSuper(this, scope, result) : result;
        }
        if (isSuper) {
            if ((frame.nonArrow.flags & FunctionNode.IS_METHOD) == 0) {
                throw unsupported();
            }
            frame.nonArrow.flags |= FunctionNode.USES_SUPER;
            frame.flags |= FunctionNode.USES_THIS;
            scope.addIdentifierReference("super");
        }
        if (computed) {
            return new IndexNode(base.getToken(), end(node), base, expression(scope, node + ComputedMemberExpression.expression, depth + 1), isSuper, optional, chain);
        }
        return new AccessNode(base.getToken(), end(node), base, name(node + StaticMemberExpression.property), isSuper, false, optional, chain);
    }

    private Expression argument(Scope scope, long entry, int depth, TokenType spreadType) {
        if (memory.u8(entry) == Argument.SpreadElement) {
            long spread = memory.i64(entry + Argument.PAYLOAD);
            return new UnaryNode(Token.toDesc(spreadType, start(spread), 3), expression(scope, spread + SpreadElement.argument, depth + 1));
        }
        return expression(scope, entry, depth + 1);
    }

    private List<Expression> arguments(Scope scope, long vec, int depth) {
        int count = memory.length(vec);
        long entry = memory.elements(vec, count, Argument.SIZE, Argument.ALIGN);
        var values = new Expression[count];
        for (int i = 0; i < count; i++, entry += Argument.SIZE) {
            values[i] = argument(scope, entry, depth, TokenType.SPREAD_ARGUMENT);
        }
        return List.of(values);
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
        int tag = memory.u8(entry);
        long prop = memory.i64(entry + ObjectPropertyKind.PAYLOAD);
        if (tag == ObjectPropertyKind.SpreadProperty) {
            long token = Token.toDesc(TokenType.SPREAD_OBJECT, start(prop), 3);
            var spread = new UnaryNode(token, expression(scope, prop + SpreadElement.argument, depth + 1));
            return new PropertyNode(token, end(prop), spread, null, null, null, false, false, false, false);
        }
        boolean method = tag == ObjectPropertyKind.MethodProperty;
        require(method || tag == ObjectPropertyKind.ObjectProperty);
        long key = prop + (method ? ObjectMethodProperty.key : ObjectProperty.key);
        var property = OxcPatterns.key(this, scope, key, depth);
        boolean computed = OxcPatterns.computed(memory.u8(key));
        if (method) {
            int kind = memory.u8(prop + ObjectMethodProperty.kind);
            boolean getter = kind == ObjectMethodKind.Get;
            boolean setter = kind == ObjectMethodKind.Set;
            var name = computed ? null : ((com.oracle.js.parser.ir.PropertyKey) property).getPropertyNameTS();
            var fn = OxcFunctions.method(this, scope, memory.i64(prop + ObjectMethodProperty.value), depth + 1, name,
                            getter ? FunctionNode.IS_GETTER : setter ? FunctionNode.IS_SETTER : 0, start(prop));
            return new PropertyNode(property.getToken(), end(prop), property, getter || setter ? null : fn, getter ? fn : null, setter ? fn : null, false, computed, false, false);
        }
        var value = expression(scope, prop + ObjectProperty.value, depth + 1);
        boolean proto = !computed && memory.u8(prop + ObjectProperty.shorthand) == 0 && "__proto__".equals(((com.oracle.js.parser.ir.PropertyKey) property).getPropertyName());
        if (!computed && !proto && property instanceof com.oracle.js.parser.ir.PropertyKey keyName) {
            value = OxcExpressions.inferName(keyName.getPropertyNameTS(), value);
        }
        return new PropertyNode(property.getToken(), end(prop), property, value, null, null, false, computed, false, proto, false,
                        computed && ((value instanceof FunctionNode fn && fn.isAnonymous()) || (value instanceof com.oracle.js.parser.ir.ClassNode clazz && clazz.isAnonymous())));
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
