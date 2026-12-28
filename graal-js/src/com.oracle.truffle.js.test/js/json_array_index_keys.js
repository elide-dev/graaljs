/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const calls = [];
const item = {
    get toJSON() {
        calls.push('get');
        return function (key) {
            assertSame(item, this);
            assertSame('string', typeof key);
            calls.push('toJSON ' + key);
            return key;
        };
    }
};
const items = [0, item, , undefined, Symbol(), null, true, 'word'];
assertSame('[0,"1",null,null,null,null,true,"word"]', JSON.stringify(items));
assertSameContent(['get', 'toJSON 1'], calls);
calls.length = 0;
assertSame('[0,"1",null,null,null,null,true,"word"]', JSON.stringify(items, function (key, value) {
    assertSame('string', typeof key);
    if (key !== '') assertSame(items, this);
    calls.push('replacer ' + key);
    return value;
}));
assertSameContent(['replacer ', 'replacer 0', 'get', 'toJSON 1', 'replacer 1',
    'replacer 2', 'replacer 3', 'replacer 4', 'replacer 5', 'replacer 6', 'replacer 7'], calls);

const many = new Array(1025).fill(null);
many[1024] = item;
assertTrue(JSON.stringify(many).endsWith(',"1024"]'));
assertSame('["0",{"kept":"kept"}]', JSON.stringify([item, {kept: item, omitted: item}], ['kept']));
assertSame('["0"]', JSON.stringify(new Proxy([item], {})));

const mutable = [{toJSON(k) { mutable[1] = item; return k; }}, 2];
assertSame('["0","1"]', JSON.stringify(mutable));
assertThrows(() => JSON.stringify([1n]), TypeError);
try {
    BigInt.prototype.toJSON = function (key) { return key; };
    assertSame('[0,"1"]', JSON.stringify([0, 1n]));
} finally {
    delete BigInt.prototype.toJSON;
}

// Compact integer arrays may use byte or int storage, including spare capacity.
assertSame('[-128,0,127]', JSON.stringify([-128, 0, 127]));
assertSame('[-2147483648,2147483647]', JSON.stringify([-2147483648, 2147483647]));
const packed = [];
for (let i = 0; i < 17; ++i) packed.push(i);
packed.length = 3;
assertSame('{"a":[0,1,2],"b":[0,1,2]}', JSON.stringify({a: packed, b: packed}));
assertSame('[[0,1,2]]', JSON.stringify([packed], []));
assertSame('[\n  0,\n  1,\n  2\n]', JSON.stringify(packed, null, 2));
assertSame('[0,42,2]', JSON.stringify(packed, function (key, value) {
    if (key === '0') this[1] = 42;
    return value;
}));

const extended = [1, 2];
extended.length = 4;
Object.setPrototypeOf(extended, {get 3() { return 7; }});
assertSame('[1,2,null,7]', JSON.stringify(extended));
const changed = [1, 2, 3];
changed.toJSON = function () {
    Object.defineProperty(this, '1', {get() { this[2] = 5; return 4; }});
    return this;
};
assertSame('[1,4,5]', JSON.stringify(changed));
assertSame('[1,7]', JSON.stringify(new Proxy([1, 2], {
    get(target, key) { return key === '1' ? 7 : target[key]; }
})));

// A cached replacer call must preserve the receiver and arguments across reentry.
const nested = { x: 3 };
const seen = [];
const replacer = new Proxy(function () {}, {
    apply(target, receiver, args) {
        const [key, value] = args;
        assertSame(2, args.length);
        seen.push(key);
        if (key === '') {
            assertSame(value, receiver['']);
            return value;
        }
        assertSame(nested, receiver);
        return JSON.stringify(value, (k, v) => v + 1);
    }
});
assertSame('{"x":"4"}', JSON.stringify(nested, replacer));
assertSameContent(['', 'x'], seen);
assertThrows(() => JSON.stringify(nested, () => { throw new RangeError(); }), RangeError);
const bound = function (key, value) {
    assertSame(nested, this);
    return value;
}.bind(nested);
assertSame('{"x":3}', JSON.stringify(nested, bound));

const observedKeys = Array.from({length: 513}, (_, i) => String(i));
const keyText = JSON.stringify(observedKeys, function (key, value) {
    if (key !== '') assertSame(value, key);
    return value;
});
assertSameContent(observedKeys, JSON.parse(keyText, function (key, value) {
    if (key !== '') assertSame(value, key);
    return value;
}));

// A hole or an object ends the primitive string prefix. Later values may still change.
const suffix = ['head', {toJSON() { suffix[2] = 'new'; return 'middle'; }}, 'old'];
assertSame('["head","middle","new"]', JSON.stringify(suffix));
const partial = ['first', , 'last'];
Object.setPrototypeOf(partial, {get 1() { partial[2] = 'changed'; return 'inherited'; }});
assertSame('["first","inherited","changed"]', JSON.stringify(partial));
const stringArray = Array.from({length: 10}, (_, i) => String(i));
stringArray.length = 3;
stringArray.length = 5;
assertSame('["0","1","2",null,null]', JSON.stringify(stringArray));
assertSame('["a","B"]', JSON.stringify(['a','b'], (k, v) => k === '1' ? 'B' : v));

// A replacer can change the array strategy between reads. Length is captured only once.
const liveArray = ['start', 'deleted', 'replaced', 'removed'];
let inheritedReads = 0;
Object.setPrototypeOf(liveArray, {get 1() { ++inheritedReads; return 'inherited'; }});
assertSame('["start","inherited","getter",null]', JSON.stringify(liveArray, function (key, value) {
    if (key === '0') {
        delete this[1];
    } else if (key === '1') {
        Object.defineProperty(this, '2', {get() { this.length = 3; return 'getter'; }});
    }
    return value;
}));
assertSame(1, inheritedReads);

const liveNumbers = [1, 2, 3];
assertSame('[1,"1",4.5]', JSON.stringify(liveNumbers, function (key, value) {
    if (key === '0') this[1] = {toJSON(k) { liveNumbers[2] = 4.5; return k; }};
    return value;
}));
