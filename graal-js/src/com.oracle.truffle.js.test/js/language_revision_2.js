/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

for (let i = 0; i < 10000; i++) {
    assertSame("SGVsbG8=", "base64, SGVsbG8=".replace(/^base64,/, "").replace(/\s/g, ""));
}
assertSame("aXc", "abc".replace("b", "X"));
assertSame("abbc", "abc".replace(/(?<n>b)/, "$1$<n>"));
assertSame("aa$bc", "abc".replace("b", "$`$$$&"));
assertSame("", "abc".replaceAll(/./g, ""));

const symbol = Symbol();
for (let i = 0; i < 5; i++) {
    const obj = { b: i, a: 1, [symbol]: 2 };
    const copy = { ...obj, a: 4 };
    assertSame(i, copy.b);
    assertSame(4, copy.a);
    assertSame(2, copy[symbol]);
    const keys = Object.keys(obj);
    assertSameContent(["b", "a"], keys);
    keys[0] = 42;
    keys.sort();
    assertSameContent(["b", "a"], Object.keys(obj));
}
const src = {get first() { delete this.second; return 1; }, second: 2};
assertSameContent(["first"], Object.keys({...src}));
assertSameContent(["1", "2", "a"], Object.keys({...{a: 0, 2: 4, 1: 5}}));

for (const n of [0, 1, 8, 9, 14, 16, 17, 32]) {
    const input = Array.from({length: 32}, (_, i) => i);
    assertSameContent(input.slice(0, n), input.filter(i => i < n));
    const changed = input.filter((v, i, a) => { if (!i) a[1] = "changed"; return true; });
    assertSame("changed", changed[1]);
}
const custom = Array.from({length: 32}, (_, i) => i);
const target = [];
custom.constructor = {[Symbol.species]: function(n) { assertSame(0, n); return target; }};
assertSame(target, custom.filter(i => i < 2));
assertSameContent([0, 1], target);

for (const count of [2, 128]) {
    const keys = Array.from({length: count}, (_, i) => i + 128);
    const map = new Map(keys.map(k => [k, k + 1]));
    const set = new Set(keys);
    for (const k of keys) {
        assertSame(k + 1, map.get(k));
        assertTrue(set.has(k));
        map.delete(k);
        set.delete(k);
        assertSame(undefined, map.get(k));
        assertFalse(set.has(k));
    }
}
assertSame(1, new Map([[-0, 1]]).get(0));
assertTrue(new Set([NaN]).has(NaN));
assertTrue(new Set(["ab"]).has(["a", "b"].join("")));
assertSame(15n, (8n * 31n + 5n) >> 4n);
assertSame(-16n, (-8n * 31n + 5n) >> 4n);
assertSame(-1n, (-1n << 63n) >> 99n);
assertSame(1n << 126n, (1n << 63n) * (1n << 63n));
assertSame(1n << 63n, ((1n << 63n) - 1n) + 1n);

const record = '{"a":1,"b":2}';
JSON.parse(record).b = 9;
assertSame(record, JSON.stringify(JSON.parse(record)));
assertSame(2, JSON.parse('{"a":1,"a":2}').a);
assertTrue(Object.is(JSON.parse("-0"), -0));
assertTrue(Object.hasOwn(JSON.parse('{"__proto__":1}'), "__proto__"));
assertSame(4, JSON.parse(record, (k, v) => k === "b" ? 4 : v).b);
assertThrows(() => JSON.parse('{"a":}'), SyntaxError);
const inherited = Object.create({toJSON(k) { return k + "ok"; }});
assertSame('"ok"', JSON.stringify(inherited));
assertSame('[\n  3\n]', JSON.stringify([2], function(k, v) { assertSame(this[k], v); return k === "0" ? 3 : v; }, 2));
const cycle = {}; cycle.self = cycle;
assertThrows(() => JSON.stringify(cycle), TypeError);
assertThrows(() => JSON.stringify(1n), TypeError);
assertSame('"\\ud800"', JSON.stringify("\ud800"));
assertSame("😀", "\ud83d".concat("\ude00"));
assertSame("abc", "abc".concat());
assertSame("a;b", "a&b".slice(0, 1) + ";" + "a&b".slice(2));
function join(a, b) { return a + ";" + b(); }
const events = [];
assertSame("a;b", join({valueOf() { events.push(1); return "a"; }}, () => { events.push(2); return "b"; }));
assertSameContent([1, 2], events);
assertThrows(() => join(Symbol(), () => events.push(3)), TypeError);
assertSameContent([1, 2], events);
assertSame("a;3", join("a", () => 3));
assertSame("\ud800;\udc00", join("\ud800", () => "\udc00"));
assertSame("abc;def", join("abc", () => "def"));
for (const count of [4, 5, 32]) {
    const words = Array.from({length: count}, (_, i) => "word" + i);
    const map = new Map(words.map((k, i) => [k, i]));
    const set = new Set(words);
    for (let i = 0; i < count; i++) {
        const word = ["wo", "rd", String(i)].join("");
        assertSame(i, map.get(word));
        assertTrue(set.has(word));
        assertFalse(set.has(word + "!"));
    }
}
assertSame(-1n, -(1n << 125n) >> (1n << 64n));
assertSame(0n, (1n << 125n) >> (1n << 64n));
assertSame(64n, 4n >> -4n);
assertSame(-2n, -3n >> 1n);
