/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

for (const eol of ['\n', '\r', '\r\n', '\u2028', '\u2029']) {
    // A line terminator inside a comment matters for automatic semicolon insertion.
    assertSame(undefined, new Function('return // comment' + eol + '42')());
    assertSame(undefined, new Function('return /* body' + eol + ' *** tail */ 42;')());
    assertSame(42, new Function('//\0 text' + eol + '   return    42; // no newline')());
    assertSame(42, new Function('return /***/ 40 /* text ** text ***/ + 2;')());
    assertSame(42, new Function('/*' + eol + '*/' + ' '.repeat(256) + 'return\t42;')());
}
assertSame(undefined, new Function('//')());
assertSame(42, new Function('return /* /* */ 42;')());
assertThrows(() => new Function('return 1; /* unfinished'), SyntaxError);
assertThrows(() => new Function('return 1; /* unfinished **'), SyntaxError);
