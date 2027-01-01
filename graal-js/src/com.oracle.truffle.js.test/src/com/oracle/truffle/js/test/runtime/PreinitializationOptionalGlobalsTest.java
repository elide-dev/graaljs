/*
 * Copyright (c) 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.test.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.junit.Test;

import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.JSContextOptions;
import com.oracle.truffle.js.runtime.JSEngine;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.util.DebugJSAgent;

/**
 * With {@link JSContextOptions#PREINIT_OPTIONAL_GLOBALS}, context pre-initialization defines the
 * optional globals, and patching only changes the ones whose options differ. The globals must be
 * the same as without pre-initialization.
 */
public class PreinitializationOptionalGlobalsTest {

    private static final String GLOBALS = "[typeof global === 'object' && global === globalThis, typeof print, typeof printErr, typeof console, typeof performance, " +
                    "typeof require, typeof __dirname, typeof module].join()";

    @Test
    public void adoptingAnotherPreparedRealmPreservesFreshSymbols() throws Exception {
        try (var state = Engine.newBuilder("js").preinitialize(2, engine -> {
            try (var warmup = Context.newBuilder("js").engine(engine).build()) {
                warmup.initialize("js");
            }
        }); var engine = Engine.newBuilder(state).build();
                        var first = Context.newBuilder("js").engine(engine).build()) {
            first.eval("js", "function fresh() { return Symbol('x'); } const original = fresh();");
            JSRealm firstRealm = JavaScriptLanguage.getJSRealm(first);
            assertTrue(firstRealm.getContext().isMultiContext());
            assertTrue(preinitIntlObject(firstRealm) != null);
            try (var second = Context.newBuilder("js").engine(engine).build()) {
                second.initialize("js");
                JSRealm secondRealm = JavaScriptLanguage.getJSRealm(second);
                assertSame(firstRealm.getContext(), secondRealm.getContext());
                assertTrue(preinitIntlObject(secondRealm) != null);
                assertFalse(first.eval("js", "original === fresh()").asBoolean());
            }
        }
    }

    @Test
    public void realmHookRunsOnceBeforePatchAndOnceForEachFreshContext() throws Exception {
        var previous = JSEngine.getRealmInitializedHook();
        var calls = new AtomicInteger();
        try {
            JSEngine.setRealmInitializedHook(realm -> {
                assertSame(realm, JavaScriptLanguage.getCurrentJSRealm());
                assertTrue(realm.getEnv().getContext().isEntered());
                JSObject.set(realm.getGlobalObject(), Strings.constant("installed"), realm.getEnv().isPreInitialization() ? 41 : 42);
                calls.incrementAndGet();
            });
            assertEquals("41", preinitializeAndEval(Map.of(), Map.of(), "String(installed)"));
            assertEquals(1, calls.get());
            try (var context = newContextBuilder(Map.of()).build()) {
                assertEquals(42, context.eval("js", "installed").asInt());
                context.enter();
                try {
                    JSRealm child = JavaScriptLanguage.getCurrentJSRealm().createChildRealm();
                    assertFalse(JSObject.hasOwnProperty(child.getGlobalObject(), Strings.constant("installed")));
                } finally {
                    context.leave();
                }
                context.initialize("js");
            }
            assertEquals(2, calls.get());
            JSEngine.setRealmInitializedHook(null);
            try (var context = newContextBuilder(Map.of()).build()) {
                assertEquals("undefined", context.eval("js", "typeof installed").asString());
            }
        } finally {
            JSEngine.setRealmInitializedHook(previous);
        }
    }

    @Test
    public void realmHookFailureAbortsInitialization() {
        var previous = JSEngine.getRealmInitializedHook();
        try {
            JSEngine.setRealmInitializedHook(realm -> {
                throw new IllegalStateException("realm bootstrap failed");
            });
            try (var context = newContextBuilder(Map.of()).build()) {
                var failure = assertThrows(PolyglotException.class, () -> context.initialize("js"));
                assertTrue(failure.getMessage(), Objects.requireNonNull(failure.getMessage()).contains("realm bootstrap failed"));
            }
        } finally {
            JSEngine.setRealmInitializedHook(previous);
        }
    }

