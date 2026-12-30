/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.nodes.control;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.TruffleStackTrace;
import com.oracle.truffle.api.TruffleStackTraceElement;
import com.oracle.truffle.api.bytecode.ContinuationRootNode;
import com.oracle.truffle.api.frame.MaterializedFrame;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.StandardTags;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.object.HiddenKey;
import com.oracle.truffle.api.profiles.BranchProfile;
import com.oracle.truffle.api.profiles.ConditionProfile;
import com.oracle.truffle.api.utilities.TruffleWeakReference;
import com.oracle.truffle.js.nodes.JavaScriptNode;
import com.oracle.truffle.js.nodes.access.JSReadFrameSlotNode;
import com.oracle.truffle.js.nodes.arguments.AccessIndexedArgumentNode;
import com.oracle.truffle.js.nodes.bytecode.JSBytecodeRootNode;
import com.oracle.truffle.js.nodes.function.FunctionRootNode;
import com.oracle.truffle.js.nodes.function.JSFunctionCallNode;
import com.oracle.truffle.js.nodes.instrumentation.JSTags;
import com.oracle.truffle.js.nodes.promise.AsyncHandlerRootNode;
import com.oracle.truffle.js.nodes.promise.AsyncHandlerRootNode.AsyncStackTraceInfo;
import com.oracle.truffle.js.nodes.promise.AsyncRootNode;
import com.oracle.truffle.js.nodes.promise.NewPromiseCapabilityNode;
import com.oracle.truffle.js.nodes.promise.PerformPromiseThenNode;
import com.oracle.truffle.js.nodes.promise.PromiseReactionJobNode;
import com.oracle.truffle.js.nodes.promise.PromiseResolveNode;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSFrameUtil;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.JavaScriptRootNode;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.UserScriptException;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.builtins.JSPromise;
import com.oracle.truffle.js.runtime.builtins.JSPromiseObject;
import com.oracle.truffle.js.runtime.objects.AsyncContext;
import com.oracle.truffle.js.runtime.objects.Completion;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.PromiseCapabilityRecord;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;

public abstract class AbstractAwaitNode extends JavaScriptNode implements ResumableNode, SuspendNode {

    protected final int stateSlot;
    @Child protected @Nullable JavaScriptNode expression;
    @Child protected @Nullable JSReadFrameSlotNode readAsyncResultNode;
    @Child protected @Nullable JSReadFrameSlotNode readAsyncContextNode;
    @Child private @Nullable NewPromiseCapabilityNode newPromiseCapabilityNode;
    @Child private PerformPromiseThenNode performPromiseThenNode;
    @Child private @Nullable PromiseResolveNode promiseResolveNode;
    @Child private @Nullable JSFunctionCallNode callPromiseResolveNode;
    // The weakly held job cache may change between executions.
    @SuppressWarnings("TruffleMutableNodeField")
    private volatile @Nullable JSFunctionData fulfilledAwaitJobData;
    // The weakly held job cache may change between executions.
    @SuppressWarnings("TruffleMutableNodeField")
    private volatile @Nullable TruffleWeakReference<JSFunctionObject> fulfilledAwaitJob;
    private final boolean captureAsyncCallNode;
    protected final JSContext context;
    private final ConditionProfile asyncTypeProf = ConditionProfile.create();
    private final ConditionProfile pendingAwaitProf = ConditionProfile.create();
    private final ConditionProfile resumptionTypeProf = ConditionProfile.create();
    private final BranchProfile saveStackBranch = BranchProfile.create();

    public static final HiddenKey ASYNC_CONTEXT = new HiddenKey("AsyncContext");
    public static final HiddenKey ASYNC_TARGET = new HiddenKey("AsyncTarget");
    public static final HiddenKey ASYNC_GENERATOR = new HiddenKey("AsyncGenerator");
    public static final HiddenKey ASYNC_CALL_NODE = new HiddenKey("AsyncCallNode");

