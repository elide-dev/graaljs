/*
 * Copyright (c) 2027, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('../assert.js');

// A trimmed package may omit Turkish formatting bundles but retain global rules.
for (const service of [Intl.DateTimeFormat, Intl.NumberFormat, Intl.PluralRules, Intl.Segmenter]) {
    for (const options of [undefined, {localeMatcher: 'lookup'}]) {
        const requested = ['tr-u-nu-latn', 'es', 'zh-TW'];
        const supported = service.supportedLocalesOf(requested, options);
        const hasTurkish = supported[0] === requested[0];
        if (service === Intl.PluralRules || service === Intl.Segmenter) {
            assertTrue(hasTurkish);
        }
        assertSame(hasTurkish ? requested.join() : 'es,zh-TW', supported.join());
        const resolved = new service(requested, options).resolvedOptions().locale;
        assertSame(hasTurkish ? 'tr' : 'es', resolved.split('-u-')[0]);
    }
}
assertSame('İ', 'i'.toLocaleUpperCase('tr'));
