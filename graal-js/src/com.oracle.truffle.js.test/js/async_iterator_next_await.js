/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * Async iteration calls next synchronously and validates the result after awaiting it.
 * @option unhandled-rejections=throw
 */

load('assert.js');

function check(run, arity) {
    const log = [];
    const iterator = {
        [Symbol.asyncIterator]() { return this; },
        next() {
            log.push('next');
            assertSame(iterator, this);
            assertSame(arity, arguments.length);
            return 42;
        }
    };
    const result = run(iterator, log);
    log.push('after');
    result.then(() => fail('expected rejection'), error => {
        assertTrue(error instanceof TypeError);
        assertSameContent(['next', 'after', 'finally'], log);
    });
    assertSameContent(['next', 'after'], log);
}

async function* delegate(iterator, log) {
    try {
        yield* iterator;
    } finally {
        log.push('finally');
    }
}

check((iterator, log) => delegate(iterator, log).next(), 1);

check(async (iterator, log) => {
    try {
        for await (const value of iterator) {
            fail('unexpected value');
        }
    } finally {
        log.push('finally');
    }
}, 0);
