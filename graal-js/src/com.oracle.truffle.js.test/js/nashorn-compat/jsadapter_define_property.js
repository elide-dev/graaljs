/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * JSAdapter forwards a missing descriptor value as JavaScript undefined.
 *
 * @option nashorn-compat=true
 * @option ecmascript-version=2015
 */

load('../assert.js');

const writes = [];
const adapter = new JSAdapter({
    __put__(key, value) {
        writes.push(key, value);
    }
});
Object.defineProperty(adapter, 'empty', {});
Object.defineProperty(adapter, 'explicit', {value: null});
assertSameContent(['empty', undefined, 'explicit', null], writes);
