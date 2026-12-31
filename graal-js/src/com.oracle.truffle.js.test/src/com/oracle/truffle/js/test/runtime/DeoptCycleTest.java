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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.junit.Test;

import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.access.HasPropertyCacheNode;
import com.oracle.truffle.js.nodes.access.PropertyGetNode;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSOrdinary;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.test.JSTest;

public class DeoptCycleTest {

    private static Engine newEngine(String root) {
        Engine.Builder builder = JSTest.newEngineBuilder();
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileOnly", root).option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        return builder.build();
    }

    @Test
    public void obsoleteShapesCountTowardsReadCacheLimits() {
        try (Context context = JSTest.newContextBuilder().build()) {
            var realm = JavaScriptLanguage.getJSRealm(context);
            var jsContext = realm.getContext();
            var has = HasPropertyCacheNode.create(Strings.VALUE, jsContext);
            var own = HasPropertyCacheNode.create(Strings.VALUE, jsContext, true);
            var read = PropertyGetNode.create(Strings.VALUE, jsContext);
            context.enter();
            try {
                // Invalidate each entry before the next miss, so the live chain never grows.
                for (int i = 0; i <= jsContext.getPropertyCacheLimit(); i++) {
                    JSObject descriptor = JSOrdinary.create(jsContext, realm);
                    JSObject.set(descriptor, Strings.fromJavaString("key" + i), 0);
                    JSObject.set(descriptor, Strings.VALUE, 1);
                    assertTrue(has.hasProperty(descriptor));
                    assertTrue(own.hasProperty(descriptor));
                    assertEquals(1, read.getValue(descriptor));
                    var shape = descriptor.getShape();
                    JSObject.set(descriptor, Strings.VALUE, Strings.EMPTY_STRING);
                    assertFalse(shape.isValid());
                }
                assertEquals(1, NodeUtil.findAllNodeInstances(has, HasPropertyCacheNode.GenericHasPropertyCacheNode.class).size());
                assertEquals(1, NodeUtil.findAllNodeInstances(own, HasPropertyCacheNode.GenericHasPropertyCacheNode.class).size());
                assertEquals(1, NodeUtil.findAllNodeInstances(read, PropertyGetNode.GenericPropertyGetNode.class).size());
                JSObject empty = JSOrdinary.create(jsContext, realm);
                assertFalse(has.hasProperty(empty));
                assertFalse(own.hasProperty(empty));
                assertEquals(42, read.getValueOrDefault(empty, 42));
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void denseWritesDoNotRepeatedlyInvalidateCompiledLoops() {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        Context.Builder builder = JSTest.newContextBuilder().err(log);
        if (Engine.supportsCompilation()) {
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
            builder.option("engine.OSRCompilationThreshold", "16384").option("engine.TraceCompilationDetails", "true");
        }
        try (Context context = builder.build()) {
            assertEquals(96 * 4095, context.eval(ID, """
                            function denseWrites() {
                                const a = [];
                                let sum = 0;
                                for (let round = 0; round < 96; round++) {
                                    a.length = 0;
                                    for (let i = 0; i < 4096; i++) {
                                        a[i] = i;
                                    }
                                    sum += a[4095];
                                }
                                return sum;
                            }
                            denseWrites();
                            """).asInt());
        }
        // Allow initial specialization, but catch a loop that deoptimizes on every append.
        String trace = log.toString();
        long invalidations = trace.lines().filter(line -> line.contains("opt inval.") && line.contains("<OSR>")).count();
        assertTrue(trace, invalidations < 8);
    }

    @Test
    public void compiledDescriptorCheck() {
        try (Engine engine = newEngine("formatProperty");
                        Context context = JSTest.newContextBuilder().engine(engine).build()) {
            assertTrue(context.eval(ID, """
                            function formatProperty(descriptor) {
                                return 'value' in descriptor;
                            }
                            let correct = true;
                            for (let i = 0; i < 32; i++) {
                                const descriptor = { ['key' + i]: i, value: 1 };
                                correct &&= formatProperty(descriptor);
                                descriptor.value = 'widen';
                            }
                            correct && !formatProperty(Object.getOwnPropertyDescriptor({get x() {}}, 'x'))
                                && formatProperty(Object.create({value: 0}));
                            """).asBoolean());
        }
    }

    @Test
    public void compiledDescriptorKinds() {
        try (Engine engine = newEngine("formatProperty");
                        Context context = JSTest.newContextBuilder().engine(engine).build()) {
            assertTrue(context.eval(ID, """
                            function formatProperty(desc, expected, own, inherited) {
                                return ('value' in desc) === (own || inherited) &&
                                    Object.prototype.hasOwnProperty.call(desc, 'value') === own &&
                                    desc.value === expected;
                            }
                            const values = [1, 'x', undefined, null, 2.5, {}, Symbol(), 1n];
                            const accessor = Object.getOwnPropertyDescriptor({get x() { throw Error(); }}, 'x');
                            const inherited = Object.create({value: 7});
                            let correct = true;
                            for (let i = 0; i < 64; i++) {
                                const v = values[i % values.length];
                                const data = Object.getOwnPropertyDescriptor({x: v}, 'x');
                                correct &&= formatProperty(data, v, true, false);
                                correct &&= formatProperty(accessor, undefined, false, false);
                                correct &&= formatProperty({value: v, enumerable: true}, v, true, false);
                                correct &&= formatProperty(inherited, 7, false, true);
                            }
                            correct;
                            """).asBoolean());
        }
    }

    @Test
    public void compiledContextBoundPromiseReactions() {
        try (Engine engine = newEngine("PromiseResolveRootNode");
                        Context context = JSTest.newContextBuilder().engine(engine).option(JSContextOptions.ASYNC_CONTEXT_NAME, "true").build()) {
            context.eval(ID, """
                            const store = new AsyncContext.Variable();
                            const values = [1, 'two', 3.5, true, {}, null, undefined, 42n];
                            let count = 0;
                            for (let i = 0; i < 64; i++) {
                                let resolve;
                                const pending = new Promise(r => resolve = r);
                                const expected = values[i % values.length];
                                store.run(i, () => pending.then(value => {
                                    if (store.get() === i && Object.is(value, expected)) count++;
                                }));
                                resolve(expected);
                            }
                            """);
            assertEquals(64, context.eval(ID, "count").asInt());
            assertTrue(context.eval(ID, "store.get() === undefined").asBoolean());
        }
    }
}
