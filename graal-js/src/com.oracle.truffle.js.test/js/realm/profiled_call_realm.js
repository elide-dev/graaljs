/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * A previously local call or continuation can cross realms even with an unchanged target.
 *
 * @option v8-realm-builtin=true
 * @option testV8-mode
 * @option unhandled-rejections=throw
 */

load('../assert.js');

const parentPrototype = Object.prototype;
const child = Realm.createAllowCrossRealmAccess();
const foreign = Realm.global(child);

function handler(value) {
    if (value === null) {
        throw new TypeError();
    }
    return {};
}

function* items() {
    yield {};
    null.property;
}

let done = false;
(async function () {
    // An idle child should not require a transition at any of these call sites.
    // Reach the last compilation tier before the first cross-realm call.
    for (let i = 0; i < 32768; i++) {
        const item = items().next();
        const result = await Promise.resolve(item.value).then(handler);
        assertSame(Object.prototype, Object.getPrototypeOf(result));
    }

    // Invoke the same reaction handler from the child, first taking its exceptional exit.
    try {
        await foreign.Promise.resolve(null).then(handler);
        fail('Expected rejection');
    } catch (error) {
        assertSame(TypeError.prototype, Object.getPrototypeOf(error));
    }
    // Realm.current() tracks V8 evaluations separately. Check the active intrinsic too.
    assertSame(parentPrototype, Object.getPrototypeOf({}));
    for (const root of [foreign, globalThis, foreign]) {
        const pending = root.Promise.resolve(1).then(handler);
        assertSame(root.Promise.prototype, Object.getPrototypeOf(pending));
        assertSame(parentPrototype, Object.getPrototypeOf(await pending));
        assertSame(parentPrototype, Object.getPrototypeOf({}));
        assertSame(0, Realm.current());
    }

    // Borrow the child's next method to resume the very same generator target.
    const next = Realm.eval(child, '(function* () {})().next');
    const iterator = items();
    const first = next.call(iterator);
    assertSame(Object.prototype, Object.getPrototypeOf(first.value));
    assertThrows(() => next.call(iterator), TypeError);
    assertSame(parentPrototype, Object.getPrototypeOf({}));
    const last = next.call(iterator);
    assertTrue(last.done);
    assertSame(foreign.Object.prototype, Object.getPrototypeOf(last));
    assertSame(0, Realm.current());
    done = true;
})();

TestV8.runMicrotasks();
assertTrue(done);
assertSame(0, Realm.current());
