/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("assert.js");

function observeMissing(array, seen) {
    Object.setPrototypeOf(array, new Proxy(Array.prototype, {
        has(target, key) {
            seen.push(key);
            return Reflect.has(target, key);
        }
    }));
}

function reverse(array) {
    return array.reverse();
}

for (let i = 0; i < 3; i++) {
    const seen = [];
    const shrinking = ["first", "second"];
    observeMissing(shrinking, seen);
    Object.defineProperty(shrinking, "0", {
        get() {
            seen.push("get");
            shrinking.length = 0;
            return "first";
        }
    });
    assertSame(shrinking, reverse(shrinking));
    assertSameContent(["get", "1"], seen);
    assertFalse(Object.hasOwn(shrinking, "0"));
    assertSame("first", shrinking[1]);

    // A hole must be probed once, in pair order. The middle element is untouched.
    const holes = new Array(7);
    seen.length = 0;
    observeMissing(holes, seen);
    assertSame(holes, reverse(holes));
    assertSameContent(["0", "6", "1", "5", "2", "4"], seen);

    // An accessor can install an observable prototype during the first pair.
    const changed = [, , , , "last"];
    seen.length = 0;
    Object.defineProperty(changed, "0", {
        get() {
            observeMissing(changed, seen);
            return "first";
        },
        set(value) {
            seen.push(value);
        }
    });
    reverse(changed);
    assertSameContent(["last", "1", "3"], seen);
    assertSame("first", changed[4]);
}

// Preserve sparse lookahead on a proxy-free chain even after invalidation.
const proto = Object.create(Array.prototype);
proto[1234] = "inherited";
const sparse = new Array(1_000_000);
Object.setPrototypeOf(sparse, proto);
sparse[27] = "own";
reverse(sparse);
assertSame("inherited", sparse[999999 - 1234]);
assertSame("own", sparse[999999 - 27]);
