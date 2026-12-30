/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.js.nodes.function;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.Lock;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.HostCompilerDirectives.InliningCutoff;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.InstrumentableNode;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnknownKeyException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.profiles.BranchProfile;
import com.oracle.truffle.api.profiles.ValueProfile;
import com.oracle.truffle.api.source.SourceSection;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.api.utilities.TruffleWeakReference;
import com.oracle.truffle.js.nodes.JSGuards;
import com.oracle.truffle.js.nodes.JSNodeUtil;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.JavaScriptNode;
import com.oracle.truffle.js.nodes.access.JSConstantNode.JSConstantUndefinedNode;
import com.oracle.truffle.js.nodes.access.JSProxyCallNode;
import com.oracle.truffle.js.nodes.access.JSTargetableNode;
import com.oracle.truffle.js.nodes.access.OptionalChainNode.OptionalTargetableNode;
import com.oracle.truffle.js.nodes.access.OptionalChainNode.ShortCircuitException;
import com.oracle.truffle.js.nodes.access.OptionalChainNode.ShortCircuitTargetableNode;
import com.oracle.truffle.js.nodes.access.PropertyGetNode;
import com.oracle.truffle.js.nodes.access.PropertyNode;
import com.oracle.truffle.js.nodes.access.SuperPropertyReferenceNode;
import com.oracle.truffle.js.nodes.control.ResumableNode;
import com.oracle.truffle.js.nodes.control.YieldException;
import com.oracle.truffle.js.nodes.function.JSFunctionArgumentsNode.ArgumentsState;
import com.oracle.truffle.js.nodes.instrumentation.JSInputGeneratingNodeWrapper;
import com.oracle.truffle.js.nodes.instrumentation.JSMaterializedInvokeTargetableNode;
import com.oracle.truffle.js.nodes.instrumentation.JSTags;
import com.oracle.truffle.js.nodes.instrumentation.JSTags.FunctionCallTag;
import com.oracle.truffle.js.nodes.instrumentation.JSTags.ReadElementTag;
import com.oracle.truffle.js.nodes.instrumentation.JSTags.ReadPropertyTag;
import com.oracle.truffle.js.nodes.instrumentation.NodeObjectDescriptor;
import com.oracle.truffle.js.nodes.interop.ExportArgumentsNode;
import com.oracle.truffle.js.nodes.interop.ForeignObjectPrototypeNode;
import com.oracle.truffle.js.nodes.interop.ImportValueNode;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSException;
import com.oracle.truffle.js.runtime.JSNoSuchMethodAdapter;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.runtime.JavaScriptFunctionCallNode;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.builtins.JSProxy;
import com.oracle.truffle.js.runtime.interop.JSInteropUtil;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.runtime.util.DebugCounter;
import com.oracle.truffle.js.runtime.util.SimpleArrayList;

public abstract class JSFunctionCallNode extends JavaScriptNode implements JavaScriptFunctionCallNode {
    private static final DebugCounter megamorphicCount = DebugCounter.create("Megamorphic call site count");

    static final byte CALL = 0;
    static final byte NEW = 1 << 0;
    static final byte NEW_TARGET = 1 << 1;

    protected final byte flags;
    @Child protected @Nullable AbstractCacheNode cacheNode;

    protected JSFunctionCallNode(byte flags) {
        this.flags = flags;
    }

    @NeverDefault
    public static JSFunctionCallNode createCall() {
        return create(false, false);
    }

    /**
     * Creates a childless named call paired with a method-mode property read. Reads that fetch the
     * actual callable, such as computed and super property reads, must use {@link #createCall()}.
     */
    @NeverDefault
    public static JSFunctionCallNode createNamedCall(TruffleString propertyKey) {
        return new ExecuteNamedCallNode(createFlags(false, false), propertyKey);
    }

    @NeverDefault
    public static JSFunctionCallNode createNew() {
        return create(true);
    }

    @NeverDefault
    public static JSFunctionCallNode createNewTarget() {
        return create(true, true);
    }

    public static JSFunctionCallNode create(boolean isNew) {
        return create(isNew, false);
    }

    public static JSFunctionCallNode create(boolean isNew, boolean isNewTarget) {
        return new ExecuteCallNode(createFlags(isNew, isNewTarget));
    }

    private static byte createFlags(boolean isNew, boolean isNewTarget) {
        return (isNewTarget ? NEW_TARGET : (isNew ? NEW : CALL));
    }

    public static JSFunctionCallNode createCall(JavaScriptNode function, @Nullable JavaScriptNode target, JavaScriptNode[] arguments, boolean isNew, boolean isNewTarget) {
        byte flags = createFlags(isNew, isNewTarget);
        boolean spread = hasSpreadArgument(arguments);
        if (spread) {
            return new CallSpreadNode(target, function, arguments, flags);
        }
        if (arguments.length == 0) {
            return new Call0Node(target, function, flags);
        } else if (arguments.length == 1) {
            return new Call1Node(target, function, arguments[0], flags);
        }
        return new CallNNode(target, function, arguments, flags);
    }

    public static JSFunctionCallNode createInvoke(JSTargetableNode targetFunction, JavaScriptNode[] arguments, boolean isNew, boolean isNewTarget) {
        return createInvoke(null, targetFunction, arguments, createFlags(isNew, isNewTarget));
    }

    private static InvokeNode createInvoke(@Nullable JavaScriptNode target, JSTargetableNode targetFunction, JavaScriptNode[] arguments, byte flags) {
        if (hasSpreadArgument(arguments)) {
            return new InvokeSpreadNode(target, targetFunction, arguments, flags);
        }
        if (arguments.length == 0) {
            return new Invoke0Node(target, targetFunction, flags);
        } else if (arguments.length == 1) {
            return new Invoke1Node(target, targetFunction, arguments[0], flags);
        }
        return new InvokeNNode(target, targetFunction, arguments, flags);
    }

    @NeverDefault
    public static JSFunctionCallNode getUncachedCall() {
        return Uncached.CALL;
    }

    @NeverDefault
    public static JSFunctionCallNode getUncachedNew() {
        return Uncached.NEW;
    }

    static boolean isNewTarget(byte flags) {
        return (flags & NEW_TARGET) != 0;
    }

    static boolean isNew(byte flags) {
        return (flags & NEW) != 0;
    }

    private static boolean hasSpreadArgument(JavaScriptNode[] arguments) {
        for (JavaScriptNode arg : arguments) {
            if (arg instanceof SpreadArgumentNode) {
                return true;
            }
        }
        return false;
    }

    public final boolean isNew() {
        return isNew(flags);
    }

    public final boolean isInvoke() {
        return this instanceof InvokeNode;
    }

    protected @Nullable Object getPropertyKey() {
        return null;
    }

    @Override
    public boolean hasTag(Class<? extends Tag> tag) {
        if (tag == FunctionCallTag.class) {
            return true;
        } else {
            return super.hasTag(tag);
        }
    }

    @Override
    public Object getNodeObject() {
        NodeObjectDescriptor descriptor = JSTags.createNodeObjectDescriptor();
        descriptor.addProperty("isNew", isNew());
        descriptor.addProperty("isInvoke", isInvoke());
        return descriptor;
    }

    @ExplodeLoop
    public Object executeCall(Object[] arguments) {
        Object function = JSArguments.getFunctionObject(arguments);
        for (AbstractCacheNode c = cacheNode; c != null; c = c.nextNode) {
            if (c.accept(function)) {
                return c.executeCall(arguments);
            }
        }
        CompilerDirectives.transferToInterpreterAndInvalidate();
        return executeAndSpecialize(arguments);
    }

    private Object executeAndSpecialize(Object[] arguments) {
        CompilerAsserts.neverPartOfCompilation();
        Object function = JSArguments.getFunctionObject(arguments);

        AbstractCacheNode c;
        Lock lock = getLock();
        lock.lock();
        try {
            AbstractCacheNode currentHead = cacheNode;
            int cachedCount = 0;
            boolean generic = false;
            c = currentHead;

            while (c != null) {
                if (c.accept(function)) {
                    break;
                }
                if (isCached(c)) {
                    assert !generic;
                    cachedCount++;
                } else {
                    generic = generic || isGeneric(c);
                }
                c = c.nextNode;
            }
            if (c == null) {
                JSContext context = getLanguage().getJSContext();
                if (cachedCount < context.getFunctionCacheLimit() && !generic) {
                    if (JSFunction.isJSFunction(function)) {
                        c = specializeDirectCall((JSFunctionObject) function, currentHead);
                    }
                }
                if (c == null) {
                    boolean hasCached = cachedCount > 0;
                    if (JSFunction.isJSFunction(function)) {
                        c = specializeGenericFunction(currentHead, hasCached);
                    } else if (JSProxy.isJSProxy(function)) {
                        c = insertAtFront(specializeProxyCall(function, context), currentHead);
                    } else if (JSGuards.isForeignObject(function)) {
                        c = specializeForeignCall(arguments, currentHead);
                    } else if (function instanceof JSNoSuchMethodAdapter) {
                        c = insertAtFront(new JSNoSuchMethodAdapterCacheNode(), currentHead);
                    } else {
                        c = insertAtFront(new GenericFallbackCacheNode(isNew(flags)), dropCachedNodes(currentHead, hasCached));
                    }
                }
                assert c.getParent() != null;
            }
        } finally {
            lock.unlock();
        }
        if (c.accept(function)) {
            return c.executeCall(arguments);
        } else {
            throw CompilerDirectives.shouldNotReachHere("Inconsistent guard.");
        }
    }

