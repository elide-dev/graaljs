/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

for (const values of [[10, 20], new Uint8Array([10, 20]), new Set([10, 20]), new Map([[0, 10], [1, 20]])]) {
    const frames = [];
    const receiver = {};
    values.forEach(function() {
        assertSame(receiver, this);
        frames.push(arguments);
    }, receiver);
    assertSame(2, frames.length);
    for (let i = 0; i < frames.length; ++i) {
        const value = (i + 1) * 10;
        assertSameContent([value, values instanceof Set ? value : i, values], frames[i]);
    }
}

for (const C of [Array, Int32Array]) {
    const receiver = {};
    const output = C.from([4, 7], function(value, index) {
        assertSame(receiver, this);
        assertSameContent([value, index], arguments);
        return value + index;
    }, receiver);
    assertSameContent([4, 8], output);
}

function args() { return Array.from(arguments); }
const source = [1, 2, 3, 4];
assertSameContent(source, args.apply(null, source));
assertSameContent([source], args(source));
assertSameContent([source, 2], args(source, 2));
assertSameContent([1, 2, 3, 4, 5], args(...source, 5));
assertSame(10, source.reduce(function(acc, v, i, a) {
    assertSameContent([acc, source[i], i, source], arguments);
    return acc + v;
}, 0));

const holder = {
    collect() {
        assertSame(holder, this);
        return Array.from(arguments);
    }
};
assertSameContent([source, 2], holder.collect(source, 2));
assertSameContent([1, 2, 3], holder.collect(1, ...[2, 3]));
assertSameContent([1, 2], holder.collect(...[], ...[1, 2]));
assertSameContent([], args(...[], ...[]));

const order = [];
function first() { order.push(1); return 'a'; }
function second() { order.push(2); return 'b'; }
function stop() { throw new TypeError(); }
assertSameContent(['a', 'b'], args(first(), second()));
assertThrows(() => holder.collect(stop(), second()), TypeError);
assertSameContent([1, 2], order);

function* suspend() {
    return holder.collect(first(), ...(yield 3));
}
const it = suspend();
assertSame(3, it.next().value);
const original = holder.collect;
holder.collect = stop;
assertSameContent(['a', 'b', 'c'], it.next(['b', 'c']).value);
assertSameContent([1, 2, 1], order);
holder.collect = original;
