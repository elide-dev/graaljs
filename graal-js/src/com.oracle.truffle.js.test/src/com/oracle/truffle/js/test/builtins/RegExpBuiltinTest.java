/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.test.builtins;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Value;

import org.junit.Assert;
import org.junit.Test;

import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.builtins.JSRegExpObject;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.TestHelper;

public class RegExpBuiltinTest {

    @Test
    public void flagReadsPreserveLazyLiteral() {
        try (TestHelper helper = new TestHelper()) {
            JSRegExpObject literal = (JSRegExpObject) helper.runNoPolyglot("""
                            const re = /plain/;
                            if (re.flags !== '' || String(re) !== '/plain/') throw Error('flags');
                            re;
                            """);
            Assert.assertNotNull(literal.getUncompiledPattern());
            Assert.assertTrue(helper.runBoolean("re.test('plain') && re.flags === ''"));
            Assert.assertNull(literal.getUncompiledPattern());
        }
    }

    @Test
    public void flagReadsObserveOverridesAndRecompilation() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const re = /before/;
                            const getGlobal = Object.getOwnPropertyDescriptor(RegExp.prototype, 'global').get;
                            let calls = 0;
                            Object.defineProperty(re, 'global', {get() {
                                calls++;
                                re.compile('after', 'im');
                                return 1;
                            }});
                            !getGlobal.call(re) && re.flags === 'gim' && calls === 1 && !getGlobal.call(re) && re.test('AFTER');
                            """).asBoolean());
        }
    }

    @Test
    public void flaglessLiteralSourceBeforeAndAfterExecution() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertTrue(context.eval(JavaScriptLanguage.ID, """
                            function make() { return /plain/; }
                            const first = make();
                            if (first.source !== 'plain' || first.lastIndex !== 0) throw Error("initial");
                            first.lastIndex = 7;
                            if (first.exec('xplain').index !== 1 || first.lastIndex !== 7) throw Error("exec");
                            if (first.source !== 'plain' || first.flags !== '') throw Error("compiled");
                            const next = make();
                            if (next === first || next.lastIndex !== 0 || next.test("miss")) throw Error("reuse");
                            const identity = /\\\u00e9/;
                            if (identity.source !== '\\\\\u00e9' || !identity.test('\u00e9') || identity.source !== '\\\\\u00e9') throw Error("escape");
                            const copy = new RegExp(/copy/);
                            if (!copy.test('copy') || copy.source !== 'copy') throw Error("copy");
                            const changed = /before/;
                            changed.compile('(?<v>after)', 'i');
                            if (changed.exec("AFTER").groups.v !== "AFTER" || changed.source !== "(?<v>after)") throw Error("compile");
                            for (const bad of ['/(x/', '/[z-a]/', '/x/gg', '/x/uv']) {
                                try { eval('if (false) ' + bad); throw Error("no early error for " + bad); }
                                catch (e) { if (!(e instanceof SyntaxError)) throw e; }
                            }
                            /a\\/b/.source === 'a\\\\/b' && /a.b/.test('a_b') && /upper/i.test('UPPER');
                            """).asBoolean());
        }
    }

    @Test
    public void overlongSequenceFailsOnFirstEvaluation() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Assert.assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const make = eval('() => /' + 'a'.repeat(32768) + '/');
                            for (let i = 0; i < 2; i++) {
                                try { make(); throw Error("missing sequence length error"); }
                                catch (e) { if (!(e instanceof SyntaxError)) throw e; }
                            }
                            true;
                            """).asBoolean());
        }
    }

    @Test
    public void testForeignExecOnSharedEngine() {
        try (Engine engine = JSTest.newEngineBuilder().build();
                        Context context = JSTest.newContextBuilder().engine(engine).option("js.load", "true").build()) {
            Value result = context.eval(JavaScriptLanguage.ID, """
                            const match = loadWithNewGlobal({name: 'a.js', script: "r => RegExp.prototype[Symbol.match].call(r, 'a')"});
                            const other = loadWithNewGlobal({name: 'b.js', script: '({rx: /a/d, Array})'});
                            const result = match(other.rx);
                            Object.getPrototypeOf(result) === other.Array.prototype &&
                                Object.getPrototypeOf(result.indices) === other.Array.prototype;
                            """);
            Assert.assertTrue(result.asBoolean());
        }
    }

    @Test
    public void testUndefinedFlags() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value flags = context.eval(JavaScriptLanguage.ID, "new RegExp('.', Object('')).flags");
            Assert.assertTrue(flags.isString());
            Assert.assertEquals("", flags.asString());
            // undefined flags should be converted to an empty string
            // (even when Object specialization for flags is activated)
            flags = context.eval(JavaScriptLanguage.ID, "new RegExp('.').flags");
            Assert.assertTrue(flags.isString());
            Assert.assertEquals("", flags.asString());
        }
    }

}
