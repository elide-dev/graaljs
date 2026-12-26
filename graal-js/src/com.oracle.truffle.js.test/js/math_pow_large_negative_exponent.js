/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load("./assert.js");

for (const pow of [Math.pow, (base, exponent) => base ** exponent]) {
    for (const e of [-(2 ** 52), -(2 ** 52 - 0.5), -(2 ** 51 + 0.5), -(2 ** 51), -Infinity]) {
        assertSame(Infinity, pow(-0, e));
        assertSame(0, pow(-Infinity, e));
    }
    for (const e of [-(2 ** 52 + 1), -(2 ** 52 - 1), -(2 ** 51 + 1), -1]) {
        assertSame(-Infinity, pow(-0, e));
        assertSame(-0, pow(-Infinity, e));
        assertSame(Infinity, pow(0, e));
    }
}
