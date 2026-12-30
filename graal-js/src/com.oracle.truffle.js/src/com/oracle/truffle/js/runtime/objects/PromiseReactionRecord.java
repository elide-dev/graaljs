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
package com.oracle.truffle.js.runtime.objects;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.js.nodes.control.AbstractAwaitNode;
import com.oracle.truffle.js.runtime.JobCallback;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;

public sealed class PromiseReactionRecord {
    private final @Nullable PromiseCapabilityRecord capability;
    private final boolean fulfill;
    // JobCallback, null, or a JS function with the registration context and no host data.
    private @Nullable Object handler;
    private final AsyncContext asyncContextMapping;
    private final Object continuationPreservedEmbedderData;

    private PromiseReactionRecord(@Nullable PromiseCapabilityRecord capability, @Nullable Object handler, boolean fulfill, AsyncContext asyncContextMapping, Object continuationPreservedEmbedderData) {
        this.capability = capability;
        this.handler = handler;
        this.fulfill = fulfill;
        this.asyncContextMapping = asyncContextMapping;
        this.continuationPreservedEmbedderData = continuationPreservedEmbedderData;
    }

    /**
     * The optional host queue token for forwarding a value or reason without a handler.
     * This never changes the handler or the async context in which the job runs.
     */
    public @Nullable Object getFallbackQueue() {
        return null;
    }

    // Keep the common reaction layout unchanged, including on hosts without queue routing.
    private static final class WithFallbackQueue extends PromiseReactionRecord {
        private final Object fallbackQueue;

        WithFallbackQueue(PromiseCapabilityRecord capability, boolean fulfill, AsyncContext asyncContextMapping, Object embedderData, Object fallbackQueue) {
            super(capability, null, fulfill, asyncContextMapping, embedderData);
            this.fallbackQueue = fallbackQueue;
        }

        @Override
        public Object getFallbackQueue() {
            return fallbackQueue;
        }
    }

    public static PromiseReactionRecord createWithFallbackQueue(PromiseCapabilityRecord capability, boolean fulfill, AsyncContext asyncContextMapping, Object embedderData, Object fallbackQueue) {
        assert fallbackQueue != null;
        return new WithFallbackQueue(capability, fulfill, asyncContextMapping, embedderData, fallbackQueue);
    }

    public @Nullable PromiseCapabilityRecord getCapability() {
        return capability;
    }

    public @Nullable JobCallback getHandler() {
        if (handler instanceof JSFunctionObject callback) {
            handler = new JobCallback(callback, asyncContextMapping);
        }
        JobCallback job = (JobCallback) handler;
        if (job != null) {
            AbstractAwaitNode.exposeAwaitHandler(job.callback());
        }
        return job;
    }

    /** Internal dispatch and stack inspection do not require host-visible handler metadata. */
    public @Nullable Object getHandlerCallback() {
        return handler instanceof JobCallback job ? job.callback() : handler;
    }

    public boolean isFulfill() {
        return fulfill;
    }

    public boolean isReject() {
        return !isFulfill();
    }

    public AsyncContext getAsyncContextMapping() {
        return asyncContextMapping;
    }

    public Object getContinuationPreservedEmbedderData() {
        return continuationPreservedEmbedderData;
    }

    /**
     * The freshly registered job has not escaped. Store just the function when its context is
     * already captured by this reaction. Materialize the wrapper once if a host requests it.
     */
    public static PromiseReactionRecord createForRegistration(@Nullable PromiseCapabilityRecord capability, @Nullable JobCallback handler, boolean fulfill, AsyncContext mapping, Object embedderData) {
        if (handler != null && handler.callback() instanceof JSFunctionObject callback && handler.asyncContextSnapshot() == mapping && handler.hostDefined() == null) {
            return new PromiseReactionRecord(capability, callback, fulfill, mapping, embedderData);
        }
        return create(capability, handler, fulfill, mapping, embedderData);
    }

    public static PromiseReactionRecord create(@Nullable PromiseCapabilityRecord capability, @Nullable JobCallback handler, boolean fulfill, AsyncContext asyncContextMapping, Object continuationPreservedEmbedderData) {
        return new PromiseReactionRecord(capability, handler, fulfill, asyncContextMapping, continuationPreservedEmbedderData);
    }
}
