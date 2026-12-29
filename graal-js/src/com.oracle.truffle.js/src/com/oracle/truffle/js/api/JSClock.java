/*
 * Copyright (c) 2025, 2025, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.api;

import java.util.Objects;
import java.util.function.LongSupplier;

import org.graalvm.polyglot.Context;

import com.oracle.truffle.js.runtime.JSRealm;

/**
 * Host-controlled JavaScript time. Implementations may hold both clocks fixed between guest
 * turns. Reads must be safe on any thread entering the context, and must not reenter JavaScript.
 * Host scheduling, timeouts and random seeds are independent of this clock.
 */
public interface JSClock {
    /** Wall time in nanoseconds since the Unix epoch. */
    long epochNanos();

    /** Nondecreasing time in nanoseconds from an arbitrary origin. */
    long monotonicNanos();

    /**
     * Builds a context and initializes JavaScript with this clock, including when restoring a
     * preinitialized context. The caller owns the returned context. Child realms share the clock
     * and establish their own performance origins. The builder retains no reference to the clock.
     */
    @SuppressWarnings("TruffleHostInterop") // Host API for creating a context with an embedder clock.
    default Context createContext(Context.Builder builder) {
        return JSRealm.createContextWithClock(builder, this);
    }

    /**
     * Like {@link #createContext(Context.Builder)}, with a seed source for {@code Math.random()}.
     * Each realm, including a restored realm, child realm or worker, requests one seed when it
     * initializes and draws from its own generator thereafter. The supplier must be thread-safe
     * and must not reenter JavaScript. Cryptographic randomness is unaffected.
     */
    @SuppressWarnings("TruffleHostInterop") // Host API for creating a context with an embedder clock.
    default Context createContext(Context.Builder builder, LongSupplier randomSeeds) {
        return JSRealm.createContextWithClock(builder, this, Objects.requireNonNull(randomSeeds));
    }
}
