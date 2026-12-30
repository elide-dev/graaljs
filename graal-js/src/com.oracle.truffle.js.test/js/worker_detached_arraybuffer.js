/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * Licensed under the Universal Permissive License v 1.0 as shown at http://oss.oracle.com/licenses/upl.
 */

/**
 * @option worker
 */

load("assert.js");

const worker = new Worker("onmessage = event => postMessage(event.data.byteLength);", {type: "string"});
try {
    const buffer = new ArrayBuffer(4);
    worker.postMessage(buffer, [buffer]);
    assertSame(4, worker.getMessage());
    assertSame(0, buffer.byteLength);
    assertThrows(() => worker.postMessage(buffer), Error, "could not be cloned");
    assertThrows(() => worker.postMessage(0, [buffer]), Error, "could not be cloned");
} finally {
    worker.terminate();
}
