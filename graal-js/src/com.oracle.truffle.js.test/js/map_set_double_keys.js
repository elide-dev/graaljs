/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

const map = new Map([[0.5, 1], [1.5, 3], [-0, 4], [NaN, 5]]);
const set = new Set(map.keys());
const bytes = new DataView(new ArrayBuffer(8));
bytes.setUint32(0, 0xfff80000);
bytes.setUint32(4, 42);
const otherNaN = bytes.getFloat64(0);

function lookup(key, expected) {
    assertSame(expected, map.get(key));
    assertSame(expected !== undefined, set.has(key));
}

function checkNumbers() {
    for (let i = 0; i < 10000; i++) {
        lookup((i & 1) + 0.5, (i & 1) ? 3 : 1);
    }
    lookup(-0.5, undefined);
    lookup(0, 4);
    lookup(-0, 4);
    lookup(otherNaN, 5);
}

// Switch from linear lookup to buckets and back at the same mixed call sites.
checkNumbers();
const object = {};
for (const key of [128, 2147483648, -2147483649, Infinity, -Infinity, Number.MIN_VALUE, 128n, "0.5", object]) {
    map.set(key, 6);
    set.add(key);
    lookup(key, 6);
    lookup({}, undefined);
    checkNumbers();
    assertTrue(map.delete(key));
    assertTrue(set.delete(key));
    lookup(key, undefined);
}
assertTrue(map.delete(otherNaN));
assertTrue(set.delete(otherNaN));
lookup(NaN, undefined);
map.set(otherNaN, 5);
set.add(otherNaN);
map.set(0, 4);
set.add(0);
assertSame(4, map.size);
assertSame(4, set.size);
checkNumbers();
