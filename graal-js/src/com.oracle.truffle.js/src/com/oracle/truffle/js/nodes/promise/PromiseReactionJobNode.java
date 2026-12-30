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
package com.oracle.truffle.js.nodes.promise;

import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.TruffleStackTraceElement;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.frame.Frame;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.InstrumentableNode;
import com.oracle.truffle.api.instrumentation.ProbeNode;
import com.oracle.truffle.api.instrumentation.StandardTags;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.object.DynamicObject;
import com.oracle.truffle.api.object.HiddenKey;
import com.oracle.truffle.api.profiles.ConditionProfile;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.access.PropertyGetNode;
import com.oracle.truffle.js.nodes.control.AwaitNode;
import com.oracle.truffle.js.nodes.control.AwaitResumeNode;
import com.oracle.truffle.js.nodes.control.TryCatchNode;
import com.oracle.truffle.js.nodes.function.JSFunctionCallNode;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSAgent;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSFrameUtil;
import com.oracle.truffle.js.runtime.JavaScriptRootNode;
import com.oracle.truffle.js.runtime.PromiseHook;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.objects.AsyncContext;
import com.oracle.truffle.js.runtime.objects.PromiseCapabilityRecord;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;

@GenerateUncached
public abstract class PromiseReactionJobNode extends JavaScriptBaseNode {
    static final HiddenKey REACTION_KEY = new HiddenKey("Reaction");
    static final HiddenKey ARGUMENT_KEY = new HiddenKey("Argument");

    protected PromiseReactionJobNode() {
    }

    @NeverDefault
    public static PromiseReactionJobNode create() {
        return PromiseReactionJobNodeGen.create();
    }

    // Factory for explicit uncached use by callers without an AST.
    @SuppressWarnings("TruffleUncachedOnFastPath")
    @NeverDefault
    public static PromiseReactionJobNode getUncached() {
        return PromiseReactionJobNodeGen.getUncached();
    }

    public abstract JSFunctionObject execute(PromiseReactionRecord reaction, Object argument);

    @Specialization
    protected JSFunctionObject doExecute(PromiseReactionRecord reaction, Object argument,
                    @Cached DynamicObject.PutNode setReaction,
                    @Cached DynamicObject.PutNode setArgument) {
        JSContext context = getJSContext();
        JSFunctionData functionData = context.getOrCreateBuiltinFunctionData(JSContext.BuiltinFunctionKey.PromiseReactionJob, (c) -> createPromiseReactionJobImpl(c));
        JSFunctionObject function = JSFunction.create(getRealm(), functionData);
        setReaction.execute(function, REACTION_KEY, reaction);
        setArgument.execute(function, ARGUMENT_KEY, argument);
        return function;
    }

    public static JSFunctionData createPromiseReactionJobImpl(JSContext context) {
        return JSFunctionData.createCallOnly(context, new PromiseReactionJobRootNode(context).getCallTarget(), 0, Strings.EMPTY_STRING);
    }

    public static JSFunctionData createFulfilledAwaitJob(JSContext context) {
        return JSFunctionData.createCallOnly(context, new FulfilledAwaitJobRootNode(context).getCallTarget(), 0, Strings.EMPTY_STRING);
    }

    /**
     * Guard for embedders draining the agent queue in a compiled loop. Recognizes both ordinary
     * promise reactions and prepared await continuations. Thenable resolution and unrelated
     * microtasks must still take the host's normal dispatch path.
     * <p>
     * A match does not imply a shared call target. Guard each direct call by target identity,
     * pass the original queued arguments unchanged to {@link JSFunction#callDirectInFunctionRealm},
     * and leave queue ownership, ordering and checkpoints to the host.
     */
    public static boolean isReactionJobTarget(CallTarget target) {
        return target instanceof RootCallTarget root && root.getRootNode() instanceof AbstractPromiseJobRootNode;
    }

    public abstract static class AbstractPromiseJobRootNode extends JavaScriptRootNode implements InstrumentableNode {
        protected final JSContext context;

        AbstractPromiseJobRootNode(JSContext context) {
            super(context.getLanguage(), null, null);
            this.context = context;
        }

        @Override
        public boolean isCaptureFramesForTrace(@SuppressWarnings("unused") boolean compiledFrame) {
            return context.isOptionAsyncStackTraces();
        }

        @Override
        public boolean hasTag(Class<? extends Tag> tag) {
            return tag == StandardTags.RootTag.class;
        }

        @Override
        public boolean isInstrumentable() {
            return false;
        }

        @Override
        public WrapperNode createWrapper(ProbeNode probe) {
            throw Errors.shouldNotReachHere();
        }
    }

    private static final class FulfilledAwaitJobRootNode extends AbstractPromiseJobRootNode {
        @Child private AwaitResumeNode resume = AwaitResumeNode.create(false);

        FulfilledAwaitJobRootNode(JSContext context) {
            super(context);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            Object[] args = frame.getArguments();
            JSAgent agent = getRealm().getAgent();
            Object previousData = agent.swapContinuationPreservedEmbedderData(Undefined.instance);
            AsyncContext previousMapping = agent.asyncContextSwap(AsyncContext.empty());
            try {
                CallTarget target = (CallTarget) JSArguments.getUserArgument(args, 0);
                return resume.execute(target, JSArguments.getUserArgument(args, 1), JSArguments.getUserArgument(args, 2), JSArguments.getUserArgument(args, 3));
            } finally {
                agent.asyncContextSwap(previousMapping);
                agent.setContinuationPreservedEmbedderData(previousData);
            }
        }

