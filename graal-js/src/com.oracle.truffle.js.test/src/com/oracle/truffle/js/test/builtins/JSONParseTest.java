/*
 * Copyright (c) 2019, 2022, Oracle and/or its affiliates. All rights reserved.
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

import static com.oracle.truffle.js.lang.JavaScriptLanguage.ID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.junit.Assert;
import org.junit.Test;

import com.oracle.truffle.js.test.JSTest;

public class JSONParseTest {

    @Test
    public void testJSONParseNumber() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value result = context.eval(ID, "JSON.parse('9007199254740992')");
            assertTrue(result.fitsInDouble());
            assertEquals(9007199254740992d, result.asDouble(), 0.0);
        }
    }

    @Test
    public void testRepeatedObjectKeys() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            (() => {
                                const names = ["name", "name", "named", "nAme", "name", "\uD83D\uDE80\u03C0", "\uD83D\uDE80\u03C0",
                                    "a".repeat(64), "a".repeat(65), "a".repeat(64), "", "x", "00"];
                                const rows = names.map((name, i) => ({[name]: i, nested: {value: i}, text: name}));
                                const text = JSON.stringify(rows);
                                for (let i = 0; i < 3; i++) {
                                    if (JSON.stringify(JSON.parse(text)) !== text) return false;
                                }
                                const wide = Object.fromEntries(Array.from({length: 40}, (_, i) => ["key" + i, i]));
                                const pair = JSON.stringify([wide, wide]);
                                return JSON.stringify(JSON.parse(pair)) === pair;
                            })()
                            """).asBoolean());
        }
    }

    @Test
    public void testKeyChangesAcrossCallsAndRows() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            (() => {
                                const changing = Array.from({length: 96}, (_, i) =>
                                    ({["prop" + i]: i, ["field" + i]: 2 * i, ["value" + i]: {label: "row"}}));
                                const same = Array(96).fill({property: 1, field: 2, value: {label: "row"}});
                                for (const rows of [changing, same]) {
                                    for (const row of rows) {
                                        const json = JSON.stringify(row);
                                        if (JSON.stringify(JSON.parse(json)) !== json) return false;
                                    }
                                    const text = JSON.stringify(rows);
                                    if (JSON.stringify(JSON.parse(text)) !== text) return false;
                                }
                                return true;
                            })()
                            """).asBoolean());
        }
    }

    @Test
    public void testRepeatedKeysAfterEscapesAndErrors() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            (() => {
                                JSON.parse('{"name":1}');
                                const obj = JSON.parse(String.raw`{"name":1,"na\\u006de":2,"__proto__":3}`);
                                if (obj.name !== 2 || obj.__proto__ !== 3 || Object.getPrototypeOf(obj) !== Object.prototype) return false;
                                for (const bad of ['{"na', '{"name', '{"name" 1}', '{"na\\tme":0}', String.raw`{"na\\qme":0}`]) {
                                    try { JSON.parse(bad); return false; }
                                    catch (e) { if (!(e instanceof SyntaxError)) throw e; }
                                    if (JSON.parse('{"name":42}').name !== 42) return false;
                                }
                                return true;
                            })()
                            """).asBoolean());
        }
    }

    @Test
    public void testJSONParseFail() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, "JSON.parse('- 43')");
            Assert.fail("failure expected");
        } catch (PolyglotException ex) {
            assertTrue(ex.isSyntaxError());
        }
    }

    @Test
    public void testJSONParseErrorPosition() {
        parseErrorPosition(3, "\"\\\\_\"");
        parseErrorPosition(15, "{\"name\": \"val\" 123}");
        parseErrorPosition(15, "{\"name\": \"val\" \"str\"}");
        parseErrorPosition(6, "{\"name\t\": \"val\"}");
        parseErrorPosition(1, "-");
        parseErrorPosition(1, "- 43");
        parseErrorPosition(4, "[1,2;");
    }

    private static void parseErrorPosition(int expectedPosition, String failingCode) {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, "JSON.parse('" + failingCode + "')");
            Assert.fail("failure expected");
        } catch (PolyglotException ex) {
            assertTrue(ex.isSyntaxError());
            String message = ex.getMessage();
            String posStrPattern = "position ";
            int idx = Objects.requireNonNull(message).indexOf(posStrPattern);
            Assert.assertTrue(idx >= 0);
            String posStr = message.substring(idx + posStrPattern.length());
            int pos = Integer.parseInt(posStr);
            Assert.assertEquals(expectedPosition, pos);
        }
    }

}
