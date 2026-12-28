/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const from = String.fromCharCode;
assertSame(1, from.length);
assertSame('', from());
assertSame('\ud800', from(0xd800));
assertSame('\udc00', from(0xdc00));
assertSame('\u{10000}', from(0xd800, 0xdc00));
assertSame('\u{10ffff}', from(0xdbff, 0xdfff));
assertSame('😀', from.call(null, 0xd83d - 65536, '0x1de00'));
assertSame('😀', from.bind(null, 0xd83d)(0xde00));
assertSame('\udc00\ud800', from(0xdc00, 0xd800));
assertSame('\ud800\ud800', from(0xd800, 0xd800));
assertSame('A\udc00', from(65.9, 0xdc00));
assertSame('\0\0', from(undefined, Infinity));
assertSame('A😀B', from.apply(null, [65, 0xd83d, 0xde00, 66]));
assertSame('x'.repeat(10000), from(...Array(10000).fill(120)));

let calls = '';
function unit(label, value) {
    return {
        [Symbol.toPrimitive](hint) {
            assertSame('number', hint);
            calls += label;
            return value;
        }
    };
}
const first = unit('a', 0xd83d);
const second = unit('b', 0xde00);
assertSame('😀', from(first, second));
assertSame('ab', calls);
calls = '';
assertThrows(() => from(first, unit('c', 42n)), TypeError);
assertSame('ac', calls);
calls = '';
assertThrows(() => from(unit('d', Symbol()), second), TypeError);
assertSame('d', calls);
calls = '';
assertThrows(() => from(first, unit('e', 42n), second), TypeError);
assertSame('ae', calls);
