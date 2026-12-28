/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

for (const decode of [decodeURI, decodeURIComponent]) {
    // Shortest and longest encodings at each width, including both sides of the surrogate range.
    assertSame('\0\x7f\x80\u07ff\u0800\ud7ff\ue000\uffff\u{10000}\u{10ffff}',
        decode('%00%7f%C2%80%DF%BF%E0%A0%80%ED%9F%BF%EE%80%80%EF%BF%BF%F0%90%80%80%f4%8f%bf%bf'));
    assertSame('\ud800π\udc00', decode('\ud800π\udc00'));
    assertSame('a\ud800é-π-\u{1f600}\udc00z', decode('a\ud800%c3%a9-π-%f0%9F%98%80\udc00z'));
    assertSame('%20+', decode('%2520+'));

    for (const invalid of [
        '%', '%A', '%XZ', '%80', '%BF', '%F8%80%80%80%80', '%FF',
        '%C2', '%E2%82', '%F0%90%80', '%C2x80', '%E2%82%ZZ', '%E2%41%AC', '%F0%90%80%C0',
        '%C0%80', '%C1%BF', '%E0%9F%BF', '%F0%8F%BF%BF',
        '%ED%A0%80', '%ED%BF%BF', '%F4%90%80%80', '%F5%80%80%80'
    ]) {
        assertThrows(() => decode('x%41' + invalid), URIError);
    }
}

const reserved = '%3b%2F%3f%3A%40%26%3d%2b%24%2C%23';
assertSame(reserved, decodeURI(reserved));
assertSame(';/?:@&=+$,#', decodeURIComponent(reserved));
