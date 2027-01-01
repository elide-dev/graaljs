/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

for (const n of [0, 1, 2, 3, 4, 5, 32, 8192]) {
    const text = "a".repeat(n);
    for (const quote of ["'", '"']) {
        const string = quote + text;
        assertSame(text + quote + text, eval(string + "\\" + quote + text + quote));
        assertSame(text + "B" + text, eval(string + "\\u0042" + text + quote));
        assertSame(text + "\u2028\u2029" + text, eval(string + "\u2028\u2029" + text + quote));
        for (const line of ["\n", "\r", "\r\n", "\u2028", "\u2029"]) {
            assertSame(text + text, eval(string + "\\" + line + text + quote));
        }
        assertThrows(() => eval(string), SyntaxError);
        assertThrows(() => eval(string + "\\"), SyntaxError);
        assertThrows(() => eval(string + "\n" + quote), SyntaxError);
    }
    const template = "`" + text;
    assertSame(text + "$a3" + text, eval(template + "$a${1+2}" + text + "`"));
    assertSame(text + "${x}" + text, eval(template + "\\${x}" + text + "`"));
    assertSame(text + "\n" + text, eval(template + "\r\n" + text + "`"));
    assertSame(text + "\u2028\u2029" + text, eval(template + "\u2028\u2029" + text + "`"));
    assertThrows(() => eval(template), SyntaxError);
}
