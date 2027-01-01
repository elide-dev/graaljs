/*
 * Copyright (c) 2027, Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option stack-trace-api=true
 */

load("./assert.js");

Error.prepareStackTrace = (_, frames) => frames;
const receiver = {
    capture() {
        return new Error("capture");
    },
    strictCapture() {
        "use strict";
        return new Error("strict");
    }
};

for (const count of [0, 1, 2, 256, 1024]) {
    const values = Array(count).fill({});
    const frame = receiver.capture(...values).stack[0];
    assertSame(receiver, frame.getThis());
    assertSame(receiver.capture, frame.getFunction());
    const strict = receiver.strictCapture(...values).stack[0];
    assertSame(undefined, strict.getThis());
    assertSame(undefined, strict.getFunction());
}
