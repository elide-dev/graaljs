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
package com.oracle.truffle.js.nodes.binary;

import static com.oracle.truffle.api.CompilerDirectives.SLOWPATH_PROBABILITY;
import static com.oracle.truffle.api.CompilerDirectives.injectBranchProbability;

import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.Strings;

public abstract class JSConcatStringsNode extends JavaScriptBaseNode {

    protected final int stringLengthLimit;

    protected JSConcatStringsNode(int stringLengthLimit) {
        this.stringLengthLimit = stringLengthLimit;
    }

    @NeverDefault
    public static JSConcatStringsNode create(int stringLengthLimit) {
        return JSConcatStringsNodeGen.create(stringLengthLimit);
    }

    @NeverDefault
    public static JSConcatStringsNode create() {
        return create(JavaScriptLanguage.getCurrentLanguage().getJSContext().getStringLengthLimit());
    }

    public abstract TruffleString executeTString(TruffleString a, TruffleString b);

    @Specialization
    protected final TruffleString doConcat(TruffleString left, TruffleString right,
                    @Cached InlinedBranchProfile errorBranch,
                    @Cached TruffleString.ConcatNode concatNode) {
        validateStringLength(Strings.length(left) + Strings.length(right), errorBranch);
        return Strings.concat(concatNode, left, right);
    }

    private void validateStringLength(int resultLength, InlinedBranchProfile errorBranch) {
        if (injectBranchProbability(SLOWPATH_PROBABILITY, resultLength < 0 || resultLength > stringLengthLimit)) {
            errorBranch.enter(this);
            throw Errors.createRangeErrorInvalidStringLength(this);
        }
    }

    /** Join three strings into one buffer, including when the last operand widens the result. */
    public abstract static class ShortJoinNode extends JavaScriptBaseNode {
        private static final int MAX_LENGTH = 64;

        @Child private TruffleString.GetStringCompactionLevelNode compaction = TruffleString.GetStringCompactionLevelNode.create();
        @Child private TruffleString.SwitchEncodingNode switchEncoding = TruffleString.SwitchEncodingNode.create();
        @Child private TruffleString.CopyToByteArrayNode copy = TruffleString.CopyToByteArrayNode.create();
        @Child private TruffleString.FromByteArrayNode fromBytes = TruffleString.FromByteArrayNode.create();

        @NeverDefault
        public static ShortJoinNode create() {
            return JSConcatStringsNodeGen.ShortJoinNodeGen.create();
        }

        public static int limit(int stringLengthLimit) {
            return Math.min(MAX_LENGTH, stringLengthLimit);
        }

        /** The caller checks the string length limit before taking this path. */
        public abstract TruffleString execute(TruffleString first, TruffleString middle, TruffleString last);

        // A short string can be a view of a large parent. Keep only the detached result and
        // weakly guard the immutable operands. Diverse sites switch to the ordinary copy path.
        // Allow for several concat callers sharing one built-in node in the same realm.
        @Specialization(guards = {"first == cachedFirst", "middle == cachedMiddle", "last == cachedLast"}, limit = "4")
        @SuppressWarnings("unused")
        protected TruffleString doCached(TruffleString first, TruffleString middle, TruffleString last,
                        @Cached(value = "first", weak = true) TruffleString cachedFirst,
                        @Cached(value = "middle", weak = true) TruffleString cachedMiddle,
                        @Cached(value = "last", weak = true) TruffleString cachedLast,
                        @Cached("cachedJoin(first, middle, last)") TruffleString result) {
            return result;
        }

        // Cache initialization must not train the generic copy nodes on the initial inputs.
        protected static TruffleString cachedJoin(TruffleString first, TruffleString middle, TruffleString last) {
            return Strings.concatAll(first, middle, last);
        }

        @Specialization(replaces = "doCached")
        protected TruffleString doGeneric(TruffleString first, TruffleString middle, TruffleString last) {
            assert (long) Strings.length(first) + Strings.length(middle) + Strings.length(last) <= MAX_LENGTH;
            if (isCompact(first) && isCompact(middle) && isCompact(last)) {
                // Compact UTF-16 is byte-compatible with Latin-1. The switches are normally no-ops
                // and also support Truffle's strict encoding checks.
                TruffleString result = join(asLatin1(first), asLatin1(middle), asLatin1(last), TruffleString.Encoding.ISO_8859_1);
                return switchEncoding.execute(result, TruffleString.Encoding.UTF_16);
            }
            // Copy whole UTF-16 code units. Surrogates may form a pair across an operand boundary.
            return join(first, middle, last, TruffleString.Encoding.UTF_16);
        }

        private boolean isCompact(TruffleString value) {
            return compaction.execute(value, TruffleString.Encoding.UTF_16) == TruffleString.CompactionLevel.S1;
        }

        private TruffleString asLatin1(TruffleString value) {
            return switchEncoding.execute(value, TruffleString.Encoding.ISO_8859_1);
        }

        private TruffleString join(TruffleString first, TruffleString middle, TruffleString last, TruffleString.Encoding encoding) {
            int a = first.byteLength(encoding);
            int b = middle.byteLength(encoding);
            int c = last.byteLength(encoding);
            byte[] result = new byte[a + b + c];
            copy.execute(first, 0, result, 0, a, encoding);
            copy.execute(middle, 0, result, a, b, encoding);
            copy.execute(last, 0, result, a + b, c, encoding);
            return fromBytes.execute(result, encoding, false);
        }
    }
}
