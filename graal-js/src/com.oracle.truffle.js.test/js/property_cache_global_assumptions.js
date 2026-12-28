/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

function readValue() {
    return globalAssumptionValue;
}

globalThis.globalAssumptionValue = 7;
for (let i = 0; i < 1000; i++) {
    assertSame(7, readValue());
}
let calls = 0;
Object.defineProperty(globalThis, 'globalAssumptionValue', {
    configurable: true,
    get() { assertSame(globalThis, this); return ++calls; }
});
assertSame(1, readValue());
assertSame(2, readValue());
delete globalThis.globalAssumptionValue;
assertThrows(readValue, ReferenceError);
globalThis.globalAssumptionValue = 'restored';
assertSame('restored', readValue());
delete globalThis.globalAssumptionValue;
