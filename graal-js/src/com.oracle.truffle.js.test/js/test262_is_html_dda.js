/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option test262-mode
 */

load("assert.js");

const dda = $262.IsHTMLDDA;
assertFalse(Boolean(dda));
assertFalse(!!dda);
assertSame("undefined", typeof dda);
assertTrue(dda == null && undefined == dda);
assertTrue(dda !== undefined && dda !== null);
assertSame(dda, dda ?? 42);
assertSame(null, dda?.());
assertSame(null, dda(""));
assertSame("function", typeof new Proxy(dda, {}));
assertTrue(!!new Proxy(dda, {}));
assertTrue(dda !== $262.createRealm().IsHTMLDDA);
