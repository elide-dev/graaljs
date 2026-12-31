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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.jspecify.annotations.Nullable;
import org.junit.Assume;
import org.junit.Test;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.promise.BuiltinPromiseRejectionTracker;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSAgent;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSContext.PreparedPromiseJob;
import com.oracle.truffle.js.runtime.JSContextOptions.UnhandledRejectionsTrackingMode;
import com.oracle.truffle.js.runtime.JSException;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JavaScriptRootNode;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.PromiseHook;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;

public class PreparedPromiseJobTest {
    private static final class Agent extends JSAgent {
        int checkpoints;
        @Nullable Thread completionThread;
        final List<Boolean> completions = new ArrayList<>();
        boolean routing;
        @Nullable JSFunctionObject accepted;
        final List<JSFunctionObject> routed = new ArrayList<>();

        Agent() {
            super(false);
        }

        @Override
        public void wake() {
            throw new AssertionError();
        }

        @Override
        protected void beforePromiseJobs() {
            checkpoints++;
        }

        @Override
        protected void afterPromiseJobs(boolean drained) {
            completionThread = Thread.currentThread();
            completions.add(drained);
        }

        @Override
        protected boolean hasCustomPromiseJobQueue() {
            return routing;
        }

        @Override
        protected boolean routePromiseJob(JSFunctionObject job, @Nullable PromiseReactionRecord reaction, @Nullable JobCallback then) {
            assertNull(reaction);
            assertNull(then);
            routed.add(job);
            return job == accepted;
        }
    }

    private static JSFunctionObject hostJob(JSRealm realm, Runnable action) {
        JSContext context = realm.getContext();
        JavaScriptRootNode root = new JavaScriptRootNode(context.getLanguage()) {
            @Override
            public Object execute(VirtualFrame frame) {
                runHostJob(frame.getArguments(), action);
                return Undefined.instance;
            }
        };
        return JSFunction.create(realm, JSFunctionData.createCallOnly(context, root.getCallTarget(), 0, Strings.TEST));
    }

    @TruffleBoundary
    private static void runHostJob(Object[] arguments, Runnable action) {
        assertSame(Undefined.instance, JSArguments.getThisObject(arguments));
        assertEquals(0, JSArguments.getUserArgumentCount(arguments));
        action.run();
    }

    @Test
    public void repeatedAndInterleaved() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            Agent agent = new Agent();
            realm.setAgent(agent);
            context.enter();
            try {
                StringBuilder calls = new StringBuilder();
                JSFunctionObject a = hostJob(realm, () -> calls.append('a'));
                PreparedPromiseJob first = js.preparePromiseJob(realm, a);
                PreparedPromiseJob second = js.preparePromiseJob(realm, hostJob(realm, () -> calls.append('b')));
                for (int i = 0; i < 2048; i++) {
                    js.enqueuePreparedPromiseJob(realm, first);
                    js.enqueuePreparedPromiseJob(realm, first);
                    js.enqueuePreparedPromiseJob(realm, second);
                    js.enqueuePromiseJob(realm, a);
                }
                assertFalse(js.getLanguage().getPromiseJobsQueueEmptyAssumption().isValid());
                js.processAllPendingPromiseJobs(realm);
                assertEquals("aaba".repeat(2048), calls.toString());
                js.processAllPendingPromiseJobs(realm);
                assertEquals(1, agent.checkpoints);
                assertEquals(List.of(true), agent.completions);
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void independentDrainsOnSameThread() {
        try (Context outer = Context.create("js"); Context inner = Context.create("js")) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(outer);
            Agent outerAgent = new Agent();
            Agent innerAgent = new Agent();
            realm.setAgent(outerAgent);
            JavaScriptLanguage.getJSRealm(inner).setAgent(innerAgent);
            outer.enter();
            try {
                outerAgent.enqueuePromiseJob(hostJob(realm, () -> {
                    // Interop exit drains the other agent while this agent's job is still running.
                    inner.eval("js", "Promise.resolve().then(() => 1)");
                    assertEquals(List.of(true), innerAgent.completions);
                    assertTrue(outerAgent.completions.isEmpty());
                }));
                outerAgent.processAllPromises(false);
                assertEquals(List.of(true), outerAgent.completions);
                assertEquals(List.of(true), innerAgent.completions);
            } finally {
                outer.leave();
            }
        }
    }

