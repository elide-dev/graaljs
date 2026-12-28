/*
 * Copyright (c) 2020, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * Tests of CallSite built-ins.
 * 
 * @option v8-compat
 */

load('assert.js');

function receiverChecks(callSite) {
    for (var illegalReceiver of [42, null, undefined, {}]) {
        assertThrows(() => callSite.isToplevel.call(illegalReceiver), TypeError);
        assertThrows(() => callSite.getFileName.call(illegalReceiver), TypeError);
        assertThrows(() => callSite.getLineNumber.call(illegalReceiver), TypeError);
    }
}

function check() {
    var oldPrepareStackTrace = Error.prepareStackTrace;
    Error.prepareStackTrace = (e, stack) => stack;
    var stack = new Error().stack;
    Error.prepareStackTrace = oldPrepareStackTrace;

    var callSite = stack[0];
    assertTrue(callSite.isToplevel());
    assertSame(globalThis, callSite.getThis());
    assertSame('global', callSite.getTypeName());
    receiverChecks(callSite);

    var constructor = Object.getPrototypeOf(callSite).constructor;
    assertSame('CallSite', constructor.name);
    assertSame(0, constructor.length);
    assertSame(undefined, constructor());
}

function checkStrict(thiz) {
    "use strict";
    var oldPrepareStackTrace = Error.prepareStackTrace;
    Error.prepareStackTrace = (e, stack) => stack;
    var stack = new Error().stack;
    Error.prepareStackTrace = oldPrepareStackTrace;

    var callSite = stack[0];
    assertTrue(callSite.isToplevel());
    assertSame(undefined, callSite.getThis());
    assertSame((thiz === globalThis) ? 'global' : null, callSite.getTypeName());
    receiverChecks(callSite);
}

for (let thiz of [undefined, null, globalThis]) {
    check.call(thiz);
    checkStrict.call(thiz, thiz);
}

// Ordinary stacks can be read before the realm needs its first structured stack.
function freshSites() {
    return loadWithNewGlobal({
        name: "structured.js",
        script: `
            if (typeof new Error().stack !== "string") throw Error("stack");
            Error.prepareStackTrace = (_, frames) => frames;
            [new Error().stack[0], new Error().stack[0]];
        `
    });
}
const [first, second] = freshSites();
const proto = Object.getPrototypeOf(first);
assertTrue(first !== second);
assertSame(proto, Object.getPrototypeOf(second));
assertSame(proto, proto.constructor.prototype);
assertSame("CallSite", proto.constructor.name);
assertSame("structured.js", first.getFileName());
proto.marker = 42;
const [other] = freshSites();
assertTrue(proto !== Object.getPrototypeOf(other));
assertTrue(first.constructor !== other.constructor);
assertSame(undefined, other.marker);
assertSame(42, second.marker);
