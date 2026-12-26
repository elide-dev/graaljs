/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.TestHelper;

public class StringSliceTest {

    @Test
    public void reuseShortSlicesWithCommonEndpoints() {
        try (TestHelper helper = new TestHelper(JSTest.newContextBuilder().allowExperimentalOptions(true).option("js.string-lazy-substrings", "true"))) {
            helper.enterContext();
            try {
                JSFunctionObject slice = (JSFunctionObject) helper.runNoPolyglot("(s, end) => s.slice(1, end)");
                String padding = "\u6c34".repeat(8192);
                TruffleString[] retained = new TruffleString[32];
                for (int round = 0; round < 3; round++) {
                    for (int i = 0; i < retained.length; i++) {
                        String expected = "prefix" + (char) ('A' + i) + "\u6c34!";
                        TruffleString source = Strings.fromJavaString("!" + expected + padding);
                        TruffleString result = (TruffleString) JSFunction.call(slice, Undefined.instance, new Object[]{source, 10});
                        assertEquals(expected, Strings.toJavaString(result));
                        assertEquals(expected.length() * Character.BYTES, result.getInternalByteArrayUncached(TruffleString.Encoding.UTF_16).getArray().length);
                        if (round == 2) {
                            // The first round transitions from direct specializations to the table.
                            assertSame(retained[i], result);
                        }
                        retained[i] = result;
                    }
                }
                // A shorter range can end before the selected code unit.
                TruffleString source = Strings.fromJavaString("!xy!");
                assertEquals("xy", Strings.toJavaString((TruffleString) JSFunction.call(slice, Undefined.instance, new Object[]{source, 3})));
            } finally {
                helper.leaveContext();
            }
        }
    }

    @Test
    public void reuseRotatingHostsAcrossSourceChanges() {
        checkRotatingHosts(1);
        // The low five bits of every code unit are identical in these sets.
        checkRotatingHosts(32);
        checkRotatingHosts(1024);
    }

    private static void checkRotatingHosts(int stride) {
        try (TestHelper helper = new TestHelper(JSTest.newContextBuilder().allowExperimentalOptions(true).option("js.string-lazy-substrings", "true"))) {
            helper.enterContext();
            try {
                JSFunctionObject slice = (JSFunctionObject) helper.runNoPolyglot("s => s.slice(8, 17)");
                TruffleString[] urls = new TruffleString[32];
                TruffleString[] results = new TruffleString[32];
                for (int i = 0; i < urls.length; i++) {
                    urls[i] = Strings.fromJavaString("https://" + (char) ('A' + stride * i) + ".example/a?" + i);
                }
                for (int width : new int[]{8, 32, 32, 32}) {
                    for (int i = 0; i < width; i++) {
                        TruffleString result = (TruffleString) JSFunction.call(slice, Undefined.instance, new Object[]{urls[i]});
                        assertEquals((char) ('A' + stride * i) + ".example", Strings.toJavaString(result));
                        results[i] = result;
                    }
                }
                for (int i = 0; i < urls.length; i++) {
                    assertSame(results[i], JSFunction.call(slice, Undefined.instance, new Object[]{urls[i]}));
                    // A distinct, wider string with the same slice still hits by content.
                    TruffleString other = Strings.fromJavaString("\u6c34ttps://" + (char) ('A' + stride * i) + ".example/b");
                    assertSame(results[i], JSFunction.call(slice, Undefined.instance, new Object[]{other}));
                }
                // The same first and last characters do not imply the same contents.
                TruffleString collision = Strings.fromJavaString("https://A.EXAMPLe/");
                assertEquals("A.EXAMPLe", Strings.toJavaString((TruffleString) JSFunction.call(slice, Undefined.instance, new Object[]{collision})));
                assertEquals("A.example", Strings.toJavaString(results[0]));
            } finally {
                helper.leaveContext();
            }
        }
    }

    @Test
    public void shortSlicesDoNotRetainSourceArrays() {
        try (TestHelper helper = new TestHelper(JSTest.newContextBuilder().allowExperimentalOptions(true).option("js.string-lazy-substrings", "true"))) {
            helper.enterContext();
            try {
                // Populate an unrelated site with the same initial characters and lengths.
                JSFunctionObject other = (JSFunctionObject) helper.runNoPolyglot("text => text.slice(1, 10)");
                for (int i = 0; i < 32; i++) {
                    TruffleString source = Strings.fromJavaString("!" + (char) ('A' + i) + "\u6d77".repeat(8) + "!");
                    JSFunction.call(other, Undefined.instance, new Object[]{source});
                }
                JSFunctionObject slice = (JSFunctionObject) helper.runNoPolyglot("s => s.slice(1, 10)");
                String padding = "\u6c34".repeat(8192);
                for (int distinct : new int[]{2, 3, 32}) {
                    for (int i = 0; i < 64; i++) {
                        // Non-Latin-1 code units ensure that reading the UTF-16 backing array
                        // observes the original storage rather than inflating a compact string.
                        String expected = (char) ('A' + i % distinct) + "\u6c34".repeat(8);
                        TruffleString source = Strings.fromJavaString("!" + expected + padding);
                        TruffleString result = (TruffleString) JSFunction.call(slice, Undefined.instance, new Object[]{source});
                        assertEquals(expected.length() * Character.BYTES, result.getInternalByteArrayUncached(TruffleString.Encoding.UTF_16).getArray().length);
                        assertEquals(expected, Strings.toJavaString(result));
                    }
                }
            } finally {
                helper.leaveContext();
            }
        }
    }
}
