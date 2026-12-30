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

import com.oracle.truffle.api.profiles.BranchProfile;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.control.AbstractAwaitNode.AwaitState;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.objects.PromiseReactionRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.runtime.util.SimpleArrayList;

public class TriggerPromiseReactionsNode extends JavaScriptBaseNode {
    private final JSContext context;
    private final BranchProfile singleReaction = BranchProfile.create();
    private final BranchProfile pendingAwait = BranchProfile.create();
    private final BranchProfile exposedAwait = BranchProfile.create();
    private final BranchProfile reactionList = BranchProfile.create();
    @Child private PromiseReactionJobNode promiseReactionJob;

    protected TriggerPromiseReactionsNode(JSContext context) {
        this.context = context;
        this.promiseReactionJob = PromiseReactionJobNode.create();
    }

    public static TriggerPromiseReactionsNode create(JSContext context) {
        return new TriggerPromiseReactionsNode(context);
    }

    /**
     * For each reaction in reactions, in original insertion order, do Perform
     * EnqueueJob("PromiseJobs", PromiseReactionJob, << reaction, argument >>).
     */
    public Object execute(@Nullable Object reactions, Object argument) {
        if (reactions instanceof PromiseReactionRecord reaction) {
            singleReaction.enter();
            enqueue(reaction, argument);
        } else if (reactions instanceof AwaitState state) {
            pendingAwait.enter();
            JSRealm realm = getRealm();
            assert state.job() != null;
            if (state.job().getRealm() == realm && context.canEnqueueFulfilledAwait(realm)) {
                state.enqueueFulfilled(realm, argument);
            } else {
                // The settling realm, hooks or queue may differ from those at suspension.
                exposedAwait.enter();
                enqueue(state.materializeReaction(true), argument);
            }
        } else if (reactions != null) {
            reactionList.enter();
            SimpleArrayList<?> list = (SimpleArrayList<?>) reactions;
            for (int i = 0; i < list.size(); i++) {
                enqueue((PromiseReactionRecord) list.get(i), argument);
            }
        }
        return Undefined.instance;
    }

    private void enqueue(PromiseReactionRecord reaction, Object argument) {
        context.enqueuePromiseReactionJob(getRealm(), promiseReactionJob, reaction, argument);
    }
}