    @Test
    public void test262ModeUsesPreinitializedRealm() throws Exception {
        Map<String, String> runtime = Map.of(JSContextOptions.TEST262_MODE_NAME, "true", JSContextOptions.SOURCE_PHASE_IMPORTS_NAME, "true");
        String code = """
                        const child = $262.createRealm();
                        const buffer = new ArrayBuffer(8);
                        $262.detachArrayBuffer(buffer);
                        [$262.global === globalThis, $262.evalScript("40 + 2"), buffer.byteLength,
                         typeof $262.AbstractModuleSource, $262.agent.getReport() === null,
                         child.global !== globalThis, child.global.$262 === child, child.agent.getReport() === null].join()
                        """;
        for (boolean optionalGlobals : List.of(false, true)) {
            assertEquals("true,42,0,function,true,true,true,true", preinitializeAndEval(Map.of(), runtime, code, optionalGlobals));
        }
        assertEquals("undefined", preinitializeAndEval(Map.of(), Map.of(), "typeof $262"));
    }

    @Test
    public void disablingTest262RequiresFreshRealm() throws Exception {
        assertEquals("undefined", preinitializeAndEval(Map.of(JSContextOptions.TEST262_MODE_NAME, "true"), Map.of(), "typeof $262", true, PatchExpectation.FRESH));
    }

    @Test
    public void test262ModeDoesNotOverwriteEmbedderGlobal() throws Exception {
        var previous = JSEngine.getRealmInitializedHook();
        try {
            JSEngine.setRealmInitializedHook(realm -> {
                if (realm.getEnv().isPreInitialization()) {
                    realm.setAgent(new DebugJSAgent(true));
                    JSObject.set(realm.getGlobalObject(), Strings.constant("$262"), 42);
                }
            });
            assertEquals("object", preinitializeAndEval(Map.of(), Map.of(JSContextOptions.TEST262_MODE_NAME, "true"), "typeof $262", true, PatchExpectation.FRESH));
        } finally {
            JSEngine.setRealmInitializedHook(previous);
        }
    }

    @Test
    public void test262ModeReinitializesHookUsingDefaultAgent() throws Exception {
        var previous = JSEngine.getRealmInitializedHook();
        try {
            JSEngine.setRealmInitializedHook(realm -> {
                boolean testAgent = realm.getAgent() instanceof DebugJSAgent;
                JSObject.set(realm.getGlobalObject(), Strings.constant("hasTestAgent"), testAgent);
            });
            assertEquals("true", preinitializeAndEval(Map.of(), Map.of(JSContextOptions.TEST262_MODE_NAME, "true"), "String(hasTestAgent)", true, PatchExpectation.FRESH));
        } finally {
            JSEngine.setRealmInitializedHook(previous);
        }
    }

    @Test
    public void test262ModePreservesEmbedderAgent() throws Exception {
        var previous = JSEngine.getRealmInitializedHook();
        try {
            JSEngine.setRealmInitializedHook(realm -> {
                if (realm.getEnv().isPreInitialization()) {
                    realm.setAgent(new DebugJSAgent(true) {
                        @Override
                        public Object getReport() {
                            return 42;
                        }
                    });
                }
            });
            assertEquals("42", preinitializeAndEval(Map.of(), Map.of(JSContextOptions.TEST262_MODE_NAME, "true"), "String($262.agent.getReport())"));
        } finally {
            JSEngine.setRealmInitializedHook(previous);
        }
    }

