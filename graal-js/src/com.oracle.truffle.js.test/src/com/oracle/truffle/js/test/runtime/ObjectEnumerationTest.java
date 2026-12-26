/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.test.runtime;

import static com.oracle.truffle.js.lang.JavaScriptLanguage.ID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.graalvm.polyglot.Context;
import org.junit.Test;

import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.builtins.JSDictionary;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.TestHelper;

public class ObjectEnumerationTest {
    @Test
    public void currentValuesAndFreshArrays() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            Object.keys(function Buffer() {});
                            Object.values([]);
                            const records = [{a: 1, b: 2}, {a: 3, b: 4}];
                            function keys(r) { return Object.keys(r); }
                            function values(r) { return Object.values(r); }
                            for (let n = 0; n < 10000; n++) {
                                let i = n & 1;
                                if (keys(records[i])[i] !== (i ? 'b' : 'a') || values(records[i])[i] !== (i ? 4 : 1)) throw Error(n);
                            }
                            const r = records[0];
                            const k = keys(r), v = values(r);
                            r.a = 42;
                            const k2 = keys(r), v2 = values(r);
                            if (k === k2 || v === v2 || v[0] !== 1 || v2[0] !== 42) throw Error('stale value');
                            k[0] = 'changed';
                            v.splice(0, 2, 7);
                            if (k2[0] !== 'a' || v2.join() !== '42,2' || keys(r)[0] !== 'a') throw Error('shared array');
                            r.c = 'three';
                            if (keys(r).join() !== 'a,b,c' || values(r).join() !== '42,2,three') throw Error('added');
                            delete r.b;
                            r.a = r;
                            keys(r).join() === 'a,c' && values(r)[0] === r && values(r)[1] === 'three';
                            """).asBoolean());
        }
    }

    @Test
    public void retainedKeysUseCalleeRealm() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true").build()) {
            assertTrue(context.eval(ID, """
                            const child = Realm.createAllowCrossRealmAccess();
                            const keys = Realm.global(child).Object.keys;
                            const records = [{a: 1, b: 2}, {a: 3, b: 4}];
                            const kept = [null, null];
                            for (let i = 0; i < 10000; ++i) kept[i & 1] = keys(records[i & 1]);
                            if (Object.getPrototypeOf(kept[0]) !== Realm.global(child).Array.prototype) throw Error('realm');
                            kept[0][0] = 'changed';
                            Object.defineProperty(records[1], 'a', {enumerable: false});
                            kept[0] !== kept[1] && kept[1].join() === 'a,b' && keys(records[1]).join() === 'b' &&
                                keys(records[0]).join() === 'a,b' && keys([1,2]).join() === '0,1';
                            """).asBoolean());
        }
    }

    @Test
    public void retainKeysAcrossDestinationChanges() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            const records = [{a: 1, b: 2}, {a: 3, b: 4}];
                            function store(kept, i) {
                                const result = Object.keys(records[i]);
                                kept[i] = result;
                                return result[i];
                            }
                            function fill(kept, n) {
                                for (let j = 0; j < n; j++) {
                                    const i = j & 1;
                                    if (store(kept, i) !== (i ? 'b' : 'a')) throw Error('read');
                                }
                                if (kept[0] === kept[1] || kept.some(a => a.join() !== 'a,b')) throw Error('retention');
                            }
                            const original = [null, null];
                            fill(original, 20000);
                            original[0][0] = 'changed';
                            for (let i = 0; i < 10000; i++) fill([null, null], 2);
                            const fresh = [null, null];
                            fill(fresh, 2);
                            original[0][0] === 'changed' && original[1][0] === 'a' && fresh[0] !== original[0];
                            """).asBoolean());
        }
    }

    @Test
    public void indexedReadsAfterPairMutation() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            function read(a, i) { return a[i]; }
                            const record = {a: 'hi', b: 'hello'};
                            const arrays = [['hi', 'hello'], ['hi', 'hello', 'extra'], Object.keys(record), Object.values(record)];
                            for (let n = 0; n < 10000; n++) {
                                let i = n & 1;
                                for (const a of arrays) {
                                    const want = a === arrays[2] ? (i ? 'b' : 'a') : (i ? 'hello' : 'hi');
                                    if (read(a, i) !== want) throw Error(n);
                                }
                            }
                            if (read(arrays[1], 2) !== 'extra') throw Error('third element');
                            const keys = arrays[2], values = arrays[3];
                            keys.shift();
                            if (read(keys, 0) !== 'b' || read(keys, 1) !== undefined) throw Error('shrunk');
                            values.splice(1, 0, 'middle');
                            if (read(values, 1) !== 'middle' || read(values, 2) !== 'hello') throw Error('grown');
                            delete values[1];
                            Object.setPrototypeOf(values, {1: 'inherited'});
                            const frozen = Object.freeze(Object.keys(record));
                            read(values, 1) === 'inherited' && read(frozen, 1) === 'b' && read(frozen, 2) === undefined;
                            """).asBoolean());
        }
    }

    @Test
    public void keysAfterCacheSaturation() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            function keys(o) { return Object.keys(o); }
                            for (const o of [[], {x: 0}, {y: 0}, {z: 0}]) keys(o);
                            const record = {a: 1, b: 2};
                            const kept = keys(record);
                            const changed = keys(record);
                            changed[0] = 42;
                            changed.reverse();
                            changed.length = 0;
                            const later = keys(record);
                            later.splice(0, 1, record);
                            kept !== later && kept.join() === 'a,b' && keys(record).join() === 'a,b' &&
                                later[0] === record && keys({}).length === 0;
                            """).asBoolean());
        }
    }

    @Test
    public void enumerableStringKeysInOrder() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            const o = {x: 'x', 10: 'ten', [Symbol()]: 0, 2: 'two', y: true};
                            Object.defineProperty(o, 'hidden', {get() { throw Error('hidden'); }});
                            Object.keys(o).join() === '2,10,x,y' && Object.values(o).join() === 'two,ten,x,true' &&
                                JSON.stringify(Object.entries(o)) === '[["2","two"],["10","ten"],["x","x"],["y",true]]';
                            """).asBoolean());
        }
    }

    @Test
    public void sideEffectsDuringEnumeration() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            function values(o) { return Object.values(o); }
                            const obj = {a: 1, b: 2};
                            values(obj);
                            Object.defineProperty(obj, 'a', {get() { delete this.b; this.c = 3; return 9; }});
                            if (Object.keys(obj).join() !== 'a,b' || values(obj).join() !== '9') throw Error('getter');
                            const log = [];
                            const proxy = new Proxy({x: 1, y: 2}, {
                                ownKeys() { log.push('keys'); return ['y', 'x']; },
                                getOwnPropertyDescriptor(t, k) { log.push('desc:' + k); return Reflect.getOwnPropertyDescriptor(t, k); },
                                get(t, k) { log.push('get:' + k); return t[k]; }
                            });
                            Object.keys(proxy).join() === 'y,x' && values(proxy).join() === '2,1' &&
                                log.join() === 'keys,desc:y,desc:x,keys,desc:y,get:y,desc:x,get:x';
                            """).asBoolean());
        }
    }

    @Test
    public void dictionaryConversion() {
        try (TestHelper helper = new TestHelper()) {
            helper.enterContext();
            try {
                var object = (JSDynamicObject) helper.runNoPolyglot("const obj = {a: 1, b: 2}; function read() { return Object.keys(obj).join() + '/' + Object.values(obj).join(); } obj;");
                assertEquals("a,b/1,2", helper.runValue("read()").asString());
                JSDictionary.makeDictionaryObject(object, "test");
                assertEquals("b,c/4,5", helper.runValue("delete obj.a; obj.b = 4; obj.c = 5; read()").asString());
            } finally {
                helper.leaveContext();
            }
        }
    }
}