        @Override
        protected @Nullable List<TruffleStackTraceElement> findAsynchronousFrames(Frame frame) {
            if (!context.isOptionAsyncStackTraces()) {
                return null;
            }
            PromiseCapabilityRecord capability = (PromiseCapabilityRecord) JSArguments.getUserArgument(frame.getArguments(), 2);
            return AwaitNode.findAsyncStackFramesFromPromise(capability.getPromise());
        }
    }

    public static final class PromiseReactionJobRootNode extends AbstractPromiseJobRootNode {
        @Child private PropertyGetNode getReaction;
        @Child private PropertyGetNode getArgument;
        @Child private @Nullable JSFunctionCallNode callResolveNode;
        @Child private @Nullable JSFunctionCallNode callRejectNode;
        @Child private @Nullable JSFunctionCallNode callHandlerNode;
        @Child private TryCatchNode.@Nullable GetErrorObjectNode getErrorObjectNode;
        private final ConditionProfile handlerProf = ConditionProfile.create();

        PromiseReactionJobRootNode(JSContext context) {
            super(context);
            this.getReaction = PropertyGetNode.createGetHidden(REACTION_KEY, context);
            this.getArgument = PropertyGetNode.createGetHidden(ARGUMENT_KEY, context);
        }

        private PromiseReactionRecord reaction(Frame frame) {
            Object[] args = frame.getArguments();
            return (PromiseReactionRecord) (JSArguments.getUserArgumentCount(args) == 2 ? JSArguments.getUserArgument(args, 0) : getReaction.getValue(JSFrameUtil.getFunctionObject(frame)));
        }

        private Object argument(Frame frame) {
            Object[] args = frame.getArguments();
            return JSArguments.getUserArgumentCount(args) == 2 ? JSArguments.getUserArgument(args, 1) : getArgument.getValue(JSFrameUtil.getFunctionObject(frame));
        }

        @Override
        public Object execute(VirtualFrame frame) {
            PromiseReactionRecord reaction = reaction(frame);
            Object argument = argument(frame);

            PromiseCapabilityRecord promiseCapability = reaction.getCapability();
            Object handler = reaction.getHandlerCallback();
            assert promiseCapability != null || handler != null;
            JSAgent agent = getRealm().getAgent();
            Object previousEmbedderData = agent.swapContinuationPreservedEmbedderData(reaction.getContinuationPreservedEmbedderData());
            var previousContextMapping = agent.asyncContextSwap(reaction.getAsyncContextMapping());

            try {
                if (promiseCapability != null) {
                    context.notifyPromiseHook(PromiseHook.TYPE_BEFORE, promiseCapability.getPromise());
                }

                Object handlerResult;
                boolean fulfill;
                if (handlerProf.profile(handler == null)) {
                    handlerResult = argument;
                    fulfill = reaction.isFulfill();
                } else {
                    try {
                        handlerResult = callHandler().executeCall(JSArguments.createOneArg(Undefined.instance, handler, argument));
                        // If promiseCapability is undefined, return NormalCompletion(empty).
                        if (promiseCapability == null) {
                            return Undefined.instance;
                        }
                        fulfill = true;
                    } catch (AbstractTruffleException ex) {
                        // If promiseCapability is undefined, handlerResult is not an abrupt completion.
                        if (promiseCapability == null) {
                            assert context.isOptionTopLevelAwait();
                            // top-level-await evaluation: throw exception directly from promise job
                            // when TopLevelCapability is rejected (via Context.eval(moduleSource)).
                            throw ex;
                        }
                        handlerResult = getErrorObject().execute(ex);
                        fulfill = false;
                    }
                }
                if (promiseCapability == null) {
                    return Undefined.instance;
                }
                Object status;
                if (fulfill) {
                    status = callResolve().executeCall(JSArguments.createOneArg(Undefined.instance, promiseCapability.getResolve(), handlerResult));
                } else {
                    status = callReject().executeCall(JSArguments.createOneArg(Undefined.instance, promiseCapability.getReject(), handlerResult));
                }

                context.notifyPromiseHook(PromiseHook.TYPE_AFTER, promiseCapability.getPromise());
                return status;
            } finally {
                agent.asyncContextSwap(previousContextMapping);
                agent.setContinuationPreservedEmbedderData(previousEmbedderData);
            }
        }

        private JSFunctionCallNode callResolve() {
            if (callResolveNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                callResolveNode = insert(JSFunctionCallNode.createCall());
            }
            return callResolveNode;
        }

        private JSFunctionCallNode callReject() {
            if (callRejectNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                callRejectNode = insert(JSFunctionCallNode.createCall());
            }
            return callRejectNode;
        }

        private JSFunctionCallNode callHandler() {
            if (callHandlerNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                callHandlerNode = insert(JSFunctionCallNode.createCall());
            }
            return callHandlerNode;
        }

        private TryCatchNode.GetErrorObjectNode getErrorObject() {
            if (getErrorObjectNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                getErrorObjectNode = insert(TryCatchNode.GetErrorObjectNode.create());
            }
            return getErrorObjectNode;
        }

        @Override
        protected @Nullable List<TruffleStackTraceElement> findAsynchronousFrames(Frame frame) {
            if (!context.isOptionAsyncStackTraces()) {
                return null;
            }

            PromiseReactionRecord reaction = reaction(frame);
            PromiseCapabilityRecord promiseCapability = reaction.getCapability();
            if (promiseCapability != null && !promiseCapability.isThrowaway()) {
                return AwaitNode.findAsyncStackFramesFromPromise(promiseCapability.getPromise());
            }
            Object argument = argument(frame);
            if (reaction.getHandlerCallback() instanceof JSFunctionObject callbackFunction) {
                return AwaitNode.findAsyncStackFramesFromHandler(callbackFunction, argument);
            }
            return null;
        }
    }
}