    @Test
    public void completionsFollowVirtualThreadOwners() throws Exception {
        Assume.assumeTrue(Runtime.version().feature() >= 21);
        // The test suite also builds on JDK 17.
        var pool = (ExecutorService) Executors.class.getMethod("newVirtualThreadPerTaskExecutor").invoke(null);
        try (Engine engine = Engine.create("js")) {
            Callable<Thread> task = () -> {
                Thread owner = Thread.currentThread();
                try (Context context = Context.newBuilder("js").engine(engine).build()) {
                    JSRealm realm = JavaScriptLanguage.getJSRealm(context);
                    Agent agent = new Agent();
                    realm.setAgent(agent);
                    for (int i = 1; i <= 32; i++) {
                        // Let another agent use the carrier between a direct and an interop drain.
                        context.enter();
                        try {
                            agent.enqueuePromiseJob(hostJob(realm, Thread::yield));
                            agent.processAllPromises(false);
                        } finally {
                            context.leave();
                        }
                        assertSame(owner, agent.completionThread);
                        assertEquals(2 * i - 1, agent.completions.size());
                        Thread.yield();
                        context.eval("js", "Promise.resolve().then(() => 1).then(() => 2)");
                        assertSame(owner, agent.completionThread);
                        assertEquals(2 * i, agent.completions.size());
                        assertEquals(agent.checkpoints, agent.completions.size());
                    }
                    assertFalse(agent.completions.contains(false));
                }
                return owner;
            };
            var owners = pool.invokeAll(List.of(task, task));
            assertTrue(owners.get(0).get() != owners.get(1).get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void nestedDrainAndThrow() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            Agent agent = new Agent();
            realm.setAgent(agent);
            context.enter();
            try {
                List<String> calls = new ArrayList<>();
                JSException failure = Errors.createTypeError("test");
                PreparedPromiseJob[] job = new PreparedPromiseJob[1];
                job[0] = js.preparePromiseJob(realm, hostJob(realm, () -> {
                    calls.add("start");
                    if (calls.size() == 1) {
                        js.enqueuePreparedPromiseJob(realm, job[0]);
                        agent.processAllPromises(false);
                        calls.add("throw");
                        throw failure;
                    }
                }));
                js.enqueuePreparedPromiseJob(realm, job[0]);
                js.enqueuePromiseJob(realm, hostJob(realm, () -> calls.add("ordinary")));
                assertSame(failure, assertThrows(JSException.class, () -> agent.processAllPromises(false)));
                assertEquals(List.of("start", "ordinary", "start", "throw"), calls);
                assertEquals(1, agent.checkpoints);
                assertTrue(agent.completions.isEmpty());
                js.enqueuePreparedPromiseJob(realm, job[0]);
                agent.processAllPromises(false);
                assertEquals(5, calls.size());
                assertEquals(2, agent.checkpoints);
                assertEquals(List.of(true), agent.completions);
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void completionAfterRejectionProcessing() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            Agent agent = new Agent();
            realm.setAgent(agent);
            context.enter();
            try {
                List<String> calls = new ArrayList<>();
                JSFunctionObject job = hostJob(realm, () -> calls.add("job"));
                RuntimeException failure = new IllegalStateException();
                js.setPromiseRejectionTracker(agent, new BuiltinPromiseRejectionTracker(js, UnhandledRejectionsTrackingMode.THROW) {
                    int processed;

                    @Override
                    public void promiseReactionJobsProcessed() {
                        calls.add("tracker");
                        if (++processed == 1) {
                            agent.enqueuePromiseJob(job);
                        } else if (processed == 3) {
                            throw failure;
                        }
                    }
                });
                agent.enqueuePromiseJob(job);
                agent.processAllPromises(true);
                assertEquals(List.of(false), agent.completions);
                agent.processAllPromises(true);
                assertEquals(List.of(false, true), agent.completions);
                // The tracker failure takes precedence over the pending job exception.
                agent.enqueuePromiseJob(hostJob(realm, () -> {
                    calls.add("job");
                    throw Errors.createTypeError("pending");
                }));
                assertSame(failure, assertThrows(IllegalStateException.class, () -> agent.processAllPromises(true)));
                assertEquals(List.of(false, true), agent.completions);
                assertEquals(List.of("job", "tracker", "job", "tracker", "job", "tracker"), calls);
            } finally {
                js.setPromiseRejectionTracker(agent, null);
                context.leave();
            }
        }
    }

    @Test
    public void cancelledBatchDoesNotComplete() {
        Context context = Context.newBuilder("js").allowExperimentalOptions(true).build();
        Agent agent = new Agent();
        JavaScriptLanguage.getJSRealm(context).setAgent(agent);
        context.getBindings("js").putMember("cancel", (ProxyExecutable) args -> {
            context.close(true);
            return null;
        });
        PolyglotException error = assertThrows(PolyglotException.class, () -> context.eval("js", "Promise.resolve().then(cancel)"));
        assertTrue(error.isCancelled());
        assertEquals(1, agent.checkpoints);
        assertTrue(agent.completions.isEmpty());
    }

    @Test
    public void lateRoutingAndFallback() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            Agent agent = new Agent();
            realm.setAgent(agent);
            context.enter();
            try {
                List<String> calls = new ArrayList<>();
                JSFunctionObject a = hostJob(realm, () -> calls.add("a"));
                JSFunctionObject b = hostJob(realm, () -> calls.add("b"));
                PreparedPromiseJob first = js.preparePromiseJob(realm, a);
                PreparedPromiseJob second = js.preparePromiseJob(realm, b);
                js.enqueuePreparedPromiseJob(realm, first);
                agent.accepted = a;
                agent.routing = true;
                js.enqueuePreparedPromiseJob(realm, first);
                js.enqueuePreparedPromiseJob(realm, second);
                agent.routing = false;
                js.enqueuePreparedPromiseJob(realm, first);
                assertEquals(List.of(a, b), agent.routed);
                agent.processAllPromises(false);
                assertEquals(List.of("a", "b", "a"), calls);
                JSFunction.call(JSArguments.createZeroArg(Undefined.instance, agent.routed.get(0)));
                assertEquals(List.of("a", "b", "a", "a"), calls);
                agent.routing = true;
                js.enqueuePreparedPromiseJob(realm, first);
                agent.processAllPromises(false);
                assertEquals(List.of(a, b, a), agent.routed);
                assertEquals(List.of(true), agent.completions);
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void promiseHooksInstalledAfterPreparation() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            context.enter();
            try {
                JSFunctionObject job = hostJob(realm, () -> context.eval("js", "Promise.resolve(1).then(() => {});"));
                PreparedPromiseJob prepared = js.preparePromiseJob(realm, job);
                int[] events = new int[4];
                js.setPromiseHook((type, promise, parent) -> events[type]++);
                js.enqueuePromiseJob(realm, job);
                js.enqueuePreparedPromiseJob(realm, prepared);
                js.processAllPendingPromiseJobs(realm);
                assertEquals(4, events[PromiseHook.TYPE_INIT]);
                assertEquals(4, events[PromiseHook.TYPE_RESOLVE]);
                assertEquals(2, events[PromiseHook.TYPE_BEFORE]);
                assertEquals(2, events[PromiseHook.TYPE_AFTER]);
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void controllerWithInlinePreparedJob() {
        class Controller extends PreparedPromiseJob {
            Controller(JSRealm realm, JSFunctionObject job) {
                super(realm, job);
            }
        }
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            context.enter();
            try {
                StringBuilder turns = new StringBuilder();
                JSFunctionObject job = hostJob(realm, () -> turns.append('x'));
                Controller controller = new Controller(realm, job);
                assertSame(job, controller.getCallable());
                assertThrows(IllegalArgumentException.class, () -> new Controller(realm.createChildRealm(), job));
                for (int count : new int[]{1, 3, 32}) {
                    turns.setLength(0);
                    for (int i = 0; i < count; i++) {
                        js.enqueuePreparedPromiseJob(realm, controller);
                    }
                    js.processAllPendingPromiseJobs(realm);
                    assertEquals("x".repeat(count), turns.toString());
                }
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void bindHostFunctionOnce() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            Agent agent = new Agent();
            realm.setAgent(agent);
            context.enter();
            try {
                List<String> calls = new ArrayList<>();
                JSFunctionObject.PreparedJob[] bound = new JSFunctionObject.PreparedJob[1];
                JSFunctionObject original = hostJob(realm, () -> {
                    calls.add("bound");
                    if (calls.size() == 1) {
                        bound[0].enqueue(realm);
                    }
                });
                bound[0] = js.bindPromiseJob(realm, original.getFunctionData(), calls);
                JSFunctionObject.PreparedJob job = bound[0];
                assertSame(calls, JSFunction.getLexicalThis(job));
                assertTrue(job.isOwnedBy(realm));
                assertThrows(IllegalArgumentException.class, () -> js.bindPromiseJob(realm, realm.getObjectConstructor().getFunctionData(), calls));
                assertThrows(IllegalArgumentException.class, () -> js.enqueueBoundPromiseJob(realm, job, JSArguments.createZeroArg(Undefined.instance, job)));
                assertThrows(IllegalArgumentException.class, () -> job.enqueue(realm.createChildRealm()));
                job.enqueue(realm);
                assertFalse(js.getLanguage().getPromiseJobsQueueEmptyAssumption().isValid());
                js.enqueuePromiseJob(realm, hostJob(realm, () -> calls.add("ordinary")));
                job.enqueue(realm);
                agent.processAllPromises(false);
                assertEquals(List.of("bound", "ordinary", "bound", "bound"), calls);
                agent.routing = true;
                agent.accepted = job;
                job.enqueue(realm);
                agent.accepted = null;
                job.enqueue(realm);
                assertEquals(List.of(job, job), agent.routed);
                agent.processAllPromises(false);
                assertEquals(5, calls.size());
                JSFunction.call(JSArguments.createZeroArg(Undefined.instance, agent.routed.get(0)));
                assertEquals(6, calls.size());
                realm.setAgent(new Agent());
                assertFalse(job.isOwnedBy(realm));
                assertThrows(IllegalArgumentException.class, () -> job.enqueue(realm));
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void rejectWrongOwner() {
        try (Context context = Context.newBuilder("js").allowExperimentalOptions(true).build()) {
            JSRealm realm = JavaScriptLanguage.getJSRealm(context);
            JSContext js = realm.getContext();
            context.enter();
            try {
                JSRealm child = realm.createChildRealm();
                JSFunctionObject job = hostJob(realm, () -> {
                    throw new AssertionError();
                });
                PreparedPromiseJob prepared = js.preparePromiseJob(realm, job);
                assertSame(job, prepared.getCallable());
                assertEquals(true, prepared.isOwnedBy(realm));
                assertEquals(false, prepared.isOwnedBy(child));
                assertThrows(IllegalArgumentException.class, () -> js.preparePromiseJob(child, job));
                assertThrows(IllegalArgumentException.class, () -> js.enqueuePreparedPromiseJob(child, prepared));
                realm.setAgent(new Agent());
                assertEquals(false, prepared.isOwnedBy(realm));
                assertThrows(IllegalArgumentException.class, () -> js.enqueuePreparedPromiseJob(realm, prepared));
            } finally {
                context.leave();
            }
        }
    }
}
