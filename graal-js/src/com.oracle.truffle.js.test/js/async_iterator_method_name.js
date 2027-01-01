/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option async-iterator-helpers=true
 */
load("./assert.js");

const method = AsyncIterator.prototype[Symbol.asyncIterator];
const name = Object.getOwnPropertyDescriptor(method, "name");
assertSame("[Symbol.asyncIterator]", name.value);
assertTrue(name.configurable);
assertFalse(name.enumerable);
assertFalse(name.writable);
assertSame(0, method.length);
const receiver = {};
assertSame(receiver, method.call(receiver));
assertSame("[Symbol.iterator]", Iterator.prototype[Symbol.iterator].name);
