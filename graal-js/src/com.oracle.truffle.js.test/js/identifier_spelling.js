/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

// Same length and endpoints must not conflate different identifiers.
const foo = 10;
const fmo = 20;
const fooBar = 1;
const foobar = 2;
assertSame(31, foo + fmo + fooBar);
assertSame(32, fmo + foo + foobar);
assertSame(40, foo + fmo + foo);

// The same identifier can have several spellings, including non-BMP code points.
const π = 3;
const 𐐀 = 7;
assertSame(6, π + \u03c0);
assertSame(14, \u{10400} + 𐐀);
assertSame(20, \u0066oo + foo);
assertThrows(() => new Function('let a, \\u0061;'), SyntaxError);
assertThrows(() => new Function('let \\u0069f;'), SyntaxError);
assertThrows(() => new Function('let \\u{110000};'), SyntaxError);

class Fields {
    #foo = foo;
    #fmo = fmo;
    total() {
        return this.#\u0066oo + this.#fmo + this.#foo;
    }
}
assertSame(40, new Fields().total());
assertSame('10 20 10', `${foo} ${fmo} ${\u0066oo}`);
assertSame(3, new Function('let foo = 1, fmo = 2; return foo + fmo;')());

// Short function bodies use the same identifier decoding without a spelling cache.
for (const padding of ['', ' '.repeat(128)]) {
    assertSame(42, new Function('x', padding + 'return \\u0078;')(42));
    assertThrows(() => new Function(padding + 'let \\u0069f;'), SyntaxError);
}

// Alternate ordinary character runs, surrogate pairs and escapes in the same token.
const identifier = 'foo𐐀barΩbaz';
const escaped = 'foo\\u{10400}bar\\u03a9baz';
assertSame(17, new Function(identifier, 'return ' + escaped)(17));
assertSame(19, new Function(escaped, 'return ' + identifier)(19));
assertThrows(() => new Function('let prefix\\u0020suffix;'), SyntaxError);
assertThrows(() => new Function('let prefix\ud800;'), SyntaxError);
