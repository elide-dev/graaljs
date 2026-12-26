/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const maxLength = 2 ** 32 - 1;
const lastIndex = maxLength - 1;

for (const length of [32, maxLength]) {
    // Definition order differs from array index order. No getter should run on deletion.
    const array = [0, 1, 2, 3, 4, 5];
    Object.defineProperty(array, length - 2, {get() { fail('getter'); }, configurable: true});
    Object.defineProperty(array, 2, {configurable: false});
    Object.defineProperty(array, 4, {configurable: true, enumerable: false});
    Object.defineProperty(array, 1, {configurable: false});
    array[length - 1] = 42;
    array[maxLength] = 'not an index';
    array['03'] = 'leading zero';
    const symbol = Symbol();
    array[symbol] = 'symbol';

    assertThrows(() => {
        'use strict';
        array.length = 0;
    }, TypeError);
    assertSame(3, array.length);
    assertSame(2, array[2]);
    assertFalse(3 in array);
    assertFalse(4 in array);
    assertFalse(5 in array);
    assertFalse((length - 2) in array);
    assertFalse((length - 1) in array);
    assertSame('not an index', array[maxLength]);
    assertSame('leading zero', array['03']);
    assertSame('symbol', array[symbol]);

    array.length = length;
    assertFalse(Reflect.defineProperty(array, 'length', {value: 0, writable: false}));
    assertSame(3, array.length);
    assertFalse(Object.getOwnPropertyDescriptor(array, 'length').writable);
}

const sparse = [1];
Object.defineProperty(sparse, 0, {configurable: false});
sparse.length = maxLength;
sparse.length = 1;
assertSame(1, sparse.length);
Object.defineProperty(sparse, lastIndex, {value: 7, configurable: true});
Object.defineProperty(sparse, 'length', {value: 1});
assertFalse(lastIndex in sparse);
assertSame(1, sparse.length);

const sealed = [1, 2, 3];
Object.defineProperty(sealed, 0, {configurable: false});
sealed.length = maxLength;
Object.seal(sealed);
assertFalse(Reflect.set(sealed, 'length', 0));
assertSame(3, sealed.length);
assertSame(3, sealed[2]);

// The descriptor conversion itself can change a fast array into a slow one.
const changed = [0, 1, 2];
assertFalse(Reflect.defineProperty(changed, 'length', {value: {
    valueOf() {
        Object.defineProperty(changed, 1, {configurable: false});
        return 0;
    }
}}));
assertSame(2, changed.length);
assertSame(1, changed[1]);
assertFalse(2 in changed);
