/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

load('assert.js');

const keys = [];
function key(name) {
    keys.push(name);
    return name;
}

assertThrows(() => class {
    static [key('prototype')]() {}
    static [key('later')]() {}
}, TypeError);
assertSameContent(['prototype'], keys);

keys.length = 0;
assertThrows(() => class {
    static get [key('prototype')]() {}
    [key('later')]() {}
}, TypeError);
assertSameContent(['prototype'], keys);

// Static fields are initialized after the computed keys have been evaluated.
keys.length = 0;
assertThrows(() => class {
    static [key('prototype')];
    [key('later')]() {}
}, TypeError);
assertSameContent(['prototype', 'later'], keys);
