/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

const from = String.fromCodePoint;
assertSame("", from());
assertSame("\0", from(-0));
assertSame("\ud800", from(0xd800));
assertSame("A\xff\u0100\ud800x\udfff\u{10000}\u{10ffff}", from(65, 255, 256, 0xd800, "120", 0xdfff, 0x10000, 0x10ffff));
assertSame("\u{10000}\0A", from(0xd800, 0xdc00, -0, 65));
assertSame("\u{10000}", [...from(0xd800, 0xdc00)][0]);

// Large argument lists can require two code units per input, even after a compact prefix.
const args = Array(10000).fill(0x1f600);
args[0] = 65;
assertSame("A" + "\u{1f600}".repeat(9999), from.apply(null, args));

let order = "";
const record = (key, value) => ({valueOf() { order += key; return value; }});
assertSame("AB", from(record("a", 65), record("b", 66)));
assertSame("ab", order);
for (const value of [-1, 1.5, NaN, Infinity, -Infinity, 0x110000, 2 ** 32 + 65]) {
    order = "";
    assertThrows(() => from(record("a", 65), record("b", value), record("c", 66)), RangeError);
    assertSame("ab", order);
}
assertThrows(() => from(65, 66n), TypeError);
assertThrows(() => from(65, Symbol()), TypeError);
