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
package com.oracle.truffle.js.builtins.helper;

import java.util.ArrayList;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.Strings;

/**
 * Helper for parsing replacement value parameters of String.prototype.[@@replace] and
 * RegExp.prototype.[@@replace].
 */
public final class ReplaceStringParser<T extends @Nullable Object> {

    public interface Consumer<T extends @Nullable Object, R> {

        void literal(T node, int start, int end);

        void match(T node);

        void matchHead(T node);

        void matchTail(T node);

        void captureGroup(T node, int groupNumber, int literalStart, int literalEnd);

        void namedCaptureGroup(T node, TruffleString groupName);

        R getResult();
    }

    private static final class TokenConsumer implements Consumer<@Nullable Void, Token[]> {

        private final ArrayList<Token> tokens = new ArrayList<>();

        @Override
        public void literal(@Nullable Void node, int start, int end) {
            tokens.add(new Token(Token.Kind.literal, start, end, 0, null));
        }

        @Override
        public void match(@Nullable Void node) {
            tokens.add(new Token(Token.Kind.match));
        }

        @Override
        public void matchHead(@Nullable Void node) {
            tokens.add(new Token(Token.Kind.matchHead));
        }

        @Override
        public void matchTail(@Nullable Void node) {
            tokens.add(new Token(Token.Kind.matchTail));
        }

        @Override
        public void captureGroup(@Nullable Void node, int groupNumber, int literalStart, int literalEnd) {
            tokens.add(new Token(Token.Kind.captureGroup, literalStart, literalEnd, groupNumber, null));
        }

        @Override
        public void namedCaptureGroup(@Nullable Void node, TruffleString groupName) {
            tokens.add(new Token(Token.Kind.namedCaptureGroup, 0, 0, 0, groupName));
        }

        @Override
        public Token[] getResult() {
            return tokens.toArray(new Token[0]);
        }
    }

    // Keep the representation final. Loading a new subclass while compiling a cold replace
    // call invalidates the compiler's leaf-type dependency during code installation.
    public static final class Token {

        public enum Kind {
            literal,
            match,
            matchHead,
            matchTail,
            captureGroup,
            namedCaptureGroup,
        }

        private final Kind kind;

        private final int start;
        private final int end;
        private final int groupNumber;
        private final @Nullable TruffleString groupName;

        private Token(Kind kind) {
            this(kind, 0, 0, 0, null);
        }

        private Token(Kind kind, int start, int end, int groupNumber, @Nullable TruffleString groupName) {
            this.kind = kind;
            this.start = start;
            this.end = end;
            this.groupNumber = groupNumber;
            this.groupName = groupName;
        }
    }

    private static final Token[] EMPTY = new Token[0];

    private final TruffleString replaceStr;
    private final int maxGroupNumber; // exclusive
    private final boolean parseNamedCaptureGroups;
    private int index = 0;

    private ReplaceStringParser(TruffleString replaceStr, int maxGroupNumber, boolean parseNamedCaptureGroups) {
        this.replaceStr = replaceStr;
        this.maxGroupNumber = maxGroupNumber;
        this.parseNamedCaptureGroups = parseNamedCaptureGroups;
    }

    public static <T, R> R process(JSContext context, TruffleString replaceStr, int maxGroupNumber, boolean parseNamedCaptureGroups, Consumer<T, R> consumer, T node,
                    @Nullable Node profileNode, InlinedBranchProfile hasDollarBranch) {
        new ReplaceStringParser<T>(replaceStr, maxGroupNumber, parseNamedCaptureGroups).process(consumer, node, profileNode, hasDollarBranch, context);
        return consumer.getResult();
    }

    @TruffleBoundary
    public static Token[] parse(JSContext context, TruffleString replaceStr, int maxGroupNumber, boolean parseNamedCaptureGroups) {
        if (Strings.length(replaceStr) == 0) {
            return EMPTY;
        }
        TokenConsumer consumer = new TokenConsumer();
        new ReplaceStringParser<@Nullable Void>(replaceStr, maxGroupNumber, parseNamedCaptureGroups).process(consumer, null, null, InlinedBranchProfile.getUncached(), context);
        return consumer.getResult();
    }

    public static boolean isLiteral(Token[] tokens, TruffleString replacement) {
        // A single literal token can also be an escaped dollar, covering only part of the input.
        return tokens.length == 0 || (tokens.length == 1 && tokens[0].kind == Token.Kind.literal && tokens[0].start == 0 && tokens[0].end == Strings.length(replacement));
    }

