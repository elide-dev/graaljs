/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("assert.js");

function shift(array) {
    return array.shift();
}

function check(array, expected) {
    const length = array.length;
    Object.defineProperty(array, "length", {writable: false});
    assertThrows(() => shift(array), TypeError);
    assertSame(length, array.length);
    const descriptor = Object.getOwnPropertyDescriptor(array, "length");
    assertSame(length, descriptor.value);
    assertFalse(descriptor.writable);
    assertSameContent(Object.keys(expected), Object.keys(array));
    assertSameContent(expected, array);
}

for (let i = 0; i < 3; i++) {
    const ordinary = [7, 8, 9];
    assertSame(7, shift(ordinary));
    assertSameContent([8, 9], ordinary);
    check([], []);
    check([7], [,]);
    check([7, 8, 9], [8, 9, ,]);
    check([7, , 9], [, 9, ,]);
    // A failed deletion leaves the last property and the preceding writes in place.
    check(Object.defineProperty([7, 8, 9], "2", {configurable: false}), [8, 9, 9]);
}
