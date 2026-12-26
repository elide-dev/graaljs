/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

const map = new Map([[0.5, 1], [1.5, 3], [-0, 4], [NaN, 5]]);
const set = new Set(map.keys());
const bytes = new DataView(new ArrayBuffer(8));
bytes.setUint32(0, 0xfff80000);
bytes.setUint32(4, 42);
const otherNaN = bytes.getFloat64(0);

// Keep the probes numeric while the first two entries change representation and order.
{
    const m = new Map([[1.25, 1], [-2.75, 3]]);
    const s = new Set([1.25]);
    function check(key, value, present) {
        assertSame(value, m.get(key));
        assertSame(present, s.has(key));
    }
    for (let i = 0; i < 10000; i++) {
        check((i & 1) ? 1.25 : -2.75, (i & 1) ? 1 : 3, !!(i & 1));
    }
    check(1.5, undefined, false);
    m.set(1.25, 2);
    s.add(-2.75);
    check(1.25, 2, true);
    check(-2.75, 3, true);
    for (const key of [otherNaN, Infinity, -Infinity, -0, 2147483648, Number.MIN_VALUE]) {
        m.delete(-2.75);
        s.delete(-2.75);
        m.set(key, 4);
        s.add(key);
        const alias = Number.isNaN(key) ? NaN : key + 0;
        check(alias, 4, true);
        check(-2.75, undefined, false);
        for (let i = 1; i <= 3; i++) {
            m.set(i, i);
            s.add(i);
        }
        check(alias, 4, true);
        for (let i = 1; i <= 3; i++) {
            m.delete(i);
            s.delete(i);
        }
        check(alias, 4, true);
        m.delete(alias);
        s.delete(alias);
        check(alias, undefined, false);
        m.set(-2.75, 3);
        s.add(-2.75);
        check(-2.75, 3, true);
    }
}

function lookup(key, expected) {
    assertSame(expected, map.get(key));
    assertSame(expected !== undefined, set.has(key));
}

function checkNumbers() {
    for (let i = 0; i < 10000; i++) {
        lookup((i & 1) + 0.5, (i & 1) ? 3 : 1);
    }
    lookup(-0.5, undefined);
    lookup(0, 4);
    lookup(-0, 4);
    lookup(otherNaN, 5);
}

// Switch from linear lookup to buckets and back at the same mixed call sites.
checkNumbers();
const object = {};
for (const key of [128, 2147483648, -2147483649, Infinity, -Infinity, Number.MIN_VALUE, 128n, "0.5", object]) {
    map.set(key, 6);
    set.add(key);
    lookup(key, 6);
    lookup({}, undefined);
    checkNumbers();
    assertTrue(map.delete(key));
    assertTrue(set.delete(key));
    lookup(key, undefined);
}
assertTrue(map.delete(otherNaN));
assertTrue(set.delete(otherNaN));
lookup(NaN, undefined);
map.set(otherNaN, 5);
set.add(otherNaN);
map.set(0, 4);
set.add(0);
assertSame(4, map.size);
assertSame(4, set.size);
checkNumbers();

// Exercise the same numeric lookups on both sides of the bucket threshold.
map.clear();
set.clear();
for (const key of [2147483648, Number.MAX_SAFE_INTEGER, -2147483648, 9007199254740991n, Number.MIN_VALUE]) {
    map.set(key, key);
    set.add(key);
    lookup(key, key);
    lookup(Number.MAX_VALUE, undefined);
    lookup(Object(key), undefined);
}
for (const key of [Number.MIN_VALUE, 9007199254740991n]) {
    lookup(-1 >>> 1, undefined);
    lookup(1 << 31, -2147483648);
    lookup((1 << 31) >>> 0, 2147483648);
    lookup(2 ** 53 - 1, Number.MAX_SAFE_INTEGER);
    lookup(9007199254740991n, 9007199254740991n);
    assertTrue(map.delete(key));
    assertTrue(set.delete(key));
    lookup(key, undefined);
}