    protected AbstractAwaitNode(JSContext context, int stateSlot, @Nullable JavaScriptNode expression, @Nullable JSReadFrameSlotNode readAsyncContextNode, @Nullable JSReadFrameSlotNode readAsyncResultNode) {
        this.stateSlot = stateSlot;
        this.context = context;
        this.expression = expression;
        this.readAsyncResultNode = readAsyncResultNode;
        this.readAsyncContextNode = readAsyncContextNode;

        this.captureAsyncCallNode = context.isOptionAsyncStackTraces() && (expression == null || expression.hasTag(StandardTags.CallTag.class));

        this.performPromiseThenNode = PerformPromiseThenNode.create();
        if (context.usePromiseResolve()) {
            this.promiseResolveNode = PromiseResolveNode.create(context);
        } else {
            this.callPromiseResolveNode = JSFunctionCallNode.createCall();
        }
    }

    @Override
    public boolean hasTag(Class<? extends Tag> tag) {
        if (tag == JSTags.ControlFlowBranchTag.class || tag == JSTags.InputNodeTag.class) {
            return true;
        }
        return super.hasTag(tag);
    }

    protected final JSReadFrameSlotNode getAsyncContextNode() {
        assert readAsyncContextNode != null;
        return readAsyncContextNode;
    }

    protected final JSReadFrameSlotNode getAsyncResultNode() {
        assert readAsyncResultNode != null;
        return readAsyncResultNode;
    }

    protected final JavaScriptNode getAwaitExpression() {
        assert expression != null;
        return expression;
    }

    protected final Object suspendAwait(VirtualFrame frame, Object value) {
        Object[] initialState = (Object[]) getAsyncContextNode().execute(frame);
        prepareAwait(frame, initialState, value);
        throw YieldException.AWAIT_NULL; // value is ignored
    }

    protected final Object prepareAwait(@Nullable VirtualFrame frame, Object[] initialState, Object value) {
        CallTarget resumeTarget = (CallTarget) initialState[AsyncRootNode.CALL_TARGET_INDEX];
        Object generatorOrCapability = initialState[AsyncRootNode.GENERATOR_OBJECT_OR_PROMISE_CAPABILITY_INDEX];
        MaterializedFrame asyncContext = (MaterializedFrame) initialState[AsyncRootNode.ASYNC_FRAME_INDEX];

        if (asyncTypeProf.profile(generatorOrCapability instanceof PromiseCapabilityRecord)) {
            JSDynamicObject parentPromise = ((PromiseCapabilityRecord) generatorOrCapability).getPromise();
            context.notifyPromiseHook(-1 /* parent info */, parentPromise);
        }

        JSPromiseObject promise = promiseResolve(value);
        context.notifyPromiseHook(-1 /* parent info */, promise);
        PromiseCapabilityRecord throwawayCapability = newThrowawayCapability();

        fillAsyncStackTrace(initialState);

        echoInput(frame, promise);
        boolean ordinaryAwait = throwawayCapability == null && generatorOrCapability instanceof PromiseCapabilityRecord;
        if (ordinaryAwait && JSPromise.isFulfilled(promise) && context.canEnqueueFulfilledAwait(getRealm())) {
            // The reaction can never be observed on a settled promise. Keep one job in the FIFO,
            // but give each await site its own resume dispatch instead of sharing a target cache.
            assert promise.getPromiseResult() != null;
            context.enqueueFulfilledAwait(getRealm(), getFulfilledAwaitJob(), resumeTarget, asyncContext, (PromiseCapabilityRecord) generatorOrCapability, promise.getPromiseResult());
            promise.setIsHandled(true);
        } else {
            // A bytecode continuation may update initialState on the next suspension. Snapshot
            // its fields now and share the immutable state between the two call-only handlers.
            Node callNode = captureAsyncCallNode ? (expression == null ? this : expression) : null;
            JSFunctionObject job = ordinaryAwait && JSPromise.isPending(promise) ? getFulfilledAwaitJob() : null;
            AwaitState state = new AwaitState(resumeTarget, asyncContext, generatorOrCapability, callNode, job);
            JSRealm realm = getRealm();
            if (pendingAwaitProf.profile(job != null && context.canEnqueueFulfilledAwait(realm) && promise.tryAddPendingAwait(state))) {
                promise.setIsHandled(true);
            } else {
                // Keep the function factory constant even when compiled code serves several realms.
                JSFunctionObject onFulfilled = createAwaitFulfilledFunction(context, realm, state);
                JSFunctionObject onRejected = createAwaitRejectedFunction(context, realm, state);
                performPromiseThenNode.execute(promise, onFulfilled, onRejected, throwawayCapability);
            }
        }

        return generatorOrCapability;
    }

