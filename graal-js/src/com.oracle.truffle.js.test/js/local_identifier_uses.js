/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

load("./assert.js");

function makeReader(initial) {
    let value = initial;
    value = value + value;
    const read = (() => value + later);
    const later = (value, value + 1);
    return [read, () => ++value, () => eval("value + later")];
}

const [read, increment, readEval] = makeReader(10);
assertSame(41, read());
assertSame(21, increment());
assertSame(42, read());
assertSame(42, readEval());

function shadow(value) {
    const outer = () => value + value;
    {
        const inner = () => value + value;
        assertThrows(inner, ReferenceError);
        let value = 1;
        return outer() + inner();
    }
}
assertSame(42, shadow(20));
assertSame(42, ((x, y = () => x + x) => y())(21));