    @Test
    public void test262AgentStartsInPatchedContext() throws Exception {
        String code = """
                        $262.agent.start("$262.agent.report('ready'); $262.agent.leaving();");
                        $262.agent.getReport()
                        """;
        assertEquals("ready", preinitializeAndEval(Map.of(), Map.of(JSContextOptions.TEST262_MODE_NAME, "true"), code, true, PatchExpectation.REUSE_WITH_THREADS));
    }

    @Test
    public void sameOptionsKeepPreinitializedGlobals() throws Exception {
        Map<String, String> options = options("true", "true", "true", "true");
        assertEquals("true,function,function,object,object,function,string,object", preinitializeAndEval(options, options, GLOBALS));
    }

    @Test
    public void configurableCommonJSAccessors() throws Exception {
        String code = """
                        (() => {
                            const keys = ['__dirname', '__filename', 'module', 'exports'];
                            const flags = keys.map(key => {
                                const d = Object.getOwnPropertyDescriptor(globalThis, key);
                                if (typeof d.get !== 'function' || d.set !== undefined || d.enumerable) throw Error(key);
                                return d.configurable;
                            });
                            for (const key of ['module', 'exports']) {
                                flags.push(Reflect.defineProperty(globalThis, key, {value: 42}) && globalThis[key] === 42);
                            }
                            return flags.join();
                        })()
                        """;
        for (boolean configurable : new boolean[]{false, true}) {
            Map<String, String> options = options("true", "true", "true", "true");
            if (configurable) {
                options.put(JSContextOptions.COMMONJS_CONFIGURABLE_MODULE_EXPORTS_NAME, "true");
            }
            String expected = configurable ? "false,false,true,true,true,true" : "false,false,false,false,false,false";
            try (Context context = newContextBuilder(options).build()) {
                assertEquals(expected, context.eval("js", code).asString());
            }
            assertEquals(expected, preinitializeAndEval(options, options, code, false));
            assertEquals(expected, preinitializeAndEval(options, options, code, true));
        }
    }

    @Test
    public void optionsDisabledAtRuntimeRemoveGlobals() throws Exception {
        assertEquals("false,undefined,undefined,undefined,undefined,function,string,object",
                        preinitializeAndEval(options("true", "true", "true", "true"), options("false", "false", "false", "false"), GLOBALS));
    }

    @Test
    public void disablingOnlyConsoleRemovesItsGlobalAtRealmPatch() throws Exception {
        Map<String, String> runtime = options("true", "true", "false", "true");
        String code = "[Object.hasOwn(globalThis, 'console'), typeof console, typeof print, typeof performance].join()";
        assertEquals("false,undefined,function,object", preinitializeAndEval(options("true", "true", "true", "true"), runtime, code));
        assertEquals("false,undefined,function,object", preinitializeAndEval(runtime, runtime, code));
    }

    @Test
    public void optionsEnabledAtRuntimeAddGlobals() throws Exception {
        assertEquals("true,function,function,object,object,function,string,object",
                        preinitializeAndEval(options("false", "false", "false", "false"), options("true", "true", "true", "true"), GLOBALS));
    }

    /**
     * The global object has the same properties as when the optional globals are added while
     * patching, for matching and for differing options.
     */
    @Test
    public void globalsMatchPreinitializationWithoutOption() throws Exception {
        String code = GLOBALS + " + ';' + Object.getOwnPropertyNames(globalThis).sort().join()";
        Map<String, String> on = options("true", "true", "true", "true");
        Map<String, String> off = options("false", "false", "false", "false");
        assertEquals(preinitializeAndEval(on, on, code, false), preinitializeAndEval(on, on, code, true));
        assertEquals(preinitializeAndEval(on, off, code, false), preinitializeAndEval(on, off, code, true));
        assertEquals(preinitializeAndEval(off, on, code, false), preinitializeAndEval(off, on, code, true));
    }

