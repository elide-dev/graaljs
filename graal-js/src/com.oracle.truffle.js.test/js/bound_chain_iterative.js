/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

load("./assert.js");

function target(...args) {
    return [this, args, new.target];
}
function alternate() {}
const receiver = {};
let bound = target.bind(receiver, 1);
const inner = bound;
for (let i = 0; i < 2000; i++) {
    bound = i === 1000 ? bound.bind({}, 2) : bound.bind({});
}
const [self, args, nt] = bound(3);
assertSame(receiver, self);
assertSameContent([1, 2, 3], args);
assertSame(undefined, nt);
assertSame(target, new bound(3)[2]);
for (const newTarget of [bound, inner, alternate]) {
    const result = Reflect.construct(bound, [3], newTarget);
    assertSameContent([1, 2, 3], result[1]);
    assertSame(newTarget === alternate ? alternate : target, result[2]);
    assertSame(result[2].prototype, Object.getPrototypeOf(result[0]));
}

let proxy = new Proxy(target, {construct(fn, params, newTarget) { return [newTarget, params]; }});
for (let i = 0; i < 100; i++) {
    proxy = proxy.bind(null, i);
}
const result = Reflect.construct(proxy, [100], alternate);
assertSame(alternate, result[0]);
assertSameContent(Array.from({length: 101}, (_, i) => i), result[1]);

function C() {}
const instance = new C();
let chain = C;
for (let i = 0; i < 2000; i++) {
    chain = chain.bind(null);
    if (i % 2 === 0) {
        Object.defineProperty(chain, Symbol.hasInstance, {value: undefined});
    }
}
assertTrue(instance instanceof chain);
assertFalse({} instanceof chain);

let lookups = 0;
const custom = C.bind(null);
Object.defineProperty(custom, Symbol.hasInstance, {
    get() {
        lookups++;
        return function (value) { return this === custom && value === 42; };
    }
});
assertTrue(42 instanceof custom.bind(null).bind(null));
assertSame(1, lookups);
