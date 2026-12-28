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

order.length = 0;
assertSameContent(['a', 'b', source], args(first(), second(), source));
assertSameContent([source, 'a', 'b', 4], holder.collect(source, first(), second(), 4));
assertThrows(() => holder.collect(first(), source, stop(), second()), TypeError);
assertSameContent([1, 2, 1, 2, 1], order);

function captureBound() {
    return {receiver: this, values: arguments, target: new.target};
}
const innerBound = captureBound.bind(holder, 1);
const outerBound = innerBound.bind(source, 2);
const savedBound = outerBound(3, 4);
assertSame(holder, savedBound.receiver);
assertSameContent([1, 2], outerBound().values);
assertSameContent([1, 2, 3, 4], savedBound.values);
function invokeBound(fn) { return fn(5); }
for (let i = 0; i < 12; i++) {
    const dynamic = invokeBound(captureBound.bind(holder, i, source));
    assertSame(holder, dynamic.receiver);
    assertSameContent([i, source, 5], dynamic.values);
}
function AlternateTarget() {}
for (const target of [outerBound, innerBound, AlternateTarget]) {
    const constructed = Reflect.construct(outerBound, [3], target);
    assertSame(target === AlternateTarget ? target : captureBound, constructed.target);
    assertSameContent([1, 2, 3], constructed.values);
    assertSame(constructed.target.prototype, Object.getPrototypeOf(constructed.receiver));
}
assertSameContent([1, 2], new outerBound().values);

// Exercise fixed arities on either side of the compiled bound-copy limit.
function invokeFour(fn) { return fn(1, 2, 3, 4); }
function invokeFive(fn) { return fn(1, 2, 3, 4, 5); }
for (const prefix of [[], [0], [-1, 0]]) {
    const fn = captureBound.bind(holder, ...prefix);
    assertSameContent([...prefix, 1, 2, 3, 4], invokeFour(fn).values);
    assertSameContent([...prefix, 1, 2, 3, 4, 5], invokeFive(fn).values);
    assertSameContent([...prefix, 1, 2, 3, 4], Reflect.construct(fn, [1, 2, 3, 4], AlternateTarget).values);
}

// Packed arguments must be fully copied before invoking the callee.
for (const packed of [[-128, 0, 127], [-2147483648, 2147483647], Array.from({length: 64}, (_, i) => i)]) {
    const expected = packed.slice();
    const result = Reflect.apply(function() {
        packed.length = 0;
        return arguments;
    }, undefined, packed);
    assertSameContent(expected, result);
}

// GetIterator and the next getter can expose or advance an otherwise ordinary iterator.
for (const values of [[-128, 127], [-2147483648, 2147483647]]) {
    const expected = values.slice();
    const exposed = values.values();
    const iterable = {[Symbol.iterator]() { return exposed; }};
    function mutate() {
        values[0] = 42;
        values.push(43);
        assertTrue(exposed.next().done);
        return 4;
    }
    assertSameContent([1, ...expected, 4], holder.collect(1, ...iterable, mutate()));
}
const advanced = [1, 2, 3].values();
const advance = advanced.next;
let reads = 0;
Object.defineProperty(advanced, 'next', {get() {
    reads++;
    advance.call(this);
    return advance;
}});
assertSameContent([2, 3], args(...advanced));
assertSame(1, reads);
const custom = [1, 2].values();
let calls = 0;
custom.next = () => ({value: 10, done: ++calls > 1});
assertSameContent([10], args(...custom));
assertSame(2, calls);
