/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * Inferred class names must be installed before members and decorators are evaluated.
 *
 * @option ecmascript-version=staging
 */

load('assert.js');

for (const key of ['inferred', Symbol('inferred')]) {
    const expectedName = typeof key === 'symbol' ? '[inferred]' : key;
    const Method = {
        [key]: class {
            static name() { return 42; }
            static observedName = this.name;
        }
    }[key];
    assertSame('function', typeof Method.name);
    assertSame(42, Method.name());
    assertSame(Method.name, Method.observedName);

    const Getter = {
        [key]: class {
            static get name() { return 43; }
            static observedName = this.name;
        }
    }[key];
    assertSame(43, Getter.name);
    assertSame(43, Getter.observedName);
    assertSame('function', typeof Object.getOwnPropertyDescriptor(Getter, 'name').get);

    let assignedName;
    const Setter = {
        [key]: class {
            static set name(value) { assignedName = value; }
        }
    }[key];
    assertSame(undefined, Setter.name);
    Setter.name = 44;
    assertSame(44, assignedName);

    class Holder {
        [key] = class { static name() { return 45; } };
        static [key] = class { static get name() { return 46; } };
    }
    assertSame(45, new Holder()[key].name());
    assertSame(46, Holder[key].name);

    let decoratorCalls = 0;
    // The inferred name is already visible to decorators. Freezing here prevents
    // the subsequent definition of Symbol.metadata on the final constructor.
    let frozenEarly;
    function freezeEarly(constructor) {
        decoratorCalls++;
        assertSame(expectedName, constructor.name);
        frozenEarly = Object.freeze(constructor);
    }
    assertThrows(() => ({ [key]: @freezeEarly class {} }), TypeError);
    assertSame(expectedName, frozenEarly.name);
    assertTrue(Object.isFrozen(frozenEarly));
    assertFalse(Object.hasOwn(frozenEarly, Symbol.metadata));

    function freeze(constructor, context) {
        decoratorCalls++;
        assertSame(expectedName, constructor.name);
        context.addInitializer(function() {
            assertSame(context.metadata, this[Symbol.metadata]);
            Object.freeze(this);
        });
    }
    const Frozen = { [key]: @freeze class {} }[key];
    assertSame(expectedName, Frozen.name);
    assertTrue(Object.isFrozen(Frozen));

    function replace(constructor) {
        decoratorCalls++;
        assertSame(expectedName, constructor.name);
        return class Replacement {};
    }
    const Replaced = { [key]: @replace class {} }[key];
    assertSame('Replacement', Replaced.name);
    assertSame(3, decoratorCalls);
}
