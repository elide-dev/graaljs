package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.BreakNode;
import com.oracle.js.parser.ir.CaseNode;
import com.oracle.js.parser.ir.CatchNode;
import com.oracle.js.parser.ir.ContinueNode;
import com.oracle.js.parser.ir.DebuggerNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ForNode;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.IfNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.LabelNode;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.SwitchNode;
import com.oracle.js.parser.ir.Symbol;
import com.oracle.js.parser.ir.ThrowNode;
import com.oracle.js.parser.ir.TryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.js.parser.ir.WhileNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.typescript.OxcLayout.BindingPattern;
import com.oracle.truffle.js.typescript.OxcLayout.BreakStatement;
import com.oracle.truffle.js.typescript.OxcLayout.CatchClause;
import com.oracle.truffle.js.typescript.OxcLayout.CatchParameter;
import com.oracle.truffle.js.typescript.OxcLayout.ContinueStatement;
import com.oracle.truffle.js.typescript.OxcLayout.DoWhileStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForInStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForOfStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForStatementInit;
import com.oracle.truffle.js.typescript.OxcLayout.ForStatementLeft;
import com.oracle.truffle.js.typescript.OxcLayout.IfStatement;
import com.oracle.truffle.js.typescript.OxcLayout.LabelIdentifier;
import com.oracle.truffle.js.typescript.OxcLayout.LabeledStatement;
import com.oracle.truffle.js.typescript.OxcLayout.SwitchCase;
import com.oracle.truffle.js.typescript.OxcLayout.SwitchStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ThrowStatement;
import com.oracle.truffle.js.typescript.OxcLayout.TryStatement;
import com.oracle.truffle.js.typescript.OxcLayout.VariableDeclaration;
import com.oracle.truffle.js.typescript.OxcLayout.VariableDeclarationKind;
import com.oracle.truffle.js.typescript.OxcLayout.VariableDeclarator;
import com.oracle.truffle.js.typescript.OxcLayout.WhileStatement;

/** Read Oxc control flow directly into GraalJS blocks, branches and loop scopes. */
final class OxcFlow {
    private static final TruffleString SWITCH_BINDING = Strings.constant(":switch");
    private static final TruffleString ERROR_BINDING = Strings.constant(":error");

    private OxcFlow() {}

    static Statement statement(OxcScript script, Scope scope, int tag, long node, int depth) {
        var memory = script.memory;
        int start = script.start(node);
        int finish = script.end(node);
        int line = script.input.getLineNumber(start);
        return switch (tag) {
            case OxcLayout.Statement.BlockStatement -> new BlockStatement(line, block(script, scope, node, depth));
            case OxcLayout.Statement.IfStatement -> {
                memory.check(node, IfStatement.SIZE, IfStatement.ALIGN);
                var test = script.expression(scope, node + IfStatement.test, depth + 1);
                var yes = branch(script, scope, node + IfStatement.consequent, depth, true);
                long alternate = node + IfStatement.alternate;
                var no = memory.u8(alternate) == OxcLayout.Statement.NONE ? null : branch(script, scope, alternate, depth, true);
                yield new IfNode(line, keyword(script, TokenType.IF, start), finish, test, yes, no);
            }
            case OxcLayout.Statement.WhileStatement -> {
                memory.check(node, WhileStatement.SIZE, WhileStatement.ALIGN);
                var test = script.expression(scope, node + WhileStatement.test, depth + 1);
                var body = loopBody(script, scope, node + WhileStatement.body, depth);
                yield new WhileNode(line, keyword(script, TokenType.WHILE, start), finish, false, new JoinPredecessorExpression(test), body);
            }
            case OxcLayout.Statement.DoWhileStatement -> {
                memory.check(node, DoWhileStatement.SIZE, DoWhileStatement.ALIGN);
                var body = loopBody(script, scope, node + DoWhileStatement.body, depth);
                var test = script.expression(scope, node + DoWhileStatement.test, depth + 1);
                yield new WhileNode(line, keyword(script, TokenType.DO, start), finish, true, new JoinPredecessorExpression(test), body);
            }
            case OxcLayout.Statement.ForStatement -> forLoop(script, scope, node, depth, line, keyword(script, TokenType.FOR, start), finish);
            case OxcLayout.Statement.ForInStatement, OxcLayout.Statement.ForOfStatement ->
                forEach(script, scope, tag, node, depth, line, keyword(script, TokenType.FOR, start), finish);
            case OxcLayout.Statement.SwitchStatement -> switchStatement(script, scope, node, depth, line, keyword(script, TokenType.SWITCH, start), finish);
            case OxcLayout.Statement.TryStatement -> tryStatement(script, scope, node, depth, line, keyword(script, TokenType.TRY, start), finish);
            case OxcLayout.Statement.DebuggerStatement -> new DebuggerNode(line, keyword(script, TokenType.DEBUGGER, start), finish);
            case OxcLayout.Statement.LabeledStatement -> {
                memory.check(node, LabeledStatement.SIZE, LabeledStatement.ALIGN);
                long label = node + LabeledStatement.label;
                long token = Token.toDesc(TokenType.IDENT, start, script.end(label) - start);
                yield new LabelNode(line, token, finish, script.name(label).toJavaStringUncached(), branch(script, scope, node + LabeledStatement.body, depth, false));
            }
            case OxcLayout.Statement.BreakStatement, OxcLayout.Statement.ContinueStatement -> {
                boolean isBreak = tag == OxcLayout.Statement.BreakStatement;
                long label = node + (isBreak ? BreakStatement.label : ContinueStatement.label);
                // Oxc checks label targets, including the iteration-only rule for continue.
                String name = memory.i64(label + LabelIdentifier.name) == 0 ? null : script.name(label).toJavaStringUncached();
                if (name == null && script.frame.loopDepth == 0 && (!isBreak || script.frame.switchDepth == 0)) {
                    throw OxcScript.unsupported();
                }
                yield isBreak ? new BreakNode(line, keyword(script, TokenType.BREAK, start), finish, name)
                                : new ContinueNode(line, keyword(script, TokenType.CONTINUE, start), finish, name);
            }
            case OxcLayout.Statement.ThrowStatement -> {
                memory.check(node, ThrowStatement.SIZE, ThrowStatement.ALIGN);
                var value = script.expression(scope, node + ThrowStatement.argument, depth + 1);
                yield new ThrowNode(line, keyword(script, TokenType.THROW, start), finish, value, false);
            }
            default -> throw OxcScript.unsupported();
        };
    }