    private AbstractCacheNode specializeProxyCall(Object function, JSContext context) {
        assert JSProxy.isJSProxy(function);
        if (getParent() instanceof JSProxyCallNode) {
            // Perform an actual call to protect against proxy cycles and deep nesting.
            return new JSProxyCallCacheNode(isNew(flags), isNewTarget(flags), context);
        } else {
            return new JSProxyInlineCacheNode(isNew(flags), isNewTarget(flags), context);
        }
    }

    private static boolean isCached(AbstractCacheNode c) {
        return c instanceof JSFunctionCacheNode;
    }

    private static boolean isGeneric(AbstractCacheNode c) {
        return c instanceof GenericJSFunctionCacheNode || c instanceof GenericFallbackCacheNode;
    }

    private static boolean isUncached(AbstractCacheNode c) {
        return c instanceof JSProxyInlineCacheNode || c instanceof JSProxyCallCacheNode || c instanceof ForeignCallNode || c instanceof JSNoSuchMethodAdapterCacheNode;
    }

    private static int getCachedCount(@Nullable AbstractCacheNode head) {
        int count = 0;
        for (AbstractCacheNode c = head; c != null; c = c.nextNode) {
            if (isCached(c)) {
                count++;
            }
        }
        return count;
    }

    private AbstractCacheNode specializeDirectCall(JSFunctionObject functionObj, @Nullable AbstractCacheNode head) {
        final JSFunctionData functionData = JSFunction.getFunctionData(functionObj);
        if (JSConfig.FunctionCacheOnInstance && !functionData.getContext().isMultiContext()) {
            return specializeDirectCallInstance(functionObj, functionData, head);
        } else {
            return specializeDirectCallShared(functionObj, functionData, head);
        }
    }

    @TruffleBoundary
    private JSFunctionCacheNode specializeDirectCallInstance(JSFunctionObject functionObj, JSFunctionData functionData, @Nullable AbstractCacheNode head) {
        JSFunctionCacheNode obsoleteNode = null;
        AbstractCacheNode previousNode = null;
        for (AbstractCacheNode p = null, c = head; c != null; p = c, c = c.nextNode) {
            if (c instanceof JSFunctionCacheNode) {
                JSFunctionCacheNode current = (JSFunctionCacheNode) c;
                if (current.isInstanceCache()) {
                    if (functionData == current.getFunctionData()) {
                        obsoleteNode = current;
                        previousNode = p;
                        break;
                    }
                }
            }
        }
        if (obsoleteNode == null) {
            JSFunctionCacheNode directCall = createCallableNode(functionObj, functionData, flags, true);
            return insertAtFront(directCall, head);
        } else {
            if (JSConfig.TraceFunctionCache) {
                getRealm().getOutputWriter().printf("FUNCTION CACHE changed function instance to function data cache %s (depth=%d)\n", getEncapsulatingSourceSection(), getCachedCount(head));
            }
            JSFunctionCacheNode newNode;
            if (obsoleteNode instanceof FunctionInstanceCacheNode) {
                DirectCallNode callNode = ((FunctionInstanceCacheNode) obsoleteNode).callNode;
                if (functionData.isBound()) {
                    newNode = new BoundFunctionDataCacheNode(functionData, callNode, flags);
                } else if (functionObj instanceof JSFunctionObject.Unbound) {
                    newNode = new UnboundFunctionDataCacheNode(functionData, callNode, flags);
                } else {
                    newNode = new AnyFunctionDataCacheNode(functionData, callNode, flags);
                }
            } else {
                newNode = createCallableNode(functionObj, functionData, flags, false);
            }
            assert head != null;
            return replaceCached(newNode, head, obsoleteNode, previousNode);
        }
    }

    private JSFunctionCacheNode specializeDirectCallShared(JSFunctionObject functionObj, JSFunctionData functionData, @Nullable AbstractCacheNode head) {
        final JSFunctionCacheNode directCall = createCallableNode(functionObj, functionData, flags, false);
        return insertAtFront(directCall, head);
    }

    private AbstractCacheNode specializeGenericFunction(@Nullable AbstractCacheNode head, boolean hasCached) {
        AbstractCacheNode otherGeneric = dropCachedNodes(head, hasCached);
        AbstractCacheNode newNode = new GenericJSFunctionCacheNode(flags, otherGeneric);
        this.cacheNode = insert(newNode);
        reportPolymorphicSpecialize();
        return newNode;
    }

    private static @Nullable AbstractCacheNode dropCachedNodes(@Nullable AbstractCacheNode head, boolean hasCached) {
        if (!hasCached) {
            assert getCachedCount(head) == 0;
            return head;
        }
        AbstractCacheNode gen = null;
        for (AbstractCacheNode c = head; c != null; c = c.nextNode) {
            if (isCached(c)) {
                continue;
            }
            assert isGeneric(c) || isUncached(c);
            gen = c.withNext(gen);
        }
        return gen;
    }

    private AbstractCacheNode specializeForeignCall(Object[] arguments, @Nullable AbstractCacheNode head) {
        AbstractCacheNode newNode;
        int userArgumentCount = JSArguments.getUserArgumentCount(arguments);
        if (isNew(flags) || isNewTarget(flags)) {
            int skippedArgs = isNewTarget(flags) ? 1 : 0;
            newNode = new ForeignInstantiateNode(skippedArgs, userArgumentCount - skippedArgs);
        } else if (getPropertyKey() instanceof TruffleString propertyName) {
            // Named calls may switch between foreign receivers and JS receivers with foreign
            // methods.
            newNode = new ForeignInvokeNode(propertyName, userArgumentCount);
        } else {
            newNode = new ForeignExecuteNode(userArgumentCount);
        }
        return insertAtFront(newNode, head);
    }

    private <T extends AbstractCacheNode> T insertAtFront(T newNode, @Nullable AbstractCacheNode head) {
        newNode.linkNext(head);
        this.cacheNode = insert(newNode);
        return newNode;
    }

    @SuppressWarnings("unused")
    private <T extends AbstractCacheNode> T replaceCached(T newNode, AbstractCacheNode head, AbstractCacheNode obsoleteNode, @Nullable AbstractCacheNode previousNode) {
        assert previousNode == null || previousNode.nextNode == obsoleteNode;
        newNode.linkNext(obsoleteNode.nextNode);
        if (previousNode != null) {
            previousNode.adoptNext(newNode);
        } else {
            this.cacheNode = insert(newNode);
        }
        return newNode;
    }

    @Override
    public @Nullable JavaScriptNode getTarget() {
        return null;
    }

    protected final Object evaluateReceiver(VirtualFrame frame, Object target) {
        JavaScriptNode targetNode = getTarget();
        if (targetNode instanceof SuperPropertyReferenceNode) {
            return ((SuperPropertyReferenceNode) targetNode).evaluateTarget(frame);
        }
        return target;
    }

    @ExplodeLoop
    private static Object[] createCallArguments(VirtualFrame frame, Object target, Object function, JavaScriptNode[] arguments) {
        if (arguments.length == 2) {
            return JSArguments.create(target, function, arguments[0].execute(frame), arguments[1].execute(frame));
        } else if (arguments.length == 3) {
            return JSArguments.create(target, function, arguments[0].execute(frame), arguments[1].execute(frame), arguments[2].execute(frame));
        } else if (arguments.length == 4) {
            return JSArguments.create(target, function, arguments[0].execute(frame), arguments[1].execute(frame), arguments[2].execute(frame), arguments[3].execute(frame));
        }
        Object[] args = JSArguments.createInitial(target, function, arguments.length);
        CompilerAsserts.partialEvaluationConstant(arguments);
        for (int i = 0; i < arguments.length; i++) {
            assert !(arguments[i] instanceof SpreadArgumentNode);
            args[i + JSArguments.RUNTIME_ARGUMENT_COUNT] = arguments[i].execute(frame);
        }
        return args;
    }

