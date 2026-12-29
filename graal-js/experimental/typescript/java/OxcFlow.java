package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.Block;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.BreakNode;
import com.oracle.js.parser.ir.ContinueNode;
import com.oracle.js.parser.ir.Expression;
import com.oracle.js.parser.ir.ForNode;
import com.oracle.js.parser.ir.IfNode;
import com.oracle.js.parser.ir.JoinPredecessorExpression;
import com.oracle.js.parser.ir.Scope;
import com.oracle.js.parser.ir.Statement;
import com.oracle.js.parser.ir.ThrowNode;
import com.oracle.js.parser.ir.WhileNode;
import com.oracle.truffle.js.typescript.OxcLayout.BreakStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ContinueStatement;
import com.oracle.truffle.js.typescript.OxcLayout.DoWhileStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForStatement;
import com.oracle.truffle.js.typescript.OxcLayout.ForStatementInit;
import com.oracle.truffle.js.typescript.OxcLayout.IfStatement;
import com.oracle.truffle.js.typescript.OxcLayout.LabelIdentifier;
import com.oracle.truffle.js.typescript.OxcLayout.ThrowStatement;
import com.oracle.truffle.js.typescript.OxcLayout.WhileStatement;

/** Read Oxc control flow directly into GraalJS blocks, branches and loop scopes. */
final class OxcFlow {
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
                var yes = branch(script, scope, node + IfStatement.consequent, depth);
                long alternate = node + IfStatement.alternate;
                var no = memory.u8(alternate) == OxcLayout.Statement.NONE ? null : branch(script, scope, alternate, depth);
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
            case OxcLayout.Statement.BreakStatement, OxcLayout.Statement.ContinueStatement -> {
                boolean isBreak = tag == OxcLayout.Statement.BreakStatement;
                long label = node + (isBreak ? BreakStatement.label : ContinueStatement.label);
                if (script.frame.loopDepth == 0 || memory.i64(label + LabelIdentifier.name) != 0) {
                    throw OxcScript.unsupported();
                }
                yield isBreak ? new BreakNode(line, keyword(script, TokenType.BREAK, start), finish, null)
                                : new ContinueNode(line, keyword(script, TokenType.CONTINUE, start), finish, null);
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
        return new Block(Token.toDesc(TokenType.LBRACE, open, 1), finish, 0, scope, body.items);
    }

    private static Block branch(OxcScript script, Scope parent, long entry, int depth) {
        int tag = script.memory.u8(entry);
        if (tag == OxcLayout.Statement.NONE || tag == OxcLayout.Statement.VariableDeclaration || tag == OxcLayout.Statement.FunctionDeclaration) {
            throw OxcScript.unsupported();
        }
        long node = script.memory.i64(entry + OxcLayout.Statement.PAYLOAD);
        if (tag == OxcLayout.Statement.BlockStatement) {
            return block(script, parent, node, depth);
        }
        // GraalJS expects a block even for an unbraced single statement.
        var scope = Scope.createBlock(parent);
        var body = new OxcScript.Statements();
        script.statement(scope, tag, node, depth + 1, body);
        if (body.items.size() != 1) {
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
            return branch(script, parent, entry, depth);
        } finally {
            frame.loopDepth--;
        }
    }

    private static Statement forLoop(OxcScript script, Scope parent, long node, int depth, int line, long token, int finish) {
        var memory = script.memory;
        memory.check(node, ForStatement.SIZE, ForStatement.ALIGN);
        var scope = Scope.createBlock(parent);
        var items = new ArrayList<Statement>(2);
        int flags = 0;
        Expression init = null;
        long initializer = node + ForStatement.init;
        int kind = memory.u8(initializer);
        if (kind == ForStatementInit.VariableDeclaration) {
            var binding = script.binding(scope, memory.i64(initializer + ForStatementInit.PAYLOAD), depth + 1);
            items.add(binding);
            // Each iteration gives captured 'let' bindings their own storage.
            if (binding.isLet()) {
                flags |= ForNode.PER_ITERATION_SCOPE;
            }
        } else if (kind != ForStatementInit.NONE) {
            init = script.expression(scope, initializer, depth + 1);
        }
        var test = optionalJoin(script, scope, node + ForStatement.test, depth + 1);
        var update = optionalJoin(script, scope, node + ForStatement.update, depth + 1);
        var body = loopBody(script, scope, node + ForStatement.body, depth);
        scope.close();
        items.add(new ForNode(line, token, finish, body, flags, init, test, update));
        return new BlockStatement(line, new Block(token, finish, 0, scope, items));
    }

    private static JoinPredecessorExpression optionalJoin(OxcScript script, Scope scope, long entry, int depth) {
        return script.memory.u8(entry) == OxcLayout.Expression.NONE ? null : new JoinPredecessorExpression(script.expression(scope, entry, depth));
    }
}
