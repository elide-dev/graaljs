/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

function named(indices) {
    return indices.groups.a;
}
function checkEquivalence(indices, namedFirst) {
    const pair = namedFirst ? named(indices) : indices[1];
    assertSameContent([0, 1], pair);
    assertSame(pair, indices[1]);
    assertSame(pair, named(indices));
    assertSame(pair, Object.getOwnPropertyDescriptor(indices.groups, "a").value);
    assertSame(undefined, indices.groups.b);
    pair[0] = 42;
    assertSame(42, named(indices)[0]);
    assertSame(42, indices[1][0]);
    return pair;
}

const re = /(?<a>.)(?<b>b)?/d;
for (let i = 0; i < 5; i++) {
    const first = checkEquivalence(re.exec("x").indices, true);
    const second = checkEquivalence(re.exec("x").indices, false);
    assertFalse(first === second);

    // Named and numbered properties are independent after assignment.
    const numbered = re.exec("x").indices;
    numbered[1] = "replaced";
    assertSameContent([0, 1], named(numbered));
    assertSame("replaced", numbered[1]);

    const byName = re.exec("x").indices;
    byName.groups.a = "replaced";
    assertSameContent([0, 1], byName[1]);
    assertSame("replaced", named(byName));

    const deleted = re.exec("x").indices;
    delete deleted[1];
    assertSameContent([0, 1], named(deleted));
    assertSame(undefined, deleted[1]);
}

// A descriptor read can materialize the pair before either property is read.
const detached = re.exec("x").indices;
const groups = detached.groups;
const original = Object.getOwnPropertyDescriptors(groups).a.value;
assertSame(original, detached[1]);
delete detached.groups;
detached.length = 0;
assertSame(original, groups.a);

const frozen = re.exec("x").indices;
Object.freeze(frozen.groups);
Object.freeze(frozen);
checkEquivalence(frozen, true);

// Duplicate names in disjoint alternatives select the participating group.
const alternatives = /(?<part>a)|(?<part>b)/d;
for (const [input, position] of [["a", 1], ["b", 2]]) {
    const indices = alternatives.exec(input).indices;
    assertSame(indices.groups.part, indices[position]);
    assertSame(undefined, indices[3 - position]);
}

// A boolean test must still update the match state without disturbing a later exec.
const tested = /(?<letter>a)(.)/dg;
assertSame(true, tested.test("xab"));
assertSame(3, tested.lastIndex);
assertSame("a", RegExp.$1);
assertSame("b", RegExp.$2);
assertSame(false, tested.test("xab"));
assertSame(0, tested.lastIndex);
assertSame("b", RegExp.$2);
const detailed = tested.exec("yac");
assertSame("a", detailed.groups.letter);
assertSameContent([1, 2], detailed.indices.groups.letter);
assertSameContent([2, 3], detailed.indices[2]);
tested.exec = () => null;
assertSame(false, tested.test("ab"));
tested.exec = () => 42;
assertThrows(() => tested.test("ab"), TypeError);
assertThrows(() => Object.freeze(/a/g).test("a"), TypeError);
