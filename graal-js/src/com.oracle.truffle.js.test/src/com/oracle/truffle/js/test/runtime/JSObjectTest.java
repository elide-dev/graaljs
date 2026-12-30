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
package com.oracle.truffle.js.test.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.api.object.HiddenKey;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.nodes.access.HasPropertyCacheNode;
import com.oracle.truffle.js.nodes.access.PropertyGetNode;
import com.oracle.truffle.js.nodes.access.PropertySetNode;
import com.oracle.truffle.js.runtime.JSErrorType;
import com.oracle.truffle.js.runtime.JSException;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSArray;
import com.oracle.truffle.js.runtime.builtins.JSOrdinary;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.PropertyDescriptor;
import com.oracle.truffle.js.test.JSTest;

public class JSObjectTest extends JSTest {

    private static final TruffleString X = Strings.constant("x");
    private static final TruffleString Y = Strings.constant("y");
    private static final TruffleString Z = Strings.constant("z");

    @Override
    public void setup() {
        super.setup();
        testHelper.enterContext();
    }

    @Override
    public void close() {
        testHelper.leaveContext();
        super.close();
    }

    private JSObject createOrdinaryObject() {
        return JSOrdinary.create(testHelper.getJSContext(), testHelper.getRealm());
    }

    @Test
    public void testAbsentHiddenProperty() {
        JSObject obj = createOrdinaryObject();
        HiddenKey key = new HiddenKey("optional");
        assertNull(JSObjectUtil.getHiddenProperty(obj, key));
        JSObjectUtil.putHiddenProperty(obj, key, 42);
        assertEquals(42, JSObjectUtil.getHiddenProperty(obj, key));
    }

    @Test
    public void testSetGet() {
        JSObject obj = createOrdinaryObject();
        JSObject.set(obj, X, 10);
        assertEquals(10, JSObject.get(obj, X));
        JSObject.set(obj, Y, 20);
        assertEquals(10, JSObject.get(obj, X));
        assertEquals(20, JSObject.get(obj, Y));
    }

    @Test
    public void testPropertyCacheParents() {
        var context = testHelper.getJSContext();
        var get = PropertyGetNode.create(X, context);
        var has = HasPropertyCacheNode.create(X, context);
        var set = PropertySetNode.create(X, false, context, false);
        JSObject a = createOrdinaryObject();
        JSObject b = createOrdinaryObject();
        // Give X distinct locations and invalidate the assumed-final values.
        JSObject.set(b, Y, 0);
        JSObject.set(a, X, 0);
        JSObject.set(a, X, 41);
        JSObject.set(b, X, 0);
        JSObject.set(b, X, 42);
        checkCaches(get, has, set, a, 41, 43);
        checkCaches(get, has, set, b, 42, 44);

        // Invalidate the tail so pruning must copy the retained head and adopt its children.
        var oldShape = a.getShape();
        JSObject.set(a, X, Z);
        assertFalse(oldShape.isValid());
        checkCaches(get, has, set, a, Z, Y);
        checkCaches(get, has, set, b, 44, 46);
    }

    @Test
    public void testPropertyCacheSharedLayout() {
        var context = testHelper.getJSContext();
        var get = PropertyGetNode.create(X, context);
        var has = HasPropertyCacheNode.create(X, context);
        var set = PropertySetNode.create(X, false, context, false);
        JSObject a = createOrdinaryObject();
        JSObject b = createOrdinaryObject();
        JSObject.set(a, X, 1);
        JSObject.set(b, X, 2);
        JSObject.set(b, Y, 3);
        checkCaches(get, has, set, a, 1, 4);
        checkCaches(get, has, set, b, 2, 5);
        checkCaches(get, has, set, a, 4, 6.5);
        checkCaches(get, has, set, b, 5, 7.5);
        checkCaches(get, has, set, a, 6.5, 8.5);
        assertEquals(3, JSObject.get(b, Y));
    }

    @Test
    public void testPropertyCachePrototypeChanges() {
        testHelper.runVoid("""
                        const proto = {x: 1};
                        const child = Object.create(proto);
                        function check(expected) {
                            if (child.x !== expected || ('x' in child) !== (expected !== undefined)) throw Error();
                        }
                        check(1);
                        proto.y = 0;
                        check(1);
                        proto.x = 2.5;
                        check(2.5);
                        Object.defineProperty(proto, 'x', {get() { return this.y + 1; }});
                        child.y = 41;
                        check(42);
                        delete proto.x;
                        check(undefined);
                        """);
    }

