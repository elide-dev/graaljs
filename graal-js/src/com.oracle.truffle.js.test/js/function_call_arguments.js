/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

function capture() {
    'use strict';
    return [this, ...arguments];
}

const receiver = {};
assertSame(1, capture.call().length);
assertSame(undefined, capture.call()[0]);
assertSame(receiver, capture.call(receiver)[0]);
assertSame(null, capture.call(null)[0]);
assertSame(0, capture.call(0)[0]);
assertSame(2, capture.call(receiver, undefined).length);
const nested = Function.prototype.call.call(capture, receiver, 'one', undefined, 'three');
assertSame(receiver, nested[0]);
assertSame('one', nested[1]);
assertSame(undefined, nested[2]);
assertSame('three', nested[3]);
assertSame(4, nested.length);

const bound = capture.bind(receiver, 1);
assertSame(receiver, bound.call(null, 2)[0]);
assertSame(2, bound.call(null, 2)[2]);
const proxy = new Proxy(capture, {
    apply(fn, target, args) {
        assertSame(receiver, target);
        assertSame(2, args.length);
        assertSame(3, args[0]);
        assertSame('four', args[1]);
        return fn.call(target, ...args);
    }
});
assertSame('four', proxy.call(receiver, 3, 'four')[2]);
assertThrows(() => Function.prototype.call.call({}, receiver, 1), TypeError);

const values = Array.from({length: 10000}, (_, i) => i);
const result = capture.call(receiver, ...values);
assertSame(values.length + 1, result.length);
assertSame(receiver, result[0]);
assertSame(9999, result[10000]);
