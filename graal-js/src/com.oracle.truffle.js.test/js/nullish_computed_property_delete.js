/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

function remove(base, getKey) {
    return delete base[getKey()];
}

const key = {
    [Symbol.toPrimitive]() {
        throw new RangeError('key converted');
    }
};

assertThrows(() => remove({}, () => key), RangeError);
for (const base of [null, undefined]) {
    let evaluated = false;
    assertThrows(() => remove(base, () => {
        evaluated = true;
        return key;
    }), TypeError);
    assertTrue(evaluated);
}
