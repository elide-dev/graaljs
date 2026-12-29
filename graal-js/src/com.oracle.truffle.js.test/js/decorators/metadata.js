/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option ecmascript-version=staging
 */

load('../assert.js');

const key = Symbol.metadata;
assertSame('symbol', typeof key);
assertSame('Symbol.metadata', key.description);
assertSame(undefined, Symbol.keyFor(key));
assertFalse(key === Symbol.for('Symbol.metadata'));
for (const [target, name, expected] of [[Symbol, 'metadata', key], [Function.prototype, key, null]]) {
    const d = Object.getOwnPropertyDescriptor(target, name);
    assertSame(expected, d.value);
    assertFalse(d.enumerable);
    assertFalse(d.writable);
    assertFalse(d.configurable);
}

const events = [];
const parent = Object.create(null);
class Base {
    static get [key]() {
        assertSame(Base, this);
        events.push('get metadata');
        return parent;
    }
}
class Plain extends Base {}
assertFalse(Object.hasOwn(Plain, key));
assertSame(0, events.length);

let shared;
function element(value, context) {
    events.push(context.kind);
    shared = context.metadata;
    assertSame(parent, Object.getPrototypeOf(shared));
    context.metadata = null;
    context.addInitializer(function() {
        events.push('method init');
        assertSame(shared, this[key]);
    });
}
let original;
let replacement;
function decorate(value, context) {
    events.push(context.kind);
    assertSame(shared, context.metadata);
    assertFalse(Object.hasOwn(value, key));
    context.addInitializer(function() {
        events.push('class init');
        assertSame(replacement, this);
        assertSame(shared, this[key]);
    });
    original = value;
    replacement = new Proxy(class extends value {}, {
        defineProperty(target, name, desc) {
            if (name === key) {
                events.push('define metadata');
                assertSame(shared, desc.value);
                assertTrue(desc.writable);
                assertTrue(desc.configurable);
                assertFalse(desc.enumerable);
            }
            return Reflect.defineProperty(target, name, desc);
        }
    });
    return replacement;
}
@decorate
class Derived extends Base {
    @element static [events.push('key')]() {}
    static {
        events.push('static block');
        assertSame(shared, this[key]);
    }
}
assertSameContent(['key', 'get metadata', 'method', 'class', 'define metadata', 'method init', 'static block', 'class init'], events);
assertSame(replacement, Derived);
assertSame(shared, Derived[key]);
assertFalse(Object.hasOwn(original, key));

function noop() {}
@noop class Simple {}
assertSame(null, Object.getPrototypeOf(Simple[key]));
@noop class NullBase extends null {}
assertSame(null, Object.getPrototypeOf(NullBase[key]));

function* suspended() {
    return class extends Base {
        @element static [yield 'pause']() {}
    };
}
events.length = 0;
const iterator = suspended();
assertSame('pause', iterator.next().value);
assertSame(0, events.length);
const resumed = iterator.next('method').value;
assertSameContent(['get metadata', 'method', 'method init'], events);
assertSame(shared, resumed[key]);

// A failure to read metadata prevents all decorator calls and initializers.
events.length = 0;
class Throwing {
    static get [key]() {
        events.push('throw');
        throw new RangeError();
    }
}
assertThrows(() => {
    @decorate class Bad extends Throwing {
        @element static [events.push('key')]() {}
        static { events.push('unexpected'); }
    }
}, RangeError);
assertSameContent(['key', 'throw'], events);

class Invalid {
    static get [key]() { return 42; }
}
assertThrows(() => {
    @noop class Bad extends Invalid {}
}, TypeError);

// Defining metadata on the final class can fail before any initializer runs.
events.length = 0;
function freeze(value, context) {
    context.addInitializer(() => events.push('class initializer'));
    return Object.preventExtensions(class {});
}
assertThrows(() => {
    @freeze class Bad extends Base {
        @element static method() {}
        static { events.push('static block'); }
    }
}, TypeError);
assertSameContent(['get metadata', 'method'], events);
