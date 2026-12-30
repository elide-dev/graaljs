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
package com.oracle.truffle.js.test.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.jspecify.annotations.Nullable;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

import com.oracle.truffle.api.object.Shape;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.Symbol;
import com.oracle.truffle.js.runtime.builtins.JSDictionary;
import com.oracle.truffle.js.runtime.builtins.JSError;
import com.oracle.truffle.js.runtime.objects.JSAttributes;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.JSProperty;
import com.oracle.truffle.js.runtime.objects.PropertyProxy;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.TestHelper;

@RunWith(Parameterized.class)
public class GlobalPropertyCacheTest {

    @Parameter public boolean multiContext;

    @Parameters(name = "multiContext={0}")
    public static List<Boolean> data() {
        return List.of(false, true);
    }

    @Test
    public void instancePropertyProxyStorageAndShape() {
        Source source = Source.create("js", "function readLazyGlobal() { return lazyGlobal; } readLazyGlobal();");
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null) {
            Shape expectedShape = null;
            for (int i = 0; i < 8; i++) {
                int value = i;
                try (Context context = newContextBuilder(engine).build()) {
                    context.initialize("js");
                    context.enter();
                    try {
                        var global = JavaScriptLanguage.getJSRealm(context).getGlobalObject();
                        JSObjectUtil.defineInstanceProxyProperty(global, Strings.fromJavaString("lazyGlobal"), new PropertyProxy() {
                            @Override
                            public Object get(JSDynamicObject store) {
                                return value;
                            }
                        }, JSAttributes.getDefault());
                        assertEquals(multiContext, JavaScriptLanguage.getJSRealm(context).getContext().isMultiContext());
                        assertEquals(!multiContext, global.getShape().getProperty(Strings.constant("lazyGlobal")).getLocation().isConstant());
                        assertEquals(value, context.eval(source).asInt());
                        if (multiContext) {
                            if (expectedShape != null) {
                                assertSame("Per-context proxy state must not be part of shared shapes", expectedShape, global.getShape());
                            }
                            expectedShape = global.getShape();
                        }
                    } finally {
                        context.leave();
                    }
                }
            }
        }
    }

    @Test
    public void instancePropertyProxyReadAndWrite() {
        Source source = Source.create("js", "(function writeAndRead(value) { lazyGlobal = value; return lazyGlobal; })");
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null) {
            for (int i = 0; i < 3; i++) {
                try (Context context = newContextBuilder(engine).build()) {
                    context.initialize("js");
                    context.enter();
                    try {
                        var global = JavaScriptLanguage.getJSRealm(context).getGlobalObject();
                        PropertyProxy proxy = new PropertyProxy() {
                            private Object value = Undefined.instance;

                            @Override
                            public Object get(JSDynamicObject store) {
                                return value;
                            }

                            @Override
                            public boolean set(JSDynamicObject store, Object newValue) {
                                value = newValue;
                                return true;
                            }
                        };
                        JSObjectUtil.defineInstanceProxyProperty(global, Strings.fromJavaString("lazyGlobal"), proxy, JSAttributes.getDefault());
                        assertEquals(i, context.eval(source).execute(i).asInt());
                        assertEquals(i, proxy.get(global));
                    } finally {
                        context.leave();
                    }
                }
            }
        }
    }

    @Test
    public void lazyInstancePropertyProxyReplacesItself() {
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null;
                        TestHelper helper = new TestHelper(newContextBuilder(engine))) {
            helper.enterContext();
            try {
                var global = helper.getGlobalObject();
                var key = Strings.fromJavaString("lazyGlobal");
                int[] calls = {0};
                JSObjectUtil.defineInstanceProxyProperty(global, key, new PropertyProxy() {
                    @Override
                    public Object get(JSDynamicObject store) {
                        calls[0]++;
                        JSObjectUtil.defineDataProperty(store, key, 42, JSAttributes.getDefault());
                        return 42;
                    }
                }, JSAttributes.getDefault());
                assertEquals(!multiContext, global.getShape().getProperty(key).getLocation().isConstant());
                var read = helper.runValue("(function readLazyGlobal() { return lazyGlobal; })");
                assertEquals(42, read.execute().asInt());
                assertEquals(42, read.execute().asInt());
                assertEquals(1, calls[0]);
                assertFalse(JSProperty.isProxy(global.getShape().getProperty(key)));
            } finally {
                helper.leaveContext();
            }
        }
    }

    @Test
    public void sharedPropertyProxyStorageAndShape() {
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null) {
            Shape expectedShape = null;
            for (int i = 0; i < 3; i++) {
                try (TestHelper helper = new TestHelper(newContextBuilder(engine))) {
                    helper.enterContext();
                    try {
                        JSDynamicObject error = (JSDynamicObject) helper.runNoPolyglot("new Error('error " + i + "')");
                        var property = error.getShape().getProperty(JSError.STACK_NAME);
                        assertEquals(multiContext, helper.getJSContext().isMultiContext());
                        assertTrue(property.getLocation().isConstant());
                        assertSame(JSError.STACK_PROXY, JSProperty.getConstantProxy(property));
                        assertTrue(Strings.toJavaString((TruffleString) JSObject.get(error, JSError.STACK_NAME)).startsWith("Error: error " + i));
                        if (multiContext) {
                            if (expectedShape != null) {
                                assertSame("Shared proxies must retain shared shapes", expectedShape, error.getShape());
                            }
                            expectedShape = error.getShape();
                        }
                    } finally {
                        helper.leaveContext();
                    }
                }
            }
        }
    }

    @Test
    public void constantPropertyProxyAttributeChangePreservesLocation() {
        String[][] cases = {
                        {"new Error('test')", "stack"},
                        {"(function named() {})", "name"},
                        {"/(?<group>a)/.exec('a').groups", "group"},
                        {"/(?<group>a)/.exec('a')", "index"}
        };
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null;
                        TestHelper helper = new TestHelper(newContextBuilder(engine))) {
            helper.enterContext();
            try {
                for (String[] testCase : cases) {
                    JSDynamicObject object = (JSDynamicObject) helper.runNoPolyglot(testCase[0]);
                    var key = Strings.fromJavaString(testCase[1]);
                    var property = object.getShape().getProperty(key);
                    var location = property.getLocation();
                    assertTrue(JSProperty.isProxy(property));
                    assertTrue(location.isConstant());
                    Object value = JSObject.get(object, key);
                    JSObjectUtil.defineDataProperty(helper.getGlobalObject(), Strings.constant("proxyObject"), object, JSAttributes.getDefault());
                    for (boolean enabled : new boolean[]{true, false}) {
                        helper.runVoid("Object.defineProperty(proxyObject, '" + testCase[1] + "', {enumerable: " + enabled + ", writable: " + enabled + "})");
                        property = object.getShape().getProperty(key);
                        assertSame(location, property.getLocation());
                        assertTrue(JSProperty.isProxy(property));
                        assertEquals(enabled, JSProperty.isEnumerable(property));
                        assertEquals(enabled, JSProperty.isWritable(property));
                        assertTrue(JSRuntime.isSameValue(value, JSObject.get(object, key)));
                    }
                }
            } finally {
                helper.leaveContext();
            }
        }
    }

    @Test
    public void instancePropertyProxyAttributeChangePreservesLocationAndShape() {
        Source source = Source.create("js", "function readLazyGlobal() { return lazyGlobal; } readLazyGlobal();");
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null) {
            Shape expectedShape = null;
            for (int i = 0; i < 3; i++) {
                int value = i;
                try (Context context = newContextBuilder(engine).build()) {
                    context.initialize("js");
                    context.enter();
                    try {
                        var global = JavaScriptLanguage.getJSRealm(context).getGlobalObject();
                        var key = Strings.constant("lazyGlobal");
                        PropertyProxy proxy = new PropertyProxy() {
                            @Override
                            public Object get(JSDynamicObject store) {
                                return value;
                            }
                        };
                        JSObjectUtil.defineInstanceProxyProperty(global, key, proxy, JSAttributes.getDefault());
                        var location = global.getShape().getProperty(key).getLocation();
                        assertEquals(!multiContext, location.isConstant());
                        assertEquals(value, context.eval(source).asInt());
                        context.eval("js", "Object.defineProperty(globalThis, 'lazyGlobal', {enumerable: false, writable: false})");
                        var property = global.getShape().getProperty(key);
                        assertSame(location, property.getLocation());
                        assertTrue(JSProperty.isProxy(property));
                        assertSame(proxy, JSDynamicObject.getOrNull(global, key));
                        assertFalse(JSProperty.isEnumerable(property));
                        assertFalse(JSProperty.isWritable(property));
                        assertEquals(value, context.eval(source).asInt());
                        assertFalse(context.eval("js", "Reflect.set(globalThis, 'lazyGlobal', 42)").asBoolean());
                        if (multiContext) {
                            if (expectedShape != null) {
                                assertSame("Attribute changes must not move instance proxies into shared shapes", expectedShape, global.getShape());
                            }
                            expectedShape = global.getShape();
                        }
                    } finally {
                        context.leave();
                    }
                }
            }
        }
    }

    @Test
    public void dictionaryPreservesProxyKeyOrder() {
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null;
                        TestHelper helper = new TestHelper(newContextBuilder(engine))) {
            helper.enterContext();
            try {
                var object = (JSDynamicObject) helper.runNoPolyglot("const obj = {first: 1, [Symbol('a')]: 1}; obj;");
                var lazy = Strings.constant("lazy");
                var symbol = Symbol.create(Strings.constant("b"));
                int[] calls = {0};
                PropertyProxy proxy = new PropertyProxy() {
                    @Override
                    public Object get(JSDynamicObject store) {
                        calls[0]++;
                        return 42;
                    }
                };
                JSObjectUtil.defineInstanceProxyProperty(object, lazy, proxy, JSAttributes.getDefault());
                JSObjectUtil.defineInstanceProxyProperty(object, symbol, proxy, JSAttributes.getDefault());
                helper.runVoid("obj.last = 3; obj[Symbol('c')] = 4; obj[10] = 10; obj[2] = 2;");
                var before = JSObject.ownPropertyKeys(object);
                JSDictionary.makeDictionaryObject(object, "test");
                assertEquals(before, JSObject.ownPropertyKeys(object));
                assertEquals(0, calls[0]);
                assertSame(proxy, JSDynamicObject.getOrNull(object, lazy));
                assertEquals("2,10,first,lazy,last", helper.run("Object.keys(obj).join()"));
                assertEquals("a,b,c", helper.run("Object.getOwnPropertySymbols(obj).map(s => s.description).join()"));
                assertEquals(42, helper.run("obj.lazy"));
                helper.runVoid("Object.defineProperty(obj, 'lazy', {value: 43})");
                assertFalse(JSProperty.isProxy(object.getShape().getProperty(lazy)));
                assertEquals(43, helper.run("obj.lazy"));
                assertEquals(before, JSObject.ownPropertyKeys(object));
                assertTrue(JSObject.delete(object, lazy));
                assertFalse(JSObject.hasOwnProperty(object, lazy));
                assertEquals("2,10,first,last", helper.run("Object.getOwnPropertyNames(obj).join()"));
                JSObjectUtil.defineInstanceProxyProperty(object, lazy, proxy, JSAttributes.getDefault());
                helper.runVoid("obj.end = 5; delete obj.first; obj.first = 6;");
                helper.runVoid("Object.defineProperty(obj, 'lazy', {configurable: false})");
                assertFalse(helper.runBoolean("Reflect.deleteProperty(obj, 'lazy')"));
                assertEquals("2,10,last,lazy,end,first", helper.run("Object.keys(obj).join()"));
            } finally {
                helper.leaveContext();
            }
        }
    }

    @Test
    public void dictionaryPreservesStackKeyOrder() {
        try (Engine engine = multiContext ? JSTest.newEngineBuilder().build() : null;
                        TestHelper helper = new TestHelper(newContextBuilder(engine).option(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "true"))) {
            helper.runVoid("""
                            const obj = {first: 1};
                            Error.captureStackTrace(obj);
                            obj.last = 3;
                            for (let i = 0; i < 1100; ++i) Reflect.set(obj, 'extra' + i, i);
                            """);
            assertEquals("first,stack,last", helper.run("Object.getOwnPropertyNames(obj).slice(0, 3).join()"));
            assertEquals("first,last", helper.run("Object.keys(obj).slice(0, 2).join()"));
            helper.runVoid("delete obj.stack; Error.captureStackTrace(obj); obj.end = 4;");
            assertEquals("extra1099,stack,end", helper.run("Object.getOwnPropertyNames(obj).slice(-3).join()"));
            helper.runVoid("delete obj.stack; obj.stack = 5; obj.tail = 6; Error.captureStackTrace(obj);");
            assertEquals("end,stack,tail", helper.run("Object.keys(obj).slice(-3).join()"));
            assertEquals(1, helper.run("Reflect.ownKeys(obj).filter(k => k === 'stack').length"));
            assertEquals("string", helper.run("typeof obj.stack"));
            helper.runVoid("delete obj.stack; Object.defineProperty(obj, 'stack', {value: 7});");
            assertTrue(helper.runBoolean("try { Error.captureStackTrace(obj); false } catch (e) { e instanceof TypeError }"));
            assertEquals(7, helper.run("obj.stack"));
        }
    }

    private static Context.Builder newContextBuilder(@Nullable Engine engine) {
        Context.Builder builder = JSTest.newContextBuilder();
        if (engine != null) {
            builder.engine(engine);
        }
        return builder;
    }

}