    /** The CommonJS root folder is checked against the run-time file system. */
    @Test
    public void commonJSRequireCwdIsValidatedAtRuntime() throws Exception {
        Map<String, String> runtime = options("true", "true", "true", "true");
        runtime.put(JSContextOptions.COMMONJS_REQUIRE_CWD_NAME, "/nonexistent/preinit-optional-globals-test");
        try {
            preinitializeAndEval(options("true", "true", "true", "true"), runtime, GLOBALS);
            fail("expected an invalid CommonJS root folder to fail");
        } catch (PolyglotException e) {
            assertTrue(e.getMessage(), Objects.requireNonNull(e.getMessage()).contains("Invalid CommonJS root folder"));
        }
    }

    private static final String STACK_TRACE_AND_DISPOSAL = """
                    (() => {
                        const r = [typeof Error.captureStackTrace, Error.stackTraceLimit, Object.getOwnPropertyNames(Error).sort().join('|')];
                        const holder = {};
                        if (typeof Error.captureStackTrace === 'function') {
                            Error.captureStackTrace(holder);
                        }
                        r.push(typeof holder.stack);
                        Error.prepareStackTrace = (e, frames) => 'prepared:' + Array.isArray(frames);
                        r.push(new Error('x').stack);
                        delete Error.prepareStackTrace;
                        r.push(typeof DisposableStack, typeof AsyncDisposableStack, typeof SuppressedError, String(Symbol.dispose), String(Symbol.asyncDispose));
                        r.push(Object.getOwnPropertyNames(Symbol).sort().join('|'));
                        const iteratorPrototype = Object.getPrototypeOf(Object.getPrototypeOf([][Symbol.iterator]()));
                        const asyncIteratorPrototype = Object.getPrototypeOf(Object.getPrototypeOf(async function*() {}).prototype);
                        r.push(Reflect.ownKeys(iteratorPrototype).map(String).sort().join('|'), Reflect.ownKeys(asyncIteratorPrototype).map(String).sort().join('|'));
                        try {
                            r.push(new Function("const l = []; { using x = { [Symbol.dispose]() { l.push('disposed'); } }; l.push('body'); } return l.join('>');")());
                        } catch (e) {
                            r.push(e.name);
                        }
                        if (typeof DisposableStack === 'function') {
                            const l = [];
                            const stack = new DisposableStack();
                            stack.defer(() => l.push('deferred'));
                            stack.dispose();
                            r.push(l.join(), stack.disposed, typeof stack[Symbol.dispose]);
                        }
                        return r.join(';');
                    })()
                    """;

    /**
     * The stack trace API and explicit resource management, both enabled by js.v8-compat, are
     * pre-initialized like the other optional globals: they match a context patched without
     * js.preinit-optional-globals for matching and for differing options.
     */
    @Test
    public void stackTraceAPIAndExplicitResourceManagementMatchPreinitializationWithoutOption() throws Exception {
        Map<String, String> on = options("true", "true", "true", "true");
        on.put(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "true");
        Map<String, String> off = options("true", "true", "true", "true");
        off.put(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "false");
        for (Map<String, String> preinit : List.of(on, off)) {
            for (Map<String, String> runtime : List.of(on, off)) {
                assertEquals(preinit + " -> " + runtime, preinitializeAndEval(preinit, runtime, STACK_TRACE_AND_DISPOSAL, false),
                                preinitializeAndEval(preinit, runtime, STACK_TRACE_AND_DISPOSAL, true));
            }
        }
        String enabled = preinitializeAndEval(on, on, STACK_TRACE_AND_DISPOSAL);
        assertTrue(enabled, enabled.startsWith("function;10;"));
        assertTrue(enabled, enabled.contains(";string;prepared:true;function;function;function;Symbol(Symbol.dispose);Symbol(Symbol.asyncDispose);"));
        assertTrue(enabled, enabled.endsWith(";body>disposed;deferred;true;function"));
        assertEquals(enabled, preinitializeAndEval(off, on, STACK_TRACE_AND_DISPOSAL));
        String disabled = preinitializeAndEval(off, off, STACK_TRACE_AND_DISPOSAL);
        assertTrue(disabled, disabled.startsWith("undefined;;"));
        assertTrue(disabled, disabled.contains(";undefined;undefined;undefined;undefined;undefined;"));
        assertTrue(disabled, disabled.endsWith(";SyntaxError"));
        assertEquals(disabled, preinitializeAndEval(on, off, STACK_TRACE_AND_DISPOSAL));
    }