    private static long keyword(OxcScript script, TokenType type, int start) {
        require(script.text.startsWith(type.getName(), start));
        return Token.toDesc(type, start, type.getLength());
    }

    private static Block block(OxcScript script, Scope parent, long node, int depth) {
        script.memory.check(node, OxcLayout.BlockStatement.SIZE, OxcLayout.BlockStatement.ALIGN);
        int open = script.start(node);
        int finish = script.end(node);
        require(open + 2 <= finish && script.text.charAt(open) == '{' && script.text.charAt(finish - 1) == '}');
        var scope = Scope.createBlock(parent);
        var body = script.statements(scope, node + OxcLayout.BlockStatement.body, depth + 1);
        return new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, body.blockFlags, scope, body.items);
    }

    private static Block branch(OxcScript script, Scope parent, long entry, int depth, boolean ifBranch) {
        int tag = script.memory.u8(entry);
        if (tag == OxcLayout.Statement.NONE || (tag == OxcLayout.Statement.FunctionDeclaration &&
                        (!ifBranch || !script.options.annexB() || (script.frame.flags & FunctionNode.IS_STRICT) != 0))) {
            throw OxcScript.unsupported();
        }
        long node = script.memory.i64(entry + OxcLayout.Statement.PAYLOAD);
        if (tag == OxcLayout.Statement.BlockStatement) {
            return block(script, parent, node, depth);
        }
        if (tag == OxcLayout.Statement.VariableDeclaration && script.memory.u8(node + VariableDeclaration.kind) != VariableDeclarationKind.Var) {
            throw OxcScript.unsupported();
        }
        // GraalJS expects a block even for an unbraced single statement.
        var scope = Scope.createBlock(parent);
        var body = new OxcScript.Statements();
        script.statement(scope, tag, node, depth + 1, body);
        if (body.items.isEmpty()) {
            throw OxcScript.unsupported();
        }
        scope.close();
        int start = script.start(node);
        int finish = script.end(node);
        long token = Token.toDesc(Token.descType(body.items.getFirst().getToken()), start, finish - start);
        return new Block(token, finish, Block.IS_SYNTHETIC, scope, body.items);
    }

    private static Block loopBody(OxcScript script, Scope parent, long entry, int depth) {
        var frame = script.frame;
        frame.loopDepth++;
        try {
            return branch(script, parent, entry, depth, false);
        } finally {
            frame.loopDepth--;
        }
    }

    private static Statement forLoop(OxcScript script, Scope parent, long node, int depth, int line, long token, int finish) {
        var memory = script.memory;
        memory.check(node, ForStatement.SIZE, ForStatement.ALIGN);
        var scope = Scope.createBlock(parent);
        var statements = new OxcScript.Statements();
        int flags = 0;
        Expression init = null;
        long initializer = node + ForStatement.init;
        int kind = memory.u8(initializer);
        if (kind == ForStatementInit.VariableDeclaration) {
            long declaration = memory.i64(initializer + ForStatementInit.PAYLOAD);
            script.bindings(scope, declaration, depth + 1, statements);
            if ((statements.blockFlags & Block.HAS_DIRECT_USING_DECLARATIONS) != 0) {
                flags |= (statements.blockFlags & Block.HAS_DIRECT_AWAIT_USING_DECLARATIONS) != 0
                                ? ForNode.IS_AWAIT_USING_DECLARATION : ForNode.IS_USING_DECLARATION;
            }
            // Each iteration gives captured 'let' bindings their own storage.
            if (memory.u8(declaration + VariableDeclaration.kind) == VariableDeclarationKind.Let && !statements.items.isEmpty()) {
                flags |= ForNode.PER_ITERATION_SCOPE;
            }
        } else if (kind != ForStatementInit.NONE) {
            init = script.expression(scope, initializer, depth + 1);
        }
        var test = optionalJoin(script, scope, node + ForStatement.test, depth + 1);
        var update = optionalJoin(script, scope, node + ForStatement.update, depth + 1);
        var body = loopBody(script, scope, node + ForStatement.body, depth);
        scope.close();
        statements.items.add(new ForNode(line, token, finish, body, flags, init, test, update));
        return new BlockStatement(line, new Block(token, finish, statements.blockFlags, scope, statements.items));
    }

    static void markUsing(OxcScript script, Scope scope, boolean async) {
        if (scope.isGlobalScope() || scope.isSwitchBlockScope()) {
            throw OxcScript.unsupported();
        }
        script.needsExplicitResourceManagement = true;
        if (async) {
            markAwait(script);
        }
    }

    private static void markAwait(OxcScript script) {
        if ((script.frame.flags & FunctionNode.IS_MODULE) != 0) {
            script.frame.flags |= FunctionNode.IS_ASYNC;
        }
        if ((script.frame.flags & FunctionNode.IS_ASYNC) == 0) {
            throw OxcScript.unsupported();
        }
    }

    private static Statement forEach(OxcScript script, Scope parent, int tag, long node, int depth, int line, long token, int finish) {
        var memory = script.memory;
        boolean of = tag == OxcLayout.Statement.ForOfStatement;
        memory.check(node, of ? ForOfStatement.SIZE : ForInStatement.SIZE, of ? ForOfStatement.ALIGN : ForInStatement.ALIGN);
        int flags = of ? ForNode.IS_FOR_OF : ForNode.IS_FOR_IN;
        if (of && memory.u8(node + ForOfStatement.await) != 0) {
            markAwait(script);
            flags = ForNode.IS_FOR_AWAIT_OF;
        }
        var scope = Scope.createBlock(parent);
        var items = new ArrayList<Statement>();
        long left = node + (of ? ForOfStatement.left : ForInStatement.left);
        Expression target;
        if (memory.u8(left) == ForStatementLeft.VariableDeclaration) {
            long declaration = memory.i64(left + ForStatementLeft.PAYLOAD);
            memory.check(declaration, VariableDeclaration.SIZE, VariableDeclaration.ALIGN);
            int kind = memory.u8(declaration + VariableDeclaration.kind);
            boolean using = kind == VariableDeclarationKind.Using || kind == VariableDeclarationKind.AwaitUsing;
            long declarations = declaration + VariableDeclaration.declarations;
            if (memory.length(declarations) != 1 || memory.u8(declaration + VariableDeclaration.declare) != 0 ||
                            (!using && kind != VariableDeclarationKind.Var && kind != VariableDeclarationKind.Let && kind != VariableDeclarationKind.Const)) {
                throw OxcScript.unsupported();
            }
            long declarator = memory.elements(declarations, 1, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
            long pattern = declarator + VariableDeclarator.id;
            long init = declarator + VariableDeclarator.init;
            boolean hasInitializer = memory.u8(init) != OxcLayout.Expression.NONE;
            // Annex B permits an initializer only on a simple, non-strict var in for-in.
            if (memory.u8(declarator + VariableDeclarator.definite) != 0 ||
                            (hasInitializer && (!script.options.annexB() || of || kind != VariableDeclarationKind.Var || memory.u8(pattern) != BindingPattern.BindingIdentifier ||
                                            (script.frame.flags & FunctionNode.IS_STRICT) != 0))) {
                throw OxcScript.unsupported();
            }
            if (kind == VariableDeclarationKind.Var) {
                long varToken = keyword(script, TokenType.VAR, script.start(declaration));
                int varFlags = memory.u8(pattern) == BindingPattern.BindingIdentifier ? 0 : VarNode.IS_DESTRUCTURING;
                var initial = hasInitializer ? script.expression(scope, init, depth + 1) : null;
                target = OxcPatterns.read(script, scope, pattern, depth + 1, id -> {
                    script.declareVar(scope, id);
                    int end = initial == null ? id.getFinish() : initial.getFinish();
                    items.add(new VarNode(line, varToken, end, id.setIsDeclaredHere(), initial == null ? null : OxcExpressions.inferName(id, initial), varFlags));
                });
            } else {
                // GraalJS initializes lexical loop names while assigning the next value.
                // Declaring them as ordinary VarNodes here would end their TDZ too soon.
                if (using) {
                    if (!of || memory.u8(pattern) != BindingPattern.BindingIdentifier) {
                        throw OxcScript.unsupported();
                    }
                    boolean async = kind == VariableDeclarationKind.AwaitUsing;
                    markUsing(script, scope, async);
                    // GraalJS disposes the value at each iteration, including on continue and break.
                    flags |= async ? ForNode.IS_AWAIT_USING_DECLARATION : ForNode.IS_USING_DECLARATION;
                }
                int symbol = kind == VariableDeclarationKind.Let ? Symbol.IS_LET : Symbol.IS_CONST;
                target = OxcPatterns.read(script, scope, pattern, depth + 1, id -> OxcScript.declare(scope, id, symbol));
                flags |= ForNode.PER_ITERATION_SCOPE;
            }
        } else {
            target = OxcPatterns.assignment(script, scope, left, depth + 1);
        }
        var source = script.expression(scope, node + (of ? ForOfStatement.right : ForInStatement.right), depth + 1);
        var body = loopBody(script, scope, node + (of ? ForOfStatement.body : ForInStatement.body), depth);
        scope.close();
        items.add(new ForNode(line, token, finish, body, flags, target, new JoinPredecessorExpression(), new JoinPredecessorExpression(source)));
        return new BlockStatement(line, new Block(token, finish, 0, scope, items));
    }

    private static Statement switchStatement(OxcScript script, Scope parent, long node, int depth, int line, long token, int finish) {
        var memory = script.memory;
        memory.check(node, SwitchStatement.SIZE, SwitchStatement.ALIGN);
        // The discriminant is resolved outside the shared lexical scope of all cases.
        var outer = Scope.createBlock(parent);
        var value = script.expression(outer, node + SwitchStatement.discriminant, depth + 1);
        var saved = new IdentNode(Token.recast(value.getToken(), TokenType.IDENT), value.getFinish(), SWITCH_BINDING);
        OxcScript.declare(outer, saved, Symbol.IS_LET);
        int valueLine = script.input.getLineNumber(value.getStart());
        var init = new VarNode(valueLine, Token.recast(value.getToken(), TokenType.LET), value.getFinish(), saved, value, VarNode.IS_LET);
        var scope = Scope.createSwitchBlock(outer);
        long vector = node + SwitchStatement.cases;
        int count = memory.length(vector);
        long entry = memory.elements(vector, count, SwitchCase.SIZE, SwitchCase.ALIGN);
        var cases = new ArrayList<CaseNode>(count);
        int defaultIndex = -1;
        var frame = script.frame;
        frame.switchDepth++;
        try {
            for (int i = 0; i < count; i++, entry += SwitchCase.SIZE) {
                int start = script.start(entry);
                long test = entry + SwitchCase.test;
                boolean fallback = memory.u8(test) == OxcLayout.Expression.NONE;
                if (fallback) {
                    if (defaultIndex != -1) {
                        throw OxcScript.unsupported();
                    }
                    defaultIndex = i;
                }
                long caseToken = keyword(script, fallback ? TokenType.DEFAULT : TokenType.CASE, start);
                var expression = fallback ? null : script.expression(scope, test, depth + 1);
                long items = entry + SwitchCase.consequent;
                int length = memory.length(items);
                long item = memory.elements(items, length, OxcLayout.Statement.SIZE, OxcLayout.Statement.ALIGN);
                var body = new OxcScript.Statements();
                for (int j = 0; j < length; j++, item += OxcLayout.Statement.SIZE) {
                    script.statement(scope, memory.u8(item), memory.i64(item + OxcLayout.Statement.PAYLOAD), depth + 1, body);
                }
                body.finish();
                cases.add(new CaseNode(caseToken, script.end(entry), expression, body.items));
            }
        } finally {
            frame.switchDepth--;
        }
        scope.close();
        outer.close();
        var statement = new SwitchNode(line, token, finish, saved, cases, defaultIndex);
        var inner = new Block(token, finish, Block.IS_SYNTHETIC | Block.IS_SWITCH_BLOCK, scope, List.of(statement));
        return new BlockStatement(line, new Block(token, finish, Block.IS_SYNTHETIC, outer, List.of(init, new BlockStatement(line, inner))));
    }

    private static Statement tryStatement(OxcScript script, Scope parent, long node, int depth, int line, long token, int finish) {
        var memory = script.memory;
        memory.check(node, TryStatement.SIZE, TryStatement.ALIGN);
        var outer = Scope.createBlock(parent);
        var body = block(script, outer, memory.i64(node + TryStatement.block), depth);
        long handler = memory.i64(node + TryStatement.handler);
        long finalizer = memory.i64(node + TryStatement.finalizer);
        require(handler != 0 || finalizer != 0);
        List<Block> catches = handler == 0 ? List.of() : List.of(catchBlock(script, outer, handler, depth));
        var cleanup = finalizer == 0 ? null : block(script, outer, finalizer, depth);
        outer.close();
        var statement = new TryNode(line, token, finish, body, catches, cleanup);
        return new BlockStatement(line, new Block(token, finish, Block.IS_SYNTHETIC, outer, List.of(statement)));
    }

    private static Block catchBlock(OxcScript script, Scope parent, long node, int depth) {
        var memory = script.memory;
        memory.check(node, CatchClause.SIZE, CatchClause.ALIGN);
        int start = script.start(node);
        int line = script.input.getLineNumber(start);
        long token = keyword(script, TokenType.CATCH, start);
        var parameters = Scope.createCatchParameter(parent);
        var items = new ArrayList<Statement>();
        IdentNode exception = null;
        Expression pattern = null;
        long parameter = node + CatchClause.param + CatchParameter.pattern;
        int tag = memory.u8(parameter);
        if (tag != CatchParameter.NONE) {
            if (tag == BindingPattern.BindingIdentifier) {
                exception = script.identifier(memory.i64(parameter + BindingPattern.PAYLOAD)).setIsCatchParameter();
            } else {
                long binding = memory.i64(parameter + BindingPattern.PAYLOAD);
                long name = Token.toDesc(TokenType.IDENT, script.start(binding), 1);
                exception = new IdentNode(name, script.end(binding), ERROR_BINDING).setIsCatchParameter();
            }
            catchDeclaration(parameters, items, line, exception, VarNode.IS_LET);
            if (tag != BindingPattern.BindingIdentifier) {
                pattern = OxcPatterns.read(script, parameters, parameter, depth + 1,
                                id -> catchDeclaration(parameters, items, line, id, VarNode.IS_LET | VarNode.IS_DESTRUCTURING));
            }
        }
        var body = block(script, parameters, memory.i64(node + CatchClause.body), depth);
        parameters.close();
        items.add(new CatchNode(line, token, script.end(node), exception, pattern, null, body, false));
        return new Block(token, script.end(node), Block.IS_SYNTHETIC, parameters, items);
    }

    private static void catchDeclaration(Scope scope, List<Statement> items, int line, IdentNode id, int flags) {
        var declaration = new VarNode(line, Token.recast(id.getToken(), TokenType.LET), id.getFinish(), id.setIsDeclaredHere(), null, flags);
        OxcScript.declare(scope, id, declaration.getSymbolFlags());
        items.add(declaration);
    }

    private static @Nullable JoinPredecessorExpression optionalJoin(OxcScript script, Scope scope, long entry, int depth) {
        return script.memory.u8(entry) == OxcLayout.Expression.NONE ? null : new JoinPredecessorExpression(script.expression(scope, entry, depth));
    }
}
