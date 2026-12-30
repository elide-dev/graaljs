/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.runtime.builtins;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.object.Shape;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.nodes.control.AbstractAwaitNode.AwaitState;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.ToDisplayStringFormat;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSNonProxyObject;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.util.SimpleArrayList;

public final class JSPromiseObject extends JSNonProxyObject {
    private int promiseState;
    private boolean promiseIsHandled;
    private @Nullable Object promiseResult;

    // Each pending slot may hold EMPTY_REACTIONS, a shared AwaitState, a single reaction,
    // or a live list. A single reject slot may also hold a JobCallback or NO_REJECT_HANDLER.
    // Clearing the slots on settlement releases both handlers and restores the null getters.
    private static final Object EMPTY_REACTIONS = new Object();
    private static final Object NO_REJECT_HANDLER = new Object();
    private @Nullable Object promiseFulfillReactions;
    private @Nullable Object promiseRejectReactions;

    protected JSPromiseObject(Shape shape, JSDynamicObject proto, int promiseState) {
        super(shape, proto);
        this.promiseState = promiseState;
    }

    public int getPromiseState() {
        return promiseState;
    }

    public void setPromiseState(int promiseState) {
        this.promiseState = promiseState;
    }

    public boolean isHandled() {
        return promiseIsHandled;
    }

    public void setIsHandled(boolean handled) {
        this.promiseIsHandled = handled;
    }

    public @Nullable Object getPromiseResult() {
        return promiseResult;
    }

    public void setPromiseResult(Object promiseResult) {
        this.promiseResult = promiseResult;
    }

    public void allocatePromiseReactions() {
        promiseFulfillReactions = EMPTY_REACTIONS;
        promiseRejectReactions = EMPTY_REACTIONS;
    }

    public boolean tryAddPendingAwait(AwaitState state) {
        assert JSPromise.isPending(this) && state.job() != null;
        if (promiseFulfillReactions != EMPTY_REACTIONS || promiseRejectReactions != EMPTY_REACTIONS) {
            return false;
        }
        // Each side can be exposed or replaced independently by the host.
        promiseFulfillReactions = state;
        promiseRejectReactions = state;
        return true;
    }

    public boolean tryAddSingleReactionPair(PromiseReactionRecord fulfill, @Nullable JobCallback rejectHandler) {
        assert JSPromise.isPending(this);
        if (promiseFulfillReactions != EMPTY_REACTIONS || promiseRejectReactions != EMPTY_REACTIONS) {
            return false;
        }
        // Both reactions share the capability and registration snapshots. On fulfillment
        // we never need to construct the rejection record.
        promiseFulfillReactions = fulfill;
        promiseRejectReactions = rejectHandler == null ? NO_REJECT_HANDLER : rejectHandler;
        return true;
    }

    private void materializeRejectReaction() {
        Object reject = promiseRejectReactions;
        if (reject == NO_REJECT_HANDLER || reject instanceof JobCallback) {
            PromiseReactionRecord fulfill = (PromiseReactionRecord) promiseFulfillReactions;
            assert fulfill != null;
            JobCallback handler = reject == NO_REJECT_HANDLER ? null : (JobCallback) reject;
            promiseRejectReactions = PromiseReactionRecord.create(fulfill.getCapability(), handler, false, fulfill.getAsyncContextMapping(), fulfill.getContinuationPreservedEmbedderData());
        }
    }

    public void addPromiseReactions(PromiseReactionRecord fulfill, PromiseReactionRecord reject, Node node, InlinedBranchProfile additionalReactions) {
        assert JSPromise.isPending(this);
        if (promiseFulfillReactions == EMPTY_REACTIONS && promiseRejectReactions == EMPTY_REACTIONS) {
            promiseFulfillReactions = fulfill;
            promiseRejectReactions = reject;
        } else {
            additionalReactions.enter(node);
            appendToReactionLists(fulfill, reject);
        }
    }

    // Keep promotion and growth out of the partial evaluation of each await and then site.
    @TruffleBoundary
    private void appendToReactionLists(PromiseReactionRecord fulfill, PromiseReactionRecord reject) {
        var fulfillments = getPromiseFulfillReactions();
        var rejections = getPromiseRejectReactions();
        assert fulfillments != null && rejections != null;
        fulfillments.addUncached(fulfill);
        rejections.addUncached(reject);
    }

    // Embedders may append to either list independently. Once exposed, keep that list live.
    public @Nullable SimpleArrayList<PromiseReactionRecord> getPromiseFulfillReactions() {
        // The embedder may replace or clear the fulfillment record as soon as we return.
        materializeRejectReaction();
        var list = asReactionList(promiseFulfillReactions, true);
        promiseFulfillReactions = list;
        return list;
    }

    public @Nullable SimpleArrayList<PromiseReactionRecord> getPromiseRejectReactions() {
        materializeRejectReaction();
        var list = asReactionList(promiseRejectReactions, false);
        promiseRejectReactions = list;
        return list;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable SimpleArrayList<PromiseReactionRecord> asReactionList(@Nullable Object reactions, boolean fulfill) {
        if (reactions instanceof AwaitState state) {
            reactions = state.materializeReaction(fulfill);
        }
        if (reactions == EMPTY_REACTIONS) {
            return new SimpleArrayList<>();
        } else if (reactions instanceof PromiseReactionRecord first) {
            var list = new SimpleArrayList<PromiseReactionRecord>();
            list.addUnchecked(first);
            return list;
        }
        return (SimpleArrayList<PromiseReactionRecord>) reactions;
    }

    public @Nullable PromiseReactionRecord getSingleFulfillReaction() {
        if (promiseFulfillReactions instanceof AwaitState state) {
            promiseFulfillReactions = state.materializeReaction(true);
        }
        if (promiseFulfillReactions instanceof PromiseReactionRecord single) {
            return single;
        } else if (promiseFulfillReactions instanceof SimpleArrayList<?> list && list.size() == 1) {
            return (PromiseReactionRecord) list.get(0);
        }
        return null;
    }

    public @Nullable Object takePromiseReactions(boolean fulfill) {
        if (!fulfill) {
            if (promiseRejectReactions instanceof AwaitState state) {
                promiseRejectReactions = state.materializeReaction(false);
            } else {
                materializeRejectReaction();
            }
        }
        Object reactions = fulfill ? promiseFulfillReactions : promiseRejectReactions;
        clearPromiseReactions();
        return reactions == EMPTY_REACTIONS ? null : reactions;
    }

    public void clearPromiseReactions() {
        promiseFulfillReactions = null;
        promiseRejectReactions = null;
    }

    @Override
    public TruffleString getClassName() {
        return JSPromise.CLASS_NAME;
    }

    @TruffleBoundary
    @Override
    public TruffleString toDisplayStringImpl(boolean allowSideEffects, ToDisplayStringFormat format, int depth) {
        return JSRuntime.objectToDisplayString(this, allowSideEffects, format, depth,
                        JSPromise.CLASS_NAME, new TruffleString[]{Strings.PROMISE_STATUS, Strings.PROMISE_VALUE}, new Object[]{JSPromise.getStatus(this), JSPromise.getPromiseResult(this)});
    }

    public static JSPromiseObject create(Shape shape, JSDynamicObject proto, int promiseState) {
        return new JSPromiseObject(shape, proto, promiseState);
    }
}