    private static void checkCaches(PropertyGetNode get, HasPropertyCacheNode has, PropertySetNode set, JSObject obj, Object expected, Object replacement) {
        assertTrue(has.hasProperty(obj));
        assertTrue(NodeUtil.verify(has));
        assertEquals(expected, get.getValue(obj));
        assertTrue(NodeUtil.verify(get));
        set.setValue(obj, replacement);
        assertTrue(NodeUtil.verify(set));
        assertEquals(replacement, JSObject.get(obj, X));
    }

    @Test
    public void testRemove() {
        JSObject obj = createOrdinaryObject();
        JSObject.set(obj, X, 10);
        JSObject.set(obj, Y, 20);
        assertEquals(10, JSObject.get(obj, X));
        assertEquals(20, JSObject.get(obj, Y));
        assertEquals(2, JSObject.ownPropertyKeys(obj).size());

        JSObject.delete(obj, X);
        assertEquals(20, JSObject.get(obj, Y));
        assertEquals(1, JSObject.ownPropertyKeys(obj).size());
        assertEquals(Y, JSObject.ownPropertyKeys(obj).get(0));
        assertEquals(false, JSObject.hasProperty(obj, X));
    }

    @Test
    public void testRemove2() {
        JSObject obj = createOrdinaryObject();
        JSObject.set(obj, X, 10);
        JSObject.set(obj, Y, 20);
        assertEquals(10, JSObject.get(obj, X));
        assertEquals(20, JSObject.get(obj, Y));
        assertEquals(2, JSObject.ownPropertyKeys(obj).size());

        JSObject.delete(obj, X);
        assertEquals(20, JSObject.get(obj, Y));
        assertEquals(1, JSObject.ownPropertyKeys(obj).size());
        assertEquals(Y, JSObject.ownPropertyKeys(obj).get(0));
        assertEquals(false, JSObject.hasProperty(obj, X));

        JSObject.set(obj, X, 11);
        assertEquals(11, JSObject.get(obj, X));
        assertEquals(20, JSObject.get(obj, Y));
        assertEquals(2, JSObject.ownPropertyKeys(obj).size());
        assertTrue(JSObject.ownPropertyKeys(obj).contains(X) && JSObject.ownPropertyKeys(obj).contains(Y));
        assertEquals(true, JSObject.hasProperty(obj, X));
        assertEquals(true, JSObject.hasProperty(obj, Y));

        JSObject.delete(obj, X);
        JSObject.delete(obj, X);

        JSObject.set(obj, X, 12);
        JSObject.delete(obj, Y);
        JSObject.set(obj, Z, 13);

        JSObject.set(obj, Y, 21);
        assertEquals(3, JSObject.ownPropertyKeys(obj).size());
    }

    @Test
    public void testDeleteArrayNonIndexProperty() {
        for (long index : new long[]{-1, 4294967295L, 4294967296L, 9999999999L, 9007199254740991L}) {
            for (boolean configurable : new boolean[]{false, true}) {
                for (boolean resultWhenNotPresent : new boolean[]{false, true}) {
                    JSObject array = JSArray.createEmpty(testHelper.getJSContext(), testHelper.getRealm(), 0);
                    TruffleString key = Strings.fromLong(index);
                    JSObject.defineOwnProperty(array, key, PropertyDescriptor.createData(42, true, true, configurable));
                    assertTrue(JSArray.isJSFastArray(array));
                    if (configurable) {
                        assertTrue(JSObject.delete(array, index, false, resultWhenNotPresent));
                        assertFalse(JSObject.hasOwnProperty(array, key));
                        assertEquals(resultWhenNotPresent, JSObject.delete(array, index, false, resultWhenNotPresent));
                    } else {
                        assertFalse(JSObject.delete(array, index, false, resultWhenNotPresent));
                        assertThrows(() -> JSObject.delete(array, index, true, resultWhenNotPresent), JSException.class,
                                        exception -> assertEquals(JSErrorType.TypeError, exception.getErrorType()));
                        assertEquals(42, JSObject.get(array, key));
                    }
                    assertEquals(0, JSArray.arrayGetLength(array));
                    assertTrue(JSArray.isJSFastArray(array));
                }
            }
        }
    }

    @Test
    public void propertyTest() {
        JSObject po = createOrdinaryObject();
        for (int i = 0; i < 10000; i++) {
            JSObject.set(po, Strings.fromInt(i), i);
        }
        boolean ok = true;
        for (int i = 0; i < 10000; i++) {
            ok = ok && (i == (Integer) JSObject.get(po, Strings.fromInt(i)));
        }
        assertTrue(ok);
    }
}
