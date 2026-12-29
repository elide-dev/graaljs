/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */
load("assert.js");

assertSame(this, (() => (() => eval("this"))())());
assertSame(this, (a => (b => ((c, d) => eval("this"))())())());
assertSame(this, (() => ((...rest) => eval("this"))())());
assertSame(this, (() => ((thiz = eval("this")) => thiz)())());

function readOuter() {
    return (() => eval("arguments[0] + 2"))();
}
assertSame(42, readOuter(40));

function nested() {
    "use strict";
    return (() => (x => eval("arguments.length + arguments[1]"))(99))();
}
assertSame(42, nested(1, 40));

function inParameter(value = (() => eval("arguments.length"))()) {
    return value;
}
assertSame(2, inParameter(undefined, 42));

function shadowed(arguments) {
    return (() => eval("arguments"))();
}
assertSame(42, shadowed(42));

true;
