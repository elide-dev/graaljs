/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

load("./assert.js");

function mapped(a, b) {
    const args = arguments;
    assertSame(mapped, args.callee);
    assertSame(Array.prototype.values, args[Symbol.iterator]);
    if (args.length) {
        a = 9;
        assertSame(9, args[0]);
        args[0] = 4;
        assertSame(4, a);
    }
    assertFalse(Object.getOwnPropertyDescriptor(args, "length").enumerable);
    args.length = 20;
    assertSame(20, args.length);
    delete args.length;
    assertFalse(Object.hasOwn(args, "length"));
    args[Symbol.iterator] = null;
    assertSame(null, args[Symbol.iterator]);
    delete args.callee;
    assertFalse(Object.hasOwn(args, "callee"));
}

function unmapped(a, b) {
    "use strict";
    assertSame(2, arguments.length);
    assertSame(Array.prototype.values, arguments[Symbol.iterator]);
    a = 99;
    assertSame(1, arguments[0]);
    assertThrows(() => arguments.callee, TypeError);
    assertFalse(Object.getOwnPropertyDescriptor(arguments, "callee").configurable);
    Object.freeze(arguments);
    assertTrue(Object.isFrozen(arguments));
}

for (let i = 0; i < 30; i++) {
    mapped(1, 2);
    mapped(1, 2);
    mapped(3);
    mapped();
    unmapped(1, 2);
}
