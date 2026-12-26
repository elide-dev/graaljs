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

// Indexed joins must fetch and coerce the first two values before reading the final one.
function indexed(a, b, c, i) {
    return a[i] + b[i] + c[i];
}
const separators = [":", "/", "☀", "", "\ude00"];
for (let i = 0; i < 10000; i++) {
    const [a, b] = pairs[i % pairs.length];
    const separator = separators[i % separators.length];
    assertSame([a, separator, b].join(""), indexed([a], [separator], [b], 0));
}
assertSame("😀!", indexed(["\ud83d"], ["\ude00"], ["!"], 0));
assertSame("12", indexed([1], [""], [2], 0));
assertSame("3x", indexed([1], [2], ["x"], 0));
assertSame(6, indexed([1], [2], [3], 0));
assertSame(6n, indexed([1n], [2n], [3n], 0));

function observed(label, value) {
    return { get 0() { events.push(label); return value; } };
}
events.length = 0;
const middle = { [Symbol.toPrimitive](hint) { events.push("middle " + hint); return ":"; } };
assertSame("left:!", indexed(observed("a", left), observed("b", middle), observed("c", "!"), 0));
assertSameContent(["a", "b", "default", "middle default", "c"], events);
events.length = 0;
assertSame("a:right", indexed(observed("a", "a"), observed("b", ":"), observed("c", right), 0));
assertSameContent(["a", "b", "c", "default"], events);
events.length = 0;
assertThrows(() => indexed(observed("a", 1), observed("b", 1n), observed("c", ""), 0), TypeError);
assertSameContent(["a", "b"], events);
events.length = 0;
assertThrows(() => indexed(observed("a", ""), observed("b", Symbol()), observed("c", ""), 0), TypeError);
assertSameContent(["a", "b"], events);

// The first two reads are complete when evaluation of the final index suspends.
function* suspendJoin(a, b, c) {
    return a[0] + b[0] + c[yield 1];
}
const before = [":"], after = ["☀"];
const suspended = suspendJoin(["hi"], before, after);
assertSame(1, suspended.next().value);
before[0] = "-";
after[0] = "é";
assertSame("hi:é", suspended.next(0).value);

// Reuse two primitive tuples at each site. Every access must still run, and changing
// any one operand must invalidate the match even when both results have the same length.
function repeatLiteral(a, b) {
    return a[0] + ":" + b[0];
}
function repeatIndexed(a, b, c) {
    return a[0] + b[0] + c[0];
}
function repeatConcat(a, b, c) {
    return a[0].concat(b[0], c[0]);
}
let reads = 0;
let separator = ":";
const changing = { get 0() { ++reads; return separator; } };
const head = ["hi"], tail = ["é"];
for (let i = 0; i < 10000; ++i) {
    separator = i & 1 ? "☀" : ":";
    assertSame(separator + ":é", repeatLiteral(changing, tail));
    assertSame("hi" + separator + "é", repeatIndexed(head, changing, tail));
    assertSame("hi:" + separator, repeatConcat(head, [":"], changing));
}
assertSame(30000, reads);
separator = "/";
assertSame("/:é", repeatLiteral(changing, tail));
assertSame("hi/é", repeatIndexed(head, changing, tail));
assertSame("hi:/", repeatConcat(head, [":"], changing));
assertSame(30003, reads);

// Move from repeated tuples to a diverse sequence, then revisit the original inputs.
for (const next of ["😀", "", "☀", "-", "a", "é", "\ud800", "b", "=", ":"]) {
    separator = next;
    assertSame(next + ":é", repeatLiteral(changing, tail));
    assertSame("hi" + next + "é", repeatIndexed(head, changing, tail));
    assertSame("hi:" + next, repeatConcat(head, [":"], changing));
}
assertSame(30033, reads);