    @ExplodeLoop
    private static Object[] createSpreadCallArguments(VirtualFrame frame, Object target, Object function, JavaScriptNode[] arguments) {
        // Append the receiver and function directly instead of allocating a temporary call frame.
        SimpleArrayList<Object> argList = SimpleArrayList.create((long) JSArguments.RUNTIME_ARGUMENT_COUNT + arguments.length + JSConfig.SpreadArgumentPlaceholderCount);
        argList.addUnchecked(target);
        argList.addUnchecked(function);
        CompilerAsserts.partialEvaluationConstant(arguments);
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i] instanceof SpreadArgumentNode) {
                ((SpreadArgumentNode) arguments[i]).executeToList(frame, argList);
            } else {
                argList.addUncached(arguments[i].execute(frame));
            }
        }
        return argList.toArray();
    }

    abstract static class CallNode extends JSFunctionCallNode {
        /**
         * May be {@code null}, the target value is {@code undefined}, then.
         */
        @Child protected @Nullable JavaScriptNode targetNode;
        @Child protected JavaScriptNode functionNode;

        protected CallNode(@Nullable JavaScriptNode targetNode, JavaScriptNode functionNode, byte flags) {
            super(flags);
            this.targetNode = targetNode;
            this.functionNode = functionNode;
        }

        @Override
        public final @Nullable JavaScriptNode getTarget() {
            return targetNode;
        }

        public final JavaScriptNode getFunction() {
            return functionNode;
        }

        protected abstract Object[] createArguments(VirtualFrame frame, Object target, Object function);

        protected abstract JavaScriptNode[] getArgumentNodes();

        protected abstract void materializeInstrumentableArguments();

        @Override
        public final Object execute(VirtualFrame frame) {
            Object target = executeTarget(frame);
            Object receiver = evaluateReceiver(frame, target);
            Object function = functionNode.execute(frame);
            // Note that the arguments must not be evaluated before the target.
            return executeCall(createArguments(frame, receiver, function));
        }

        final Object executeTarget(VirtualFrame frame) {
            if (targetNode != null) {
                return targetNode.execute(frame);
            } else {
                return Undefined.instance;
            }
        }

        @TruffleBoundary
        @Override
        public String expressionToString() {
            return Objects.toString(functionNode.expressionToString(), INTERMEDIATE_VALUE) + "(...)";
        }

        @Override
        protected @Nullable Object getPropertyKey() {
            return null;
        }

        @TruffleBoundary
        @Override
        public InstrumentableNode materializeInstrumentableNodes(Set<Class<? extends Tag>> materializedTags) {
            if (materializedTags.contains(FunctionCallTag.class)) {
                materializeInstrumentableArguments();
                if (this.hasSourceSection() && !functionNode.hasSourceSection()) {
                    transferSourceSectionAddExpressionTag(this, functionNode);
                }
                if (targetNode != null) {
                    // if we have a target, no de-sugaring needed
                    return this;
                } else {
                    JavaScriptNode materializedTargetNode = JSInputGeneratingNodeWrapper.create(JSConstantUndefinedNode.createUndefined());
                    JavaScriptNode call = createCall(cloneUninitialized(functionNode, materializedTags), materializedTargetNode, cloneUninitialized(getArgumentNodes(), materializedTags), isNew(flags),
                                    isNewTarget(flags));
                    transferSourceSectionAndTags(this, call);
                    return call;
                }
            } else {
                return this;
            }
        }
    }

    static class Call0Node extends CallNode {
        protected Call0Node(@Nullable JavaScriptNode targetNode, JavaScriptNode functionNode, byte flags) {
            super(targetNode, functionNode, flags);
        }

        @Override
        protected final Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return JSArguments.createZeroArg(target, function);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new Call0Node(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionNode, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return new JavaScriptNode[0];
        }

        @Override
        protected void materializeInstrumentableArguments() {
        }
    }

    static class Call1Node extends CallNode {
        @Child protected JavaScriptNode argument0;

        protected Call1Node(@Nullable JavaScriptNode targetNode, JavaScriptNode functionNode, JavaScriptNode argument0, byte flags) {
            super(targetNode, functionNode, flags);
            this.argument0 = argument0;
        }

        @Override
        protected final Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            Object arg0 = argument0.execute(frame);
            return JSArguments.createOneArg(target, function, arg0);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new Call1Node(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionNode, materializedTags), cloneUninitialized(argument0, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return new JavaScriptNode[]{argument0};
        }

        @Override
        protected void materializeInstrumentableArguments() {
            if (!argument0.isInstrumentable()) {
                argument0 = insert(JSInputGeneratingNodeWrapper.create(argument0));
            }
        }
    }

    static class CallNNode extends CallNode {
        @Children protected final JavaScriptNode[] arguments;

        protected CallNNode(@Nullable JavaScriptNode targetNode, JavaScriptNode functionNode, JavaScriptNode[] arguments, byte flags) {
            super(targetNode, functionNode, flags);
            this.arguments = arguments;
        }

        @Override
        protected Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return createCallArguments(frame, target, function, arguments);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new CallNNode(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionNode, materializedTags), cloneUninitialized(arguments, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return arguments;
        }

        @TruffleBoundary
        @Override
        protected void materializeInstrumentableArguments() {
            for (int i = 0; i < arguments.length; i++) {
                if (!(arguments[i] instanceof SpreadArgumentNode) && !arguments[i].isInstrumentable()) {
                    arguments[i] = insert(JSInputGeneratingNodeWrapper.create(arguments[i]));
                }
            }
        }
    }

    static class CallSpreadNode extends CallNNode implements ResumableNode.WithObjectState {

        protected CallSpreadNode(@Nullable JavaScriptNode targetNode, JavaScriptNode functionNode, JavaScriptNode[] arguments, byte flags) {
            super(targetNode, functionNode, arguments, flags);
        }

        @Override
        protected Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return createSpreadCallArguments(frame, target, function, arguments);
        }

        @Override
        public Object resume(VirtualFrame frame, int stateSlot) {
            Object state = getState(frame, stateSlot);
            if (state instanceof ArgumentsState savedArguments) {
                resetState(frame, stateSlot);
                return executeCall(JSFunctionArgumentsNode.resumeSpreadArguments(frame, arguments, savedArguments.function(), savedArguments.receiver(), JSArguments.RUNTIME_ARGUMENT_COUNT,
                                this, stateSlot, savedArguments));
            }
            Object receiver;
            if (state instanceof CallReceiverState savedReceiver) {
                resetState(frame, stateSlot);
                receiver = savedReceiver.receiver();
            } else {
                receiver = evaluateReceiver(frame, executeTarget(frame));
            }
            Object function;
            try {
                function = functionNode.execute(frame);
            } catch (YieldException e) {
                setState(frame, stateSlot, new CallReceiverState(receiver));
                throw e;
            }
            return executeCall(JSFunctionArgumentsNode.resumeSpreadArguments(frame, arguments, function, receiver, JSArguments.RUNTIME_ARGUMENT_COUNT, this, stateSlot, null));
        }

        private record CallReceiverState(Object receiver) {
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new CallSpreadNode(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionNode, materializedTags), cloneUninitialized(arguments, materializedTags), flags);
        }
    }

    /**
     * The target of {@link #functionTargetNode} also serves as the this argument of the call. If
     * {@code true}, target not only serves as the this argument of the call, but also the target
     * object for the member expression that retrieves the function.
     */
    public abstract static class InvokeNode extends JSFunctionCallNode implements ResumableNode.WithObjectState {
        @Child protected @Nullable JavaScriptNode targetNode;
        @Child protected JSTargetableNode functionTargetNode;

        protected InvokeNode(@Nullable JavaScriptNode targetNode, JSTargetableNode functionTargetNode, byte flags) {
            super(flags);
            this.targetNode = targetNode;
            this.functionTargetNode = functionTargetNode;
        }

        @Override
        public final JavaScriptNode getTarget() {
            if (targetNode != null) {
                return targetNode;
            }
            return functionTargetNode.getTarget();
        }

        protected abstract Object[] createArguments(VirtualFrame frame, Object target, Object function);

        protected abstract JavaScriptNode[] getArgumentNodes();

        protected abstract void materializeInstrumentableArguments();

        @Override
        public final Object execute(VirtualFrame frame) {
            Object target = executeTarget(frame);
            Object receiver = evaluateReceiver(frame, target);
            Object function = executeFunctionWithTarget(frame, target, receiver);
            // Note that the arguments must not be evaluated before the target.
            return executeCall(createArguments(frame, receiver, function));
        }

        @Override
        public final Object resume(VirtualFrame frame, int stateSlot) {
            Object state = getStateAndReset(frame, stateSlot);
            ArgumentsState argumentsState = state instanceof ArgumentsState savedArguments ? savedArguments : null;

            Object receiver;
            Object function;
            if (argumentsState != null) {
                receiver = argumentsState.receiver();
                function = argumentsState.function();
            } else {
                Object target;
                if (state instanceof InvokeTargetState targetState) {
                    target = targetState.target();
                    receiver = targetState.receiver();
                } else {
                    target = executeTarget(frame);
                    receiver = evaluateReceiver(frame, target);
                }
                try {
                    function = executeFunctionWithTarget(frame, target, receiver);
                } catch (YieldException e) {
                    setState(frame, stateSlot, new InvokeTargetState(target, receiver));
                    throw e;
                }
            }

            return executeCall(createResumableArguments(frame, receiver, function, stateSlot, argumentsState));
        }

        protected Object[] createResumableArguments(VirtualFrame frame, Object receiver, Object function, @SuppressWarnings("unused") int stateSlot, @Nullable ArgumentsState state) {
            assert state == null;
            return createArguments(frame, receiver, function);
        }

        private record InvokeTargetState(Object target, Object receiver) {
        }

        protected final Object executeTarget(VirtualFrame frame) {
            if (targetNode != null) {
                return targetNode.execute(frame);
            }
            return functionTargetNode.evaluateTarget(frame);
        }

        final Object executeFunctionWithTarget(VirtualFrame frame, Object target, Object receiver) {
            return functionTargetNode.executeWithTarget(frame, target, receiver);
        }

        @TruffleBoundary
        @Override
        public String expressionToString() {
            return Objects.toString(functionTargetNode.expressionToString(), INTERMEDIATE_VALUE) + "(...)";
        }

        @TruffleBoundary
        @Override
        public InstrumentableNode materializeInstrumentableNodes(Set<Class<? extends Tag>> materializedTags) {
            if (targetNode != null) {
                // if we have a target, no de-sugaring needed
                return this;
            }
            if (materializedTags.contains(FunctionCallTag.class) || materializedTags.contains(ReadPropertyTag.class) ||
                            materializedTags.contains(ReadElementTag.class)) {
                materializeInstrumentableArguments();
                JavaScriptNode[] arguments = cloneUninitialized(getArgumentNodes(), materializedTags);
                JSTargetableNode functionTargetNodeDelegate = cloneUninitialized(getFunctionTargetDelegate(), materializedTags);
                JavaScriptNode target = functionTargetNodeDelegate.getTarget();
                JavaScriptNode targetInput = !target.isInstrumentable() ? JSInputGeneratingNodeWrapper.create(target) : target;
                InvokeNode invoke = JSFunctionCallNode.createInvoke(targetInput, JSMaterializedInvokeTargetableNode.createFor(functionTargetNodeDelegate), arguments, flags);
                transferSourceSectionAndTags(functionTargetNodeDelegate, invoke.functionTargetNode);
                transferSourceSectionAndTags(this, invoke);
                return invoke;
            } else {
                return this;
            }
        }

        private JSTargetableNode getFunctionTargetDelegate() {
            if (functionTargetNode instanceof WrapperNode) {
                return (JSTargetableNode) ((WrapperNode) functionTargetNode).getDelegateNode();
            } else {
                return functionTargetNode;
            }
        }

        @Override
        protected @Nullable Object getPropertyKey() {
            JavaScriptNode propertyNode = JSNodeUtil.getWrappedNode(functionTargetNode);
            if (propertyNode instanceof ShortCircuitTargetableNode shortCircuitNode) {
                propertyNode = JSNodeUtil.getWrappedNode(shortCircuitNode.getExpressionNode());
            } else if (propertyNode instanceof OptionalTargetableNode optionalNode) {
                propertyNode = JSNodeUtil.getWrappedNode(optionalNode.getDelegateNode());
            }
            if (propertyNode instanceof PropertyNode) {
                return ((PropertyNode) propertyNode).getPropertyKey();
            }
            return null;
        }

        public JSTargetableNode getFunctionTargetNode() {
            return functionTargetNode;
        }
    }

    static class Invoke0Node extends InvokeNode {
        protected Invoke0Node(@Nullable JavaScriptNode targetNode, JSTargetableNode functionNode, byte flags) {
            super(targetNode, functionNode, flags);
        }

        @Override
        protected final Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return JSArguments.createZeroArg(target, function);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new Invoke0Node(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionTargetNode, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return new JavaScriptNode[0];
        }

        @Override
        protected void materializeInstrumentableArguments() {
        }
    }

    static class Invoke1Node extends InvokeNode {
        @Child protected JavaScriptNode argument0;

        protected Invoke1Node(@Nullable JavaScriptNode targetNode, JSTargetableNode functionNode, JavaScriptNode argument0, byte flags) {
            super(targetNode, functionNode, flags);
            this.argument0 = argument0;
        }

        @Override
        protected final Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            Object arg0 = argument0.execute(frame);
            return JSArguments.createOneArg(target, function, arg0);
        }

        @Override
        protected final Object[] createResumableArguments(VirtualFrame frame, Object receiver, Object function, int stateSlot, @Nullable ArgumentsState state) {
            Object arg0;
            try {
                arg0 = argument0.execute(frame);
            } catch (YieldException e) {
                ArgumentsState suspendedState = state == null ? new ArgumentsState(function, receiver, 0, null) : state;
                setState(frame, stateSlot, suspendedState);
                throw e;
            }
            return JSArguments.createOneArg(receiver, function, arg0);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new Invoke1Node(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionTargetNode, materializedTags), cloneUninitialized(argument0, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return new JavaScriptNode[]{argument0};
        }

        @Override
        protected void materializeInstrumentableArguments() {
            if (!argument0.isInstrumentable()) {
                argument0 = insert(JSInputGeneratingNodeWrapper.create(argument0));
            }
        }
    }

    static class InvokeNNode extends InvokeNode {
        @Children protected final JavaScriptNode[] arguments;

        protected InvokeNNode(@Nullable JavaScriptNode targetNode, JSTargetableNode functionNode, JavaScriptNode[] arguments, byte flags) {
            super(targetNode, functionNode, flags);
            this.arguments = arguments;
        }

        @Override
        protected Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return createCallArguments(frame, target, function, arguments);
        }

        @Override
        @ExplodeLoop
        protected Object[] createResumableArguments(VirtualFrame frame, Object receiver, Object function, int stateSlot, @Nullable ArgumentsState state) {
            Object[] args = state == null ? JSArguments.createInitial(receiver, function, arguments.length) : (Object[]) state.arguments();
            assert args != null;
            int start = state == null ? 0 : state.argumentIndex();
            for (int i = 0; i < arguments.length; i++) {
                if (i >= start) {
                    try {
                        assert !(arguments[i] instanceof SpreadArgumentNode);
                        args[JSArguments.RUNTIME_ARGUMENT_COUNT + i] = arguments[i].execute(frame);
                    } catch (YieldException e) {
                        setState(frame, stateSlot, new ArgumentsState(function, receiver, i, args));
                        throw e;
                    }
                }
            }
            return args;
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new InvokeNNode(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionTargetNode, materializedTags), cloneUninitialized(arguments, materializedTags), flags);
        }

        @Override
        protected JavaScriptNode[] getArgumentNodes() {
            return arguments;
        }

        @TruffleBoundary
        @Override
        protected void materializeInstrumentableArguments() {
            for (int i = 0; i < arguments.length; i++) {
                if (!(arguments[i] instanceof SpreadArgumentNode) && !arguments[i].isInstrumentable()) {
                    arguments[i] = insert(JSInputGeneratingNodeWrapper.create(arguments[i]));
                }
            }
        }
    }

    static class InvokeSpreadNode extends InvokeNNode {

        protected InvokeSpreadNode(@Nullable JavaScriptNode targetNode, JSTargetableNode functionNode, JavaScriptNode[] arguments, byte flags) {
            super(targetNode, functionNode, arguments, flags);
        }

        @Override
        protected Object[] createArguments(VirtualFrame frame, Object target, Object function) {
            return createSpreadCallArguments(frame, target, function, arguments);
        }

        @Override
        protected Object[] createResumableArguments(VirtualFrame frame, Object receiver, Object function, int stateSlot, @Nullable ArgumentsState state) {
            return JSFunctionArgumentsNode.resumeSpreadArguments(frame, arguments, function, receiver, JSArguments.RUNTIME_ARGUMENT_COUNT, this, stateSlot, state);
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new InvokeSpreadNode(cloneUninitializedOptional(targetNode, materializedTags), cloneUninitialized(functionTargetNode, materializedTags), cloneUninitialized(arguments, materializedTags),
                            flags);
        }
    }

    static class ExecuteCallNode extends JSFunctionCallNode {
        protected ExecuteCallNode(byte flags) {
            super(flags);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            throw Errors.shouldNotReachHere();
        }

        @Override
        public @Nullable String expressionToString() {
            SourceSection sourceSection = getSourceSection();
            return sourceSection == null ? null : sourceSection.getCharacters().toString();
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new ExecuteCallNode(flags);
        }
    }

    static final class ExecuteNamedCallNode extends ExecuteCallNode {
        private final TruffleString propertyKey;

        ExecuteNamedCallNode(byte flags, TruffleString propertyKey) {
            super(flags);
            this.propertyKey = propertyKey;
        }

        @Override
        protected Object getPropertyKey() {
            return propertyKey;
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return new ExecuteNamedCallNode(flags, propertyKey);
        }
    }

    protected static JSFunctionCacheNode createCallableNode(JSFunctionObject function, JSFunctionData functionData, byte flags, boolean cacheOnInstance) {
        CallTarget callTarget = getCallTarget(functionData, isNew(flags), isNewTarget(flags));
        assert callTarget != null;
        if (function instanceof JSFunctionObject.Bound boundFunction && isBoundFunctionNestingDepthWithinLimits(boundFunction)) {
            if (cacheOnInstance) {
                return new BoundFunctionInstanceCallNode(boundFunction, flags);
            } else {
                return new DynamicBoundFunctionCallNode(flags, functionData);
            }
        } else {
            JSFunctionCacheNode node = tryInlineBuiltinFunctionCall(function, functionData, callTarget, flags, cacheOnInstance);
            if (node != null) {
                return node;
            }

            if (cacheOnInstance) {
                return new FunctionInstanceCacheNode(function, callTarget, flags);
            } else if (function instanceof JSFunctionObject.Bound) {
                // used in the case of a deeply nested bound function; the bound root delegates to
                // the target through a realm-aware call.
                return new BoundFunctionDataCacheNode(functionData, callTarget, flags);
            } else if (function instanceof JSFunctionObject.Unbound) {
                return new UnboundFunctionDataCacheNode(functionData, callTarget, flags);
            } else {
                return new AnyFunctionDataCacheNode(functionData, callTarget, flags);
            }
        }
    }

    private static boolean needsFunctionRealm(JSFunctionData functionData, byte flags) {
        return isNew(flags) || isNewTarget(flags)
                        ? functionData.constructTargetNeedsRealmTransition()
                        : functionData.callTargetNeedsRealmTransition();
    }

    private static boolean isBoundFunctionNestingDepthWithinLimits(JSFunctionObject.Bound function) {
        JSFunctionObject.Bound boundFunction = function;
        for (int i = 0; i < JSConfig.BoundFunctionUnpackLimit; i++) {
            Object targetFunction = boundFunction.getBoundTargetFunction();
            if (targetFunction instanceof JSFunctionObject.Bound nestedBoundFunction) {
                boundFunction = nestedBoundFunction;
            } else {
                return true;
            }
        }
        return false;
    }

    protected static CallTarget getCallTarget(JSFunctionData functionData, boolean isNew, boolean isNewTarget) {
        if (isNewTarget) {
            return functionData.getConstructNewTarget();
        } else if (isNew) {
            return functionData.getConstructTarget();
        } else {
            return functionData.getCallTarget();
        }
    }

    private static @Nullable JSFunctionCacheNode tryInlineBuiltinFunctionCall(JSFunctionObject function, JSFunctionData functionData, CallTarget callTarget, byte flags, boolean cacheOnInstance) {
        if (!JSConfig.InlineTrivialBuiltins) {
            return null;
        }
        if (callTarget instanceof RootCallTarget) {
            RootNode rootNode = ((RootCallTarget) callTarget).getRootNode();
            if (rootNode instanceof FunctionRootNode) {
                JavaScriptNode body = ((FunctionRootNode) rootNode).getBody();
                if (body instanceof JSBuiltinNode) {
                    JSBuiltinNode builtinNode = (JSBuiltinNode) body;
                    JSBuiltinNode.Inlined inlined = builtinNode.tryCreateInlined();
                    if (inlined != null) {
                        if (cacheOnInstance) {
                            return new InlinedBuiltinFunctionInstanceCacheNode(function, callTarget, inlined, flags);
                        } else {
                            return new InlinedBuiltinFunctionDataCacheNode(functionData, callTarget, inlined, flags);
                        }
                    } else if (builtinNode.isCallerSensitive()) {
                        if (cacheOnInstance) {
                            return new CallerSensitiveBuiltinFunctionInstanceCacheNode(function, functionData, callTarget, flags);
                        } else {
                            return new CallerSensitiveBuiltinFunctionDataCacheNode(functionData, callTarget, flags);
                        }
                    }
                }
            }
        }
        return null;
    }

    private static final class FunctionInstanceCacheNode extends DirectJSFunctionCacheNode {

        /**
         * The cached function instance is only referenced weakly: a closure must not be kept alive
         * (together with everything reachable from its lexical environment) just because a call
         * site has seen it. After collection, a compiled identity check would always miss.
         * Match fresh unbound closures by function data in that case. The direct call receives
         * the actual closure and its lexical environment in the arguments.
         */
        private final TruffleWeakReference<JSFunctionObject> functionRef;
        private final JSFunctionData functionData;

        FunctionInstanceCacheNode(JSFunctionObject functionObj, CallTarget callTarget, byte flags) {
            super(callTarget, flags);
            this.functionRef = new TruffleWeakReference<>(functionObj);
            this.functionData = JSFunction.getFunctionData(functionObj);
        }

        @Override
        protected boolean accept(Object function) {
            JSFunctionObject cached = functionRef.get();
            if (cached != null) {
                return cached == function;
            }
            return function instanceof JSFunctionObject.Unbound unbound && JSFunction.getFunctionData(unbound) == functionData;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return functionData;
        }

        @Override
        protected boolean isInstanceCache() {
            return true;
        }
    }

    private static final class UnboundFunctionDataCacheNode extends DirectJSFunctionCacheNode {
        private final JSFunctionData functionData;

        UnboundFunctionDataCacheNode(JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(callTarget, flags);
            this.functionData = functionData;
            assert !functionData.isBound();
        }

        UnboundFunctionDataCacheNode(JSFunctionData functionData, DirectCallNode directCallNode, byte flags) {
            super(directCallNode, flags);
            this.functionData = functionData;
        }

        @Override
        protected boolean accept(Object function) {
            return function instanceof JSFunctionObject.Unbound && JSFunction.getFunctionData((JSFunctionObject.Unbound) function) == functionData;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return functionData;
        }
    }

    private static final class BoundFunctionDataCacheNode extends DirectJSFunctionCacheNode {
        private final JSFunctionData functionData;

        BoundFunctionDataCacheNode(JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(callTarget, flags);
            this.functionData = functionData;
            assert functionData.isBound();
        }

        BoundFunctionDataCacheNode(JSFunctionData functionData, DirectCallNode directCallNode, byte flags) {
            super(directCallNode, flags);
            this.functionData = functionData;
        }

        @Override
        protected boolean accept(Object function) {
            return function instanceof JSFunctionObject.Bound && JSFunction.getFunctionData((JSFunctionObject.Bound) function) == functionData;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return functionData;
        }
    }

    private static final class AnyFunctionDataCacheNode extends DirectJSFunctionCacheNode {
        private final JSFunctionData functionData;

        AnyFunctionDataCacheNode(JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(callTarget, flags);
            this.functionData = functionData;
        }

        AnyFunctionDataCacheNode(JSFunctionData functionData, DirectCallNode directCallNode, byte flags) {
            super(directCallNode, flags);
            this.functionData = functionData;
        }

        @Override
        protected boolean accept(Object function) {
            return function instanceof JSFunctionObject && JSFunction.getFunctionData((JSFunctionObject) function) == functionData;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return functionData;
        }
    }

    private abstract static class AbstractCacheNode extends JavaScriptBaseNode {
        @Child protected @Nullable AbstractCacheNode nextNode;

        protected abstract boolean accept(Object function);

        public abstract Object executeCall(Object[] arguments);

        // Build the chain before the caller inserts its head.
        @SuppressWarnings("TruffleChildWriteWithoutInsert")
        final void linkNext(@Nullable AbstractCacheNode next) {
            this.nextNode = next;
        }

        final void adoptNext(AbstractCacheNode next) {
            this.nextNode = insert(next);
        }

        protected AbstractCacheNode withNext(@Nullable AbstractCacheNode newNext) {
            AbstractCacheNode copy = (AbstractCacheNode) copy();
            copy.linkNext(newNext);
            return copy;
        }

    }

    private abstract static class JSFunctionCacheNode extends AbstractCacheNode {
        private final byte flags;

        JSFunctionCacheNode(byte flags) {
            this.flags = flags;
        }

        @Override
        public final Object executeCall(Object[] arguments) {
            JSFunctionData functionData = getFunctionData();
            assert functionData.getContext() == JSContext.get(this);
            // Consult the live assumption on the cached context before checking the target kind.
            if (functionData.getContext().neverCreatedChildRealms() || !needsFunctionRealm(functionData, flags)) {
                return executeCallInRealm(arguments);
            }
            JSRealm previousRealm = JSFunction.enterFunctionRealmIfDifferent(this, (JSFunctionObject) JSArguments.getFunctionObject(arguments));
            try {
                return executeCallInRealm(arguments);
            } finally {
                JSFunction.leaveFunctionRealm(this, previousRealm);
            }
        }

        protected abstract Object executeCallInRealm(Object[] arguments);

        protected boolean isInstanceCache() {
            return false;
        }

        protected abstract JSFunctionData getFunctionData();
    }

    @ExplodeLoop
    private static Object[] createBoundArguments(Object receiver, Object target, Object[] prefix, Object[] origArgs, boolean isNewTarget) {
        int skip = isNewTarget ? 1 : 0;
        int originalCount = JSArguments.getUserArgumentCount(origArgs);
        Object[] arguments = JSArguments.createInitial(receiver, target, originalCount + prefix.length);
        if (isNewTarget) {
            Object newTarget = JSArguments.getNewTarget(origArgs);
            arguments[JSArguments.RUNTIME_ARGUMENT_COUNT] = newTarget == JSArguments.getFunctionObject(origArgs) ? target : newTarget;
        }
        // Insert the bound prefix after any newTarget, copying the caller's arguments just once.
        JSArguments.setUserArguments(arguments, skip, prefix);
        int offset = JSArguments.RUNTIME_ARGUMENT_COUNT + skip;
        int count = originalCount - skip;
        if (CompilerDirectives.inCompiledCode() && CompilerDirectives.isPartialEvaluationConstant(count) && count <= 4) {
            // A dynamic prefix length can otherwise force the caller's frame to materialize.
            CompilerAsserts.partialEvaluationConstant(count);
            for (int i = 0; i < count; i++) {
                arguments[offset + prefix.length + i] = origArgs[offset + i];
            }
        } else {
            JSArguments.arraycopy(origArgs, offset, arguments, offset + prefix.length, count);
        }
        return arguments;
    }

    private static final class BoundFunctionInstanceCallNode extends JSFunctionCacheNode {
        @Child private AbstractCacheNode boundNode;

        private final JSFunctionObject boundFunctionObj;
        private final @Nullable Object boundThis;
        private final Object targetFunctionObj;
        @CompilationFinal(dimensions = 1) private final Object[] addArguments;
        private final boolean useDynamicThis;
        private final boolean isNewTarget;

        BoundFunctionInstanceCallNode(JSFunctionObject.Bound function, byte flags) {
            super(flags);
            boolean isNew = isNew(flags);
            this.isNewTarget = isNewTarget(flags);
            this.boundFunctionObj = function;
            Object lastReceiver;
            Object lastFunction = function;
            List<Object> prefixArguments = new ArrayList<>();
            do {
                JSFunctionObject.Bound boundFunction = (JSFunctionObject.Bound) lastFunction;
                Object[] extraArguments = boundFunction.getBoundArguments();
                prefixArguments.addAll(0, Arrays.asList(extraArguments));

                lastReceiver = boundFunction.getBoundThis();
                lastFunction = boundFunction.getBoundTargetFunction();
            } while (lastFunction instanceof JSFunctionObject.Bound && !isNewTarget);
            // Note: We cannot unpack nested bound functions if this is a construct-with-newTarget.
            // This is because we need to apply the SameValue(F, newTarget) check below recursively
            // for all bound functions F until we reach the unbound target function.
            // As a result, we nest a BoundCallNode for every bound function layer to be unpacked.

            this.addArguments = prefixArguments.toArray(JSArguments.EMPTY_ARGUMENTS_ARRAY);
            this.targetFunctionObj = lastFunction;
            if (isNew || isNewTarget) {
                this.useDynamicThis = true;
                this.boundThis = null;
            } else {
                this.useDynamicThis = false;
                this.boundThis = lastReceiver;
            }
            if (JSFunction.isJSFunction(lastFunction)) {
                JSFunctionObject lastJSFunction = (JSFunctionObject) lastFunction;
                this.boundNode = createCallableNode(lastJSFunction, JSFunction.getFunctionData(lastJSFunction), flags, true);
            } else if (JSProxy.isJSProxy(lastFunction)) {
                assert JSRuntime.isCallableProxy((JSDynamicObject) lastFunction);
                this.boundNode = new JSProxyCallCacheNode(isNew, isNewTarget, function.getJSContext());
            } else {
                assert JSRuntime.isCallableForeign(lastFunction);
                int expectedArgumentCount = -1; // unknown
                if (isNew || isNewTarget) {
                    int skippedArgs = isNewTarget ? 1 : 0;
                    this.boundNode = new ForeignInstantiateNode(skippedArgs, expectedArgumentCount);
                } else {
                    this.boundNode = new ForeignExecuteNode(expectedArgumentCount);
                }
            }
        }

        @Override
        protected Object executeCallInRealm(Object[] arguments) {
            assert checkTargetFunction(arguments);
            return boundNode.executeCall(bindExtraArguments(arguments));
        }

        private Object[] bindExtraArguments(Object[] origArgs) {
            Object target = useDynamicThis ? JSArguments.getThisObject(origArgs) : boundThis;
            assert target != null;
            return createBoundArguments(target, targetFunctionObj, addArguments, origArgs, isNewTarget);
        }

        private boolean checkTargetFunction(Object[] arguments) {
            Object targetFunction = JSArguments.getFunctionObject(arguments);
            while (targetFunction instanceof JSFunctionObject.Bound boundFunction) {
                targetFunction = boundFunction.getBoundTargetFunction();
                if (isNewTarget) {
                    // see note above
                    return targetFunctionObj == targetFunction;
                }
            }
            return targetFunctionObj == targetFunction;
        }

        @Override
        protected boolean accept(Object function) {
            return function == boundFunctionObj;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return JSFunction.getFunctionData(boundFunctionObj);
        }

        @Override
        protected boolean isInstanceCache() {
            return true;
        }
    }

    private static final class DynamicBoundFunctionCallNode extends JSFunctionCacheNode {
        @Child private JSFunctionCallNode boundTargetCallNode;

        private final boolean useDynamicThis;
        private final boolean isNewTarget;
        private final JSFunctionData boundFunctionData;

        DynamicBoundFunctionCallNode(byte flags, JSFunctionData boundFunctionData) {
            super(flags);
            boolean isNew = isNew(flags);
            this.isNewTarget = isNewTarget(flags);
            this.useDynamicThis = (isNew || isNewTarget);
            this.boundFunctionData = boundFunctionData;
            this.boundTargetCallNode = JSFunctionCallNode.create(isNew, isNewTarget);
        }

        @Override
        protected Object executeCallInRealm(Object[] arguments) {
            return boundTargetCallNode.executeCall(bindExtraArguments(arguments));
        }

        private Object[] bindExtraArguments(Object[] origArgs) {
            JSFunctionObject.Bound function = (JSFunctionObject.Bound) JSArguments.getFunctionObject(origArgs);
            Object boundTargetFunction = function.getBoundTargetFunction();
            Object boundThis = useDynamicThis ? JSArguments.getThisObject(origArgs) : function.getBoundThis();
            Object[] boundArguments = function.getBoundArguments();
            return createBoundArguments(boundThis, boundTargetFunction, boundArguments, origArgs, isNewTarget);
        }

        @Override
        protected boolean accept(Object function) {
            return JSFunction.isJSFunction(function) && boundFunctionData == JSFunction.getFunctionData((JSFunctionObject) function);
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return boundFunctionData;
        }
    }

    private abstract static class DirectJSFunctionCacheNode extends JSFunctionCacheNode {

        @Child DirectCallNode callNode;

        DirectJSFunctionCacheNode(CallTarget callTarget, byte flags) {
            super(flags);
            this.callNode = Truffle.getRuntime().createDirectCallNode(callTarget);

            if (callTarget instanceof RootCallTarget) {
                RootNode root = ((RootCallTarget) callTarget).getRootNode();
                if (root instanceof FunctionRootNode && ((FunctionRootNode) root).isInlineImmediately()) {
                    insert(callNode);
                    if (((FunctionRootNode) root).isSplitImmediately()) {
                        callNode.cloneCallTarget();
                    }
                    callNode.forceInlining();
                }
            }
        }

        DirectJSFunctionCacheNode(DirectCallNode callNode, byte flags) {
            super(flags);
            this.callNode = callNode;
        }

        @Override
        protected final Object executeCallInRealm(Object[] arguments) {
            return callNode.call(arguments);
        }
    }

    private abstract static class InlinedBuiltinCallNode extends JSFunctionCacheNode {
        private final CallTarget callTarget;
        @Child private JSBuiltinNode.Inlined builtinNode;
        @Child private @Nullable DirectCallNode callNode;

        InlinedBuiltinCallNode(CallTarget callTarget, JSBuiltinNode.Inlined builtinNode, byte flags) {
            super(flags);
            this.callTarget = callTarget;
            this.builtinNode = builtinNode;
        }

        @Override
        protected Object executeCallInRealm(Object[] arguments) {
            if (callNode != null) {
                return callNode.call(arguments);
            }
            try {
                return builtinNode.callInlined(arguments);
            } catch (JSBuiltinNode.RewriteToCallException e) {
                // rewrite inlined builtin to call
                CompilerDirectives.transferToInterpreterAndInvalidate();
                callNode = insert(Truffle.getRuntime().createDirectCallNode(callTarget));
                callNode.cloneCallTarget();
                callNode.forceInlining();
                return callNode.call(arguments);
            }
        }
    }

    private static final class InlinedBuiltinFunctionInstanceCacheNode extends InlinedBuiltinCallNode {
        private final JSFunctionObject functionObj;

        InlinedBuiltinFunctionInstanceCacheNode(JSFunctionObject functionObj, CallTarget callTarget, JSBuiltinNode.Inlined builtinNode, byte flags) {
            super(callTarget, builtinNode, flags);
            this.functionObj = functionObj;
        }

        @Override
        protected boolean accept(Object function) {
            return functionObj == function;
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return JSFunction.getFunctionData(functionObj);
        }

        @Override
        protected boolean isInstanceCache() {
            return true;
        }
    }

    private static final class InlinedBuiltinFunctionDataCacheNode extends InlinedBuiltinCallNode {
        private final JSFunctionData functionData;

        InlinedBuiltinFunctionDataCacheNode(JSFunctionData functionData, CallTarget callTarget, JSBuiltinNode.Inlined builtinNode, byte flags) {
            super(callTarget, builtinNode, flags);
            this.functionData = functionData;
        }

        @Override
        protected boolean accept(Object function) {
            return JSFunction.isJSFunction(function) && functionData == JSFunction.getFunctionData((JSFunctionObject) function);
        }

        @Override
        protected JSFunctionData getFunctionData() {
            return functionData;
        }
    }

    private abstract static class CallerSensitiveBuiltinCallNode extends JSFunctionCacheNode {
        @Child private DirectCallNode callNode;
        protected final JSFunctionData functionData;

        CallerSensitiveBuiltinCallNode(JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(flags);
            this.functionData = functionData;
            this.callNode = Truffle.getRuntime().createDirectCallNode(callTarget);
        }

        @Override
        protected Object executeCallInRealm(Object[] arguments) {
            JSRealm realm = getRealm();
            JavaScriptBaseNode prev = realm.getCallNode();
            try {
                realm.setCallNode(this);
                return callNode.call(arguments);
            } finally {
                realm.setCallNode(prev);
            }
        }

        @Override
        protected final JSFunctionData getFunctionData() {
            return functionData;
        }
    }

    private static final class CallerSensitiveBuiltinFunctionInstanceCacheNode extends CallerSensitiveBuiltinCallNode {
        private final JSFunctionObject functionObj;

        CallerSensitiveBuiltinFunctionInstanceCacheNode(JSFunctionObject functionObj, JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(functionData, callTarget, flags);
            this.functionObj = functionObj;
        }

        @Override
        protected boolean accept(Object function) {
            return functionObj == function;
        }

        @Override
        protected boolean isInstanceCache() {
            return true;
        }
    }

    private static final class CallerSensitiveBuiltinFunctionDataCacheNode extends CallerSensitiveBuiltinCallNode {

        CallerSensitiveBuiltinFunctionDataCacheNode(JSFunctionData functionData, CallTarget callTarget, byte flags) {
            super(functionData, callTarget, flags);
        }

        @Override
        protected boolean accept(Object function) {
            return JSFunction.isJSFunction(function) && functionData == JSFunction.getFunctionData((JSFunctionObject) function);
        }
    }

    private abstract static class ForeignCallNode extends AbstractCacheNode {
        @Child private ExportArgumentsNode exportArgumentsNode;
        @Child private ImportValueNode typeConvertNode;
        private final ValueProfile functionClassProfile = ValueProfile.createClassProfile();

        ForeignCallNode(int expectedArgumentCount) {
            this.exportArgumentsNode = ExportArgumentsNode.create(expectedArgumentCount);
            this.typeConvertNode = ImportValueNode.create();
        }

        @Override
        protected boolean accept(Object function) {
            return JSGuards.isForeignObject(functionClassProfile.profile(function));
        }

        protected final Object getForeignFunction(Object[] arguments) {
            return functionClassProfile.profile(JSArguments.getFunctionObject(arguments));
        }

        protected final Object[] exportArguments(Object[] arguments) {
            return exportArgumentsNode.export(JSArguments.extractUserArguments(arguments));
        }

        protected final Object[] exportArguments(Object[] arguments, int skip) {
            return exportArgumentsNode.export(JSArguments.extractUserArguments(arguments, skip));
        }

        protected final Object convertForeignReturn(Object returnValue) {
            return typeConvertNode.executeWithTarget(returnValue);
        }
    }

    private static class ForeignExecuteNode extends ForeignCallNode {
        @Child protected InteropLibrary interop;

        ForeignExecuteNode(int expectedArgumentCount) {
            super(expectedArgumentCount);
            this.interop = InteropLibrary.getFactory().createDispatched(JSConfig.InteropLibraryLimit);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object function = getForeignFunction(arguments);
            Object[] callArguments = exportArguments(arguments);
            try {
                return convertForeignReturn(interop.execute(function, callArguments));
            } catch (UnsupportedTypeException | ArityException | UnsupportedMessageException e) {
                throw Errors.createTypeErrorInteropException(function, e, "execute", this);
            }
        }
    }

    private static final class ForeignInvokeNode extends ForeignExecuteNode {
        private final TruffleString functionName;
        private final String functionNameJavaString;
        private final ValueProfile thisClassProfile = ValueProfile.createClassProfile();
        @Child private @Nullable ForeignObjectPrototypeNode foreignObjectPrototypeNode;
        @Child private @Nullable InteropLibrary hashFunctionInterop;
        @Child protected @Nullable JSFunctionCallNode callJSFunctionNode;
        @Child protected @Nullable PropertyGetNode getFunctionNode;
        private final BranchProfile errorBranch = BranchProfile.create();
        @CompilationFinal private boolean optimistic = true;

        ForeignInvokeNode(TruffleString functionName, int expectedArgumentCount) {
            super(expectedArgumentCount);
            this.functionName = functionName;
            this.functionNameJavaString = Strings.toJavaString(functionName);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object receiver = thisClassProfile.profile(JSArguments.getThisObject(arguments));
            Object[] callArguments = exportArguments(arguments);
            Object callReturn;
            /*
             * If the receiver is a foreign object, the property node does not send the READ message
             * but returns the receiver, in which case we send an INVOKE message here instead.
             */
            if (JSGuards.isForeignObject(receiver)) {
                assert JSArguments.getFunctionObject(arguments) == receiver;
                if (interop.isNull(receiver)) {
                    errorBranch.enter();
                    throw Errors.createTypeErrorCannotGetProperty(functionName, receiver, false, this);
                }
                if (optimistic) {
                    try {
                        callReturn = interop.invokeMember(receiver, functionNameJavaString, callArguments);
                    } catch (UnknownIdentifierException | UnsupportedMessageException e) {
                        CompilerDirectives.transferToInterpreterAndInvalidate();
                        optimistic = false;
                        callReturn = fallback(receiver, arguments, callArguments, e);
                    } catch (UnsupportedTypeException | ArityException e) {
                        errorBranch.enter();
                        throw Errors.createTypeErrorInteropException(receiver, e, "invokeMember", functionName, this);
                    }
                } else {
                    if (interop.isMemberInvocable(receiver, functionNameJavaString)) {
                        try {
                            callReturn = interop.invokeMember(receiver, functionNameJavaString, callArguments);
                        } catch (UnknownIdentifierException | UnsupportedMessageException | UnsupportedTypeException | ArityException e) {
                            errorBranch.enter();
                            throw Errors.createTypeErrorInteropException(receiver, e, "invokeMember", functionName, this);
                        }
                    } else {
                        callReturn = fallback(receiver, arguments, callArguments, null);
                    }
                }
            } else {
                Object function = getForeignFunction(arguments);
                try {
                    callReturn = interop.execute(function, callArguments);
                } catch (UnsupportedTypeException | ArityException | UnsupportedMessageException e) {
                    errorBranch.enter();
                    throw Errors.createTypeErrorInteropException(function, e, "execute", this);
                }
            }
            return convertForeignReturn(callReturn);
        }

        @InliningCutoff
        private Object fallback(Object receiver, Object[] arguments, Object[] callArguments, @Nullable InteropException caughtException) {
            InteropException ex = caughtException;
            if (getContext().getLanguageOptions().hasForeignObjectPrototype() || JSInteropUtil.isBoxedPrimitive(receiver, interop)) {
                Object function = maybeGetFromPrototype(receiver);
                if (function != Undefined.instance) {
                    return callJSFunction(receiver, function, arguments);
                }
            }
            if (getContext().getLanguageOptions().hasForeignHashProperties() && interop.hasHashEntries(receiver) && interop.isHashEntryReadable(receiver, functionName)) {
                try {
                    Object function = interop.readHashValue(receiver, functionName);
                    if (hashFunctionInterop == null) {
                        CompilerDirectives.transferToInterpreterAndInvalidate();
                        hashFunctionInterop = insert(InteropLibrary.getFactory().createDispatched(JSConfig.InteropLibraryLimit));
                    }
                    return hashFunctionInterop.execute(function, callArguments);
                } catch (UnsupportedMessageException | UnknownKeyException | UnsupportedTypeException | ArityException e) {
                    ex = e;
                    // fall through
                }
            }
            errorBranch.enter();
            // There is no valid function to invoke. Do not throw if the invocation
            // is optional, short-circuit instead.
            if (getParent() instanceof InvokeNode invokeNode && invokeNode.getFunctionTargetDelegate() instanceof ShortCircuitTargetableNode) {
                throw ShortCircuitException.instance();
            }
            throw Errors.createTypeErrorInteropException(receiver, ex != null ? ex : UnknownIdentifierException.create(Strings.toJavaString(functionName)), "invokeMember", functionName, this);
        }

        private Object maybeGetFromPrototype(Object receiver) {
            if (foreignObjectPrototypeNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                foreignObjectPrototypeNode = insert(ForeignObjectPrototypeNode.create());
            }
            JSDynamicObject prototype = foreignObjectPrototypeNode.execute(receiver);
            return getFunction(prototype, receiver);
        }

        private Object getFunction(Object object, Object receiver) {
            if (getFunctionNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                getFunctionNode = insert(PropertyGetNode.create(functionName, getContext()));
            }
            return getFunctionNode.getValueOrUndefined(object, receiver);
        }

        private Object callJSFunction(Object receiver, Object function, Object[] arguments) {
            if (callJSFunctionNode == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                callJSFunctionNode = insert(JSFunctionCallNode.createCall());
            }
            return callJSFunctionNode.executeCall(JSArguments.create(receiver, function, JSArguments.extractUserArguments(arguments)));
        }

        private JSContext getContext() {
            return getLanguage().getJSContext();
        }
    }

    private static class ForeignInstantiateNode extends ForeignCallNode {
        @Child protected InteropLibrary interop;
        private final int skip;

        ForeignInstantiateNode(int skip, int expectedArgumentCount) {
            super(expectedArgumentCount);
            this.skip = skip;
            this.interop = InteropLibrary.getFactory().createDispatched(JSConfig.InteropLibraryLimit);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object function = getForeignFunction(arguments);
            Object[] callArguments = exportArguments(arguments, skip);
            try {
                return convertForeignReturn(interop.instantiate(function, callArguments));
            } catch (UnsupportedTypeException | ArityException | UnsupportedMessageException e) {
                throw Errors.createTypeErrorInteropException(function, e, "instantiate", this);
            }
        }
    }

    /**
     * Generic case for {@link JSFunction}s.
     */
    private static class GenericJSFunctionCacheNode extends AbstractCacheNode {
        private final byte flags;

        @Child private IndirectCallNode indirectCallNode;
        @Child private @Nullable AbstractCacheNode next;
        private final BranchProfile initBranch;

        GenericJSFunctionCacheNode(byte flags, @Nullable AbstractCacheNode next) {
            this.flags = flags;
            this.indirectCallNode = Truffle.getRuntime().createIndirectCallNode();
            this.next = next;
            this.initBranch = BranchProfile.create();
            megamorphicCount.inc();
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object function = JSArguments.getFunctionObject(arguments);
            JSFunctionObject functionObject = (JSFunctionObject) function;
            JSFunctionData functionData = JSFunction.getFunctionData(functionObject);
            CallTarget callTarget;
            if (isNewTarget(flags)) {
                callTarget = functionData.getConstructNewTarget(initBranch);
            } else if (isNew(flags)) {
                callTarget = functionData.getConstructTarget(initBranch);
            } else {
                callTarget = functionData.getCallTarget(initBranch);
            }
            return JSFunction.callIndirect(callTarget, indirectCallNode, arguments, needsFunctionRealm(functionData, flags));
        }

        @Override
        protected boolean accept(Object function) {
            return JSFunction.isJSFunction(function);
        }
    }

    private static class JSProxyInlineCacheNode extends AbstractCacheNode {
        @Child private JSProxyCallNode proxyCall;

        JSProxyInlineCacheNode(boolean isNew, boolean isNewTarget, JSContext context) {
            this.proxyCall = JSProxyCallNode.create(context, isNew, isNewTarget);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            assert accept(JSArguments.getFunctionObject(arguments));
            return proxyCall.execute(arguments);
        }

        @Override
        protected boolean accept(Object function) {
            return JSProxy.isJSProxy(function);
        }
    }

    private static class JSProxyCallCacheNode extends AbstractCacheNode {
        @Child private DirectCallNode proxyCallNode;

        JSProxyCallCacheNode(boolean isNew, boolean isNewTarget, JSContext context) {
            JSFunctionData functionData = JSProxy.createProxyCallFunctionData(context);
            CallTarget target;
            if (isNewTarget) {
                target = functionData.getConstructNewTarget();
            } else if (isNew) {
                target = functionData.getConstructTarget();
            } else {
                assert !isNew && !isNewTarget;
                target = functionData.getCallTarget();
            }
            this.proxyCallNode = DirectCallNode.create(target);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            assert accept(JSArguments.getFunctionObject(arguments));
            return proxyCallNode.call(arguments);
        }

        @Override
        protected boolean accept(Object function) {
            return JSProxy.isJSProxy(function);
        }
    }

    private static class JSNoSuchMethodAdapterCacheNode extends AbstractCacheNode {
        @Child private JSFunctionCallNode noSuchMethodCallNode;

        JSNoSuchMethodAdapterCacheNode() {
            this.noSuchMethodCallNode = JSFunctionCallNode.createCall();
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object function = JSArguments.getFunctionObject(arguments);
            assert accept(function);
            JSNoSuchMethodAdapter noSuchMethod = (JSNoSuchMethodAdapter) function;
            Object[] handlerArguments = JSArguments.createInitial(noSuchMethod.getThisObject(), noSuchMethod.getFunction(), JSArguments.getUserArgumentCount(arguments) + 1);
            JSArguments.setUserArgument(handlerArguments, 0, noSuchMethod.getKey());
            JSArguments.setUserArguments(handlerArguments, 1, JSArguments.extractUserArguments(arguments));
            return noSuchMethodCallNode.executeCall(handlerArguments);
        }

        @Override
        protected boolean accept(Object function) {
            return function instanceof JSNoSuchMethodAdapter;
        }
    }

    /**
     * Fallback (TypeError) and Java method/class/package.
     */
    private static class GenericFallbackCacheNode extends AbstractCacheNode {
        private final boolean isNew;

        GenericFallbackCacheNode(boolean isNew) {
            this.isNew = isNew;
            megamorphicCount.inc();
        }

        @Override
        protected boolean accept(Object function) {
            return !JSFunction.isJSFunction(function) && !JSProxy.isJSProxy(function) &&
                            !(JSGuards.isForeignObject(function)) &&
                            !(function instanceof JSNoSuchMethodAdapter);
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object function = JSArguments.getFunctionObject(arguments);
            throw typeError(function);
        }

        @TruffleBoundary
        private JSException typeError(Object function) {
            Object expressionStr = null;
            JSFunctionCallNode callNode = null;
            for (Node current = this; current != null; current = current.getParent()) {
                if (current instanceof JSFunctionCallNode) {
                    callNode = (JSFunctionCallNode) current;
                    break;
                }
            }
            if (callNode != null) {
                if (callNode instanceof InvokeNode) {
                    expressionStr = ((InvokeNode) callNode).functionTargetNode.expressionToString();
                } else if (callNode instanceof CallNode) {
                    expressionStr = ((CallNode) callNode).functionNode.expressionToString();
                } else if (callNode instanceof ExecuteCallNode) {
                    expressionStr = callNode.expressionToString();
                }
            }
            Object targetForError = expressionStr != null ? expressionStr : function;
            if (isNew) {
                JSContext context = getLanguage().getJSContext();
                if (!context.isOptionNashornCompatibilityMode()) {
                    return Errors.createTypeErrorNotAConstructor(targetForError, this, context);
                }
            }
            return Errors.createTypeErrorNotAFunction(targetForError, this);
        }
    }

    private static class Uncached extends JSFunctionCallNode {
        @Override
        public boolean isAdoptable() {
            return false;
        }

        // Stateless non-adoptable singleton shared across contexts.
        @SuppressWarnings("TruffleStaticContextState")
        static final Uncached CALL = new Uncached(createFlags(false, false));
        // Stateless non-adoptable singleton shared across contexts.
        @SuppressWarnings("TruffleStaticContextState")
        static final Uncached NEW = new Uncached(createFlags(true, false));

        protected Uncached(byte flags) {
            super(flags);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            throw Errors.shouldNotReachHere();
        }

        @Override
        public Object executeCall(Object[] arguments) {
            Object functionObject = JSArguments.getFunctionObject(arguments);
            Object[] functionArgs = JSArguments.extractUserArguments(arguments);
            if (isNew()) {
                return JSRuntime.construct(functionObject, functionArgs);
            } else {
                return JSRuntime.call(functionObject, JSArguments.getThisObject(arguments), functionArgs);
            }
        }

        @Override
        protected JavaScriptNode copyUninitialized(Set<Class<? extends Tag>> materializedTags) {
            return this;
        }
    }
}
