/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

load("./assert.js");

(function (first, second) {
    const token = {};
    const copy = Array.prototype.slice.call(arguments, 1, -1);
    assertSameContent([second, false, undefined], copy);
    second = 7;
    assertSame(2, copy[0]);
    copy[1] = token;
    assertSame(false, arguments[2]);
    assertSameContent([7, false, undefined, 5], Array.prototype.slice.call(arguments, 1));
})(1, 2, false, undefined, 5);

(function () {
    "use strict";
    const args = arguments;
    Object.defineProperty(args, "constructor", {get() { throw new Error("species lookup"); }});
    assertSameContent([2, 3], Array.prototype.slice.call(args, -2));
    const order = [];
    const start = {valueOf() {
        order.push("start");
        Object.defineProperty(args, 1, {get() { order.push("read"); return 9; }});
        return 1;
    }};
    const end = {valueOf() { order.push("end"); return 3; }};
    assertSameContent([9, 3], Array.prototype.slice.call(args, start, end));
    assertSameContent(["start", "end", "read"], order);
})(1, 2, 3);

(function () {
    const args = arguments;
    args.length = 5;
    Object.setPrototypeOf(args, {3: "inherited"});
    const copy = Array.prototype.slice.call(args, 1);
    assertSame(4, copy.length);
    assertSame(2, copy[0]);
    assertFalse(1 in copy);
    assertSame("inherited", copy[2]);
    assertFalse(3 in copy);
    delete args[0];
    assertFalse(0 in Array.prototype.slice.call(args));
})(1, 2);
