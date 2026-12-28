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
        assertSameContent(expected, C.from(values));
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

const mutable = [1000, 1001, 1002];
assertSameContent([1000, 1001, 1002], Int32Array.from(mutable, (v, i) => {
    if (i === 0) mutable[1] = -1;
    return v;
}));
const target = new Int32Array(5);
function Custom(length) {
    mutable[2] = -2;
    return target.subarray(1, length + 1);
}
assertSameContent([1000, -1, 1002], Int32Array.from.call(Custom, mutable));
assertSameContent([0, 1000, -1, 1002, 0], target);

const exposed = mutable.values();
assertSameContent([1000, -1, -2], Int32Array.from({[Symbol.iterator]() { return exposed; }}));
mutable.push(42);
assertTrue(exposed.next().done);

// Exercise both sides of the bulk-copy threshold with extra backing capacity.
for (const length of [63, 64, 65, 4097]) {
    const ints = [];
    for (let i = 0; i <= length; i++) {
        ints.push([0x12345678, -1, 0, -2147483648, 2147483647][i % 5]);
    }
    ints.pop();
    for (const C of [Int32Array, Uint32Array]) {
        const expected = new C(length);
        for (let i = 0; i < length; i++) expected[i] = ints[i];
        for (const actual of [new C(ints), C.from(ints)]) {
            assertSameContent(new Uint8Array(expected.buffer), new Uint8Array(actual.buffer));
            actual[0] = 0;
            assertSame(0x12345678, ints[0]);
        }
    }
}
