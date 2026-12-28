/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * @option v8-realm-builtin=true
 */

load('assert.js');

function fromIterator(iterator) {
    return {[Symbol.iterator]() { return iterator; }};
}

const dense = [];
for (let i = 0; i < 16; ++i) dense.push(i * 257);
assertSameContent(dense, new Int32Array(dense));
assertSameContent([1000, -700, 0], new Int32Array([1000, -700, 0]));

// A custom iterator can return and retain an ordinary array values iterator.
// The next getter runs before the snapshot and may change the source.
const source = [1000, 2000];
const escaped = source.values();
const next = escaped.next;
let reads = 0;
Object.defineProperty(escaped, 'next', {get() {
    reads++;
    source.push(3000);
    return next;
}});
assertSameContent([1000, 2000, 3000], new Int32Array(fromIterator(escaped)));
assertSame(1, reads);
source.push(4000);
assertTrue(next.call(escaped).done);

const partial = source.values();
assertSame(1000, partial.next().value);
assertSameContent([2000, 3000, 4000], new Int32Array(fromIterator(partial)));
assertSameContent([0, 1, 2, 3], new Int32Array(fromIterator(source.keys())));
assertSameContent([1, 2000], new AggregateError(fromIterator(source.entries())).errors[1]);

const custom = source.values();
let count = 0;
custom.next = function () { return count++ === 0 ? {value: 99} : {done: true}; };
assertSameContent([99], new Int32Array(fromIterator(custom)));
assertSame(2, count);

const holey = [1000];
holey.length = 2;
Object.setPrototypeOf(holey, {__proto__: Array.prototype, get 1() {
    this.push(3000);
    return 2000;
}});
assertSameContent([1000, 2000, 3000], new Int32Array(holey));

const accesses = [];
const proxy = new Proxy([1000, 2000], {
    get(target, name, receiver) {
        accesses.push(name);
        return Reflect.get(target, name, receiver);
    }
});
assertSameContent([1000, 2000], new Int32Array(proxy));
assertSameContent([Symbol.iterator, 'length', '0', 'length', '1', 'length'], accesses);

// The source must be fully consumed even if converting the first element throws.
const bigintSource = source.values();
assertThrows(() => new BigInt64Array(fromIterator(bigintSource)), TypeError);
assertTrue(bigintSource.next().done);

// TypedArray.from consumes the entire iterable before calling a constructor or mapper.
const mapped = [1000, 2000];
const retained = mapped.values();
class CustomArray extends Int32Array {
    constructor(length) {
        super(length);
        assertTrue(retained.next().done);
        mapped[0] = -1;
    }
}
assertSameContent([1000, 2000], CustomArray.from(fromIterator(retained), value => {
    mapped[1] = -2;
    return value;
}));

const foreign = Realm.eval(Realm.create(), '[1000, 2000].values()');
assertSameContent([1000, 2000], new Int32Array(fromIterator(foreign)));
assertTrue(foreign.next().done);
