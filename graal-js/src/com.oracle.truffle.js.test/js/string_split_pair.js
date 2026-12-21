/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");


function check(input, separator, expected, limit) {
    const fields = input.split(separator, limit);
    assertSame(true, Array.isArray(fields));
    assertSame(expected.length, fields.length);
    for (let i = fields.length - 1; i >= 0; i--) {
        assertSame(expected[i], fields[i]);
    }
    assertSame(expected.join(","), [...fields].join(","));
}

check("a&b", "&", ["a", "b"]);
check("a&b", "&", [], 0);
check("a&b", "&", ["a"], 1);
check("a&b", "&", ["a", "b"], 2);
check("a&b&c", "&", ["a", "b"], 2);
check("a&b&c", "&", ["a", "b", "c"]);
check("", "&", [""]);
check("x&&", "&", ["x", "", ""]);
check("abc", "&", ["abc"]);
check("&a", "&", ["", "a"]);
check("a&", "&", ["a", ""]);
check("&", "&", ["", ""]);
check("a&&b", "&", ["a", "", "b"]);
check("a::b", "::", ["a", "b"]);
check("abc", "", ["a", "b", "c"]);
check("a\ud83d\ude00b", "\ud83d", ["a", "\ude00b"]);
check("a\ud83d\ude00b", "\ude00", ["a\ud83d", "b"]);
check("a\ud83d\ude00b", "\ud83d\ude00", ["a", "b"]);
check("a&b", /(&)/, ["a", "&", "b"]);
check("x".repeat(64) + "&y", "&", ["x".repeat(64), "y"]);

const split = s => s.split("&");
const x = split("abc&def");
const y = split("abc&def");
assertSame(false, x === y);
x[1] = "changed";
assertSame("abc", x[0]);
assertSame("def", y[1]);
delete y[0];
assertSame(false, 0 in y);
assertSame("changed", x[1]);
const z = split("abc&def");
z.length = 1;
z.push("ghi");
assertSame("abc.ghi", z.join("."));
const frozen = Object.freeze(split("abc&def"));
assertSame("def", frozen[1]);
assertSame(false, Reflect.set(frozen, 1, "changed"));
assertSame("abc", Object.getOwnPropertyDescriptor(frozen, 0).value);
assertSame("x,y", split("x&y").reverse().reverse().join(","));

const receiver = { toString() { throw Error("coerced receiver"); } };
const custom = { [Symbol.split](s, limit) { assertSame(receiver, s); return limit; } };
assertSame(12, String.prototype.split.call(receiver, custom, 12));
const log = [];
const obj = { toString() { log.push("input"); return "x&y"; } };
const sep = { toString() { log.push("separator"); return "&"; } };
const lim = { valueOf() { log.push("limit"); return 2; } };
assertSame("y", String.prototype.split.call(obj, sep, lim)[1]);
assertSame("input,limit,separator", log.join(","));

// Mutating a result must never alter an earlier array or subsequent reads of the same pair.
function repeated(input, sep) {
    return input.split(sep);
}
for (let i = 0; i < 200; i++) {
    const a = repeated("abc&def", "&");
    const b = repeated("abc&def", "&");
    assertSame(false, a === b);
    a.splice(0, 1, "replacement");
    b.length = 1;
    assertSame("abc,def", repeated("abc&def", "&").join());
    assertSame("a,c&def", repeated("abc&def", "b").join());
}
assertSame("abc&def", repeated("abc&def", "@").join());
assertSame("a,b,c", repeated("a&b&c", "&").join());