// A direct call can switch from primitive reads to generic keys and incompatible receivers.
// The ordinary call must reuse the arguments, including ignored extra arguments.
{
    const m = new Map([["Aa", 1], ["BB", 2], [0.5, 3], [4, 4]]);
    const s = new Set(m.keys());
    let effects = 0;
    function get(receiver, key) { return receiver.get(key, ++effects); }
    function has(receiver, key) { return receiver.has(key, ++effects); }
    function check(key, value) {
        const before = effects;
        assertSame(value, get(m, key));
        assertTrue(has(s, key));
        assertSame(before + 2, effects);
    }
    check(0.5, 3);
    check(4, 4);
    check(["B", "B"].join(""), 2);
    m.set("Aa水", 5);
    s.add("Aa水");
    check("Aa", 1);
    check(("!Aa水").slice(1), 5);
    const token = { [Symbol.toPrimitive]() { throw new Error("no key coercion"); } };
    m.set(token, false);
    s.add(token);
    check(token, false);
    check("BB", 2);
    assertThrows(() => get(new Proxy(m, {}), 0.5), TypeError);
    assertThrows(() => has({has: Set.prototype.has}, "Aa"), TypeError);
    m.set(undefined, null);
    s.add(undefined);
    assertSame(null, m.get());
    assertTrue(s.has());
}

// Keep these sites on string keys through replacement, promotion, demotion and clear.
{
    const m = new Map(), s = new Set();
    function check(key, expected) {
        const alias = ("!" + key + "!").slice(1, -1);
        assertSame(expected, m.get(alias));
        assertSame(expected !== undefined, s.has(alias));
    }
    const keys = ["longer", "Aa", "BB", "\ud800", "\ufffd"];
    for (const key of keys) {
        m.set(key, key);
        s.add(key);
        check(key, key);
    }
    m.set("BB", false);
    check("BB", false);
    m.delete("Aa");
    s.delete("Aa");
    check("Aa", undefined);
    check("BB", false);
    check("\ud800", "\ud800");
    check("\ufffd", "\ufffd");
    m.clear();
    s.clear();
    check("BB", undefined);
}

// A false hash match must not hide a later hit, even across unrelated entries.
{
    const prefix = "水".repeat(256);
    const [a, b, absent] = ["AaAa", "AaBB", "BBAa"].map(suffix => prefix + suffix);
    const m = new Map([[prefix + "left", 1], [a, 2], [prefix + "next", 3], [b, 4]]);
    const s = new Set(m.keys());
    function check(key, expected) {
        const probe = ("!" + key).slice(1);
        assertSame(expected, m.get(probe));
        assertSame(expected !== undefined, s.has(probe));
    }
    function probeAll() {
        check(a, 2);
        check(b, 4);
        check(absent, undefined);
        check(prefix + "none", undefined);
    }
    probeAll();
    m.set(0, 5);
    s.add(0);
    probeAll();
    m.delete(0);
    s.delete(0);
    probeAll();
}

// Reuse misses across mutations and the switch from linear to hashed storage.
{
    const prefix = "水".repeat(512);
    const keys = ["AaAa", "AaBB", "BBAa", "BBBB", "AaBC"].map(suffix => prefix + suffix);
    const s = new Set(), m = new Map();
    const miss = prefix + "AaAC";
    function check(key, present) {
        assertSame(present, s.has(key));
        assertSame(present ? false : undefined, m.get(key));
    }
    for (const key of keys) {
        check(key, false);
        s.add(key);
        m.set(key, false);
        check(key, true);
        check(("!" + key).slice(1), true);
        check(miss, false);
        check("short", false);
    }
    for (const key of keys) {
        s.delete(key);
        m.delete(key);
        check(key, false);
        check(miss, false);
    }
}

// Keep live iterators while a colliding key is updated, deleted and reinserted.
{
    const m = new Map([["Aa", 1], ["BB", 2], ["third", 3], ["fourth", 4]]);
    const s = new Set(m.keys());
    const mapKeys = m.keys();
    const setKeys = s.keys();
    assertSame("Aa", mapKeys.next().value);
    assertSame("Aa", setKeys.next().value);
    function check(expected, present) {
        const key = ["B", "B"].join("");
        assertSame(expected, m.get(key));
        assertSame(present, s.has(key));
    }
    check(2, true);
    m.set("BB", undefined);
    m.set("fifth", 5);
    s.add("fifth");
    check(undefined, true);
    assertTrue(m.delete("BB"));
    assertTrue(s.delete("BB"));
    check(undefined, false);
    m.set("BB", null);
    s.add("BB");
    check(null, true);
    assertSameContent(["third", "fourth", "fifth", "BB"], [...mapKeys]);
    assertSameContent(["third", "fourth", "fifth", "BB"], [...setKeys]);
}