    @Test
    public void newPrintGlobalPrecedesPreinitializedDisposalConstructors() throws Exception {
        Map<String, String> preinit = options("false", "true", "true", "true");
        preinit.put(JSContextOptions.EXPLICIT_RESOURCE_MANAGEMENT_NAME, "true");
        Map<String, String> runtime = new LinkedHashMap<>(preinit);
        runtime.put(JSContextOptions.PRINT_NAME, "true");
        String code = "Object.getOwnPropertyNames(globalThis).filter(k => k === 'print' || k === 'DisposableStack').join()";
        assertEquals("print,DisposableStack", preinitializeAndEval(preinit, runtime, code));
    }

    @Test
    public void explicitOptionsOverrideV8DefaultsDuringPatching() throws Exception {
        for (String enabled : List.of("false", "true")) {
            Map<String, String> preinit = options("true", "true", "true", "true");
            preinit.put(JSContextOptions.STACK_TRACE_API_NAME, enabled);
            preinit.put(JSContextOptions.EXPLICIT_RESOURCE_MANAGEMENT_NAME, enabled);
            preinit.put(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "false");
            Map<String, String> runtime = new LinkedHashMap<>(preinit);
            runtime.put(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "true");
            assertEquals(enabled, preinitializeAndEval(preinit, runtime, STACK_TRACE_AND_DISPOSAL, false),
                            preinitializeAndEval(preinit, runtime, STACK_TRACE_AND_DISPOSAL, true));
        }
    }

    /** Error.stackTraceLimit starts at js.stack-trace-limit in a pre-initialized realm. */
    @Test
    public void stackTraceLimitFollowsOption() throws Exception {
        Map<String, String> options = options("true", "true", "true", "true");
        options.put(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "true");
        options.put(JSContextOptions.STACK_TRACE_LIMIT_NAME, "7");
        assertEquals("7", preinitializeAndEval(options, options, "String(Error.stackTraceLimit)"));
    }

    @Test
    public void restoredRegExpStaticsAndArgumentsFollowRuntimeOptions() throws Exception {
        String code = """
                        /(a)(b)/.exec('zab');
                        const describe = key => {
                            const d = Object.getOwnPropertyDescriptor(RegExp, key);
                            return d && [d.configurable, d.enumerable, d.get.name, d.set?.name, RegExp[key]];
                        };
                        const args = Object.getOwnPropertyDescriptor(globalThis, 'arguments');
                        JSON.stringify([Object.getOwnPropertyNames(RegExp), ['input', '$_', '$1', '$9', 'lastMatch', '$&'].map(describe),
                                        args && [args.enumerable, Array.isArray(args.value), args.value.length, args.value.push(42)]]);
                        """;
        var defaults = Map.<String, String>of();
        var disabled = Map.of(JSContextOptions.REGEXP_STATIC_RESULT_NAME, "false", JSContextOptions.GLOBAL_ARGUMENTS_NAME, "false");
        var v8 = Map.of(JSContextOptions.V8_COMPATIBILITY_MODE_NAME, "true");
        for (var runtime : List.of(defaults, disabled, v8)) {
            String expected = preinitializeAndEval(defaults, runtime, code, false);
            for (var preinit : List.of(defaults, disabled, v8)) {
                assertEquals(preinit + " -> " + runtime, expected, preinitializeAndEval(preinit, runtime, code));
            }
        }
    }

