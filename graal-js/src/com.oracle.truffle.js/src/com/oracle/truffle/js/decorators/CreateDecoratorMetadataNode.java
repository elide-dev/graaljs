/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */
package com.oracle.truffle.js.decorators;

import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.access.CreateObjectNode;
import com.oracle.truffle.js.nodes.access.PropertyGetNode;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.Symbol;
import com.oracle.truffle.js.runtime.objects.JSAttributes;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.Null;
import com.oracle.truffle.js.runtime.objects.PropertyDescriptor;
import com.oracle.truffle.js.runtime.objects.Undefined;

/** One ordinary metadata object per evaluation, shared by all decorators of the class. */
public final class CreateDecoratorMetadataNode extends JavaScriptBaseNode {
    @Child private PropertyGetNode getParentMetadata;
    @Child private CreateObjectNode.CreateObjectWithPrototypeNode createObject;

    private CreateDecoratorMetadataNode(JSContext context) {
        this.getParentMetadata = PropertyGetNode.create(Symbol.SYMBOL_METADATA, false, context);
        this.createObject = CreateObjectNode.createOrdinaryWithPrototype(context);
    }

    @NeverDefault
    public static CreateDecoratorMetadataNode create(JSContext context) {
        return new CreateDecoratorMetadataNode(context);
    }

    public JSObject execute(Object constructorParent) {
        // A user-defined getter or proxy can observe this read. Only do it after evaluating
        // all computed keys and decorator expressions, before applying the first decorator.
        Object parent = constructorParent == Null.instance ? Null.instance : getParentMetadata.getValue(constructorParent);
        if (parent == Undefined.instance) {
            parent = Null.instance;
        } else if (parent != Null.instance && !JSRuntime.isObject(parent)) {
            throw Errors.createTypeErrorInvalidPrototype(parent);
        }
        return createObject.execute(parent);
    }

    public static void define(Object constructor, JSObject metadata) {
        // A replacement constructor may be a proxy or non-extensible. Define an own property
        // even when the parent has an inherited non-writable property.
        if (!(constructor instanceof JSObject target)) {
            throw Errors.createTypeErrorNotAnObject(constructor);
        }
        JSRuntime.definePropertyOrThrow(target, Symbol.SYMBOL_METADATA, PropertyDescriptor.createData(metadata, JSAttributes.configurableNotEnumerableWritable()));
    }
}
