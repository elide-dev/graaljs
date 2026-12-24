/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

for (const define of [descs => Object.defineProperties({}, descs), descs => Object.create(null, descs)]) {
    let formatted = false;
    const error = new Error('test');
    error.message = {
        toString() {
            formatted = true;
            return 'test';
        }
    };
    let reads = 0;
    Object.defineProperty(error, 'field', {
        enumerable: true,
        get() {
            reads++;
            return {value: 42};
        }
    });

    assertSame(42, define(error).field);
    assertSame(1, reads);
    assertFalse(formatted);
    void error.stack;
    assertTrue(formatted);
}
