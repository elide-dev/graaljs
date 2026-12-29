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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.junit.Test;

import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.test.JSTest;

public class ArrayPrototypeBuiltinsTest {

    @Test
    public void testPushCompilesAfterArrayTypeChange() {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        Context.Builder builder = JSTest.newContextBuilder().err(log);
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileOnly", "Array.prototype.push").option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
            builder.option("engine.TraceCompilation", "true");
        }
        try (Context context = builder.build()) {
            // Warm the length setter on doubles, then grow an object array past several capacities.
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            [].push(1.5);
                            const a = [];
                            for (let i = 0; i < 128; i++) {
                                if (a.push({i}) !== i + 1) throw Error("wrong push result");
                            }
                            a.length === 128 && a.every((value, i) => value.i === i);
                            """).asBoolean());
        }
        assertFalse(log.toString(), log.toString().contains("opt failed"));
    }

    @Test
    public void testIntegerSortLexicographicOrder() {
        executeSourceForResult("""
                        const a = [-2147483648, 2147483647, -1, -10, -100, 0, 1, 10, 100, 11, 9, 90, -99, 1000000000];
                        for (let i = 0; i < 1000; ++i) a.push((i * 123456789) | 0);
                        const strings = a.map(String).sort();
                        a.sort().every((n, i) => String(n) === strings[i]);
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testStableSortWithCallbacks() {
        executeSourceForResult("""
                        for (const n of [31, 32, 33, 127, 1000, 4095, 4096, 4097]) {
                            const ordered = Array.from({length:n}, (_, i) => i);
                            let count = 0;
                            function cmp(x, y) { count++; return x-y; }
                            ordered.sort(cmp);
                            ordered.reverse().sort(cmp);
                            if (ordered.some((x, i) => x !== i) || count > 2*n) throw Error('ordered');
                            const a = Array.from({length:n}, (_, i) => ({key:i % 7, i}));
                            a.push(undefined);
                            a.length++;
                            let mutated = false;
                            a.sort((x, y) => {
                                if (!mutated) { a[0] = 'modified'; mutated = true; }
                                return {valueOf() { return x.key === y.key ? NaN : x.key - y.key; }};
                            });
                            if (a[n] !== undefined || !(n in a) || (n+1) in a) throw Error('tail');
                            for (let i = 1; i < n; ++i) {
                                const x = a[i-1], y = a[i];
                                if (x.key > y.key || (x.key === y.key && x.i >= y.i)) throw Error('unstable');
                            }
                            const err = {};
                            try { a.sort(() => { throw err; }); throw Error('missing exception'); }
                            catch (e) { if (e !== err) throw e; }
                        }
                        true;
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testComparatorSnapshotAndStableMerges() {
        executeSourceForResult("""
                        for (const n of [31, 32, 33, 47, 48, 49, 63, 64, 65, 4095, 4096, 4097, 8193, 16385]) {
                            const a = Array.from({length: n}, (_, i) => ({key: (i * 17) % 31, i}));
                            a.length += 2;
                            a[n] = undefined;
                            const compare = (x, y) => x.key === y.key ? NaN : x.key - y.key;
                            const copy = Object.freeze(a).toSorted(compare);
                            if (copy === a || copy.length !== n + 2 || (n + 1) in a) throw Error('source');
                            if (copy[n] !== undefined || copy[n+1] !== undefined || !Object.hasOwn(copy, n+1)) throw Error('holes');
                            const sorted = a.slice().sort(compare);
                            for (let i = 0; i < n; ++i) {
                                if (a[i].i !== i || sorted[i] !== copy[i]) throw Error('snapshot');
                                if (i && (compare(copy[i-1], copy[i]) > 0 ||
                                    (copy[i-1].key === copy[i].key && copy[i-1].i >= copy[i].i))) throw Error('unstable');
                            }
                        }
                        // Exhaust the right run first, including when the left run is partial.
                        for (const size of [31, 32, 33, 63, 64, 65, 1024]) {
                            const input = Array.from({length: size}, (_, i) => (i + 16) % size);
                            const copy = input.toSorted((x, y) => x - y);
                            input.sort((x, y) => x - y);
                            for (let i = 0; i < size; i++) {
                                if (copy[i] !== i || input[i] !== i) throw Error('merge remainder');
                            }
                        }
                        // Insert the last element of each otherwise ordered run after earlier ties.
                        const runs = Array.from({length: 64}, (_, i) => ({key: i % 16 === 15 ? 5 : i % 16, i}));
                        const ties = runs.toSorted((x, y) => (x.key - y.key) / 2 || -0).filter(x => x.key === 5);
                        if (ties.map(x => x.i).join() !== '5,15,21,31,37,47,53,63') throw Error('tie order');
                        for (const input of [[-1, -128, 127, 0], [2147483647, -2147483648, 0], Array.from({length: 65}, (_, i) => i - 32)]) {
                            const expected = input.slice().reverse().sort((a, b) => a - b);
                            const values = input.toSorted((a, b) => {
                                input.length = 0;
                                return a - b;
                            });
                            if (values.join() !== expected.join()) throw Error('integer snapshot');
                            values.push('more');
                            if (values.pop() !== 'more') throw Error('result growth');
                        }
                        const source = Array.from({length: 65}, (_, i) => (i * 7) % 65);
                        let first = true;
                        const result = source.toSorted((x, y) => {
                            if (first) {
                                first = false;
                                source.length = 0;
                                Array.from({length: 50}, (_, i) => -i).toSorted((a,b) => a-b);
                            }
                            return {valueOf() { return x-y; }};
                        });
                        const err = {};
                        try { result.toSorted(() => { throw err; }); throw Error('missing exception'); }
                        catch (e) { if (e !== err) throw e; }
                        result.length === 65 && result.every((x, i) => x === i);
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testFilterPackedIntRetention() {
        executeSourceForResult("""
                        function prefix(input, n) {
                            let calls = 0;
                            const result = input.filter((value, index) => {
                                if (index !== calls++) throw Error('repeated callback');
                                return index < n ? {} : 0;
                            });
                            if (calls !== input.length || result === input || result.length !== n || n in result) throw Error('length');
                            for (let i = 0; i < n; i++) {
                                if (result[i] !== input[i]) throw Error('selected element');
                            }
                            result.push('end');
                            if (result[n] !== 'end') throw Error('append');
                        }
                        for (const len of [8, 9, 32, 64, 65]) {
                            const input = Array.from({length: len}, (_, j) => (j * 17 + 3) % 97);
                            for (const n of [1, len, 0, 8, 9, 12, 13, 18, 19, 27, 28, 32]) prefix(input, Math.min(n, len));
                        }
                        prefix([1000, 1001, 1002, 1003, 1004, 1005, 1006, 1007, 1008], 9);
                        true;
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testFilterPackedIntChanges() {
        executeSourceForResult("""
                        const input = Array.from({length: 12}, (_, i) => i);
                        const calls = [];
                        const result = input.filter(function (value, i, a) {
                            if (a !== input || this !== calls) throw Error('callback arguments');
                            this.push(i);
                            if (i === 0) {
                                a.push(...Array(32).fill(0));
                                a[0] = 99;
                                a[2] = 20;
                            }
                            if (i === 2) {
                                delete a[3];
                                a[4] = 4.5;
                                a[5] = 'five';
                            }
                            if (i === 6) a.length = 7;
                            return i !== 1;
                        }, calls);
                        [result.length, result.join(), calls.join()].join('|');
                        """, value -> assertEquals("5|0,20,4.5,five,6|0,1,2,4,5,6", value.asString()));
    }

    @Test
    public void testFilterPackedIntTransitions() {
        executeSourceForResult("""
                        function check(input) {
                            const calls = [];
                            const result = input.filter((value, i, a) => {
                                calls.push(i);
                                if (i === 0) {
                                    a[0] = -1;
                                    a[1] = 2010;
                                }
                                if (i === 1) {
                                    a.push(...Array(100).fill(0));
                                    a[2] = 2020;
                                }
                                if (i === 2) {
                                    a.length = 3;
                                    Object.setPrototypeOf(a, Object.create(Array.prototype, {
                                        5: {get() {
                                            calls.push('get');
                                            a[7] = 7.5;
                                            return 'inherited';
                                        }}
                                    }));
                                }
                                return true;
                            });
                            if (calls.join() !== '0,1,2,get,5,7') throw Error(calls);
                            if (result.join() !== '1000,2010,2020,inherited,7.5') throw Error(result);
                        }
                        check([1000, 1001, 1002, 1003, 1004, 1005, 1006, 1007, 1008, 1009, 1010, 1011]);
                        check(Array.from({length: 12}, (_, i) => i + 1000));

                        // Shrinking a writable array can leave its storage and element kind unchanged.
                        const packed = Array.from({length: 12}, (_, i) => i + 1000);
                        let calls = 0;
                        const short = packed.filter((value, i) => {
                            if (i === 0) packed.length = 4;
                            calls++;
                            return true;
                        });
                        if (calls !== 4 || short.join() !== '1000,1001,1002,1003') throw Error(short);
                        true;
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testFilterPackedIntSpecies() {
        executeSourceForResult("""
                        const input = Array.from({length: 12}, (_, i) => i);
                        let partial, lookups = 0;
                        input.constructor = { [Symbol.species]: function (length) {
                            if (length !== 0) throw Error('initial length');
                            partial = this;
                        }};
                        const stop = {};
                        try {
                            input.filter((value, i) => {
                                if (i === 3) throw stop;
                                return i !== 1;
                            });
                            throw Error('missing exception');
                        } catch (e) {
                            if (e !== stop) throw e;
                        }
                        if (partial[0] !== 0 || partial[1] !== 2 || 2 in partial) throw Error('partial result');
                        input.constructor = {get [Symbol.species]() {
                            if (++lookups !== 1) throw Error('species lookup');
                            Object.setPrototypeOf(input, Object.create(Array.prototype, {0: {value: 8}}));
                            delete input[0];
                            delete input[2];
                            return Array;
                        }};
                        input.filter((v, i) => i < 4).join();
                        """, value -> assertEquals("8,1,3", value.asString()));
    }

    @Test
    public void testMapPackedIntChanges() {
        executeSourceForResult("""
                        const input = Array.from({length: 6}, (_, i) => i + 1);
                        const calls = [];
                        const result = input.map(function (value, i, a) {
                            if (a !== input || this !== calls) throw Error('callback arguments');
                            this.push(i);
                            if (i === 0) {
                                a.push(...Array(32).fill(0));
                                a[1] = 20;
                            }
                            if (i === 1) {
                                delete a[3];
                                a[4] = 4.5;
                            }
                            return value * 2;
                        }, calls);
                        [result.length, 3 in result, result.join(), calls.join()].join('|');
                        """, value -> assertEquals("6|false|2,40,6,,9,12|0,1,2,4,5", value.asString()));
    }

    @Test
    public void testMapPackedIntWidenResult() {
        executeSourceForResult("""
                        const input = Array.from({length: 4}, (_, i) => i);
                        for (const at of [0, 2, 3]) {
                            for (const other of [0.5, -0, undefined, null, {}, 'text']) {
                                let calls = 0;
                                const result = input.map((v, i) => {
                                    if (i !== calls++) throw Error('unexpected callback');
                                    return i === at ? other : v + 1;
                                });
                                if (calls !== 4 || result === input) throw Error('incomplete map');
                                for (let j = 0; j < 4; j++) {
                                    if (!Object.hasOwn(result, j) || !Object.is(result[j], j === at ? other : j + 1)) throw Error('result');
                                }
                            }
                        }
                        true;
                        """, value -> assertTrue(value.asBoolean()));
    }

    @Test
    public void testMapPackedIntSpecies() {
        executeSourceForResult("""
                        const input = Array.from({length: 4}, (_, i) => i + 1);
                        let partial;
                        input.constructor = { [Symbol.species]: function (length) {
                            partial = this;
                            this.size = length;
                        }};
                        const stop = {};
                        try {
                            input.map((value, i) => {
                                if (i === 2) throw stop;
                                return value * 2;
                            });
                        } catch (e) {
                            if (e !== stop) throw e;
                        }
                        if (partial.size !== 4 || partial[0] !== 2 || partial[1] !== 4 || 2 in partial) throw Error('partial result');
                        input.constructor = {get [Symbol.species]() {
                            Object.setPrototypeOf(input, Object.create(Array.prototype, {0: {value: 8}}));
                            delete input[0];
                            return Array;
                        }};
                        input.map(x => x * 2).join();
                        """, value -> assertEquals("16,4,6,8", value.asString()));
    }

    @Test
    public void testUnshift() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(JavaScriptLanguage.ID, "var o = Object.create({ length: 20000, 10: 'foo' }); Array.prototype.unshift.call(o, 'bar');");

            // inserted "bar"
            Value value = context.eval(JavaScriptLanguage.ID, "o[0]");
            assertTrue(value.isString());
            assertEquals("bar", value.asString());

            // "foo" in prototype
            value = context.eval(JavaScriptLanguage.ID, "o.hasOwnProperty(10)");
            assertTrue(value.isBoolean());
            assertFalse(value.asBoolean());
            value = context.eval(JavaScriptLanguage.ID, "o[10]");
            assertTrue(value.isString());
            assertEquals("foo", value.asString());

            // unshifted "foo"
            value = context.eval(JavaScriptLanguage.ID, "o.hasOwnProperty(11)");
            assertTrue(value.isBoolean());
            assertTrue(value.asBoolean());
            value = context.eval(JavaScriptLanguage.ID, "o[11]");
            assertTrue(value.isString());
            assertEquals("foo", value.asString());
        }
    }

    // note: more tests, especially around Strings, are in js/array_to_reversed.js
    public static class ToReversedTests {
        @Test
        public void reversesNumberArrays() {
            String src = "[41, 42, 43, 44, 45].toReversed();";
            Integer[] expected = new Integer[]{45, 44, 43, 42, 41};

            testArray(src, expected.length, expected);

            src = "[1, 2, 3, 4, 5].toReversed();";
            expected = new Integer[]{5, 4, 3, 2, 1};

            testArray(src, expected.length, expected);
        }

        @Test
        public void reversesStringArrays() {
            String src = "['a', 'b', 'c', 'd', 'e'].toReversed();";
            String[] expected = new String[]{"e", "d", "c", "b", "a"};

            testArray(src, expected.length, expected);

            src = "['abcd', 'hello', 't2xs', 'fge^?'].toReversed();";
            expected = new String[]{"fge^?", "t2xs", "hello", "abcd"};

            testArray(src, expected.length, expected);
        }

        @Test
        public void reverseComplexArray() {
            String src = "['hello', null, undefined, 0].toReversed();";
            Object[] expected = new Object[]{0, null, null, "hello"};

            testArray(src, expected.length, expected);
        }

        @Test
        public void reverseComplexArrayUsingPrototypeCall() {
            String src = "Array.prototype.toReversed.call(['hello', null, undefined, 0]);";
            Object[] expected = new Object[]{0, null, null, "hello"};

            testArray(src, expected.length, expected);
        }
    }

    public static class ToSortedTests {
        @Test
        public void throwsTypeErrorIfCompareFunctionIsInvalid() {
            String src = "[41, 42, 43, 44, 45].toSorted(32);";
            try {
                executeSourceForResult(src, value -> {
                });
                fail("expected TypeError to be thrown");
            } catch (PolyglotException e) {
                assertEquals("TypeError: The comparison function must be either a function or undefined", e.getMessage());
            }
        }

        @Test
        public void sortWithDefaultComparator() {
            String src = "[45, 43, 41, 42, 44].toSorted();";
            Integer[] expected = new Integer[]{41, 42, 43, 44, 45};

            testArray(src, expected.length, expected);
        }

        @Test
        public void sortNumberArray() {
            String src = "[41, 42, 43, 44, 45].toSorted((a, b) => b - a);";
            Integer[] expected = new Integer[]{45, 44, 43, 42, 41};

            testArray(src, expected.length, expected);
        }

        @Test
        public void complexComparator() {
            // Comparator moves uneven numbers to the front
            String src = "[1, 2, 3, 4, 5].toSorted((a, b) => {" +
                            "   if (a % 2 == 0) return 1;" +
                            "   else if (b % 2 == 0) return -1;" +
                            "   else return a - b;" +
                            "});";
            Integer[] expected = new Integer[]{1, 3, 5, 2, 4};

            testArray(src, expected.length, expected);
        }

        @Test
        public void sortWithPrototypeCall() {
            String src = "Array.prototype.toSorted.call([45, 43, 41, 42, 44])";
            Integer[] expected = new Integer[]{41, 42, 43, 44, 45};

            testArray(src, expected.length, expected);

            src = "Array.prototype.toSorted.call([41, 42, 43, 44, 45], (a, b) => b - a);";
            expected = new Integer[]{45, 44, 43, 42, 41};

            testArray(src, expected.length, expected);
        }

        @Test
        public void sortString() {
            String src = "Array.prototype.toSorted.call('dcba')";

            String[] expected = new String[]{"a", "b", "c", "d"};
            testArray(src, expected.length, expected);

            src = "Array.prototype.toSorted.call('abcd', (a, b) => 0)";
            testArray(src, expected.length, expected);

            src = "Array.prototype.toSorted.call('dcba', (a, b) => 0)";
            expected = new String[]{"d", "c", "b", "a"};
            testArray(src, expected.length, expected);
        }

        @Test
        public void testToSortedComplexComparator() {
            String[] expected = new String[]{"a", "b", "c", "d"};

            String src = "Array.prototype.toSorted.call('abcd', (a, b) => String(a).localeCompare(String(b)))";
            testArray(src, expected.length, expected);

            src = "Array.prototype.toSorted.call('dcba', (a, b) => String(a).localeCompare(String(b)))";
            testArray(src, expected.length, expected);
        }
    }

    private static void testArray(String src, long arrayLength, Object[] result) {
        executeSourceForResult(src, value -> {
            assertEquals(arrayLength, value.getArraySize());

            for (int i = 0; i < arrayLength; i++) {
                assertEquals(result[i], value.getArrayElement(i).as(Object.class));
            }
        });
    }

    private static void executeSourceForResult(String src, Consumer<Value> consumer) {
        Context.Builder builder = JSTest.newContextBuilder();
        builder.option(JSContextOptions.ECMASCRIPT_VERSION_NAME, JSContextOptions.ECMASCRIPT_VERSION_STAGING);
        try (Context context = builder.build()) {
            var value = context.eval(JavaScriptLanguage.ID, src);
            consumer.accept(value);
        }
    }

}
