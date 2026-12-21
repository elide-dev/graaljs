/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

// Keep the same lookup sites through transitions from two results to many, and retain values
// across subsequent lookups, including collisions with the same endpoints and length.
function slice(s, start, end) {
    return s.slice(start, end);
}
function tail(s, start) {
    return s.slice(start);
}
const kept = [];
const expected = [];
for (const width of [2, 3, 32]) {
    for (let i = 0; i < 256; i++) {
        const part = String.fromCharCode(65 + i % width) + ".example";
        const text = "https://" + part;
        assertSame(part, slice(text + "/" + i, 8, 17));
        assertSame(part, tail(text, 8));
        kept.push(slice(text + "/path", 8, 17));
        expected.push(part);
    }
}
for (let i = 0; i < 256; i++) {
    const part = "A" + String.fromCharCode(0x100 + i) + "example";
    assertSame(part, slice("!" + part + "!", 1, 10));
    assertSame(part, tail("!" + part, 1));
}
assertSameContent(expected, kept);

// The first code units of C and \u0143 select the same slot. Their suffixes are identical.
function firstUnit(s) {
    return s.slice(1, 10);
}
for (const first of ["A", "B", "D", "E", "C", "\u0143", "C"]) {
    const part = first + ".example";
    assertSame(part, firstUnit("!" + part + "!"));
}

for (const length of [1, 9, 16, 17]) {
    for (const unit of ["A", "é", "水", "\ud800", "\udc00"]) {
        const part = unit.repeat(length);
        assertSame(part, slice("x" + part + "y", 1, length + 1));
        assertSame(part, slice("x" + part + "y", -length - 1, -1));
        assertSame(part, tail("x" + part, -length));
        assertSame(part, slice(part, -100, 100));
        assertSame("", slice(part, 100, 0));
    }
}
assertSame("\udc00x\ud800", slice("\ud800\udc00x\ud800\udc00", 1, 4));
assertSame("\udc00", tail("\ud800\udc00", 1));

const order = [];
const receiver = {toString() { order.push("receiver"); return "!slice!"; }};
const start = {valueOf() { order.push("start"); return 1; }};
const end = {valueOf() { order.push("end"); return -1; }};
assertSame("slice", String.prototype.slice.call(receiver, start, end));
assertSameContent(["receiver", "start", "end"], order);
