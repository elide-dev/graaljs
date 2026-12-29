/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */
package com.oracle.truffle.js.test.runtime;

import static com.oracle.truffle.js.lang.JavaScriptLanguage.ID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.graalvm.polyglot.Context;
import org.junit.Test;

import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.test.JSTest;

public class IndexStringsTest {
    @Test
    public void reuseAcrossConversions() throws TruffleString.NumberFormatException {
        TruffleString.FromLongNode node = TruffleString.FromLongNode.create();
        for (int i = 0; i < 256; i++) {
            TruffleString value = Strings.fromInt(i);
            assertSame(value, Strings.fromLong(i));
            assertSame(value, Strings.fromLong(node, i));
            assertEquals(i, Strings.parseLong(value));
            assertEquals(Integer.toString(i), Strings.toJavaString(value));
        }
    }

    @Test
    public void checkRangeBeforeNarrowing() throws TruffleString.NumberFormatException {
        TruffleString.FromLongNode node = TruffleString.FromLongNode.create();
        for (long value : new long[]{-1, 256, Integer.MIN_VALUE, Integer.MAX_VALUE, 1L << 32, (1L << 32) + 15, -(1L << 32) + 255, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertEquals(Long.toString(value), Strings.toJavaString(Strings.fromLong(node, value)));
            assertEquals(value, Strings.parseLong(Strings.fromLong(value)));
        }
    }

    @Test
    public void observableKeys() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(ID, """
                            (() => {
                                const values = Array.from({length: 258}, (_, i) => i);
                                const keys = Object.keys(values);
                                let replaces = 0, revives = 0;
                                function check(key, value) {
                                    if (key !== '' && (typeof key !== 'string' || key !== String(value) || key !== keys[value])) {
                                        throw Error('unexpected index key ' + key);
                                    }
                                    return value;
                                }
                                const json = JSON.stringify(values, (k, v) => { replaces++; return check(k, v); });
                                JSON.parse(json, (k, v) => { revives++; return check(k, v); });
                                const proxy = new Proxy({}, {get: (_, k) => k});
                                return replaces === 259 && revives === 259 && proxy[-0] === '0' && proxy[-1] === '-1' &&
                                    proxy[255] === '255' && proxy[256] === '256' && proxy[4294967311] === '4294967311' &&
                                    Object(proxy[15]) !== Object(proxy[15]);
                            })()
                            """).asBoolean());
        }
    }
}
