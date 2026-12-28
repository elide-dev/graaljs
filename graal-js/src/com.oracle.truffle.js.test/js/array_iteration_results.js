/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const proto = Object.create(Array.prototype);
proto[1] = 8;
const inherited = Object.assign(Object.create(proto), {length: 3, 0: 5, 2: 11});
for (const a of [[5, 8, 11], new Int32Array([5, 8, 11]), inherited, new Proxy([5, 8, 11], {})]) {
    assertSame(0, a.indexOf(5));
    assertSame(1, a.lastIndexOf(8));
    assertSame(-1, a.lastIndexOf(12));
    let count = 0;
    assertTrue(a.some(v => { ++count; return v === 8; }));
    assertSame(2, count);
    count = 0;
    assertFalse(a.every(v => { ++count; return v < 8; }));
    assertSame(2, count);
    assertSameContent([5, 11], a.filter(v => v !== 8));
    assertSameContent([6, 9, 12], a.map(v => v + 1));
    for (const op of ['reduce', 'reduceRight']) {
        assertSame(24, a[op]((x, y) => x + y));
        for (const value of [undefined, null, false, 0, a]) {
            const result = a[op](acc => {
                assertSame(value, acc);
                return value;
            }, value);
            assertSame(value, result);
        }
    }
}

const values = [1, , 3, 4];
const seen = [];
values.forEach((value, index) => {
    seen.push(value);
    if (index === 0) {
        values[1] = 2;
        delete values[3];
        values.push(5);
    }
});
assertSameContent([1, 2, 3], seen);
