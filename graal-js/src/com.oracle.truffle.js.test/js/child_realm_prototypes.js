/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

// Reuse the same call site after the first child realm invalidates the single-realm assumption.
function invoke(fn) { return fn(); }
function local() { return []; }
for (let i = 0; i < 1000; i++) {
    assertSame(Array.prototype, Object.getPrototypeOf(invoke(local)));
}
const remote = loadWithNewGlobal({name: 'call.js', script: '({Array, make() { return []; }, fail() { throw new Error(); }, Error})'});
assertSame(remote.Array.prototype, Object.getPrototypeOf(invoke(remote.make)));
assertSame(remote.Array.prototype, Object.getPrototypeOf(invoke(remote.make.bind(null))));
try {
    invoke(remote.fail);
    throw new Error('missing exception');
} catch (e) {
    assertSame(remote.Error.prototype, Object.getPrototypeOf(e));
}
assertSame(Array.prototype, Object.getPrototypeOf(invoke(local)));

function child() {
    return loadWithNewGlobal({name: 'child.js', script: '({Map, Object, RegExp, map: new Map()})'});
}
const first = child();
const second = child();
const left = first.Map.prototype;
const right = second.Map.prototype;
assertFalse(left === right);
assertSame(first.Map, left.constructor);
assertSame(second.Map, right.constructor);
assertSame(first.Object.prototype, Object.getPrototypeOf(left));
assertSame(second.Object.prototype, Object.getPrototypeOf(right));

function read(obj) {
    return obj.amount;
}
first.Object.prototype.amount = 1;
second.Object.prototype.amount = 2;
for (let i = 0; i < 1000; i++) {
    assertSame(1, read(first.map));
    assertSame(2, read(second.map));
}
Object.setPrototypeOf(left, {amount: 3});
assertSame(3, read(first.map));
assertSame(2, read(second.map));
Object.defineProperty(second.Object.prototype, 'amount', {get() {
    assertSame(second.map, this);
    return 4;
}});
assertSame(4, read(second.map));
assertSame(3, read(first.map));
assertSame(undefined, read(new Map()));

const regex = new first.RegExp('x');
assertTrue(regex.test('x'));
first.RegExp.prototype.exec = () => null;
assertFalse(regex.test('x'));
assertTrue(new second.RegExp('x').test('x'));

// Calling a borrowed match method must use the receiver's inherited exec and Array constructor.
const match = loadWithNewGlobal({name: 'match.js', script: "r => RegExp.prototype[Symbol.match].call(r, 'a')"});
const other = loadWithNewGlobal({name: 'regex.js', script: '({rx: /a/d, Array})'});
const result = match(other.rx);
assertSame(other.Array.prototype, Object.getPrototypeOf(result));
assertSame(other.Array.prototype, Object.getPrototypeOf(result.indices));

// Reuse the same builtin call site across realms and restore its caller after an abrupt return.
function makeArray(ctor, size) { return ctor(size); }
for (let i = 0; i < 100; i++) {
    assertSame(Array.prototype, Object.getPrototypeOf(makeArray(Array, 1)));
    assertSame(remote.Array.prototype, Object.getPrototypeOf(makeArray(remote.Array, 1)));
}
const remoteRangeError = loadWithNewGlobal({name: 'range.js', script: '({Array, RangeError})'});
assertThrows(() => makeArray(remoteRangeError.Array, -1), remoteRangeError.RangeError);
assertSame(Array.prototype, Object.getPrototypeOf(makeArray(Array, 1)));
