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
