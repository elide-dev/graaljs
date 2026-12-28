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
package com.oracle.truffle.js.nodes.access;

import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateUncached;
import com.oracle.truffle.api.dsl.ImportStatic;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.array.ScriptArray;
import com.oracle.truffle.js.runtime.array.dyn.ConstantByteArray;
import com.oracle.truffle.js.runtime.array.dyn.ConstantIntArray;
import com.oracle.truffle.js.runtime.array.dyn.ZeroBasedIntArray;
import com.oracle.truffle.js.runtime.builtins.JSArray;
import com.oracle.truffle.js.runtime.builtins.JSArrayIteratorObject;
import com.oracle.truffle.js.runtime.builtins.JSArrayObject;
import com.oracle.truffle.js.runtime.interop.JSInteropUtil;
import com.oracle.truffle.js.runtime.objects.IteratorRecord;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.runtime.util.SimpleArrayList;

/**
 * Implements the part of {@code IterableToList(items, [method])} after {@code GetIterator}.
 *
 * Combine with {@link GetIteratorNode} to get the full operation.
 */
@GenerateUncached
@ImportStatic(JSInteropUtil.class)
public abstract class IterableToListNode extends JavaScriptBaseNode {

    protected IterableToListNode() {
    }

    public abstract SimpleArrayList<Object> execute(IteratorRecord iterator);

    @Specialization
    protected final SimpleArrayList<Object> iterableToList(IteratorRecord iterator,
                    @Cached IteratorStepNode iteratorStepNode,
                    @Cached IteratorValueNode getIteratorValueNode,
                    @Cached InlinedBranchProfile growProfile) {
        JSArrayIteratorObject arrayIterator = isAdoptable() ? getPackedIntIterator(iterator, getRealm()) : null;
        if (arrayIterator != null) {
            JSArrayObject array = (JSArrayObject) arrayIterator.getIteratedObject();
            return collectPackedInts(arrayIterator, array, (int) JSArray.arrayGetLength(array));
        }
        SimpleArrayList<Object> values = new SimpleArrayList<>();
        while (true) {
            Object next = iteratorStepNode.execute(iterator);
            if (next == Boolean.FALSE) {
                break;
            }
            Object nextValue = getIteratorValueNode.execute(next);
            values.add(nextValue, this, growProfile);
        }
        return values;
    }

    /**
     * Exhaust a packed iterator and return its source. The caller must consume the backing store
     * before executing any user code. The iterator method or the next getter may have exposed it.
     */
    public static JSArrayObject tryConsumePackedInts(IteratorRecord iterator, JSRealm realm) {
        JSArrayIteratorObject arrayIterator = getPackedIntIterator(iterator, realm);
        if (arrayIterator == null) {
            return null;
        }
        JSArrayObject array = (JSArrayObject) arrayIterator.getIteratedObject();
        arrayIterator.setNextIndex(JSArray.arrayGetLength(array));
        arrayIterator.setIteratedObject(Undefined.instance);
        return array;
    }

    /** Returns a fresh packed values iterator only when consuming it cannot invoke user code. */
    private static JSArrayIteratorObject getPackedIntIterator(IteratorRecord iterator, JSRealm realm) {
        // GetIterator already ran the iterator method and looked up next. Check the actual
        // iterator afterwards since either operation can run user code and expose the iterator.
        if (iterator.getIterator() instanceof JSArrayIteratorObject arrayIterator &&
                        arrayIterator.getIterationKind() == JSRuntime.ITERATION_KIND_VALUE && arrayIterator.getNextIndex() == 0 && !arrayIterator.isSkipGetLength() &&
                        iterator.getNextMethod() == realm.getArrayIteratorNextMethod() &&
                        arrayIterator.getIteratedObject() instanceof JSArrayObject array && JSArray.isJSFastArray(array)) {
            long length = JSArray.arrayGetLength(array);
            ScriptArray type = JSArray.arrayGetArrayType(array);
            if (length <= JSConfig.SOFT_MAX_ARRAY_LENGTH && (type instanceof ConstantByteArray || type instanceof ConstantIntArray ||
                            (type instanceof ZeroBasedIntArray && JSArray.arrayGetUsedLength(array) == length))) {
                return arrayIterator;
            }
        }
        return null;
    }

    private SimpleArrayList<Object> collectPackedInts(JSArrayIteratorObject iterator, JSArrayObject array, int length) {
        // Dense own integers exclude holes, inherited getters and element coercion. Snapshot the
        // values before a consumer can invoke a constructor, mapping function or conversion.
        Object elements = JSArray.arrayGetArray(array);
        SimpleArrayList<Object> values = new SimpleArrayList<>(length);
        if (elements instanceof byte[] bytes) {
            for (int i = 0; i < length; i++) {
                values.addUnchecked((int) bytes[i]);
                TruffleSafepoint.poll(this);
            }
        } else {
            int[] ints = (int[]) elements;
            for (int i = 0; i < length; i++) {
                values.addUnchecked(ints[i]);
                TruffleSafepoint.poll(this);
            }
        }
        iterator.setNextIndex(length);
        iterator.setIteratedObject(Undefined.instance);
        reportLoopCount(this, length);
        return values;
    }
}
