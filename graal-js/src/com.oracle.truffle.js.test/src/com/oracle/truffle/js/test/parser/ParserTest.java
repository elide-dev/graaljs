/*
 * Copyright (c) 2016, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.js.test.parser;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.jspecify.annotations.Nullable;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.js.parser.ErrorManager;
import com.oracle.js.parser.Parser;
import com.oracle.js.parser.ParserException;
import com.oracle.js.parser.ScriptEnvironment;
import com.oracle.js.parser.Source;
import com.oracle.js.parser.TokenKind;
import com.oracle.js.parser.TokenLookup;
import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.BlockStatement;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.TryNode;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.js.test.JSTest;

public class ParserTest {

    @Test
    public void operatorLookahead() {
        testHelper("<!-- comment\nlet x = 8; x >>>= 1;\n--> comment\nx === 4 && x !== 0;");
        ScriptEnvironment env = ScriptEnvironment.builder().ecmaScriptVersion(ScriptEnvironment.ES_2020).build();
        Source source = Source.sourceFor("", "let a = true?.5:0; let b = a?.value; let c = [...[1, 2]];");
        assertPresent(new Parser(env, source, new ErrorManager.ThrowErrorManager()).parse());
        for (String suffix : new String[]{"?", "?.", ">", ">>", ">>>", ">>>=", "=", "==", "===", ".", ".."}) {
            Assert.assertThrows(suffix, ParserException.class, () -> testHelper("x " + suffix));
        }
    }

    @Test
    public void keywordLookup() {
        for (TokenType token : TokenType.values()) {
            String name = token.getName();
            if (name != null && token.getKind() != TokenKind.SPECIAL && name.charAt(0) >= 'a' && name.charAt(0) <= 'z') {
                Assert.assertSame(name, token, TokenLookup.lookupKeyword(" " + name + " ", 1, name.length()));
                Assert.assertSame(name, TokenType.IDENT, TokenLookup.lookupKeyword(name + "$", 0, name.length() + 1));
            }
        }
    }

    static <T> T assertPresent(@Nullable T value) {
        Assert.assertNotNull(value);
        return value;
    }

    private static FunctionNode testHelper(String code) {
        ScriptEnvironment env = ScriptEnvironment.builder().build();
        return assertPresent(new Parser(env, Source.sourceFor("", code), new ErrorManager.ThrowErrorManager()).parse());
    }

    @Test
    public void testUnusedCatchBindings() {
        try (Context context = JSTest.newContextBuilder().allowExperimentalOptions(true).option("js.omit-unused-catch-bindings", "true").build()) {
            Assert.assertEquals(42, context.eval("js", """
                            (function () {
                                function fail() { null.missing; }
                                let result = 0, read, captured;
                                try { fail(); } catch (unused) { result++; }
                                try { fail(); } catch (e) { read = () => e; }
                                if (read() instanceof TypeError && read().stack.includes('fail')) result++;
                                try { throw 10; } catch (e) { result += eval('e'); }
                                try { throw 10; } catch (e) { captured = () => eval('e'); }
                                result += captured();
                                try { throw {get x() { result += 10; }}; } catch ({x}) {}
                                try { try { throw 10; } catch (e) { throw e; } } catch (e) { result += e; }
                                return result;
                            })()
                            """).asInt());
        }
    }

    @Test
    public void testOptionalCatchBindingToString() {
        FunctionNode program = testHelper("try {} catch {}");
        BlockStatement outer = (BlockStatement) program.getBody().getStatements().get(0);
        TryNode tryNode = (TryNode) outer.getBlock().getStatements().get(0);
        Assert.assertEquals("catch", tryNode.getCatches().get(0).toString().trim());
    }

    @Test
    public void testIdentifierStartsAndParts() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertEquals(42, context.eval("js", """
                            const \\u0061 = 1, a\\u0062 = 2, \uD801\uDC00 = 4, $\uD801\uDC00 = 8, \u03C0 = 27;
                            a + ab + \\u{10400} + $\\u{10400} + \u03C0
                            """).asInt());
        }
        Assert.assertThrows(ParserException.class, () -> testHelper("var \\u0030bad;"));
        Assert.assertThrows(ParserException.class, () -> testHelper("var a\\u0020b;"));
    }

    @Test
    public void testParameterUses() {
        FunctionNode program = testHelper("var f = function (unused, read, captured) { read; return () => captured; };");
        FunctionNode function = (FunctionNode) assertPresent(((VarNode) program.getBody().getStatements().get(0)).getInit());
        var scope = function.getBody().getScope();
        Assert.assertFalse(scope.requireExistingSymbol("unused").isUsed());
        Assert.assertTrue(scope.requireExistingSymbol("read").isUsed());
        Assert.assertTrue(scope.requireExistingSymbol("captured").isClosedOver());
    }

    @Test
    public void testParameterResolutionAcrossEmptyScopes() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertTrue(context.eval("js", """
                            (function () {
                                function f(a, b = () => a, c = b()) {
                                    { { return (b(), () => a + c); } }
                                }
                                function g(a = b, b = 1) { return a; }
                                try { g(); } catch (e) { return e instanceof ReferenceError && f(21)() === 42; }
                                return false;
                            })()
                            """).asBoolean());
        }
    }

    @Test
    public void testIdentifierSpellings() {
        FunctionNode program = testHelper("var itemName = 1; itemName; \\u0069temName; // padding for the identifier cache");
        var body = program.getBody();
        var statements = body.getStatements();
        IdentNode declaration = ((VarNode) statements.get(0)).getName();
        Assert.assertSame(declaration.getName(), body.getScope().requireExistingSymbol("itemName").getName());
        for (int i = 1; i < 3; i++) {
            IdentNode use = (IdentNode) ((ExpressionStatement) statements.get(i)).getExpression();
            Assert.assertNotSame(declaration, use);
            Assert.assertEquals(declaration.getName(), use.getName());
            if (i == 1) {
                Assert.assertSame(declaration.getName(), use.getName());
            }
            Assert.assertSame(declaration.getNameTS(), use.getNameTS());
        }
    }

    @Test
    public void testInternedStringCollisions() {
        // Same length and endpoints. Force replacement, then mix in a
        // literal whose value is the raw spelling of an escaped identifier.
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertTrue(context.eval("js", """
                            (() => {
                                const aAName = 1, aBName = 2, aCName = 4, aDName = 8;
                                const raw = '\\\\u0061CName', cooked = 'aCName', empty = '';
                                const obj = {aAName, aBName, aCName, aDName};
                                return raw !== cooked && !(raw in obj) && obj[cooked] === \\u0061CName &&
                                    obj['aAName'] + aBName + aCName + obj.aDName === 15 && empty === '';
                            })()
                            """).asBoolean());
        }
    }

    @Test(expected = ParserException.class) // should not throw AssertionError
    public void testUnfinishedTemplate() {
        testHelper("`${");
    }

    @Test(expected = ParserException.class) // should not throw AssertionError
    public void testMissingCatchBlock() {
        testHelper("try {} catch (e) ");
    }

    @Test
    public void testIncompleteFunction() {
        try (Context ctx = JSTest.newContextBuilder().build()) {
            org.graalvm.polyglot.Source incompleteSource = org.graalvm.polyglot.Source.newBuilder("js", "function incompleteFunction(arg) { ", "test").buildLiteral();
            ctx.eval(incompleteSource);
        } catch (PolyglotException e) {
            Assert.assertTrue(e.isIncompleteSource());
            return;
        }
        Assert.fail();
    }

    @Test
    public void testNotIncomplete() {
        try (Context ctx = JSTest.newContextBuilder().build()) {
            org.graalvm.polyglot.Source incompleteSource = org.graalvm.polyglot.Source.newBuilder("js", ");", "test").buildLiteral();
            ctx.eval(incompleteSource);
        } catch (PolyglotException e) {
            Assert.assertFalse(e.isIncompleteSource());
            return;
        }
        Assert.fail();
    }

    /**
     * Regression test for parsing switch statement with missing LBRACE. Should result in
     * SyntaxError but not trigger any assertion or internal errors.
     */
    @Test
    public void testIncompleteSwitch1() {
        try (Context ctx = JSTest.newContextBuilder().build()) {
            org.graalvm.polyglot.Source incompleteSource = org.graalvm.polyglot.Source.newBuilder("js", """
                            function bad() {
                                switch (42) ;
                            }
                            bad();
                            """, "test").buildLiteral();
            ctx.eval(incompleteSource);
            Assert.fail("should have thrown SyntaxError");
        } catch (PolyglotException e) {
            if (e.isInternalError()) {
                throw e;
            } else {
                Assert.assertTrue("SyntaxError", e.isSyntaxError());
            }
        }
    }

    @Test
    public void testIncompleteSwitch2() {
        try (Context ctx = JSTest.newContextBuilder().build()) {
            org.graalvm.polyglot.Source incompleteSource = org.graalvm.polyglot.Source.newBuilder("js", """
                            function bad() {
                                switch (42)
                            """, "test").buildLiteral();
            ctx.eval(incompleteSource);
            Assert.fail("should have thrown SyntaxError");
        } catch (PolyglotException e) {
            if (e.isInternalError()) {
                throw e;
            } else {
                Assert.assertTrue("SyntaxError", e.isSyntaxError());
                Assert.assertTrue("incomplete source", e.isIncompleteSource());
            }
        }
    }

    /** All tagged-template grammar paths must mark their call node, unlike ordinary calls. */
    @Test
    public void testTaggedTemplateCalls() {
        for (String source : new String[]{"tag``", "tag`a${x}b`", "obj.tag``", "obj[key]``", "tag()``", "(tag)``", "tag````", "tag``.next``", "tag()````"}) {
            FunctionNode tree = testHelper(source + ";");
            CallNode call = (CallNode) ((ExpressionStatement) tree.getBody().getStatements().get(0)).getExpression();
            Assert.assertTrue(source, call.isTaggedTemplateLiteral());
            Assert.assertFalse(source, call.isWebCompatAssignmentTargetType());
        }
        for (String source : new String[]{"tag()", "obj.tag()", "tag``()"}) {
            FunctionNode tree = testHelper(source + ";");
            CallNode call = (CallNode) ((ExpressionStatement) tree.getBody().getStatements().get(0)).getExpression();
            Assert.assertFalse(source, call.isTaggedTemplateLiteral());
        }
    }

    @Test
    public void indentedReturnAndForwardReferences() {
        try (Context context = JSTest.newContextBuilder().build()) {
            for (String newline : new String[]{"\n", "\r\n", "\u2028"}) {
                String source = "(function(){ function f(){return" + newline + "    42;} " +
                                "const a = () => x, b = () => () => x, c = () => x; let x = 14;" +
                                "return f() === undefined && a() + b()() + c() === 42; })()";
                Assert.assertTrue(context.eval("js", source).asBoolean());
            }
        }
    }
}
