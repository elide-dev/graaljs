/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

function multiplyAdd(a, b) {
    return a * b + 5n;
}
const min = -(1n << 63n);
const max = (1n << 63n) - 1n;
assertSame(9223372036854775808n, max + 1n);
assertSame(-9223372036854775809n, min - 1n);
assertSame(9223372036854775813n, multiplyAdd(min, -1n));
assertSame(85070591730234615865843651857942052869n, multiplyAdd(min, min));
assertSame(-1n, min >> 100000000000000000000n);
assertSame(0n, max >> 64n);
assertSame(min, BigInt.asIntN(64, max + 1n));
assertSame(18446744073709551615n, BigInt.asUintN(64, -1n));
assertSame(1, new Map([[max, 1]]).get(BigInt("9223372036854775807")));
assertSame(2, new Map([[min, 2]]).get(-9223372036854775809n + 1n));
const order = [];
function operand(n) {
    return {valueOf() { order.push(n); return n; }};
}
assertSame(11n, multiplyAdd(operand(2n), operand(3n)));
assertSame("2,3", order.join());
assertThrows(() => multiplyAdd(1, 2), TypeError);
assertThrows(() => multiplyAdd(1, 2n), TypeError);

function key(s, i) {
    return s.slice(0, i) + s.slice(i);
}
const keys = ["ab", "a😃b", "a\udfff", "abcdefghijklmnopq", "", "a😃b"];
const set = new Set(keys);
for (const s of keys) {
    for (const i of [1, 2, 3, -2, 0, 200, 1.5, 0x100000001]) {
        assertSame(s, key(s, i));
        assertSame(true, set.has(key(s, i)));
    }
}
assertSame("\ud83d", "😃".slice(0, 1));
assertSame("\ude03", "😃".slice(1));

const child = {};
const root = [child, child];
assertSame("[{},{}]", JSON.stringify(root));
child.loop = root;
assertThrows(() => JSON.stringify(root), TypeError);
child.loop = child;
assertThrows(() => JSON.stringify(root), TypeError);
assertThrows(() => JSON.parse('{"x":['), SyntaxError);
assertSame(7, JSON.parse('{"x":7}').x);
assertSame(7, JSON.parse('{"x":1}', (k, v) => k === "x" ? JSON.parse("7") : v).x);
