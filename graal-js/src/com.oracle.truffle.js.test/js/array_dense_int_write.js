/*
 * Copyright (c) 2026, Elide Technologies, Inc. All rights reserved.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

function store(array, index, value) {
    'use strict';
    return array[index] = value;
}

// Reuse the same write site across capacity changes, overwrites and length resets.
const dense = [];
for (let round = 0; round < 3; round++) {
    dense.length = 0;
    for (let i = 0; i < 10000; i++) {
        store(dense, i, i + round);
    }
    assertSame(10000, dense.length);
    assertSame(round, dense[0]);
    assertSame(9999 + round, dense[9999]);
}
assertSame(-2147483648, store(dense, 1, -2147483648));
assertSame(10000, dense.length);
store(dense, 10001, 17);
assertFalse(10000 in dense);
assertSame(-2147483648, dense[1]);
assertSame(10002, dense.length);

// A discarded assignment can stop producing integers. The index and value must
// each run once, even when the value itself invalidates the dense write.
function appendDiscarded(array, index, value) {
    'use strict';
    array[index()] = value();
}
const discarded = [];
let indices = 0;
let values = 0;
const nextIndex = () => indices++;
for (let i = 0; i < 100; i++) {
    appendDiscarded(discarded, nextIndex, () => ++values);
}
appendDiscarded(discarded, nextIndex, () => (++values, 'changed'));
assertSame(101, indices);
assertSame(101, values);
assertSame('changed', discarded[100]);
appendDiscarded(discarded, () => 'named', () => 7);
assertSame(7, discarded.named);

function appendAndFreeze(array, freeze) {
    'use strict';
    array[array.length] = freeze ? (Object.freeze(array), 8) : 7;
}
const frozen = [];
for (let i = 0; i < 10; i++) {
    appendAndFreeze(frozen, false);
}
assertThrows(() => appendAndFreeze(frozen, true), TypeError);
assertSame(10, frozen.length);

const sized = new Array(20);
for (let i = 0; i < 10; i++) {
    store(sized, i, 42);
    assertSame(20, sized.length);
}
assertFalse(10 in sized);
sized.length = 4;
store(sized, 4, 7);
assertSame(5, sized.length);
assertFalse(5 in sized);
store(sized, -1, 11);
assertSame(11, sized[-1]);
assertSame(5, sized.length);
store(sized, 2, 0.5);
store(sized, 3, 'text');
assertSameContent([42, 42, 0.5, 'text', 7], sized);

function makeArray() {
    const a = [];
    for (let i = 0; i < 5; i++) store(a, i, i);
    return a;
}
const fixed = makeArray();
Object.defineProperty(fixed, 'length', {writable: false});
store(fixed, 1, 7);
assertThrows(() => store(fixed, 5, 8), TypeError);
assertSame(5, fixed.length);
assertSame(7, fixed[1]);
assertThrows(() => store(Object.preventExtensions(makeArray()), 5, 8), TypeError);
assertThrows(() => store(Object.freeze(makeArray()), 1, 9), TypeError);

// The RHS can change the storage or the property attributes after evaluating the index.
function assign(a, rhs) {
    'use strict';
    return a[a.length] = rhs(a);
}
const changed = makeArray();
assign(changed, () => 5);
assertThrows(() => assign(changed, a => { Object.freeze(a); return 6; }), TypeError);
assertSame(5, changed[5]);
assertSame(6, changed.length);
assertFalse(6 in changed);

let called;
const slow = makeArray();
Object.defineProperty(slow, '2', {set(v) { called = v; }});
store(slow, 2, 23);
assertSame(23, called);
const parent = makeArray();
const child = {__proto__: parent, put(i, v) { super[i] = v; }};
child.put(1, 10);
assertSame(10, child[1]);
assertSame(1, parent[1]);
child.put(5, 11);
assertSame(11, child[5]);
assertSame(5, parent.length);
assertFalse(Object.hasOwn(parent, 5));

// An inherited setter intercepts an append even if storage has spare capacity.
const intercepted = makeArray();
Object.setPrototypeOf(intercepted, {set 5(v) { called = v; }});
store(intercepted, 5, 29);
assertSame(29, called);
assertSame(5, intercepted.length);
assertFalse(Object.hasOwn(intercepted, 5));
