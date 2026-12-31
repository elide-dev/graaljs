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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.jspecify.annotations.Nullable;
import org.junit.Test;

import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.object.HiddenKey;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.control.AbstractAwaitNode;
import com.oracle.truffle.js.nodes.promise.AsyncHandlerRootNode;
import com.oracle.truffle.js.nodes.promise.CreateResolvingFunctionNode;
import com.oracle.truffle.js.nodes.promise.PromiseReactionJobNode;
import com.oracle.truffle.js.runtime.JSAgent;
import com.oracle.truffle.js.runtime.JSAgentWaiterList.WaiterRecord;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.JSFrameUtil;
import com.oracle.truffle.js.runtime.JavaScriptRootNode;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.PromiseHook;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.Symbol;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.builtins.JSPromiseObject;
import com.oracle.truffle.js.runtime.interop.ScopeVariables;
import com.oracle.truffle.js.runtime.objects.AsyncContext;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.TestHelper;

public class PromiseReactionTest {
    @Test
    public void allSettledCountsEachElementOnce() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const inputs = [Promise.resolve(), Promise.resolve(), Promise.resolve()];
                            const callbacks = [];
                            for (const input of inputs) {
                                input.then = (resolve, reject) => callbacks.push([resolve, reject]);
                            }
                            let result;
                            Promise.allSettled(inputs).then(value => { result = value; });
                            callbacks[1][1]('second');
                            callbacks[1][0]('ignored');
                            callbacks[1][1]('ignored');
                            callbacks[0][0]('first');
                            callbacks[0][1]('ignored');
                            callbacks[0][0]('ignored');
                            """);
            assertEquals("undefined", context.eval(ID, "typeof result").asString());
            context.eval(ID, "callbacks[2][0]('last'); callbacks[2][1]('ignored');");
            assertEquals("fulfilled:first,rejected:second,fulfilled:last",
                            context.eval(ID, "result.map(r => r.status + ':' + (r.value ?? r.reason)).join()").asString());
        }
    }

    @Test
    public void allUsesTheAggregateRejectFunction() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const first = Promise.resolve();
                            first.then = (resolve, reject) => { resolve('first'); reject('failed'); };
                            let result;
                            Promise.all([first, Promise.resolve('last')]).then(
                                () => { result = 'fulfilled'; },
                                reason => { result = reason; });
                            """);
            assertEquals("failed", context.eval(ID, "result").asString());
        }
    }

    @Test
    public void testPendingAndSettledOrder() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            for (const reject of [false, true]) {
                                let settle;
                                const p = new Promise((yes, no) => { settle = reject ? no : yes; });
                                const observe = i => p.then(x => log.push(x + i), e => log.push(e - i));
                                for (let i = 0; i < 10; i++) observe(i);
                                Promise.resolve().then(() => log.push('before'));
                                settle(reject ? -10 : 10);
                                Promise.resolve().then(() => log.push('after'));
                                observe(10);
                                log.push('sync');
                            }
                            """);
            assertEquals("sync,sync,before,10,11,12,13,14,15,16,17,18,19,after,20,before,-10,-11,-12,-13,-14,-15,-16,-17,-18,-19,after,-20",
                            context.eval(ID, "log.join(',')").asString());
        }
    }

    @Test
    public void testChangingListenerCountsAtOneSite() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            function notify(count) {
                                let resolve;
                                const source = new Promise(done => { resolve = done; });
                                for (let i = 0; i < count; ++i) {
                                    source.then(value => log.push(value + i));
                                }
                                resolve(count * 10);
                            }
                            for (const count of [1, 0, 3, 1, 0, 2]) notify(count);
                            log.push('sync');
                            """);
            assertEquals("sync,10,30,31,32,10,20,21", context.eval(ID, "log.join(',')").asString());
        }
    }

    @Test
    public void testAwaitAndForwarding() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            async function observe(p) {
                                try { log.push(await p); } catch (e) { log.push('caught ' + e); }
                            }
                            observe(Promise.resolve(1));
                            observe(Promise.reject(2));
                            observe(Promise.resolve(3).then(null, 42));
                            observe(Promise.reject(4).then(42, null));
                            observe(Promise.resolve(5).then(x => { throw x; }));
                            observe(Promise.reject(6).then(null, x => x + 1));
                            log.push('sync');
                            """);
            assertEquals("sync,1,caught 2,3,caught 4,caught 5,7", context.eval(ID, "log.join(',')").asString());
        }
    }

    @Test
    public void testChangingPromiseStateAtOneAwait() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            const values = [
                                () => 1,
                                () => Promise.resolve(2),
                                () => Promise.reject(3),
                                () => Promise.resolve().then(() => { throw 4; }),
                                () => ({then(_, reject) { reject(5); }}),
                                () => 6
                            ];
                            (async () => {
                                for (const value of values) {
                                    try { log.push(await value()); }
                                    catch (error) { log.push('caught ' + error); }
                                }
                            })();
                            Promise.resolve().then(() => log.push('tick'));
                            log.push('sync');
                            """);
            assertEquals("sync,1,tick,2,caught 3,caught 4,caught 5,6", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testManyAwaitContinuations() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            const workers = Array.from({length: 16}, (_, i) => eval(
                                '(async function worker' + i + '(p) { log.push(' + i + ' + await p); })'));
                            const ready = Promise.resolve(1);
                            for (const worker of workers) worker(ready);
                            for (const worker of workers.slice().reverse()) worker(ready);
                            """);
            assertEquals("1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,16,15,14,13,12,11,10,9,8,7,6,5,4,3,2,1", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testFulfilledAwaitJobsInSharedEngine() {
        Source source = Source.create(ID, """
                        const log = [];
                        async function twice(value) {
                            log.push(await value);
                            log.push(await Promise.resolve(value + 1));
                        }
                        twice(seed);
                        Promise.resolve().then(() => log.push("middle"));
                        twice(seed + 2);
                        """);
        try (Engine engine = JSTest.newEngineBuilder().build()) {
            for (int i = 0; i < 4; i++) {
                try (Context context = JSTest.newContextBuilder().engine(engine).build()) {
                    context.getBindings(ID).putMember("seed", i);
                    context.eval(source);
                    assertEquals(i + ",middle," + (i + 2) + "," + (i + 1) + "," + (i + 3), context.eval(ID, "log.join()").asString());
                }
            }
        }
    }

    @Test
    public void testFulfilledAwaitAsyncParent() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ASYNC_STACK_TRACES_NAME, "true").build()) {
            context.eval(ID, """
                            let stack;
                            async function inner() {
                                await Promise.resolve(1);
                                throw new Error("after await");
                            }
                            async function outer() { return await inner(); }
                            outer().catch(error => stack = error.stack);
                            """);
            assertEquals(true, context.eval(ID, "stack.includes('inner') && stack.includes('outer')").asBoolean());
        }
    }

    @Test
    public void testFulfilledAwaitHostQueue() {
        try (Context context = JSTest.newContextBuilder().build()) {
            List<PromiseReactionRecord> routed = new ArrayList<>();
            var agent = new JSAgent(false) {
                boolean custom;


                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                protected boolean hasCustomPromiseJobQueue() {
                    return custom;
                }

                @Override
                protected boolean routePromiseJob(JSFunctionObject job, @Nullable PromiseReactionRecord reaction, @Nullable JobCallback then) {
                    assertNotNull(reaction);
                    routed.add(reaction);
                    return false;
                }

                @Override
                public Object getPromiseReactionFallbackQueue(Object oppositeHandler, AsyncContext registrationContext) {
                    throw new AssertionError("An already fulfilled await has a handler");
                }
            };
            JavaScriptLanguage.getJSRealm(context).setAgent(agent);
            context.eval(ID, """
                            let seen, resolve;
                            async function observe(value) { seen = await value; }
                            observe(1);
                            observe(new Promise(r => resolve = r));
                            """);
            assertEquals(1, context.eval(ID, "seen").asInt());
            assertEquals(0, routed.size());
            // Routing must be checked when the job is enqueued, even after this site has run.
            agent.custom = true;
            context.eval(ID, "resolve(2); observe(42);");
            assertEquals(42, context.eval(ID, "seen").asInt());
            assertEquals(2, routed.size());
            PromiseReactionRecord reaction = routed.get(0);
            assertNull(reaction.getCapability());
            JSFunctionObject handler = (JSFunctionObject) Objects.requireNonNull(reaction.getHandler()).callback();
            assertNotNull(JSObjectUtil.getHiddenProperty(handler, AbstractAwaitNode.ASYNC_TARGET));
            assertNotNull(JSObjectUtil.getHiddenProperty(handler, AbstractAwaitNode.ASYNC_CONTEXT));
            assertNotNull(JSObjectUtil.getHiddenProperty(handler, AbstractAwaitNode.ASYNC_GENERATOR));
        }
    }

    @Test
    public void testPendingAwaitListAccess() throws ReflectiveOperationException {
        Field fulfill = JSPromiseObject.class.getDeclaredField("promiseFulfillReactions");
        Field reject = JSPromiseObject.class.getDeclaredField("promiseRejectReactions");
        fulfill.setAccessible(true);
        reject.setAccessible(true);
        for (boolean inspectFulfill : List.of(false, true)) {
            try (TestHelper helper = new TestHelper()) {
                helper.runVoid("""
                                var settle, fail, seen;
                                var pending = new Promise((resolve, reject) => { settle = resolve; fail = reject; });
                                (async () => {
                                    try { seen = await pending; } catch (error) { seen = 'caught ' + error; }
                                })();
                                """);
                JSPromiseObject pending = (JSPromiseObject) helper.requireBinding(Strings.constant("pending"));
                Object snapshot = fulfill.get(pending);
                assertEquals(true, snapshot instanceof AbstractAwaitNode.AwaitState);
                assertSame(snapshot, reject.get(pending));
                assertEquals(true, pending.isHandled());
                var list = inspectFulfill ? pending.getPromiseFulfillReactions() : pending.getPromiseRejectReactions();
                assertNotNull(list);
                assertEquals(1, list.size());
                PromiseReactionRecord reaction = list.get(0);
                assertEquals(inspectFulfill, reaction.isFulfill());
                assertSame(Objects.requireNonNull(reaction.getHandler()).callback(), reaction.getHandlerCallback());
                assertSame(snapshot, (inspectFulfill ? reject : fulfill).get(pending));
                list.clear();
                assertSame(list, inspectFulfill ? pending.getPromiseFulfillReactions() : pending.getPromiseRejectReactions());
                helper.runVoid(inspectFulfill ? "fail(42)" : "settle(42)");
                assertEquals(inspectFulfill ? "caught 42" : "42", helper.run("String(seen)"));
                assertNull(pending.getPromiseFulfillReactions());
                assertNull(pending.getPromiseRejectReactions());
            }
        }
    }

    @Test
    public void testPendingAwaitSecondObserver() {
        for (boolean reject : List.of(false, true)) {
            try (TestHelper helper = new TestHelper()) {
                helper.runVoid("""
                                var settle, fail, log = [];
                                var pending = new Promise((resolve, reject) => { settle = resolve; fail = reject; });
                                async function observe(name) {
                                    try { log.push(name + await pending); } catch (e) { log.push(name + e); }
                                }
                                observe("a");
                                pending.then(v => log.push("b" + v), e => log.push("b" + e));
                                observe("c");
                                """);
                JSPromiseObject pending = (JSPromiseObject) helper.requireBinding(Strings.constant("pending"));
                assertNull(pending.getSingleFulfillReaction());
                assertEquals(3, Objects.requireNonNull(pending.getPromiseFulfillReactions()).size());
                assertEquals(3, Objects.requireNonNull(pending.getPromiseRejectReactions()).size());
                helper.runVoid(reject ? "fail(7)" : "settle(7)");
                assertEquals("a7,b7,c7", helper.run("log.join()"));
            }
        }
    }

    @Test
    public void testPendingAwaitHooks() {
        for (boolean late : List.of(false, true)) {
            try (Context context = JSTest.newContextBuilder().build()) {
                int[] events = new int[4];
                PromiseHook hook = (type, promise, parent) -> events[type]++;
                var js = JavaScriptLanguage.getJSContext(context);
                if (!late) {
                    js.setPromiseHook(hook);
                }
                context.eval(ID, """
                                let settle, seen;
                                const pending = new Promise(resolve => { settle = resolve; });
                                (async () => { seen = await pending; })();
                                """);
                if (late) {
                    js.setPromiseHook(hook);
                }
                context.eval(ID, "settle(42)");
                assertEquals(42, context.eval(ID, "seen").asInt());
                // Only a hook present at suspension creates an observable throwaway capability.
                assertEquals(late ? 0 : 1, events[PromiseHook.TYPE_BEFORE]);
                assertEquals(late ? 0 : 1, events[PromiseHook.TYPE_AFTER]);
                assertEquals(late ? 2 : 3, events[PromiseHook.TYPE_RESOLVE]);
            }
        }
    }

    @Test
    public void testPendingAwaitCrossRealmRouting() {
        var builder = JSTest.newContextBuilder().option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true").option(JSContextOptions.TESTV8_MODE_NAME, "true");
        for (boolean reject : List.of(false, true)) {
            try (Context context = builder.build()) {
                var parent = JavaScriptLanguage.getJSRealm(context);
                var agent = new JSAgent(false) {
                    boolean custom;
                    @Nullable JSFunctionObject routed;
                    @Nullable PromiseReactionRecord record;

                    @Override
                    public void wake() {
                        throw new AssertionError();
                    }

                    @Override
                    protected boolean hasCustomPromiseJobQueue() {
                        return custom;
                    }

                    @Override
                    protected boolean routePromiseJob(JSFunctionObject job, @Nullable PromiseReactionRecord reaction, @Nullable JobCallback then) {
                        routed = job;
                        record = reaction;
                        return false;
                    }
                };
                parent.setAgent(agent);
                context.eval(ID, """
                                const child = Realm.createAllowCrossRealmAccess();
                                let settle, fail;
                                const pending = new Promise((r, j) => { settle = r; fail = j; });
                                pending.constructor = Realm.eval(child, 'Promise');
                                Realm.global(child).pending = pending;
                                Realm.eval(child, '(async () => { try { globalThis.seen = await pending; } catch (e) { globalThis.seen = e; } })()');
                                """);
                agent.custom = true;
                context.eval(ID, reject ? "fail(1)" : "settle(1)");
                assertEquals(1, context.eval(ID, "Realm.global(child).seen").asInt());
                assertSame(parent, Objects.requireNonNull(agent.routed).getRealm());
                assertEquals(reject, Objects.requireNonNull(agent.record).isReject());
                assertNotSame(parent, ((JSFunctionObject) Objects.requireNonNull(agent.record.getHandler()).callback()).getRealm());
            }
        }
    }

    @Test
    public void testAwaitSnapshotAcrossSuspensions() {
        try (TestHelper helper = new TestHelper(JSTest.newContextBuilder().option(JSContextOptions.ASYNC_STACK_TRACES_NAME, "true"))) {
            helper.runVoid("""
                            var fail, finish, log = [];
                            var first = new Promise((_, reject) => { fail = reject; });
                            var second = new Promise(resolve => { finish = resolve; });
                            function identity(p) { return p; }
                            (async function twice() {
                                try { await identity(first); } catch (e) { log.push(e); }
                                log.push(await identity(second));
                            })();
                            """);
            JSPromiseObject first = (JSPromiseObject) helper.requireBinding(Strings.constant("first"));
            assertEquals(1, AbstractAwaitNode.findAsyncStackFramesFromPromise(first).size());
            PromiseReactionRecord fulfillment = first.getSingleFulfillReaction();
            assertNotNull(fulfillment);
            PromiseReactionRecord rejection = Objects.requireNonNull(first.getPromiseRejectReactions()).get(0);
            JSFunctionObject rejected = (JSFunctionObject) Objects.requireNonNull(rejection.getHandler()).callback();
            Object target = JSObjectUtil.getHiddenProperty(rejected, AbstractAwaitNode.ASYNC_TARGET);
            Object frame = JSObjectUtil.getHiddenProperty(rejected, AbstractAwaitNode.ASYNC_CONTEXT);
            Object callNode = JSObjectUtil.getHiddenProperty(rejected, AbstractAwaitNode.ASYNC_CALL_NODE);
            assertNotNull(target);
            assertNotNull(frame);
            assertNotNull(callNode);

            helper.runVoid("fail('rejected');");
            // Inspect the original fulfillment for the first time after the next suspension.
            JSFunctionObject fulfilled = (JSFunctionObject) Objects.requireNonNull(fulfillment.getHandler()).callback();
            assertNotSame(rejected, fulfilled);
            assertSame(target, JSObjectUtil.getHiddenProperty(fulfilled, AbstractAwaitNode.ASYNC_TARGET));
            assertSame(frame, JSObjectUtil.getHiddenProperty(fulfilled, AbstractAwaitNode.ASYNC_CONTEXT));
            assertSame(callNode, JSObjectUtil.getHiddenProperty(fulfilled, AbstractAwaitNode.ASYNC_CALL_NODE));
            JSPromiseObject second = (JSPromiseObject) helper.requireBinding(Strings.constant("second"));
            PromiseReactionRecord next = second.getSingleFulfillReaction();
            assertNotNull(next);
            assertNotSame(fulfilled, Objects.requireNonNull(next.getHandler()).callback());
            helper.runVoid("finish('fulfilled');");
            assertEquals("rejected,fulfilled", helper.run("log.join()"));
        }
    }

    @Test
    public void testHandlerIdentityAndContext() {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("var handler = x => x, p = new Promise(() => {}); p.then(handler);");
            Object callback = helper.requireBinding(Strings.constant("handler"));
            JSPromiseObject promise = (JSPromiseObject) helper.requireBinding(Strings.constant("p"));
            PromiseReactionRecord reaction = promise.getSingleFulfillReaction();
            JobCallback job = Objects.requireNonNull(reaction).getHandler();
            assertSame(callback, Objects.requireNonNull(job).callback());
            assertSame(reaction.getAsyncContextMapping(), job.asyncContextSnapshot());
            assertSame(job, reaction.getHandler());

            AsyncContext mapping = reaction.getAsyncContextMapping();
            JobCallback custom = new JobCallback(callback, mapping, new Object());
            assertSame(custom, PromiseReactionRecord.createForRegistration(null, custom, true, mapping, Undefined.instance).getHandler());
            AsyncContext other = mapping.withMapping(Symbol.createPrivate(Strings.constant("other")), 42);
            JobCallback different = new JobCallback(callback, other);
            assertSame(different, PromiseReactionRecord.createForRegistration(null, different, true, mapping, Undefined.instance).getHandler());
            assertSame(job, PromiseReactionRecord.create(null, job, true, mapping, Undefined.instance).getHandler());
        }
    }

    @Test
    public void testEscapedResolvingFunctions() throws InteropException {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("""
                            var yes, no, log = [];
                            var p = new Promise((resolve, reject) => { yes = resolve; no = reject; });
                            for (const f of [yes, no]) {
                                if (Object.hasOwn(f, 'prototype')) throw new Error('unexpected prototype');
                                f.prototype = 42;
                                Object.freeze(f);
                            }
                            (async () => { log.push(await Promise.resolve(p)); })();
                            """);
            Object promise = helper.requireBinding(Strings.constant("p"));
            for (String name : List.of("yes", "no")) {
                JSFunctionObject function = (JSFunctionObject) helper.requireBinding(Strings.constant(name));
                RootCallTarget target = (RootCallTarget) JSFunction.getFunctionData(function).getCallTarget();
                AsyncHandlerRootNode root = (AsyncHandlerRootNode) target.getRootNode();
                assertSame(promise, root.getAsyncStackTraceInfo(function).promise);

                // A debugger reading an uninitialized receiver must see the argument, never the internal capture.
                FrameDescriptor.Builder builder = FrameDescriptor.newBuilder();
                int slot = builder.addSlot(FrameSlotKind.Object, JSFrameUtil.THIS_SLOT_ID, null);
                VirtualFrame frame = Truffle.getRuntime().createVirtualFrame(JSArguments.createZeroArg(promise, function), builder.build());
                frame.setObject(slot, Undefined.instance);
                ScopeVariables scope = ScopeVariables.create(frame, true, target.getRootNode(), frame);
                helper.enterContext();
                try {
                    assertSame(promise, InteropLibrary.getUncached().readMember(scope, "this"));
                } finally {
                    helper.leaveContext();
                }
            }

            // The original pair is locked before reading then. The thenable job gets a fresh pair.
            helper.runVoid("""
                            yes.call(no, { get then() {
                                log.push('get');
                                no('reentrant');
                                return (resolve, reject) => {
                                    log.push('then');
                                    resolve('first');
                                    reject('second');
                                };
                            }});
                            no('late');
                            log.push('sync');
                            Promise.resolve().then(() => log.push('tick'));
                            """);
            assertEquals("get,sync,then,tick,first", helper.run("log.join()"));
        }
    }

    @Test
    public void testOverlappingPreparedThenables() throws ReflectiveOperationException {
        Context.Builder builder = JSTest.newContextBuilder();
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileOnly", "HostReactionDrain").option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        try (Context context = builder.build()) {
            JSAgent agent = JavaScriptLanguage.getJSRealm(context).getAgent();
            Field queueField = JSAgent.class.getDeclaredField("promiseJobsQueue");
            queueField.setAccessible(true);
            Deque<?> queue = (Deque<?>) queueField.get(agent);
            context.enter();
            agent.interopBoundaryEnter();
            try {
                context.eval(ID, """
                                const log = [];
                                function adopt(id) {
                                    const obj = {get then() {
                                        log.push('get' + id);
                                        return function(resolve, reject) {
                                            log.push(this === obj);
                                            if (id === 1) adopt(3);
                                            resolve(id);
                                            reject('ignored');
                                            throw new Error('ignored');
                                        };
                                    }};
                                    Promise.resolve(obj).then(v => log.push(v));
                                }
                                adopt(1);
                                adopt(2);
                                """);
                assertEquals(2, queue.size());
                Object[] a = (Object[]) queue.getLast();
                Object[] b = (Object[]) queue.getFirst();
                assertNotSame(a, b);
                JSFunctionObject job = (JSFunctionObject) JSArguments.getFunctionObject(a);
                assertSame(job, JSArguments.getFunctionObject(b));
                assertEquals(true, CreateResolvingFunctionNode.isPreparedThenableJobTarget(JSFunction.getCallTarget(job)));
                assertFalse(PromiseReactionJobNode.isReactionJobTarget(JSFunction.getCallTarget(job)));
                var drain = new HostReactionDrain(JavaScriptLanguage.getJSContext(context).getLanguage(), job).getCallTarget();
                assertEquals(3, drain.call(queue));
                while (!queue.isEmpty()) {
                    JSFunction.call((Object[]) queue.removeLast());
                }
            } finally {
                agent.interopBoundaryExit();
                context.leave();
            }
            assertEquals("get1,get2,true,get3,true,true,1,2,3", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testSpeciesAndThenable() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            class Custom extends Promise {
                                static get [Symbol.species]() { log.push('species'); return Promise; }
                            }
                            const p = Custom.resolve(1).then(x => ({
                                get then() {
                                    log.push('getter');
                                    return resolve => { log.push('then'); resolve(x + 1); };
                                }
                            }));
                            log.push(p.constructor === Promise);
                            p.then(x => log.push(x));
                            Promise.resolve().then(() => log.push('tick'));
                            """);
            assertEquals("species,true,getter,tick,then,2", context.eval(ID, "log.join(',')").asString());
        }
    }

    @Test
    public void testLiveHostReactionLists() {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("""
                            var log = [], reject, fail;
                            var a = new Promise((_, no) => { reject = no; });
                            var b = new Promise((_, no) => { fail = no; });
                            var handler = e => log.push('host' + e);
                            b.catch(e => log.push('early' + e));
                            """);
            JSAgent agent = helper.getRealm().getAgent();
            for (String name : List.of("a", "b")) {
                JSPromiseObject promise = (JSPromiseObject) helper.requireBinding(Strings.fromJavaString(name));
                var rejections = promise.getPromiseRejectReactions();
                assertNotNull(rejections);
                int previousSize = rejections.size();
                var handler = agent.hostMakeJobCallback(helper.requireBinding(Strings.constant("handler")));
                rejections.addUncached(PromiseReactionRecord.create(null, handler, false, agent.getAsyncContextMapping(), Undefined.instance));
                helper.runVoid(name + ".catch(e => log.push('late' + e));");
                assertSame(rejections, promise.getPromiseRejectReactions());
                assertEquals(previousSize + 2, rejections.size());
                assertEquals(previousSize + 1, Objects.requireNonNull(promise.getPromiseFulfillReactions()).size());
                helper.runVoid(name.equals("a") ? "reject(1)" : "fail(2)");
                assertNull(promise.getPromiseFulfillReactions());
                assertNull(promise.getPromiseRejectReactions());
            }
            assertEquals("host1,late1,early2,host2,late2", helper.run("log.join(',')"));
        }
    }

    @Test
    public void testPendingChainForwarding() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            const inc = x => x + 1;
                            async function observe(first) {
                                try { log.push(await Promise.resolve(1).then(first).then(inc)); }
                                catch (e) { log.push('caught ' + e); }
                            }
                            observe(inc);
                            observe(() => { throw 42; });
                            Promise.resolve().then(() => log.push('tick'));
                            log.push('sync');
                            """);
            assertEquals("sync,tick,3,caught 42", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testIndependentRejectionAfterFulfillmentListMutation() {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("""
                            var reject, seen;
                            var p = new Promise((_, no) => { reject = no; });
                            var handler = error => { seen = error; };
                            """);
            JSAgent agent = helper.getRealm().getAgent();
            AsyncContext mapping = AsyncContext.empty().withMapping(Symbol.createPrivate(Strings.constant("registration")), 1);
            AsyncContext previous = agent.asyncContextSwap(mapping);
            try {
                helper.runVoid("p.then(null, handler);");
            } finally {
                agent.asyncContextSwap(previous);
            }
            JSPromiseObject promise = (JSPromiseObject) helper.requireBinding(Strings.constant("p"));
            PromiseReactionRecord first = promise.getSingleFulfillReaction();
            var fulfillments = promise.getPromiseFulfillReactions();
            assertNotNull(fulfillments);
            fulfillments.clear();
            assertSame(fulfillments, promise.getPromiseFulfillReactions());
            var rejections = promise.getPromiseRejectReactions();
            assertNotNull(rejections);
            assertEquals(1, rejections.size());
            PromiseReactionRecord rejection = rejections.get(0);
            assertSame(Objects.requireNonNull(first).getCapability(), rejection.getCapability());
            assertSame(mapping, rejection.getAsyncContextMapping());
            assertSame(mapping, Objects.requireNonNull(rejection.getHandler()).asyncContextSnapshot());
            assertSame(helper.requireBinding(Strings.constant("handler")), rejection.getHandler().callback());
            helper.runVoid("reject(42);");
            assertEquals(42, helper.run("seen"));
        }
    }

    @Test
    public void testHandlerlessReactionFallbackQueue() {
        List<PromiseReactionRecord> routed = new ArrayList<>();
        try (Context context = JSTest.newContextBuilder().allowExperimentalOptions(true).option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true").build()) {
            var parent = JavaScriptLanguage.getJSRealm(context);
            Object childQueue = new Object();
            List<AsyncContext> registrations = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                protected boolean hasCustomPromiseJobQueue() {
                    return true;
                }

                @Override
                protected boolean routePromiseJob(JSFunctionObject job, @Nullable PromiseReactionRecord reaction, @Nullable JobCallback then) {
                    assertNotNull(reaction);
                    routed.add(reaction);
                    return false;
                }

                @Override
                public @Nullable Object getPromiseReactionFallbackQueue(Object oppositeHandler, AsyncContext registrationContext) {
                    registrations.add(registrationContext);
                    return ((JSFunctionObject) oppositeHandler).getRealm() == parent ? null : childQueue;
                }
            };
            parent.setAgent(agent);
            context.eval(ID, """
                            const child = Realm.create();
                            const unused = Realm.eval(child, "() => { throw Error('wrong handler'); }");
                            const log = [];
                            const ok = v => log.push(v);
                            let resolve, reject;
                            const a = new Promise(yes => resolve = yes);
                            const b = new Promise((_, no) => reject = no);
                            """);
            AsyncContext mapping = AsyncContext.empty().withMapping(Symbol.createPrivate(Strings.constant("queue")), 42);
            agent.interopBoundaryEnter();
            try {
                // With an empty mapping the queue token must still take the host enqueue path.
                context.eval(ID, """
                                Promise.resolve(1).then(undefined, unused).then(ok, ok);
                                Promise.reject(2).then(unused).then(ok, ok);
                                """);
                AsyncContext previous = agent.asyncContextSwap(mapping);
                try {
                    context.eval(ID, """
                                    a.then(null, unused).then(ok, ok);
                                    b.then(unused, 42).then(ok, ok);
                                    """);
                } finally {
                    agent.asyncContextSwap(previous);
                }
                assertEquals(List.of(AsyncContext.empty(), AsyncContext.empty(), mapping, mapping), registrations);
                context.eval(ID, "resolve(3); reject(4)");
                assertEquals(4, routed.size());
                int index = 0;
                for (PromiseReactionRecord reaction : routed) {
                    assertSame(childQueue, reaction.getFallbackQueue());
                    assertNull(reaction.getHandler());
                    assertSame(registrations.get(index++), reaction.getAsyncContextMapping());
                }
                // Neither an absent pair nor an already selected handler needs the fallback.
                context.eval(ID, """
                                Promise.resolve(5).then().then(ok, ok);
                                Promise.reject(6).then(undefined, null).then(ok, ok);
                                Promise.resolve(7).then(ok, unused);
                                Promise.reject(8).then(unused, ok);
                                """);
                for (PromiseReactionRecord reaction : routed.subList(4, routed.size())) {
                    assertNull(reaction.getFallbackQueue());
                }
                assertEquals(4, registrations.size());
            } finally {
                agent.interopBoundaryExit();
            }
            context.eval(ID, "void 0");
            assertEquals("7,8,1,2,3,4,5,6", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testCompiledCrossRealmReactions() {
        Context.Builder builder = JSTest.newContextBuilder().option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true").option(JSContextOptions.TESTV8_MODE_NAME, "true");
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileImmediately", "true").option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        try (Context context = builder.build()) {
            // Make the shared reaction root's handler call generic in the main realm before
            // crossing into the child. A lost profile update causes repeated deoptimization.
            assertEquals(636800, context.eval(ID, """
                            const child = Realm.createAllowCrossRealmAccess();
                            const local = [], foreign = [];
                            for (let i = 0; i < 16; i++) {
                                local.push(new Function('v', 'return v + ' + i));
                                foreign.push(Realm.eval(child, '(v) => v - ' + i));
                            }
                            let sum = 0;
                            for (let round = 0; round < 200; round++) {
                                for (const h of local) Promise.resolve(round).then(h).then(v => { sum += v; });
                                TestV8.runMicrotasks();
                                for (const h of foreign) Promise.resolve(round).then(h).then(v => { sum += v; });
                                TestV8.runMicrotasks();
                            }
                            sum;
                            """).asInt());
        }
    }

    @Test
    public void testAwaitNormalAndAbruptResumption() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval(ID, """
                            const log = [];
                            const error = {};
                            async function run(count) {
                                let value = 0;
                                for (let i = 0; i < count; ++i) value = await (value + 1);
                                log.push(value);
                            }
                            for (const n of [8, 2, 1, 0]) run(n);
                            (async () => {
                                try { await Promise.reject(error); }
                                catch (e) { log.push(e === error); }
                                log.push(await undefined === undefined);
                                log.push(await null === null);
                                log.push(await error === error);
                            })();
                            """);
            assertEquals("0,1,true,2,true,true,true,8", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testCompiledAwaitFallbackInSharedEngine() {
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        Engine.Builder builder = JSTest.newEngineBuilder().err(log);
        if (Engine.supportsCompilation()) {
            builder.option("engine.TraceCompilation", "true").option("engine.CompileOnly", "compiledAwaitFallback").option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        Source source = Source.create(ID, """
                        async function compiledAwaitFallback(p) {
                            try { return await p; } catch (e) { return -e; }
                        }
                        let resolve, log = [];
                        const pending = new Promise(r => resolve = r);
                        pending.then(v => log.push(v));
                        compiledAwaitFallback(pending).then(v => log.push(v + 1));
                        compiledAwaitFallback(Promise.reject(7)).then(v => log.push(v));
                        resolve(41);
                        """);
        try (Engine engine = builder.build();
                        Context first = JSTest.newContextBuilder().engine(engine).build();
                        Context second = JSTest.newContextBuilder().engine(engine).build()) {
            for (Context context : List.of(first, second)) {
                context.eval(source);
                assertEquals("41,-7,42", context.eval(ID, "log.join()").asString());
            }
        }
        assertFalse(log.toString(), log.toString().contains("opt failed"));
    }

    @Test
    public void testFirstReactionInSharedEngine() {
        Engine.Builder builder = JSTest.newEngineBuilder();
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileOnly", "PromiseResolveRootNode").option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        // Resolve a pending promise so the shared resolve root enqueues each realm's first job.
        Source source = Source.create(ID, """
                        let resolve, value;
                        new Promise(r => resolve = r).then(x => value = x);
                        resolve(42);
                        """);
        try (Engine engine = builder.build()) {
            for (int i = 0; i < 32; i++) {
                try (Context context = JSTest.newContextBuilder().engine(engine).build()) {
                    context.eval(source);
                    assertEquals(42, context.eval(ID, "value").asInt());
                }
            }
        }
    }

    @Test
    public void testHostQueueCheckpoints() {
        try (Context context = JSTest.newContextBuilder().allowExperimentalOptions(true).option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true").build()) {
            var parent = JavaScriptLanguage.getJSRealm(context);
            Object parentQueue = new Object();
            Deque<JSFunctionObject> childQueue = new ArrayDeque<>();
            List<JobCallback> thenables = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                protected boolean hasCustomPromiseJobQueue() {
                    return true;
                }

                @Override
                public Object getPromiseReactionFallbackQueue(Object oppositeHandler, AsyncContext registrationContext) {
                    return queueFor(oppositeHandler);
                }

                private Object queueFor(Object callback) {
                    return ((JSFunctionObject) callback).getRealm() == parent ? parentQueue : childQueue;
                }

                @Override
                protected boolean routePromiseJob(JSFunctionObject job, @Nullable PromiseReactionRecord reaction, @Nullable JobCallback then) {
                    Object target;
                    if (reaction != null) {
                        target = reaction.getHandler() == null ? reaction.getFallbackQueue() : queueFor(reaction.getHandler().callback());
                    } else if (then != null) {
                        thenables.add(then);
                        target = queueFor(then.callback());
                    } else {
                        return false;
                    }
                    if (target == childQueue) {
                        childQueue.addLast(job);
                        return true;
                    }
                    return false;
                }
            };
            parent.setAgent(agent);
            context.eval(ID, """
                            const child = Realm.createAllowCrossRealmAccess();
                            const log = [];
                            const record = Realm.eval(child, "v => log.push(v)");
                            Realm.global(child).log = log;
                            const unused = () => log.push('wrong');
                            let settle;
                            const pending = new Promise(resolve => settle = resolve);
                            """);
            context.enter();
            agent.interopBoundaryEnter();
            try {
                context.eval(ID, """
                                Realm.global(child).unused = unused;
                                Realm.eval(child, "Promise.resolve(1).then(undefined, unused).then(v => log.push(v)); 0");
                                """);
                assertEquals(0, childQueue.size());
                assertEquals("", context.eval(ID, "log.join()").asString());
                agent.processAllPromises(false);
                assertEquals("", context.eval(ID, "log.join()").asString());
                assertEquals(1, childQueue.size());
                JSFunction.call(JSArguments.createZeroArg(Undefined.instance, childQueue.removeFirst()));
                assertEquals("1", context.eval(ID, "log.join()").asString());
                // An empty parent mapping must not hide child functions or thenables.
                context.eval(ID, """
                                pending.then(record);
                                settle(2);
                                Promise.resolve({then: Realm.eval(child, "resolve => {log.push(3); resolve(0)}")});
                                """);
                assertEquals(1, thenables.size());
                assertEquals(2, childQueue.size());
                while (!childQueue.isEmpty()) {
                    JSFunction.call(JSArguments.createZeroArg(Undefined.instance, childQueue.removeFirst()));
                }
                assertEquals("1,2,3", context.eval(ID, "log.join()").asString());
            } finally {
                agent.interopBoundaryExit();
                context.leave();
            }
        }
    }

    @Test
    public void testSettledHandlersKeepIndependentJobs() {
        try (Context context = JSTest.newContextBuilder().build()) {
            var jsContext = JavaScriptLanguage.getJSContext(context);
            JSAgent agent = JavaScriptLanguage.getJSRealm(context).getAgent();
            context.enter();
            agent.interopBoundaryEnter();
            try {
                context.eval(ID, """
                                const log = [];
                                const shared = Promise.resolve(1);
                                shared.then(v => { log.push(v); throw 3; }).catch(v => log.push(v));
                                shared.then(v => { log.push(v + 1); return {then(resolve) { resolve(4); }}; }).then(v => log.push(v));
                                """);
                int[] hooks = new int[4];
                jsContext.setPromiseHook((type, promise, parent) -> hooks[type]++);
                agent.processAllPromises(false);
                assertEquals("1,2,3,4", context.eval(ID, "log.join()").asString());
                // Four reactions and one job adopting the returned thenable.
                assertEquals(5, hooks[PromiseHook.TYPE_BEFORE]);
                assertEquals(5, hooks[PromiseHook.TYPE_AFTER]);
            } finally {
                agent.interopBoundaryExit();
                context.leave();
            }
        }
    }

    @Test
    public void testMixedHostReactionTargets() throws ReflectiveOperationException {
        Context.Builder builder = JSTest.newContextBuilder().option(JSContextOptions.V8_REALM_BUILTIN_NAME, "true");
        if (Engine.supportsCompilation()) {
            builder.option("engine.CompileOnly", "HostReactionDrain").option("engine.CompileImmediately", "true");
            builder.option("engine.BackgroundCompilation", "false").option("engine.CompilationFailureAction", "Throw");
        }
        try (Context context = builder.build()) {
            var jsContext = JavaScriptLanguage.getJSContext(context);
            JSAgent agent = JavaScriptLanguage.getJSRealm(context).getAgent();
            Field queueField = JSAgent.class.getDeclaredField("promiseJobsQueue");
            queueField.setAccessible(true);
            Deque<?> queue = (Deque<?>) queueField.get(agent);
            context.enter();
            agent.interopBoundaryEnter();
            try {
                context.eval(ID, """
                                const log = [];
                                const child = Realm.createAllowCrossRealmAccess();
                                Realm.global(child).log = log;
                                async function append(value) { log.push(await value); }
                                append('ready');
                                Promise.resolve('then').then(v => log.push(v));
                                Realm.eval(child, "(async () => { const label = await 'child'; log.push({label}); })()");
                                Promise.resolve({then(f) { log.push('host'); f('last'); }}).then(v => log.push(v));
                                Promise.reject('caught').catch(v => log.push(v));
                                let settle;
                                append(new Promise(resolve => settle = resolve));
                                settle('pending');
                                """);
                // Cache the first await site. The other realm and ordinary reactions have their
                // own targets. A thenable job stops the loop without losing its FIFO position.
                var first = (JSFunctionObject) JSArguments.getFunctionObject((Object[]) queue.getLast());
                var drain = new HostReactionDrain(jsContext.getLanguage(), first).getCallTarget();
                assertEquals(3, drain.call(queue));
                JSFunction.call((Object[]) queue.removeLast());
                assertEquals(3, drain.call(queue));
                assertEquals(0, queue.size());
                int[] hooks = new int[4];
                jsContext.setPromiseHook((type, promise, parent) -> hooks[type]++);
                context.eval(ID, "append('hook')");
                assertEquals(1, drain.call(queue));
                assertEquals(1, hooks[PromiseHook.TYPE_BEFORE]);
                assertEquals(1, hooks[PromiseHook.TYPE_AFTER]);
            } finally {
                agent.interopBoundaryExit();
                context.leave();
            }
            assertEquals(true, context.eval(ID, "Object.getPrototypeOf(log[2]) === Realm.global(child).Object.prototype").asBoolean());
            assertEquals("ready,then,child,host,caught,pending,last,hook", context.eval(ID, "log.map(v => v.label ?? v).join()").asString());
        }
    }

    private static final class HostReactionDrain extends JavaScriptRootNode {
        private final boolean thenables;
        @Child private DirectCallNode first;
        @Child private IndirectCallNode other = IndirectCallNode.create();

        HostReactionDrain(JavaScriptLanguage language, JSFunctionObject job) {
            super(language);
            first = DirectCallNode.create(JSFunction.getCallTarget(job));
            thenables = CreateResolvingFunctionNode.isPreparedThenableJobTarget(first.getCallTarget());
        }

        @Override
        public Object execute(VirtualFrame frame) {
            var queue = (Deque<?>) frame.getArguments()[0];
            int count = 0;
            while (queue.peekLast() instanceof Object[] next) {
                var target = JSFunction.getCallTarget((JSFunctionObject) JSArguments.getFunctionObject(next));
                if (thenables ? !CreateResolvingFunctionNode.isPreparedThenableJobTarget(target) : !PromiseReactionJobNode.isReactionJobTarget(target)) {
                    break;
                }
                queue.removeLast();
                if (target == first.getCallTarget()) {
                    JSFunction.callDirectInFunctionRealm(first, next);
                } else {
                    JSFunction.callIndirectInFunctionRealm(target, other, next);
                }
                count++;
            }
            return count;
        }
    }

    @Test
    public void testHostDrainsPreparedAwaits() throws ReflectiveOperationException {
        // Native embedders can drain prepared jobs through their nominal function, bypassing
        // JSAgent.processAllPromises. Exercise both immediate and deferred fulfillment this way.
        Field queueField = JSAgent.class.getDeclaredField("promiseJobsQueue");
        queueField.setAccessible(true);
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ASYNC_STACK_TRACES_NAME, "true").build()) {
            JSAgent agent = JavaScriptLanguage.getJSRealm(context).getAgent();
            Deque<?> queue = (Deque<?>) queueField.get(agent);
            context.enter();
            agent.interopBoundaryEnter();
            try {
                context.eval(ID, """
                                let resolve, stack;
                                const log = [];
                                const pending = new Promise(r => resolve = r);
                                async function inner(value) {
                                    log.push(await value);
                                    throw new Error("after await");
                                }
                                async function outer(value) { return await inner(value); }
                                outer(1).catch(error => stack = error.stack);
                                outer(pending).catch(() => log.push("caught"));
                                resolve(2);
                                """);
                assertEquals(2, queue.size());
                while (!queue.isEmpty()) {
                    Object[] args = (Object[]) queue.removeLast();
                    assertSame(Undefined.instance, JSArguments.getThisObject(args));
                    JSFunction.call(args);
                }
            } finally {
                agent.interopBoundaryExit();
                context.leave();
            }
            assertEquals("1,2,caught", context.eval(ID, "log.join()").asString());
            assertEquals(true, context.eval(ID, "stack.includes('inner') && stack.includes('outer')").asBoolean());
        }
    }

    @Test
    public void testMappedReactionJobsRetainHostRoutingData() throws ReflectiveOperationException {
        Field queueField = JSAgent.class.getDeclaredField("promiseJobsQueue");
        queueField.setAccessible(true);
        Field keyField = PromiseReactionJobNode.class.getDeclaredField("REACTION_KEY");
        keyField.setAccessible(true);
        HiddenKey reactionKey = (HiddenKey) keyField.get(null);
        try (Context context = JSTest.newContextBuilder().build()) {
            JSAgent agent = JavaScriptLanguage.getJSRealm(context).getAgent();
            context.eval(ID, "let settle; const pending = new Promise(resolve => settle = resolve); const log = [];");
            AsyncContext mapping = AsyncContext.empty().withMapping(Symbol.createPrivate(Strings.constant("queue")), 1);
            agent.interopBoundaryEnter();
            try {
                AsyncContext previous = agent.asyncContextSwap(mapping);
                try {
                    context.eval(ID, "pending.then(x => log.push(x)); Promise.resolve(1).then(x => log.push(x))");
                } finally {
                    agent.asyncContextSwap(previous);
                }
                // The pending reaction settles outside the context that registered it.
                context.eval(ID, "settle('two')");
                Deque<?> queue = (Deque<?>) queueField.get(agent);
                assertEquals(2, queue.size());
                // The settlement value must not specialize the host job's shape.
                var first = (JSFunctionObject) JSArguments.getFunctionObject((Object[]) queue.getFirst());
                for (Object job : queue) {
                    Object[] args = (Object[]) job;
                    assertEquals(0, JSArguments.getUserArgumentCount(args));
                    JSFunctionObject function = (JSFunctionObject) JSArguments.getFunctionObject(args);
                    assertSame(first.getShape(), function.getShape());
                    PromiseReactionRecord reaction = (PromiseReactionRecord) JSObjectUtil.getHiddenProperty(function, reactionKey);
                    assertNotNull(reaction);
                    assertSame(mapping, reaction.getAsyncContextMapping());
                }
            } finally {
                agent.interopBoundaryExit();
            }
            context.eval(ID, "void 0");
            assertEquals("1,two", context.eval(ID, "log.join()").asString());
        }
    }

    @Test
    public void testReentrantReactionJobs() {
        try (Engine engine = JSTest.newEngineBuilder().build();
                        Context first = JSTest.newContextBuilder().engine(engine).build();
                        Context second = JSTest.newContextBuilder().engine(engine).build()) {
            List<String> events = new ArrayList<>();
            ProxyExecutable record = args -> {
                events.add(args[0].asString());
                return null;
            };
            first.getBindings(ID).putMember("record", record);
            second.getBindings(ID).putMember("record", record);
            JSAgent agent = JavaScriptLanguage.getJSRealm(first).getAgent();
            first.getBindings(ID).putMember("reenter", (ProxyExecutable) args -> {
                second.eval(ID, "Promise.resolve('other').then(record)");
                first.eval(ID, "Promise.reject('nested').catch(record)");
                agent.processAllPromises(false);
                return args[0].asString();
            });
            first.eval(ID, """
                            Promise.resolve('outer').then(reenter).then(record);
                            Promise.resolve('queued').then(record);
                            """);
            assertEquals(List.of("other", "queued", "nested", "outer"), events);
        }
    }

    @Test
    public void testBeforePromiseJobs() {
        try (Context context = JSTest.newContextBuilder().build()) {
            List<String> log = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                protected void beforePromiseJobs() {
                    log.add("start");
                    context.eval(ID, "Promise.resolve().then(() => record('added'))");
                    log.add("end");
                }

                @Override
                protected void afterPromiseJobs(boolean drained) {
                    log.add("done:" + drained);
                }
            };
            JavaScriptLanguage.getJSRealm(context).setAgent(agent);
            context.getBindings(ID).putMember("record", (ProxyExecutable) args -> {
                log.add(args[0].asString());
                return null;
            });
            context.getBindings(ID).putMember("drain", (ProxyExecutable) args -> {
                agent.processAllPromises(false);
                return null;
            });
            context.eval(ID, "Promise.resolve().then(() => record('nested')); drain()");
            context.eval(ID, "Promise.resolve().then(() => record('a')).then(() => record('b'))");
            context.eval(ID, "record('sync')");
            context.eval(ID, "Promise.resolve().then(() => record('c'))");
            assertEquals(List.of("nested", "start", "end", "a", "added", "b", "done:true", "sync", "start", "end", "c", "added", "done:true"), log);
        }
    }

    @Test
    public void testBeforeCallbackDrainsEntireBatch() {
        try (Context context = JSTest.newContextBuilder().build()) {
            List<String> log = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                protected void beforePromiseJobs() {
                    log.add("before");
                    processAllPromises(false);
                    log.add("returned");
                }

                @Override
                protected void afterPromiseJobs(boolean drained) {
                    log.add("after:" + drained);
                }
            };
            JavaScriptLanguage.getJSRealm(context).setAgent(agent);
            context.getBindings(ID).putMember("record", (ProxyExecutable) args -> {
                log.add("job");
                return null;
            });
            context.eval(ID, "Promise.resolve().then(record).then(record)");
            assertEquals(List.of("before", "job", "job", "returned", "after:true"), log);
        }
    }

    @Test
    public void testBeforePromiseJobsFromWaitAsync() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, JSContextOptions.ECMASCRIPT_VERSION_STAGING).build()) {
            List<Boolean> completions = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                @Override
                public void wake() {
                    // The notifying agent also processes the queue on return from eval.
                }

                @Override
                protected void beforePromiseJobs() {
                    context.eval(ID, "events.push('start')");
                }

                @Override
                protected void afterPromiseJobs(boolean drained) {
                    completions.add(drained);
                }
            };
            JavaScriptLanguage.getJSRealm(context).setAgent(agent);
            context.eval(ID, """
                            const events = [];
                            const a = new Int32Array(new SharedArrayBuffer(4));
                            Atomics.waitAsync(a, 0, 0).value.then(value => events.push(value));
                            """);
            assertTrue(completions.isEmpty());
            context.eval(ID, "events.push(Atomics.notify(a, 0))");
            assertEquals(List.of(true), completions);
            // Resolving a waiter without a reaction must not trigger another checkpoint.
            context.eval(ID, "Atomics.waitAsync(a, 0, 0); events.push(Atomics.notify(a, 0))");
            assertEquals("1,start,ok,1", context.eval(ID, "events.join()").asString());
            assertEquals(List.of(true), completions);
        }
    }

    @Test
    public void testNotifyWakesFiniteAndInfiniteAsyncWaits() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ECMASCRIPT_VERSION_NAME, JSContextOptions.ECMASCRIPT_VERSION_STAGING).build()) {
            List<String> events = new ArrayList<>();
            JavaScriptLanguage.getJSRealm(context).setAgent(new JSAgent(false) {
                @Override
                public void enqueueWaitAsyncPromiseJob(WaiterRecord waiter) {
                    events.add("enqueue");
                    super.enqueueWaitAsyncPromiseJob(waiter);
                }

                @Override
                public void wake() {
                    events.add("wake");
                }
            });
            context.getBindings(ID).putMember("record", (ProxyExecutable) args -> {
                events.add(args[0].asString());
                return null;
            });
            context.eval(ID, "const a = new Int32Array(new SharedArrayBuffer(4))");
            for (String delay : List.of("60000", "Infinity")) {
                events.clear();
                context.eval(ID, "Atomics.waitAsync(a, 0, 0, " + delay + ").value.then(record)");
                assertEquals(delay.equals("Infinity") ? List.of() : List.of("enqueue"), events);
                assertEquals(1, context.eval(ID, "Atomics.notify(a, 0)").asInt());
                assertEquals(0, context.eval(ID, "Atomics.notify(a, 0)").asInt());
                assertEquals(List.of("enqueue", "wake", "ok"), events);
            }
        }
    }

    @Test
    public void testGrowingMixedQueue() {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("""
                            var log = [];
                            function makeJob(i) {
                                return () => {
                                    log.push(i);
                                    Promise.resolve().then(() => log.push(i + 4097));
                                };
                            }
                            var jobs = Array.from({length: 4097}, (_, i) => makeJob(i));
                            """);
            JSAgent agent = helper.getRealm().getAgent();
            helper.enterContext();
            try {
                JSDynamicObject jobs = (JSDynamicObject) helper.requireBinding(Strings.constant("jobs"));
                for (int i = 0; i < 4097; i++) {
                    agent.enqueuePromiseJob((JSFunctionObject) JSObject.get(jobs, i));
                }
                agent.processAllPromises(true);
            } finally {
                helper.leaveContext();
            }
            assertEquals(true, helper.run("log.length === 8194 && log.every((v, i) => v === i)"));
        }
    }

    @Test
    public void testHostEnqueuedJobArguments() {
        try (TestHelper helper = new TestHelper()) {
            helper.runVoid("""
                            var log = [];
                            function job() {
                                'use strict';
                                log.push(this === undefined && arguments.length === 0 ? 'job' : 'bad arguments');
                                Promise.resolve().then(() => log.push('reaction'));
                            }
                            """);
            JSAgent agent = helper.getRealm().getAgent();
            JSFunctionObject job = (JSFunctionObject) helper.requireBinding(Strings.constant("job"));
            helper.enterContext();
            try {
                assertFalse(PromiseReactionJobNode.isReactionJobTarget(JSFunction.getCallTarget(job)));
                agent.enqueuePromiseJob(job);
                agent.enqueuePromiseJob(job);
                agent.processAllPromises(true);
            } finally {
                helper.leaveContext();
            }
            assertEquals("job,job,reaction,reaction", helper.run("log.join(',')"));
        }
    }

    @Test
    public void testRegistrationContext() {
        try (Context context = JSTest.newContextBuilder().option(JSContextOptions.ASYNC_CONTEXT_NAME, "true").build()) {
            List<Object> completions = new ArrayList<>();
            JSAgent agent = new JSAgent(false) {
                private Object data = Undefined.instance;

                @Override
                public void wake() {
                    throw new AssertionError();
                }

                @Override
                public Object getContinuationPreservedEmbedderData() {
                    return data;
                }

                @Override
                public void setContinuationPreservedEmbedderData(Object value) {
                    data = value;
                }

                @Override
                protected void afterPromiseJobs(boolean drained) {
                    completions.add(getContinuationPreservedEmbedderData());
                }
            };
            JavaScriptLanguage.getJSRealm(context).setAgent(agent);
            List<String> results = new ArrayList<>();
            context.getBindings(ID).putMember("record", (ProxyExecutable) args -> {
                results.add(args[0].asString() + "/" + agent.getContinuationPreservedEmbedderData());
                return null;
            });
            context.eval(ID, """
                            let settle, fail, resume;
                            const p = new Promise(resolve => { settle = resolve; });
                            const q = new Promise((_, reject) => { fail = reject; });
                            const awaited = new Promise(resolve => { resume = resolve; });
                            const v = new AsyncContext.Variable();
                            const observe = name => v.run(name, () => p.then(() => record(v.get())));
                            """);
            agent.setContinuationPreservedEmbedderData("first");
            context.eval(ID, "observe('A'); v.run('D', () => q.catch(() => record(v.get())));");
            context.eval(ID, "v.run('E', async () => { await awaited; record(v.get()); });");
            agent.setContinuationPreservedEmbedderData("second");
            context.eval(ID, "observe('B')");
            agent.setContinuationPreservedEmbedderData("current");
            context.eval(ID, "settle('C'); p.then(record); fail('E'); resume();");
            assertEquals(List.of("A/first", "B/second", "C/current", "D/first", "E/first"), results);
            assertEquals("current", agent.getContinuationPreservedEmbedderData());
            assertEquals(List.of("current"), completions);
        }
    }
}
