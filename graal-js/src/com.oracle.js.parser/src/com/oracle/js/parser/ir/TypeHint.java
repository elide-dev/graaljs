/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */
package com.oracle.js.parser.ir;

/**
 * Optional frontend prediction about a single value. A consumer must guard it at runtime.
 * Ordinals are also used by the bytecode builder, so keep existing entries in order.
 */
public enum TypeHint {
    NONE, NUMBER, STRING, BOOLEAN, BIGINT;

    private static final TypeHint[] VALUES = values();

    static TypeHint decode(int id) {
        return VALUES[id];
    }
}
