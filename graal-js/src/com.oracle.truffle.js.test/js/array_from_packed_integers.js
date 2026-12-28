/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const source = [];
for (let i = 0; i < 128; i++) source.push(i + 256);
source.length = 100;
const copy = Array.from(source);
assertSame(100, copy.length);
assertSame(355, copy[99]);
copy[1] = 1;
source[0] = 0;
assertSame(257, source[1]);
assertSame(256, copy[0]);
assertSame(101, copy.push(100));

const iterator = source.values();
const intrinsicNext = iterator.next;
let reads = 0;
Object.defineProperty(iterator, 'next', {get() {
    reads++;
    source[2] = 999;
    return intrinsicNext;
}});
const iterable = {[Symbol.iterator]() { return iterator; }};
const result = Array.from(iterable);
assertSame(999, result[2]);
assertSame(1, reads);
source.push(1);
assertTrue(intrinsicNext.call(iterator).done);
assertSame(0, Array.from(iterable).length);

const partial = [256, 257, 258].values();
partial.next();
assertSameContent([257, 258], Array.from({[Symbol.iterator]() { return partial; }}));
assertSameContent([0, 1], Array.from([256, 257].keys()));
const sparse = [256, , 258];
Object.setPrototypeOf(sparse, Object.create(Array.prototype, {1: {get() { return 100; }}}));
assertSameContent([256, 100, 258], Array.from(sparse));

const observed = [256, 257, 258];
assertSameContent([256, 42], Array.from(observed, (v, i) => {
    if (i === 0) {
        observed[1] = 42;
        observed.length = 2;
    }
    return v;
}));
const order = [];
class Custom extends Array {
    constructor() {
        super();
        order.push('construct');
    }
}
const custom = Custom.from({[Symbol.iterator]() {
    order.push('iterator');
    return source.values();
}});
assertTrue(custom instanceof Custom);
assertSameContent(['construct', 'iterator'], order);
assertSame(source.length, custom.length);

// Both small signed bytes and larger integer literals have copy-on-write storage.
for (const literal of [[-128, 0, 127], [-4096, 0, 4096]]) {
    const original = literal.slice();
    const cloned = Array.from(literal);
    assertSameContent(original, cloned);
    assertSameContent(original, Array.from(Int32Array.from(literal)));
    cloned[1] = 3;
    assertSame(0, literal[1]);
    literal[0] = 2;
    assertSame(original[0], cloned[0]);
    delete cloned[2];
    assertSame(original[2], literal[2]);
    literal.length = 1;
    assertSame(3, cloned.length);
}