    private static Map<String, String> options(String print, String globalProperty, String console, String performance) {
        Map<String, String> options = new LinkedHashMap<>();
        options.put(JSContextOptions.COMMONJS_REQUIRE_NAME, "true");
        options.put(JSContextOptions.PRINT_NAME, print);
        options.put(JSContextOptions.GLOBAL_PROPERTY_NAME, globalProperty);
        options.put(JSContextOptions.CONSOLE_NAME, console);
        options.put(JSContextOptions.PERFORMANCE_NAME, performance);
        return options;
    }

    private static Context.Builder newContextBuilder(Map<String, String> options) {
        return Context.newBuilder("js").allowExperimentalOptions(true).allowIO(org.graalvm.polyglot.io.IOAccess.ALL).options(options);
    }

    /**
     * Pre-initializes a context with {@code preinitOptions} and, if requested,
     * {@link JSContextOptions#PREINIT_OPTIONAL_GLOBALS}, then evaluates {@code code} in a context
     * with {@code runtimeOptions}, which must use the pre-initialized context.
     */
    private static String preinitializeAndEval(Map<String, String> preinitOptions, Map<String, String> runtimeOptions, String code) throws Exception {
        return preinitializeAndEval(preinitOptions, runtimeOptions, code, true);
    }

    private static String preinitializeAndEval(Map<String, String> preinitOptions, Map<String, String> runtimeOptions, String code, boolean preinitOptionalGlobals) throws Exception {
        return preinitializeAndEval(preinitOptions, runtimeOptions, code, preinitOptionalGlobals, PatchExpectation.REUSE);
    }

    private enum PatchExpectation {
        REUSE, REUSE_WITH_THREADS, FRESH
    }

    private static String preinitializeAndEval(Map<String, String> preinitOptions, Map<String, String> runtimeOptions, String code, boolean preinitOptionalGlobals,
                    PatchExpectation expectation) throws Exception {
        Class<?> holder = Class.forName("org.graalvm.polyglot.Engine$ImplHolder", true, PreinitializationOptionalGlobalsTest.class.getClassLoader());
        Method preInitializeEngine = holder.getDeclaredMethod("preInitializeEngine");
        Method resetPreInitializedEngine = holder.getDeclaredMethod("resetPreInitializedEngine");
        preInitializeEngine.setAccessible(true);
        resetPreInitializedEngine.setAccessible(true);
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("polyglot.image-build-time.PreinitializeContexts", "js");
        properties.put("polyglot.image-build-time.PreinitializeAllowExperimentalOptions", "true");
        properties.put("polyglot." + JSContextOptions.PREINIT_OPTIONAL_GLOBALS_NAME, String.valueOf(preinitOptionalGlobals));
        for (Map.Entry<String, String> option : preinitOptions.entrySet()) {
            properties.put("polyglot." + option.getKey(), option.getValue());
        }
        try {
            properties.forEach(System::setProperty);
            preInitializeEngine.invoke(null);
        } finally {
            properties.keySet().forEach(System::clearProperty);
        }
        boolean allowCreateThread = expectation == PatchExpectation.REUSE_WITH_THREADS;
        try (Context context = newContextBuilder(runtimeOptions).allowCreateThread(allowCreateThread).build()) {
            String result = context.eval("js", code).asString();
            context.enter();
            try {
                JSRealm realm = JavaScriptLanguage.getJSRealm(context);
                assertEquals("pre-initialized context reuse", expectation != PatchExpectation.FRESH, preinitIntlObject(realm) != null);
                assertEquals("runtime thread creation permission", allowCreateThread, realm.getEnv().isCreateThreadAllowed());
            } finally {
                context.leave();
            }
            return result;
        } finally {
            resetPreInitializedEngine.invoke(null);
        }
    }

    private static Object preinitIntlObject(JSRealm realm) throws ReflectiveOperationException {
        Field field = JSRealm.class.getDeclaredField("preinitIntlObject");
        field.setAccessible(true);
        return field.get(realm);
    }
}
