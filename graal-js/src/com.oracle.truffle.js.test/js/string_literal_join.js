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
}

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