    private JSFunctionObject getFulfilledAwaitJob() {
        // The same code can run in unrelated realms. Keep its target across collections, but
        // never keep a realm alive through the cached function or call it in a different realm.
        JSRealm realm = getRealm();
        TruffleWeakReference<JSFunctionObject> ref = fulfilledAwaitJob;
        JSFunctionObject job = ref == null ? null : ref.get();
        if (job == null || job.getRealm() != realm) {
            return createFulfilledAwaitJob(realm);
        }
        return job;
    }

    @TruffleBoundary
    private JSFunctionObject createFulfilledAwaitJob(JSRealm realm) {
        if (fulfilledAwaitJobData == null) {
            atomic(() -> {
                if (fulfilledAwaitJobData == null) {
                    fulfilledAwaitJobData = PromiseReactionJobNode.createFulfilledAwaitJob(context);
                }
            });
        }
        assert fulfilledAwaitJobData != null;
        JSFunctionObject job = JSFunction.create(realm, fulfilledAwaitJobData);
        fulfilledAwaitJob = new TruffleWeakReference<>(job);
        return job;
    }

    private void fillAsyncStackTrace(Object[] asyncContext) {
        if (context.isOptionAsyncStackTraces()) {
            int asyncStackDepth = 0;
            if (CompilerDirectives.injectBranchProbability(CompilerDirectives.SLOWPATH_PROBABILITY,
                            asyncContext[AsyncRootNode.STACK_TRACE_INDEX] == null && (asyncStackDepth = context.getLanguage().getAsyncStackDepth()) > 0)) {
                saveStackBranch.enter();
                asyncContext[AsyncRootNode.STACK_TRACE_INDEX] = captureStackTrace(this, asyncStackDepth);
            }
        }
    }

    @TruffleBoundary
    private static List<TruffleStackTraceElement> captureStackTrace(Node callNode, int asyncStackDepth) {
        List<TruffleStackTraceElement> stackTrace = TruffleStackTrace.getStackTrace(UserScriptException.create(Undefined.instance, callNode, asyncStackDepth));
        List<TruffleStackTraceElement> filteredStackTrace = new ArrayList<>();
        boolean seenThis = false;
        for (TruffleStackTraceElement s : stackTrace) {
            RootNode rootNode = s.getTarget().getRootNode();
            RootNode sourceRootNode = rootNode instanceof ContinuationRootNode continuationRootNode && continuationRootNode.getSourceRootNode() instanceof RootNode sourceRoot
                            ? sourceRoot
                            : rootNode;
            if (!seenThis) {
                if (sourceRootNode == callNode.getRootNode()) {
                    seenThis = true;
                }
                continue;
            }
            if (sourceRootNode instanceof FunctionRootNode functionRootNode && functionRootNode.getFunctionData().isAsync() && !functionRootNode.getFunctionData().isGenerator()) {
                continue;
            } else if (sourceRootNode instanceof JSBytecodeRootNode bytecodeRootNode && bytecodeRootNode.getFunctionData().isAsync() && !bytecodeRootNode.getFunctionData().isGenerator()) {
                continue;
            } else if (sourceRootNode instanceof JavaScriptRootNode && (((JavaScriptRootNode) sourceRootNode).isFunction() || ((JavaScriptRootNode) sourceRootNode).isResumption())) {
                filteredStackTrace.add(s);
            }
        }
        return filteredStackTrace;
    }

