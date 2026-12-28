/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const kinds = [Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array,
    Int32Array, Uint32Array, Float32Array, Float64Array];
if (typeof Float16Array !== 'undefined') kinds.push(Float16Array);
const source = [];
for (let i = 0; i < 129; ++i) source.push(i * 16777177 - 1024);
source.length = 103;
for (const C of kinds) {
    for (const values of [[-128, -1, 0, 127], [-2147483648, -1, 255, 256, 2147483647], source]) {
        const expected = new C(values.length);
        for (let i = 0; i < values.length; ++i) expected[i] = values[i];
        const result = new C(values);
        assertSameContent(expected, result);
        result[0] = 17;
        assertTrue(values[0] !== 17);
    }
}

const values = [256, 257, 258];
const iterator = values.values();
const next = iterator.next;
let reads = 0;
Object.defineProperty(iterator, 'next', {get() {
    ++reads;
    values[0] = -1;
    return next;
}});
const iterable = {[Symbol.iterator]() { return iterator; }};
class Bytes extends Uint8ClampedArray {}
const bytes = new Bytes(iterable);
assertTrue(bytes instanceof Bytes);
assertSameContent([0, 255, 255], bytes);
assertSame(1, reads);
values.push(259);
assertTrue(next.call(iterator).done);
const partial = values.values();
partial.next();
assertSameContent([257, 258, 259], new Int32Array({[Symbol.iterator]() { return partial; }}));

const numbers = [256, 257];
const escaped = numbers.values();
assertThrows(() => new BigInt64Array({[Symbol.iterator]() { return escaped; }}), TypeError);
numbers.push(258);
assertTrue(escaped.next().done);
