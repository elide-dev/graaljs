/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

// @option string-length-limit=20

load("./assert.js");

let calls = 0;
function join(left, right) {
    return left + ":" + (++calls, right);
}

const prefix = "x".repeat(18);
assertSame(20, join(prefix, "☀").length);
assertSame(1, calls);
// Failure of the first addition must precede evaluation of the final operand.
assertThrows(() => join("x".repeat(20), ""), RangeError);
assertSame(1, calls);
// The non-BMP suffix takes two UTF-16 code units.
assertThrows(() => join(prefix, "😀"), RangeError);
assertSame(2, calls);
assertSame(20, prefix.concat(":", "☀").length);
assertThrows(() => prefix.concat(":", "😀"), RangeError);
assertThrows(() => "x".repeat(20).concat(":", {toString() { calls++; return ""; }}), RangeError);
assertSame(2, calls);
