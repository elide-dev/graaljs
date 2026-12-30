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

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.api.profiles.InlinedConditionProfile;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.unary.IsCallableNode;
import com.oracle.truffle.js.runtime.JSAgent;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.builtins.JSPromise;
import com.oracle.truffle.js.runtime.builtins.JSPromiseObject;
import com.oracle.truffle.js.runtime.objects.AsyncContext;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.PromiseCapabilityRecord;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;

@GenerateUncached
public abstract class PerformPromiseThenNode extends JavaScriptBaseNode {

    protected PerformPromiseThenNode() {
    }

    @NeverDefault
    public static PerformPromiseThenNode create() {
        return PerformPromiseThenNodeGen.create();
    }

    // Factory for explicit uncached use by callers without an AST.
    @SuppressWarnings("TruffleUncachedOnFastPath")
    @NeverDefault
    public static PerformPromiseThenNode getUncached() {
        return PerformPromiseThenNodeGen.getUncached();
    }

    public final JSDynamicObject execute(JSPromiseObject promise, Object onFulfilled, Object onRejected) {
        return execute(promise, onFulfilled, onRejected, null);
    }

    public abstract JSDynamicObject execute(JSPromiseObject promise, Object onFulfilled, Object onRejected, @Nullable PromiseCapabilityRecord resultCapability);

    private static @Nullable Object fallbackQueue(JSAgent agent, @Nullable JobCallback handler, @Nullable JobCallback opposite, AsyncContext mapping) {
        return handler == null && opposite != null ? agent.getPromiseReactionFallbackQueue(opposite.callback(), mapping) : null;
    }

    private static PromiseReactionRecord createReaction(JSAgent agent, PromiseCapabilityRecord capability, @Nullable JobCallback handler, @Nullable JobCallback opposite, boolean fulfill,
                    AsyncContext mapping, Object embedderData) {
        return createReaction(capability, handler, fulfill, mapping, embedderData, fallbackQueue(agent, handler, opposite, mapping));
    }

    private static PromiseReactionRecord createReaction(PromiseCapabilityRecord capability, @Nullable JobCallback handler, boolean fulfill,
                    AsyncContext mapping, Object embedderData, @Nullable Object fallback) {
        if (fallback != null) {
            return PromiseReactionRecord.createWithFallbackQueue(capability, fulfill, mapping, embedderData, fallback);
        }
        return PromiseReactionRecord.createForRegistration(capability, handler, fulfill, mapping, embedderData);
    }

    @Specialization
    protected JSDynamicObject promiseThen(JSPromiseObject promise, Object onFulfilled, Object onRejected, PromiseCapabilityRecord resultCapability,
                    @Cached IsCallableNode isCallableFulfillNode,
                    @Cached IsCallableNode isCallableRejectNode,
                    @Cached PromiseReactionJobNode promiseReactionJobNode,
                    @Cached InlinedConditionProfile pendingProf,
                    @Cached InlinedConditionProfile fulfilledProf,
                    @Cached InlinedConditionProfile unhandledProf,
                    @Cached InlinedBranchProfile additionalReactions,
                    @Bind Node profileTarget) {
        JSRealm realm = getRealm();
        JSContext context = getJSContext();
        JSAgent agent = realm.getAgent();
        JobCallback onFulfilledHandler = isCallableFulfillNode.executeBoolean(onFulfilled) ? agent.hostMakeJobCallback(onFulfilled) : null;
        JobCallback onRejectedHandler = isCallableRejectNode.executeBoolean(onRejected) ? agent.hostMakeJobCallback(onRejected) : null;
        assert resultCapability != null || (onFulfilledHandler != null && onRejectedHandler != null);
        AsyncContext asyncContextMapping = agent.getAsyncContextMapping();
        Object embedderData = agent.getContinuationPreservedEmbedderData();

        int promiseState = JSPromise.getPromiseState(promise);
        if (pendingProf.profile(profileTarget, promiseState == JSPromise.PENDING)) {
            PromiseReactionRecord fulfillReaction = createReaction(agent, resultCapability, onFulfilledHandler, onRejectedHandler, true, asyncContextMapping, embedderData);
            // Resolve the host queue at registration, even if the promise never rejects.
            Object rejectQueue = fallbackQueue(agent, onRejectedHandler, onFulfilledHandler, asyncContextMapping);
            if (rejectQueue != null || !promise.tryAddSingleReactionPair(fulfillReaction, onRejectedHandler)) {
                PromiseReactionRecord rejectReaction = createReaction(resultCapability, onRejectedHandler, false, asyncContextMapping, embedderData, rejectQueue);
                promise.addPromiseReactions(fulfillReaction, rejectReaction, this, additionalReactions);
            }
        } else if (fulfilledProf.profile(profileTarget, promiseState == JSPromise.FULFILLED)) {
            PromiseReactionRecord fulfillReaction = createReaction(agent, resultCapability, onFulfilledHandler, onRejectedHandler, true, asyncContextMapping, embedderData);
            Object value = promise.getPromiseResult();
            assert value != null;
            context.enqueuePromiseReactionJob(realm, promiseReactionJobNode, fulfillReaction, value);
        } else {
            assert promiseState == JSPromise.REJECTED;
            PromiseReactionRecord rejectReaction = createReaction(agent, resultCapability, onRejectedHandler, onFulfilledHandler, false, asyncContextMapping, embedderData);
            Object reason = promise.getPromiseResult();
            assert reason != null;
            if (unhandledProf.profile(profileTarget, !promise.isHandled())) {
                context.notifyPromiseRejectionTracker(promise, JSPromise.REJECTION_TRACKER_OPERATION_HANDLE, Undefined.instance, agent);
            }
            context.enqueuePromiseReactionJob(realm, promiseReactionJobNode, rejectReaction, reason);
        }
        promise.setIsHandled(true);
        if (resultCapability == null) {
            return Undefined.instance;
        }
        return resultCapability.getPromise();
    }

}
