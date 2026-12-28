/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("assert.js");

const push = Array.prototype.push;
const values = [];
assertSame(0, values.push());
assertSame(1, values.push(undefined));
assertSame(4, values.push(1, 2, 3));
assertSame(6, Reflect.apply(push, values, [4, 5]));
assertSameContent([undefined, 1, 2, 3, 4, 5], values);

// Exercise the same call site first with ordinary arrays, then with custom setters.
function append(array, value) {
    return push.call(array, value);
}
for (let i = 0; i < 10; ++i) {
    assertSame(1, append([], i));
}

// An inherited setter can consume the write without growing the array.
const consumed = [];
Object.setPrototypeOf(consumed, {set 0(value) { this.saved = value; }});
assertSame(1, append(consumed, 42));
assertSame(42, consumed.saved);
assertSame(1, consumed.length);
assertFalse(Object.hasOwn(consumed, 0));

// The last write can also grow past the requested length.
const grown = [];
Object.setPrototypeOf(grown, {set 1(value) { this[4] = value; }});
assertSame(2, push.call(grown, 10, 20));
assertSame(2, grown.length);
assertSame(10, grown[0]);
assertFalse(Object.hasOwn(grown, 4));

// Matching length is insufficient when an indexed setter makes length read-only.
const locked = [];
Object.setPrototypeOf(locked, {
    set 0(value) { Object.defineProperty(this, "length", {value: 1, writable: false}); }
});
assertThrows(() => append(locked, 42), TypeError);
assertSame(1, locked.length);
assertThrows(() => push.call(locked), TypeError);

const writes = [];
const proxy = new Proxy([], {
    set(target, key, value) {
        writes.push(key + ":" + value);
        target[key] = value;
        return true;
    }
});
assertSame(2, push.call(proxy, 7, 8));
assertSameContent(["0:7", "1:8", "length:2"], writes);

const full = new Array(2 ** 32 - 2);
assertSame(2 ** 32 - 1, full.push(1));
assertThrows(() => full.push(2, 3), RangeError);
assertSame(2, full[2 ** 32 - 1]);
assertSame(3, full[2 ** 32]);
const arrayLike = {length: Number.MAX_SAFE_INTEGER};
assertThrows(() => push.call(arrayLike, 1), TypeError);
assertFalse(Object.hasOwn(arrayLike, Number.MAX_SAFE_INTEGER));
