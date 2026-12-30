/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */
package com.oracle.truffle.js.nodes.unary;

import java.util.Set;

import com.oracle.js.parser.ir.TypeHint;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.nodes.JavaScriptNode;
import com.oracle.truffle.js.runtime.BigInt;
import com.oracle.truffle.js.runtime.JSRuntime;

/** Guard an already evaluated value. A miss retires only this site and never repeats the operand. */
public final class TypeHintNode extends JSUnaryNode {
    private final TypeHint hint;
    @CompilationFinal private boolean disabled;

    public TypeHintNode(JavaScriptNode operand, TypeHint hint) {
        super(operand);
        assert hint != TypeHint.NONE;
        this.hint = hint;
    }

    @Override
    public Object execute(VirtualFrame frame) {
        Object value = getRequiredOperand().execute(frame);
        if (!disabled && !matches(hint.ordinal(), value)) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
            disabled = true;
        }
        return value;
    }

    // The bytecode interpreter encodes the prediction as an integer constant operand.
    public static boolean matches(int prediction, Object value) {
        CompilerAsserts.partialEvaluationConstant(prediction);
        if (prediction == TypeHint.NUMBER.ordinal()) {
            return JSRuntime.isNumber(value);
        } else if (prediction == TypeHint.STRING.ordinal()) {
            return value instanceof TruffleString;
        } else if (prediction == TypeHint.BOOLEAN.ordinal()) {
            return value instanceof Boolean;
        } else {
            assert prediction == TypeHint.BIGINT.ordinal();
            return value instanceof BigInt;
        }
    }

    @Override
    protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
        return new TypeHintNode(cloneUninitialized(getRequiredOperand(), materializedTags), hint);
    }
}
