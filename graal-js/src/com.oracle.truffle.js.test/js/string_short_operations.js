/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

for (const limit of [undefined, 2, 100, -1]) {
    assertSameContent(["abc", "def"], "abc&def".split("&", limit));
    assertSameContent(["", ""], "&&".split("&&", limit));
}
assertSameContent([], "a&b".split("&", 0));
assertSameContent(["a"], "a&b".split("&", 1));
assertSameContent(["a", "b"], "a&b&c".split("&", 2));
assertSameContent(["", "a", "", ""], "::a::::".split("::"));
assertSameContent(["", "a"], "😀a".split("😀"));
assertSameContent(Array(201).fill(""), "&".repeat(200).split("&"));

for (let i = 0; i <= 255; i++) {
    const s = "éa" + String.fromCharCode(i) + "z";
    assertSame(s.toLocaleUpperCase("en"), s.toUpperCase());
}
assertSame("☀É", "☀é".toUpperCase());
assertSame("SSΜŸ", "ßµÿ".toUpperCase());
assertSame("\u{10400}\ud800A", "\u{10428}\ud800a".toUpperCase());
assertSame("İI", "iı".toLocaleUpperCase("tr"));
assertSame("É".repeat(33), "é".repeat(33).toUpperCase());
