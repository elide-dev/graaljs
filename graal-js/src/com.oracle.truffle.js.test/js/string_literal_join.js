/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

// Keep the literal and computed forms on separate call sites. The final operand can widen
// a Latin-1 prefix to UTF-16, including when it is a slice ending in a lone surrogate.
function literal(left, right) {
    return left + ":" + right;
}
function computed(left, separator, right) {
    return left + separator + right;
}

const pairs = [
    ["hi", "cafe"], ["hello", "sun"], ["hi", "café"], ["hello", "té"],
    ["hi", "寒"], ["hello", "☀"], ["", ""], ["☀", "é"], ["é", "😀"],
    ["x".repeat(62), "a"], ["x".repeat(62), "寒寒"], ["left", "😀".slice(0, 1)]
];
for (let i = 0; i < 10000; ++i) {
    const [left, right] = pairs[i % pairs.length];
    const expected = [left, right].join(":");
    assertSame(expected, literal(left, right));
    assertSame(expected, computed(left, ":", right));
    assertSame(expected, left.concat(":", right));
}

// The two halves of a pair may come from different operands. Lone halves must survive too.
function withLowSurrogate(left, right) {
    return left + "\ude00" + right;
}
assertSame("a😀\ud800", withLowSurrogate("a\ud83d", "\ud800"));
assertSame("a😀\ud800", "a\ud83d".concat("\ude00", "\ud800"));
assertSame("😀", "\ud83d".concat("", "\ude00"));
assertSame("x:😀", literal("x", "😀"));
assertSame("", "".concat("", ""));

// Retain the joined values across calls with different widths and different slice boundaries.
function replaceSeparator(s, p) {
    return s.slice(0, p) + ";" + s.slice(p + 1);
}
const joined = [];
for (let i = 0; i < 128; i++) {
    const input = [i, i & 1 ? "☀" : "é"].join("&");
    joined.push(replaceSeparator(input, input.indexOf("&")));
}
for (let i = 0; i < joined.length; i++) {
    assertSame([i, i & 1 ? "☀" : "é"].join(";"), joined[i]);
}

// Use nonzero-offset views of a large parent, beyond the short-slice cache.
function fromLargeParent() {
    const unit = "abc☀";
    const parent = unit.repeat(16384);
    const start = parent.length - 24;
    return literal(parent.slice(start, start + 20), parent.slice(1, 21));
}
assertSame(["abc☀".repeat(5), "bc☀a".repeat(5)].join(":"), fromLargeParent());

const events = [];
function withEffects(left) {
    return left + ":" + (events.push("right"), "ok");
}
const left = {
    [Symbol.toPrimitive](hint) {
        events.push(hint);
        return "left";
    }
};
assertSame("left:ok", withEffects(left));
assertSameContent(["default", "right"], events);
events.length = 0;
assertThrows(() => withEffects(Symbol()), TypeError);
assertSame(0, events.length);

const right = {
    [Symbol.toPrimitive](hint) {
        events.push(hint);
        return "right";
    }
};
assertSame("left:right", literal(left, right));
assertSameContent(["default", "default"], events);
events.length = 0;
assertSame("left:right", String.prototype.concat.call(left, ":", right));
assertSameContent(["string", "string"], events);
events.length = 0;
assertThrows(() => "".concat(Symbol(), right), TypeError);
assertSame(0, events.length);
