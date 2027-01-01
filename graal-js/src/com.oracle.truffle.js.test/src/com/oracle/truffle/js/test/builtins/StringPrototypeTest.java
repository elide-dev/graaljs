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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.junit.Test;

import com.oracle.truffle.js.builtins.StringPrototypeBuiltins;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.Symbol;
import com.oracle.truffle.js.test.JSTest;

/**
 * String.prototype.* behavior not sufficiently tested by test262.
 */
public class StringPrototypeTest {

    @Test
    public void iteratorLookupUsesSymbolIdentity() {
        var builtins = StringPrototypeBuiltins.BUILTINS;
        var iterator = Symbol.SYMBOL_ITERATOR;
        assertNotNull(builtins.lookupFunctionByKey(iterator));
        assertNull(builtins.lookupFunctionByKey(Symbol.create(iterator.getName())));
        assertNull(builtins.lookupFunctionByKey(iterator.getName()));
    }

    private static boolean testIntl(String sourceText) {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value result = context.eval(Source.newBuilder(JavaScriptLanguage.ID, sourceText, "string-prototype-test").buildLiteral());
            return result.asBoolean();
        }
    }

    private static Value evalWithLocale(String code, String locale) {
        try (Context context = JSTest.newContextBuilder().option("js.locale", locale).build()) {
            return context.eval(JavaScriptLanguage.ID, code);
        }
    }

    @Test
    public void applyFromCodePointPreservesArrayAndCallSemantics() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const original = String.fromCodePoint;
                            function convert(xs) { return String.fromCodePoint.apply(null, xs); }
                            const xs = [0x1f642, 0xd800, 0x41, 0x10ffff];
                            const expected = original(...xs);
                            if (convert(xs) !== expected) throw Error("UTF-16");
                            xs.length = 0;
                            for (let i = 0; i < 10000; i++) xs.push(0x10000 + i);
                            if (convert(xs) !== original(...xs)) throw Error("dense");
                            xs.length = 2;
                            if (convert(xs) !== original(0x10000, 0x10001)) throw Error("length");
                            for (const invalid of [-1, 0x110000, 1.5]) {
                                try { convert([0x41, invalid]); throw Error("no error"); }
                                catch (e) { if (!(e instanceof RangeError)) throw e; }
                            }
                            const events = [];
                            const sparse = [0x41, 0, { valueOf() { events.push("number"); return 67; } }];
                            delete sparse[1];
                            Object.setPrototypeOf(sparse, {get 1() { events.push("get"); return 66; }});
                            if (convert(sparse) !== "ABC" || events.join() !== "get,number") throw Error("order");
                            String.fromCodePoint = function fromCodePoint() { return arguments.length; };
                            if (convert(xs) !== 2) throw Error("overridden function");
                            String.fromCodePoint = new Proxy(original, {apply() { return "proxy"; }});
                            convert(xs) === "proxy" && original.apply(null, xs) === original(...xs);
                            """).asBoolean());
        }
    }

    @Test
    public void testCodePointAtRotatingIndices() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const read = (s, i) => s.codePointAt(i);
                            const rows = [
                                ["aZ", [97, 90]],
                                ["\\u03bb\\u00ff\\u805e", [0x3bb, 255, 0x805e]],
                                ["\\ud83d\\ude00", [0x1f600, 0xde00]],
                                ["\\ud840x\\udc00\\ud800", [0xd840, 120, 0xdc00, 0xd800]],
                                ["\\ud800\\ud800\\udc00", [0xd800, 0x10000, 0xdc00]],
                                ["", []]
                            ];
                            for (const [s, expected] of rows) {
                                const padded = "x".repeat(64) + s + "y".repeat(64);
                                for (const text of [s, padded.slice(64, 64 + s.length), s.repeat(12)]) {
                                    for (let i = 0; i < text.length; ++i) {
                                        if (read(text, i) !== expected[i % s.length]) throw Error(i);
                                    }
                                    if (read(text, -1) !== undefined || read(text, text.length) !== undefined) throw Error("bounds");
                                }
                            }
                            String.prototype.charCodeAt = () => { throw Error("unexpected call"); };
                            if (read("x", 0) !== 120) throw Error("charCodeAt");
                            String.prototype.codePointAt = i => i + 42;
                            read("x", 0) === 42;
                            """).asBoolean());
        }
    }

    @Test
    public void testCodePointAtCoercions() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const log = [];
                            const receiver = {toString() { log.push("string"); return "ab"; }};
                            const index = {valueOf() { log.push("index"); return 1.9; }};
                            const read = (s, i) => String.prototype.codePointAt.call(s, i);
                            if (read("ab", 1) !== 98 || read(receiver, index) !== 98) throw Error("coercion");
                            try { read(null, index); throw Error("null"); } catch (e) { if (!(e instanceof TypeError)) throw e; }
                            try { read("ab", 0n); throw Error("bigint"); } catch (e) { if (!(e instanceof TypeError)) throw e; }
                            log.join() === "string,index" && "ab".codePointAt() === 97 &&
                                read("ab", NaN) === 97 && read("ab", -0.9) === 97 &&
                                read("ab", Infinity) === undefined && read("ab", -Infinity) === undefined;
                            """).asBoolean());
        }
    }

    @Test
    public void testLocaleCompare() {
        assertTrue(testIntl("'abc'.localeCompare('abc') === 0;"));
        assertFalse(testIntl("'abc'.localeCompare('def') === 0;"));
    }

    @Test
    public void testToLocaleLowerCase() {
        String code = "'I'.toLocaleLowerCase()";
        assertEquals("i", evalWithLocale(code, "de").asString());
        assertEquals("\u0131", evalWithLocale(code, "tr").asString());
    }

    @Test
    public void testToLocaleUpperCase() {
        String code = "'i'.toLocaleUpperCase()";
        assertEquals("I", evalWithLocale(code, "de").asString());
        assertEquals("\u0130", evalWithLocale(code, "tr").asString());
    }

    @Test
    public void testLiteralReplaceLength() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.STRING_LENGTH_LIMIT_NAME, "32").build()) {
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            const base = "a".repeat(30), face = String.fromCodePoint(0x1F600);
                            const replace = (s, needle) => s.replace(needle, face);
                            const exact = replace(base + ":", ":") === base + face;
                            const miss = replace(base + "aa", ":") === base + "aa";
                            const empty = replace(base, "") === face + base;
                            let threw = false;
                            try { replace(base + "a", ""); } catch (e) { threw = e instanceof RangeError; }
                            const dynamic = r => base.replace("", r);
                            const first = dynamic("x") === "x" + base;
                            let tooLong = 0;
                            for (const r of ["abc", "$'", () => "abc"]) {
                                try { dynamic(r); } catch (e) { if (e instanceof RangeError) tooLong++; }
                            }
                            exact && miss && empty && threw && first && tooLong === 3;
                            """).asBoolean());
        }
    }

    @Test
    public void testSingleUnitReplace() {
        assertTrue(testIntl("""
                        const replace = (s, r) => s.replace("&", r);
                        for (const n of [1, 7, 16, 17, 64, 65]) {
                            for (const c of ["a", "\\u00e9", "\\u754c"]) {
                                const base = c.repeat(n);
                                if (replace(base, ";") !== base) throw Error("miss");
                                for (const pos of [0, n >> 1, n - 1]) {
                                    const left = base.slice(0, pos), right = base.slice(pos + 1);
                                    const input = left + "&" + right;
                                    for (const r of [";", "&", "$", "\\u00ff", "\\u754c", String.fromCharCode(0xdc00)]) {
                                        if (replace(input, r) !== left + r + right) throw Error("replacement");
                                    }
                                }
                            }
                        }
                        replace("&a&b", ";") === ";a&b" && replace("", ";") === "" &&
                            replace("a&b", "$&") === "a&b" && replace("a&b", "$$") === "a$b" &&
                            replace("a&b", (m, i, s) => m + i + s) === "a&1a&bb" &&
                            "a&b&".replace(/&/g, ";") === "a;b;";
                        """));
    }

    @Test
    public void testSingleUnitReplaceChangingKeys() {
        assertTrue(testIntl("""
                        const replace = (s, needle, value) => s.replace(needle, value);
                        const wide = "\\u6c34".repeat(8192);
                        const chars = ["\\u6c34", "\\u754c", String.fromCharCode(0), String.fromCharCode(0xd800)];
                        for (let i = 0; i < 100; i++) {
                            const a = chars[i % 4], b = chars[(i + 1) % 4];
                            const needle = (wide + a).substring(wide.length);
                            const replacement = (wide + b).substring(wide.length);
                            const input = "!" + a + "!" + a;
                            if (replace(input, needle, replacement) !== "!" + b + "!" + a) throw Error("wrong replacement");
                        }
                        replace("abc", "", "x") === "xabc" && replace("abc", "a", "") === "bc";
                        """));
    }

    @Test
    public void testSingleUnitReplaceSurrogates() {
        assertTrue(testIntl("""
                        const hi = String.fromCharCode(0xd83d), lo = String.fromCharCode(0xde00);
                        const change = s => s.replace(hi, "x");
                        change(hi + lo) === "x" + lo && change(hi + "a") === "xa" &&
                            (hi + lo).replace(lo, "x") === hi + "x" && ("x" + lo).replace("x", hi) === hi + lo;
                        """));
    }

    @Test
    public void testReplaceLiteralAndSubstitutions() {
        assertTrue(testIntl("""
                        const s = "12345678&abcdefgh";
                        const replace = r => s.replace("&", r);
                        const first = replace(";") === "12345678;abcdefgh";
                        const trace = [];
                        const coerce = value => ({toString() { trace.push(value); return value; }});
                        const result = String.prototype.replace.call(coerce("abc"), coerce("b"), coerce("-"));
                        first && replace("") === "12345678abcdefgh" &&
                            "abc".replace("b", "$$") === "a$c" && "abc".replace("b", "$&") === "abc" &&
                            "abc".replace("b", "$`/$'") === "aa/cc" && "abc".replace("b", "$x") === "a$xc" &&
                            "abc".replace("b", (m, i, str) => str[i] + m) === "abbc" &&
                            s.replace({ [Symbol.replace]() { return 42; } }, ";") === 42 &&
                            result === "a-c" && trace.join() === "abc,b,-";
                        """));
    }

    @Test
    public void testReplaceAllRedefinedFlags() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, String.valueOf(2021)).build()) {
            // Checks that String.prototype.replaceAll does not refuse the regexp
            // as non-global one. There is no match intentionally. There would be
            // an infinite loop if there was a match (because RegExpBuiltinExec
            // checks [[OriginalFlags]], not flags property i.e. thinks that
            // the regexp is not global and does not set lastIndex when a match is found).
            String code = "var re = /a/; Object.defineProperty(re, 'flags', {value: 'g'}); 'c'.replaceAll(re, 'b');";
            Value result = context.eval(JavaScriptLanguage.ID, code);
            assertTrue(result.isString());
            assertEquals("c", result.asString());
        }
    }

    @Test
    public void testReplaceAllCustomNonGlobalRegExp() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, String.valueOf(2021)).build()) {
            String code = "var searchValue = { [Symbol.match]: true, flags: '' }; var expectedError = false; try { 'a'.replaceAll(searchValue, 'b') } catch (e) { expectedError = e instanceof TypeError }";
            Value result = context.eval(JavaScriptLanguage.ID, code);
            assertTrue(result.isBoolean());
            assertEquals(true, result.asBoolean());
        }
    }

    @Test
    public void testReplaceAllCustomGlobalRegExp() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, String.valueOf(2021)).build()) {
            String code = "var searchValue = { [Symbol.match]: true, flags: 'g', [Symbol.replace]: () => 42 }; 'a'.replaceAll(searchValue, 'b');";
            Value result = context.eval(JavaScriptLanguage.ID, code);
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());
        }
    }

    @Test
    public void testReplaceAllReplaceValueToString() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, String.valueOf(2021)).build()) {
            String code = "var toStringCount = 0; var replaceValue = { toString() { toStringCount++; return 'b'; } }; 'aa'.replaceAll('a', replaceValue); toStringCount;";
            Value result = context.eval(JavaScriptLanguage.ID, code);
            assertTrue(result.isNumber());
            assertEquals(1, result.asInt());
        }
    }

}