    private JSPromiseObject promiseResolve(Object value) {
        if (context.usePromiseResolve()) {
            assert promiseResolveNode != null;
            return (JSPromiseObject) promiseResolveNode.execute(getRealm().getPromiseConstructor(), value);
        } else {
            PromiseCapabilityRecord promiseCapability = newPromiseCapability();
            Object resolve = promiseCapability.getResolve();
            assert callPromiseResolveNode != null;
            callPromiseResolveNode.executeCall(JSArguments.createOneArg(Undefined.instance, resolve, value));
            return (JSPromiseObject) promiseCapability.getPromise();
        }
    }

    private @Nullable PromiseCapabilityRecord newThrowawayCapability() {
        if (context.getEcmaScriptVersion() >= JSConfig.ECMAScript2019 && !context.hasPromiseHook()) {
            return null;
        }
        PromiseCapabilityRecord throwawayCapability = newPromiseCapability();
        throwawayCapability.markAsThrowaway();
        ((JSPromiseObject) throwawayCapability.getPromise()).setIsHandled(true);
        return throwawayCapability;
    }

    @Override
    public Object getNodeObject() {
        return JSTags.createNodeObjectDescriptor("type", JSTags.ControlFlowBranchTag.Type.Await.name());
    }

    protected final Completion resumeAwaitCompletion(VirtualFrame frame) {
        Object result = getAsyncResultNode().execute(frame);
        Completion completion = result instanceof Completion c ? c : Completion.forNormal(result);
        echoInput(frame, completion.getValue());
        return completion;
    }

    protected final Object resumeAwait(VirtualFrame frame) {
        // Async generators and modules still provide records for normal completions.
        Object result = getAsyncResultNode().execute(frame);
        if (result instanceof Completion completion) {
            Object value = completion.getValue();
            echoInput(frame, value);
            if (resumptionTypeProf.profile(completion.isNormal())) {
                return value;
            }
            assert completion.isThrow();
            throw JSRuntime.getException(value, this);
        }
        echoInput(frame, result);
        return result;
    }

