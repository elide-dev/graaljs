/*
 * Copyright (c) 2018, 2023, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.builtins.json;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

public class JSONData {

    // Most records have no nested containers. Allocate the remaining path only on descent.
    private @Nullable Object root;
    private @Nullable List<Object> nested;
    private int indent;
    private final TruffleString gap;
    private final @Nullable List<Object> propertyList;
    private final @Nullable Object replacerFnObj;

    private static final int MAX_STACK_SIZE = 1000;

    static TruffleString indexKey(int index) {
        assert index >= 0;
        return Strings.fromInt(index);
    }

    public JSONData(TruffleString gap, @Nullable Object replacerFnObj, @Nullable List<Object> replacerList) {
        this.gap = gap;
        this.replacerFnObj = replacerFnObj;
        this.propertyList = replacerList;
    }

    public TruffleString getGap() {
        return gap;
    }

    public int getIndent() {
        return indent;
    }

    public void setIndent(int indentCount) {
        this.indent = indentCount;
    }

    public @Nullable List<Object> getPropertyList() {
        return propertyList;
    }

    public @Nullable Object getReplacerFnObj() {
        return replacerFnObj;
    }

    public void pushStack(Object value) {
        if (root == null) {
            root = value;
        } else {
            if (nested == null) {
                nested = new ArrayList<>(4);
            }
            nested.add(value);
        }
    }

    public boolean contains(Object value) {
        return (root != null && value.equals(root)) || (nested != null && nested.contains(value));
    }

    public boolean stackTooDeep() {
        return nested != null && nested.size() >= MAX_STACK_SIZE;
    }

    public void popStack() {
        if (nested == null || nested.isEmpty()) {
            root = null;
        } else {
            nested.remove(nested.size() - 1);
        }
    }
}