    public static <T, R> R processParsed(Token[] tokens, Consumer<T, R> consumer, T node) {
        for (Token t : tokens) {
            switch (t.kind) {
                case literal:
                    consumer.literal(node, t.start, t.end);
                    break;
                case match:
                    consumer.match(node);
                    break;
                case matchHead:
                    consumer.matchHead(node);
                    break;
                case matchTail:
                    consumer.matchTail(node);
                    break;
                case captureGroup:
                    consumer.captureGroup(node, t.groupNumber, t.start, t.end);
                    break;
                case namedCaptureGroup:
                    assert t.groupName != null;
                    consumer.namedCaptureGroup(node, t.groupName);
                    break;
            }
        }
        return consumer.getResult();
    }

    public void process(Consumer<T, ?> consumer, T node, @Nullable Node profileNode, InlinedBranchProfile hasDollarBranch, JSContext context) {
        while (hasNext()) {
            parseNextDollar(consumer, node, profileNode, hasDollarBranch, context);
        }
    }

    private boolean hasNext() {
        return index < Strings.length(replaceStr);
    }

    private void parseNextDollar(Consumer<T, ?> consumer, T node, @Nullable Node profileNode, InlinedBranchProfile hasDollarBranch, JSContext context) {
        assert hasNext();
        int dollarPos = Strings.indexOf(replaceStr, '$', index);
        if (dollarPos < 0 || dollarPos + 1 == Strings.length(replaceStr)) {
            literal(consumer, node, Strings.length(replaceStr), Strings.length(replaceStr));
            return;
        }
        hasDollarBranch.enter(profileNode);
        char ch = Strings.charAt(replaceStr, dollarPos + 1);
        switch (ch) {
            case '$':
                literal(consumer, node, dollarPos + 1, dollarPos + 2);
                return;
            case '&':
                match(consumer, node, dollarPos, dollarPos + 2);
                return;
            case '`':
                matchHead(consumer, node, dollarPos, dollarPos + 2);
                return;
            case '\'':
                matchTail(consumer, node, dollarPos, dollarPos + 2);
                return;
            case '<':
                if (parseNamedCaptureGroups) {
                    int groupNameStart = dollarPos + 2;
                    int groupNameEnd = Strings.indexOf(replaceStr, '>', groupNameStart);
                    if (groupNameEnd >= 0) {
                        namedCaptureGroup(consumer, node, dollarPos, Strings.substring(context, replaceStr, groupNameStart, groupNameEnd - groupNameStart), groupNameEnd + 1);
                        return;
                    }
                }
                break;
            default:
                if (isDigit(ch)) {
                    int firstDigit = ch - '0';
                    if (Strings.length(replaceStr) > (dollarPos + 2) && isDigit(Strings.charAt(replaceStr, dollarPos + 2))) {
                        int groupNumber = firstDigit * 10 + (Strings.charAt(replaceStr, dollarPos + 2) - '0');
                        if (0 < groupNumber && groupNumber < maxGroupNumber) {
                            captureGroup(consumer, node, dollarPos, groupNumber, dollarPos + 3);
                            return;
                        }
                    }
                    if (0 < firstDigit && firstDigit < maxGroupNumber) {
                        captureGroup(consumer, node, dollarPos, firstDigit, dollarPos + 2);
                        return;
                    }
                }
                break;
        }
        literal(consumer, node, dollarPos + 2, dollarPos + 2);
    }

    private void literal(Consumer<T, ?> consumer, T node, int literalEnd, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        index = nextIndex;
    }

    private void match(Consumer<T, ?> consumer, T node, int literalEnd, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        consumer.match(node);
        index = nextIndex;
    }

    private void matchHead(Consumer<T, ?> consumer, T node, int literalEnd, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        consumer.matchHead(node);
        index = nextIndex;
    }

    private void matchTail(Consumer<T, ?> consumer, T node, int literalEnd, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        consumer.matchTail(node);
        index = nextIndex;
    }

    private void captureGroup(Consumer<T, ?> consumer, T node, int literalEnd, int groupNumber, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        consumer.captureGroup(node, groupNumber, literalEnd, nextIndex);
        index = nextIndex;
    }

    private void namedCaptureGroup(Consumer<T, ?> consumer, T node, int literalEnd, TruffleString groupName, int nextIndex) {
        consumer.literal(node, index, literalEnd);
        consumer.namedCaptureGroup(node, groupName);
        index = nextIndex;
    }

    private boolean isDigit(char ch) {
        return maxGroupNumber > 0 && '0' <= ch && ch <= '9';
    }
}
