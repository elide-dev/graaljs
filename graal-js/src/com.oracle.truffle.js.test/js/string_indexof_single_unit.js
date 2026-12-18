/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

function find(text, needle) {
    return text.indexOf(needle);
}

const delimiter = "&";
assertSame(1, find("a&b", delimiter));
assertSame(-1, find("", delimiter));
assertSame(-1, find("abc", delimiter));
assertSame(2, find("😀&a", delimiter));
assertSame(1024, find("a".repeat(1024) + delimiter, delimiter));
assertSame(3, "a&b&".indexOf(delimiter, 2));
assertSame(1, find("a&b", delimiter));

// A single UTF-16 code unit can match within a surrogate pair.
const low = "\uDE00";
const face = "\uD83D\uDE00";
assertSame(1, find(face, low));
assertSame(2, find("x" + face, low));
assertSame(-1, find("abc", low));
assertSame(-1, find("", low));
assertSame(0, find(low, low));
assertSame(1025, find("a".repeat(1024) + face, low));

// Exercise the same site with empty and multi-unit searches.
assertSame(0, find(face, "\uD83D"));
assertSame(1, find("a&b", "&"));
assertSame(-1, find("a&b", "?"));
assertSame(0, find("", ""));
assertSame(1, find("a" + face, face));
assertSame(1, find(face, low));
assertSame(1, face.indexOf(low, 1));
assertSame(-1, face.indexOf(low, 2));
assertSame(0, "a".indexOf("a", -1));
assertSame(1, "a".indexOf("", Infinity));

const log = [];
const text = {toString() { log.push("text"); return "abc"; }};
const needle = {toString() { log.push("needle"); return "b"; }};
const start = {valueOf() { log.push("start"); return 1; }};
assertSame(1, String.prototype.indexOf.call(text, needle, start));
assertSameContent(["text", "needle", "start"], log);
assertThrows(() => find("abc", Symbol()), TypeError);