    private PromiseCapabilityRecord newPromiseCapability() {
        if (newPromiseCapabilityNode == null) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
            newPromiseCapabilityNode = insert(NewPromiseCapabilityNode.create(context));
        }
        return newPromiseCapabilityNode.executeDefault();
    }

    // These are call-only functions. Their lexical-this slot can hold the continuation
    // without additional per-handler property storage.
    public record AwaitState(CallTarget target, MaterializedFrame frame, Object generator, @Nullable Node callNode, @Nullable JSFunctionObject job) {
        /**
         * Only ordinary awaits registered without async context or embedder data can occupy
         * the pending promise slots. Materialize the requested side in its original realm.
         */
        @TruffleBoundary
        public PromiseReactionRecord materializeReaction(boolean fulfill) {
            assert job != null;
            JSRealm realm = job.getRealm();
            JSContext context = realm.getContext();
            JSFunctionObject callback = fulfill ? createAwaitFulfilledFunction(context, realm, this) : createAwaitRejectedFunction(context, realm, this);
            return PromiseReactionRecord.create(null, new JobCallback(callback, AsyncContext.empty()), fulfill, AsyncContext.empty(), Undefined.instance);
        }

        public void enqueueFulfilled(JSRealm realm, Object value) {
            assert job != null && job.getRealm() == realm;
            realm.getContext().enqueueFulfilledAwait(realm, job, target, frame, (PromiseCapabilityRecord) generator, value);
        }
    }

    /**
     * A pending promise keeps its handlers for rejection, async stacks and host routing. Once it
     * fulfills on the ordinary queue, it can use the same job as an already fulfilled await.
     */
    public static boolean tryEnqueueFulfilledAwait(JSRealm realm, @Nullable Object callback, Object value) {
        if (callback instanceof JSFunctionObject function && function.getLexicalThis() instanceof AwaitState state && state.job() != null && function.getRealm() == realm) {
            JSContext context = realm.getContext();
            if (JSFunction.getFunctionData(function) == context.getOrCreateBuiltinFunctionData(JSContext.BuiltinFunctionKey.AwaitFulfilled, AbstractAwaitNode::createAwaitFulfilledImpl)) {
                state.enqueueFulfilled(realm, value);
                return true;
            }
        }
        return false;
    }

    /**
     * Preserve the hidden fields for embedders inspecting a promise reaction. Internal callbacks
     * and async stack walkers use the snapshot directly.
     */
    public static void exposeAwaitHandler(Object callback) {
        if (callback instanceof JSFunctionObject function && function.getLexicalThis() instanceof AwaitState state && !JSObjectUtil.hasHiddenProperty(function, ASYNC_TARGET)) {
            JSObjectUtil.putHiddenProperty(function, ASYNC_TARGET, state.target());
            JSObjectUtil.putHiddenProperty(function, ASYNC_CONTEXT, state.frame());
            JSObjectUtil.putHiddenProperty(function, ASYNC_GENERATOR, state.generator());
            if (state.callNode() != null) {
                JSObjectUtil.putHiddenProperty(function, ASYNC_CALL_NODE, state.callNode());
            }
        }
    }

    private static JSFunctionObject createAwaitFulfilledFunction(JSContext context, JSRealm realm, AwaitState state) {
        JSFunctionData functionData = context.getOrCreateBuiltinFunctionData(JSContext.BuiltinFunctionKey.AwaitFulfilled, AbstractAwaitNode::createAwaitFulfilledImpl);
        return JSFunction.createLexicalThis(realm, functionData, JSFrameUtil.NULL_MATERIALIZED_FRAME, state);
    }

    static class AwaitSettledRootNode extends JavaScriptRootNode implements AsyncHandlerRootNode {
        @Child private JavaScriptNode valueNode;
        @Child private AwaitResumeNode awaitResumeNode;

        AwaitSettledRootNode(JSContext context, boolean rejected) {
            super(context.getLanguage());
            this.valueNode = AccessIndexedArgumentNode.create(0);
            this.awaitResumeNode = AwaitResumeNode.create(rejected);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            AwaitState state = (AwaitState) JSFunction.getLexicalThis(JSFrameUtil.getFunctionObject(frame));
            Object value = valueNode.execute(frame);
            return awaitResumeNode.execute(state.target(), state.frame(), state.generator(), value);
        }

        @Override
        public AsyncStackTraceInfo getAsyncStackTraceInfo(JSFunctionObject handlerFunction) {
            assert JSFunction.isJSFunction(handlerFunction) && ((RootCallTarget) JSFunction.getFunctionData(handlerFunction).getCallTarget()).getRootNode() == this;
            AwaitState state = (AwaitState) JSFunction.getLexicalThis(handlerFunction);
            RootCallTarget asyncTarget = (RootCallTarget) state.target();
            RootNode asyncRootNode = asyncTarget.getRootNode();
            if (asyncRootNode instanceof AsyncRootNode || isBytecodeAsyncContinuation(asyncRootNode)) {
                MaterializedFrame asyncContextFrame = state.frame();
                Node callNode = state.callNode();
                TruffleStackTraceElement asyncStackTraceElement = TruffleStackTraceElement.create(callNode, asyncTarget, asyncContextFrame);
                Object generatorOrPromiseCapability = state.generator();
                JSDynamicObject asyncPromise;
                if (asyncRootNode instanceof AsyncRootNode asyncRoot) {
                    asyncPromise = asyncRoot.getAsyncFunctionPromise(asyncContextFrame, generatorOrPromiseCapability);
                } else if (generatorOrPromiseCapability instanceof PromiseCapabilityRecord promiseCapability) {
                    asyncPromise = promiseCapability.getPromise();
                } else {
                    asyncPromise = null;
                }
                return new AsyncStackTraceInfo(asyncPromise, asyncStackTraceElement);
            }
            return new AsyncStackTraceInfo();
        }

        private static boolean isBytecodeAsyncContinuation(RootNode rootNode) {
            if (rootNode instanceof ContinuationRootNode continuationRootNode && continuationRootNode.getSourceRootNode() instanceof JSBytecodeRootNode bytecodeRootNode) {
                return bytecodeRootNode.getFunctionData().isAsync() && !bytecodeRootNode.getFunctionData().isGenerator();
            }
            return false;
        }
    }

    private static JSFunctionData createAwaitFulfilledImpl(JSContext context) {
        class AwaitFulfilledRootNode extends AwaitSettledRootNode {
            AwaitFulfilledRootNode() {
                super(context, false);
            }
        }
        return JSFunctionData.createCallOnly(context, new AwaitFulfilledRootNode().getCallTarget(), 1, Strings.EMPTY_STRING);
    }

    private static JSFunctionObject createAwaitRejectedFunction(JSContext context, JSRealm realm, AwaitState state) {
        JSFunctionData functionData = context.getOrCreateBuiltinFunctionData(JSContext.BuiltinFunctionKey.AwaitRejected, AbstractAwaitNode::createAwaitRejectedImpl);
        return JSFunction.createLexicalThis(realm, functionData, JSFrameUtil.NULL_MATERIALIZED_FRAME, state);
    }

    private static JSFunctionData createAwaitRejectedImpl(JSContext context) {
        class AwaitRejectedRootNode extends AwaitSettledRootNode {
            AwaitRejectedRootNode() {
                super(context, true);
            }
        }
        return JSFunctionData.createCallOnly(context, new AwaitRejectedRootNode().getCallTarget(), 1, Strings.EMPTY_STRING);
    }

    @SuppressWarnings("unused")
    protected void echoInput(@Nullable VirtualFrame frame, Object value) {
    }

    public static List<TruffleStackTraceElement> findAsyncStackFramesFromPromise(JSDynamicObject promise) {
        List<TruffleStackTraceElement> stackTrace = new ArrayList<>(4);
        collectAsyncStackFramesFromPromise(promise, stackTrace);
        return stackTrace;
    }

    private static void collectAsyncStackFramesFromPromise(JSDynamicObject startPromise, List<TruffleStackTraceElement> stackTrace) {
        JSDynamicObject nextPromise = startPromise;
        do {
            JSDynamicObject currPromise = nextPromise;
            nextPromise = null;

            if (currPromise instanceof JSPromiseObject currPromiseObj && JSPromise.isPending(currPromiseObj)) {
                // only pending promises have reactions
                PromiseReactionRecord reaction = currPromiseObj.getSingleFulfillReaction();
                if (reaction != null) {
                    if (reaction.getHandlerCallback() instanceof JSFunctionObject handlerFunction) {
                        RootNode rootNode = ((RootCallTarget) JSFunction.getCallTarget(handlerFunction)).getRootNode();
                        if (rootNode instanceof AsyncHandlerRootNode) {
                            AsyncStackTraceInfo result = ((AsyncHandlerRootNode) rootNode).getAsyncStackTraceInfo(handlerFunction);
                            if (result.stackTraceElement != null) {
                                stackTrace.add(result.stackTraceElement);
                            }
                            nextPromise = result.promise;
                            continue;
                        }
                    }
                    if (reaction.getCapability() != null) {
                        // follow the promise chain
                        nextPromise = reaction.getCapability().getPromise();
                        continue;
                    }
                }
            }
        } while (nextPromise != null);
    }

    public static List<TruffleStackTraceElement> findAsyncStackFramesFromHandler(JSFunctionObject handlerFunction, Object argument) {
        List<TruffleStackTraceElement> stackTrace = new ArrayList<>(4);
        RootNode rootNode = ((RootCallTarget) JSFunction.getCallTarget(handlerFunction)).getRootNode();
        if (rootNode instanceof AsyncHandlerRootNode) {
            AsyncStackTraceInfo result = ((AsyncHandlerRootNode) rootNode).getAsyncStackTraceInfo(handlerFunction, argument);
            JSDynamicObject promise = result.promise;
            if (promise != null) {
                collectAsyncStackFramesFromPromise(promise, stackTrace);
            }
        }
        return stackTrace;
    }
}
