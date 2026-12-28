/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

// Reusing a body must not suppress formal parameter checks or combined early errors.
const strictBody = '"use strict"; return arguments.length;';
assertSame(1, Function('x', strictBody)(0));
assertThrows(() => Function('x,x', strictBody), SyntaxError);
assertThrows(() => Function('x = 0', strictBody), SyntaxError);
assertThrows(() => Function('/*', strictBody), SyntaxError);
const lexicalBody = 'let y = 1; return y;';
assertSame(1, Function('x', lexicalBody)());
assertThrows(() => Function('y', lexicalBody), SyntaxError);
assertSame(1, Function('z', lexicalBody)());
assertSame(2, Function('z', 'let y = 2; return y;')());
for (let i = 0; i < 2; i++) {
    assertThrows(() => Function('p' + i, 'return 1; } /*'), SyntaxError);
}

// The same text has different grammar in each kind of function.
const Generator = (function*() {}).constructor;
const AsyncFunction = (async function() {}).constructor;
const AsyncGenerator = (async function*() {}).constructor;
assertSame(1, Generator('x', 'yield 1;')().next().value);
assertThrows(() => Function('x', 'yield 1;'), SyntaxError);
AsyncGenerator('x', 'yield await 1;');
assertThrows(() => Generator('x', 'yield await 1;'), SyntaxError);
AsyncFunction('x', 'await 1;');
assertThrows(() => Function('x', 'await 1;'), SyntaxError);
assertSame('function anonymous(a,b\n) {\nreturn a + b; // source\n}', Function('a', 'b', 'return a + b; // source').toString());

// A one-use parse may be collected between calls. Reusing the script must still
// create fresh functions, with the correct source, prototype and captured state.
function make(i) {
    return Function('x', 'return () => x + ' + i + ';');
}
const retained = make(1);
const closure = retained(41);
for (let i = 2; i < 20; i++) {
    assertSame(42 + i, make(i)(42)());
}
java.lang.System.gc();
for (let i = 1; i < 20; i++) {
    const a = make(i);
    const b = make(i);
    assertTrue(a !== b && a.prototype !== b.prototype);
    assertSame(a.toString(), b.toString());
    assertSame(i + 7, a(7)());
    assertSame(i + 8, b(8)());
}
assertSame(42, closure());
assertSame(42, retained(41)());
