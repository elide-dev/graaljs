/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.builtins.commonjs;

import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.CJS_EXT;
import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.JSON_EXT;
import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.JS_EXT;
import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.MJS_EXT;
import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.NODE_EXT;
import static com.oracle.truffle.js.builtins.commonjs.CommonJSResolution.getCoreModuleReplacement;
import static com.oracle.truffle.js.runtime.JSContextOptions.ModuleLoaderFactoryMode.HANDLER;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.dsl.Fallback;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.object.HiddenKey;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.builtins.GlobalBuiltins;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.ScriptNode;
import com.oracle.truffle.js.nodes.function.EvalNode;
import com.oracle.truffle.js.nodes.function.JSBuiltin;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSArguments;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.JSEngine;
import com.oracle.truffle.js.runtime.JSErrorType;
import com.oracle.truffle.js.runtime.JSException;
import com.oracle.truffle.js.runtime.JSFrameUtil;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.JavaScriptRootNode;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.builtins.JSOrdinary;
import com.oracle.truffle.js.runtime.objects.JSAttributes;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSModuleRecord;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.ScriptOrModule;
import com.oracle.truffle.js.runtime.objects.Undefined;

public abstract class CommonJSRequireBuiltin extends GlobalBuiltins.JSFileLoadingOperation {

    private static final boolean LOG_REQUIRE_PATH_RESOLUTION = false;

    private static final class Debug {
        static final ArrayDeque<String> requireDebugStack = new ArrayDeque<>();
    }

    private static final String MODULE_PREAMBLE_PREFIX = "(function (";
    private static final String MODULE_PREAMBLE_POST = ") {";
    private static final String MODULE_END = "\n});";
    /** Wrapper parameters in the same order as the arguments supplied by evalJavaScriptFile. */
    public static final List<String> MODULE_FUNCTION_ARGS = List.of("exports", "require", "module", "__filename", "__dirname");
    private static final String[] MODULE_PARSE_ARGS = {
                    JavaScriptLanguage.NODE_ENV_PARSE_TOKEN,
                    MODULE_PREAMBLE_PREFIX + String.join(", ", MODULE_FUNCTION_ARGS) + MODULE_PREAMBLE_POST,
                    MODULE_END,
                    String.valueOf(false)
    };

    public static boolean isModuleWrapper(String prolog, String epilog) {
        return MODULE_PARSE_ARGS[1].equals(prolog) && MODULE_END.equals(epilog);
    }

    public static final String UNSUPPORTED_NODE_FILE = "Unsupported .node file: ";

    /** Used to store the {@link Source} of a CJS module in its module object. */
    public static final HiddenKey MODULE_SOURCE_KEY = new HiddenKey("Source");
    private static final HiddenKey MODULE_PARSER_KEY = new HiddenKey("ModuleParser");
    private static final HiddenKey RESOLVE_REQUIRE_KEY = new HiddenKey("Require");

    /** An optional frontend for modules reached through a particular CommonJS require function. */
    @FunctionalInterface
    public interface ModuleParser {
        /** Return a CommonJS wrapper or an ES module, or null for the standard JS wrapper. */
        @Nullable ParsedModule parse(JSRealm realm, Source source);

        /** Optionally map a bare specifier before package lookup. An unmapped name returns null. */
        default @Nullable TruffleFile resolveBareSpecifier(String specifier) {
            return null;
        }

        /** Select a candidate for an explicit relative or absolute path before regular resolution. */
        default TruffleFile resolveSourceFile(TruffleFile literal, String specifier) {
            return literal;
        }
    }

    public record ParsedModule(@Nullable ScriptNode wrapper, @Nullable JSModuleRecord module) {
        public ParsedModule {
            if ((wrapper == null) == (module == null)) {
                throw new IllegalArgumentException("Expected exactly one module format");
            }
        }

        public static ParsedModule commonJS(ScriptNode wrapper) {
            return new ParsedModule(wrapper, null);
        }

        public static ParsedModule esm(JSModuleRecord module) {
            return new ParsedModule(null, module);
        }
    }

    /** Execute an already translated CommonJS wrapper using the executing realm's loader and cache. */
    public static ScriptNode createModuleScript(JSContext context, Source source, ScriptNode wrapper, ModuleParser parser) {
        var root = new ModuleScriptRoot(context, source, wrapper, parser);
        return ScriptNode.fromFunctionData(JSFunctionData.createCallOnly(context, root.getCallTarget(), 0, Strings.EMPTY_STRING));
    }

    private static final class ModuleScriptRoot extends JavaScriptRootNode implements ScriptNode.ModuleRoot {
        private final Source source;
        private final ScriptNode wrapper;
        private final ModuleParser parser;

        ModuleScriptRoot(JSContext context, Source source, ScriptNode wrapper, ModuleParser parser) {
            super(context.getLanguage(), JSBuiltin.createSourceSection());
            this.source = source;
            this.wrapper = Objects.requireNonNull(wrapper);
            this.parser = Objects.requireNonNull(parser);
        }

        @Override
        public JSFunctionData getModuleFunctionData() {
            return wrapper.getFunctionData();
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return executeModule(JSFunction.getRealm(JSFrameUtil.getFunctionObject(frame)));
        }

        @TruffleBoundary
        private Object executeModule(JSRealm realm) {
            if (!realm.getContextOptions().isCommonJSRequire()) {
                throw fail(source.getName(), "CommonJS requires js.commonjs-require");
            }
            TruffleLanguage.Env env = realm.getEnv();
            TruffleFile file;
            try {
                if (source.getPath() != null) {
                    file = moduleFile(env.getPublicTruffleFile(source.getPath()), realm);
                } else if (env.isFileIOAllowed()) {
                    file = CommonJSResolution.joinPaths(getRequireCwd(realm, env), source.getName());
                } else {
                    file = env.getPublicTruffleFile(source.getName()).normalize();
                }
            } catch (SecurityException | UnsupportedOperationException | IllegalArgumentException e) {
                throw fail(source.getName(), e.getMessage());
            }
            JSObject module = evalJavaScriptFile(file, source.getName(), realm, null, parser, source, wrapper);
            return JSObject.get(module, Strings.EXPORTS_PROPERTY_NAME);
        }
    }

    @TruffleBoundary
    public static void log(@Nullable Object... message) {
        if (LOG_REQUIRE_PATH_RESOLUTION) {
            StringBuilder s = new StringBuilder("['.'");
            for (String module : Debug.requireDebugStack) {
                s.append(" '").append(module).append("'");
            }
            s.append("] ");
            for (Object m : message) {
                String desc;
                if (m == null) {
                    desc = "null";
                } else if (m instanceof JSDynamicObject) {
                    desc = "   APIs: {" + JSObject.enumerableOwnNames((JSDynamicObject) m) + "}";
                } else {
                    desc = m.toString();
                }
                s.append(desc);
            }
            JSRealm.get(null).getErrorWriter().println(s.toString());
        }
    }

    private static void debugStackPush(String moduleIdentifier) {
        if (LOG_REQUIRE_PATH_RESOLUTION) {
            Debug.requireDebugStack.addLast(moduleIdentifier);
        }
    }

    private static void debugStackPop() {
        if (LOG_REQUIRE_PATH_RESOLUTION) {
            Debug.requireDebugStack.removeLast();
        }
    }

    @TruffleBoundary
    static TruffleFile getModuleResolveCurrentWorkingDirectory(JSRealm realm) {
        String currentFileNameFromStack = CommonJSResolution.getCurrentFileNameFromStack();
        return getModuleResolveCurrentWorkingDirectory(realm, currentFileNameFromStack);
    }

    static TruffleFile getModuleResolveCurrentWorkingDirectory(JSRealm realm, @Nullable String currentFileNameFromStack) {
        TruffleLanguage.Env env = realm.getEnv();
        if (currentFileNameFromStack != null) {
            TruffleFile truffleFile = env.getPublicTruffleFile(currentFileNameFromStack);
            if (truffleFile.isRegularFile() && truffleFile.getParent() != null) {
                return truffleFile.getParent().normalize();
            }
        }
        return getRequireCwd(realm, env);
    }

    static TruffleFile getRequireCwd(JSRealm realm, TruffleLanguage.Env env) {
        String cwdOption = realm.getContextOptions().getRequireCwd();
        return cwdOption.isEmpty() ? env.getCurrentWorkingDirectory() : env.getPublicTruffleFile(cwdOption);
    }

    CommonJSRequireBuiltin(JSContext context, JSBuiltin builtin) {
        super(context, builtin);
    }

    @TruffleBoundary
    @Specialization
    protected Object require(JSDynamicObject currentRequire, TruffleString moduleIdentifier) {
        JSRealm realm = getRealm();
        String moduleIdentifierJavaString = moduleIdentifier.toJavaStringUncached();
        try {
            ModuleParser parser = (ModuleParser) JSObjectUtil.getHiddenProperty(currentRequire, MODULE_PARSER_KEY);
            ScriptOrModule activeScriptOrModule = EvalNode.findActiveScriptOrModule(EvalNode.findCallNode(realm));
            if (parser == null && currentRequire == realm.getCommonJSRequireFunctionObject() && activeScriptOrModule instanceof NpmCompatibleESModuleLoader.ModuleFormatResolver resolver) {
                parser = resolver.requireParser();
            }
            TruffleFile resolutionEntryPath = getModuleResolutionEntryPath(currentRequire, realm, parser);
            JSObject module = requireImpl(moduleIdentifierJavaString, resolutionEntryPath, realm, activeScriptOrModule, parser);
            return JSObject.get(module, Strings.EXPORTS_PROPERTY_NAME);
        } catch (SecurityException | UnsupportedOperationException | IllegalArgumentException e) {
            throw fail(moduleIdentifierJavaString, e.getMessage());
        }
    }

    @Fallback
    protected static Object fallback(@SuppressWarnings("unused") Object function, Object moduleIdentifier) {
        throw Errors.createTypeErrorNotAString(moduleIdentifier);
    }

    static JSObject requireImpl(String moduleIdentifier, TruffleFile entryPath, JSRealm realm, @Nullable ScriptOrModule activeScriptOrModule) {
        return requireImpl(moduleIdentifier, entryPath, realm, activeScriptOrModule, null);
    }

    @TruffleBoundary
    static JSObject requireImpl(String moduleIdentifier, TruffleFile entryPath, JSRealm realm, @Nullable ScriptOrModule activeScriptOrModule, @Nullable ModuleParser parser) {
        log("required module '", moduleIdentifier, "' from path ", entryPath);
        // 1.1 (Non-spec): If a module resolver hook has been installed, give it a chance to resolve the module, but
        // only if `handler` mode is enabled for JS module resolution.
        if (realm.getContextOptions().getModuleLoaderFactoryMode().equals(HANDLER)) {
            var resolver = JSEngine.getCjsResolverHook();
            if (resolver != null) {
                log("custom import hook is active; there is a resolver. loading module '", moduleIdentifier, "'");
                var maybeResolved = resolver.resolveModule(realm, moduleIdentifier, entryPath);
                if (maybeResolved != null) {
                    log("custom handler returned module impl for '", moduleIdentifier, "'");
                    return maybeResolved;
                } else if (LOG_REQUIRE_PATH_RESOLUTION) {
                    log("custom handler returned null; falling back for module '", moduleIdentifier, "'");
                }
            }
        }
        String moduleReplacementName = getCoreModuleReplacement(realm, moduleIdentifier);
        if (moduleReplacementName != null) {
            log("using module replacement for module '", moduleIdentifier, "' with ", moduleReplacementName);
            return requireImpl(moduleReplacementName, getRequireCwd(realm, realm.getEnv()), realm, activeScriptOrModule, parser);
        } // no core module replacement alias was found: continue and search in the FS.
        TruffleFile maybeModule;
        try {
            maybeModule = resolveFile(realm, moduleIdentifier, entryPath, parser);
        } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException e) {
            // Module resolution does not execute JS code. Therefore, an exception at this stage is
            // either IO-related (e.g., file not found) or was raised in a custom Truffle FS.
            // We treat any exception as a module loading failure.
            throw fail(moduleIdentifier, e.getMessage());
        }
        log("module ", moduleIdentifier, " resolved to ", maybeModule);

        if (maybeModule == null) {
            // A custom Truffle FS might still try to map a package specifier to some file.
            TruffleFile maybeCustom = realm.getEnv().getPublicTruffleFile(moduleIdentifier);
            if (maybeCustom.exists()) {
                maybeModule = maybeCustom;
            } else {
                throw fail(moduleIdentifier);
            }
        }
        if (isJsFile(maybeModule) || isCjsFile(maybeModule)) {
            return evalJavaScriptFile(maybeModule, moduleIdentifier, realm, activeScriptOrModule, parser, null, null);
        } else if (isJsonFile(maybeModule)) {
            return evalJsonFile(maybeModule, realm);
        } else if (isNodeBinFile(maybeModule)) {
            throw fail(UNSUPPORTED_NODE_FILE, moduleIdentifier);
        } else if (maybeModule.exists() && (parser != null || !isMjsFile(maybeModule))) {
            // No extension matched: still try loading as a CJS file
            return evalJavaScriptFile(maybeModule, moduleIdentifier, realm, activeScriptOrModule, parser, null, null);
        } else {
            throw fail(moduleIdentifier);
        }
    }

    /** Keep resolve() on the same frontend and base directory as its bound require(). */
    static @Nullable TruffleFile resolveFile(JSRealm realm, JSDynamicObject resolve, String identifier) {
        if (JSObjectUtil.getHiddenProperty(resolve, RESOLVE_REQUIRE_KEY) instanceof JSDynamicObject require) {
            var parser = (ModuleParser) JSObjectUtil.getHiddenProperty(require, MODULE_PARSER_KEY);
            return resolveFile(realm, identifier, getModuleResolutionEntryPath(require, realm, parser), parser);
        }
        var caller = EvalNode.findActiveScriptOrModule(EvalNode.findCallNode(realm));
        var parser = caller instanceof NpmCompatibleESModuleLoader.ModuleFormatResolver resolver ? resolver.requireParser() : null;
        return resolveFile(realm, identifier, getModuleResolveCurrentWorkingDirectory(realm), parser);
    }

    private static @Nullable TruffleFile resolveFile(JSRealm realm, String identifier, TruffleFile entryPath, @Nullable ModuleParser parser) {
        if (parser != null && realm.getEnv().isFileIOAllowed()) {
            boolean isPath = identifier.startsWith("./") || identifier.startsWith("../") || identifier.startsWith("/");
            TruffleFile candidate = isPath ? parser.resolveSourceFile(CommonJSResolution.joinPaths(entryPath, identifier), identifier)
                            : parser.resolveBareSpecifier(identifier);
            if (candidate != null && candidate.isRegularFile()) {
                return candidate;
            }
        }
        return CommonJSResolution.resolve(realm, identifier, entryPath);
    }

    private static TruffleFile moduleFile(TruffleFile file, JSRealm realm) {
        try {
            if (realm.getEnv().isFileIOAllowed() && file.exists()) {
                return file.getCanonicalFile();
            }
            return file.normalize();
        } catch (IOException e) {
            throw Errors.createErrorFromException(e);
        }
    }

    static Source moduleSource(TruffleFile file) {
        return sourceFromTruffleFile(file);
    }

    @TruffleBoundary
    static JSObject evalJavaScriptFile(TruffleFile modulePath, String moduleIdentifier, JSRealm realm, @Nullable ScriptOrModule activeScriptOrModule, @Nullable ModuleParser parser,
                    @Nullable Source preparedSource, @Nullable ScriptNode wrapper) {
        JSContext context = realm.getContext();
        TruffleFile file = parser != null && preparedSource == null ? moduleFile(modulePath, realm) : modulePath;
        TruffleFile normalizedPath = file.normalize();
        // If cached, return from cache. This is by design to avoid infinite require loops.
        Map<TruffleFile, JSObject> commonJSCache = realm.getCommonJSRequireCache();
        // In-memory entry names are for relative resolution only. Distinct literals can share a name.
        boolean literal = preparedSource != null && preparedSource.getPath() == null;
        if (!literal && commonJSCache.containsKey(normalizedPath)) {
            JSObject moduleBuiltin = commonJSCache.get(normalizedPath);
            log("returning cached ", modulePath);
            return moduleBuiltin;
        }
        TruffleString filenameBuiltin = Strings.fromJavaString(normalizedPath.toString());
        if (preparedSource == null && modulePath.getParent() == null && !modulePath.exists()) {
            throw fail(moduleIdentifier);
        }
        Source source = preparedSource;
        if (source == null && parser != null) {
            var loader = realm.getModuleLoader() instanceof NpmCompatibleESModuleLoader npm ? npm : null;
            JSModuleRecord esm = loader == null ? null : loader.lookupRequiredModule(normalizedPath);
            if (esm == null) {
                source = sourceFromTruffleFile(file);
                ParsedModule parsed = parser.parse(realm, source);
                if (parsed != null) {
                    wrapper = parsed.wrapper();
                    esm = parsed.module();
                }
            }
            if (esm != null) {
                if (loader == null) {
                    throw fail(moduleIdentifier, "The configured module loader does not support require(esm)");
                }
                if (activeScriptOrModule != null) {
                    activeScriptOrModule.rememberImportedModuleSource(filenameBuiltin, esm.getSource());
                }
                Object exports = loader.requireModule(normalizedPath, esm);
                // Publish only successful loads. A rejected require must leave import() usable.
                var module = createModuleBuiltin(realm, exports, true, esm.getSource());
                addJSModuleProperties(module, filenameBuiltin);
                commonJSCache.put(normalizedPath, module);
                return module;
            }
            if (isMjsFile(file)) {
                throw fail(moduleIdentifier);
            }
        }
        if (source == null) {
            source = sourceFromPath(file.toString(), realm);
        }
        // Create `require` and other builtins for this module.
        TruffleFile parent = file.getParent();
        if (parent != null && parser == null) {
            parent = parent.getAbsoluteFile().normalize();
        }
        String dirnameBuiltin = parent == null ? "." : parent.toString();
        JSObject exportsBuiltin = createExportsBuiltin(realm);
        JSObject moduleBuiltin = createModuleBuiltin(realm, exportsBuiltin, false, source);
        addJSModuleProperties(moduleBuiltin, filenameBuiltin);
        JSObject requireBuiltin = createRequireBuiltin(realm, moduleBuiltin, filenameBuiltin, parser);
        JSObject env = createEnvObject(realm, context);
        // Parse the module
        Object moduleExecutableFunction = wrapper == null ? parseModule(realm, source) : wrapper.run(realm);
        if (activeScriptOrModule != null) {
            activeScriptOrModule.rememberImportedModuleSource(filenameBuiltin, source);
        }
        // Execute the module.
        if (JSFunction.isJSFunction(moduleExecutableFunction)) {
            log("adding to cache ", normalizedPath);
            if (!literal) {
                commonJSCache.put(normalizedPath, moduleBuiltin);
            }
            try {
                debugStackPush(moduleIdentifier);
                log("executing '", filenameBuiltin, "' for '", moduleIdentifier, "'");
                JSFunction.callInFunctionRealm(JSArguments.create(exportsBuiltin, moduleExecutableFunction, exportsBuiltin, requireBuiltin, moduleBuiltin, filenameBuiltin,
                                Strings.fromJavaString(dirnameBuiltin), env));
                JSObject.set(moduleBuiltin, Strings.LOADED_PROPERTY_NAME, true);
                log("done '", moduleIdentifier, "'");
                return moduleBuiltin;
            } catch (Exception | Error e) {
                if (parser != null && !literal) {
                    commonJSCache.remove(normalizedPath, moduleBuiltin);
                }
                log("EXCEPTION: '", moduleIdentifier, "': ", e);
                throw e;
            } finally {
                debugStackPop();
            }
        }
        throw fail(moduleIdentifier);
    }

    @TruffleBoundary
    private static Object parseModule(JSRealm realm, Source source) {
        // The wrapper moves the hashbang away from offset zero. Keep all source offsets intact.
        CharSequence code = source.getCharacters();
        if (code.length() >= 2 && code.charAt(0) == '#' && code.charAt(1) == '!') {
            source = Source.newBuilder(source).content("//" + code.subSequence(2, code.length())).build();
        }
        CallTarget moduleCallTarget = realm.getEnv().parsePublic(source, MODULE_PARSE_ARGS);
        return moduleCallTarget.call();
    }

    @TruffleBoundary
    private static JSObject evalJsonFile(TruffleFile jsonFile, JSRealm realm) {
        TruffleFile normalizedPath = jsonFile.normalize();
        // If cached, return from cache. This is by design to avoid infinite require loops.
        Map<TruffleFile, JSObject> commonJSCache = realm.getCommonJSRequireCache();
        if (commonJSCache.containsKey(normalizedPath)) {
            JSObject moduleBuiltin = commonJSCache.get(normalizedPath);
            log("returning cached ", jsonFile);
            return moduleBuiltin;
        }
        try {
            if (fileExists(jsonFile)) {
                Source source;
                TruffleFile file = GlobalBuiltins.resolveRelativeFilePath(jsonFile.toString(), realm.getEnv());
                if (file.isRegularFile()) {
                    source = sourceFromTruffleFile(file);
                } else {
                    throw fail(jsonFile.toString());
                }
                JSFunctionObject parse = (JSFunctionObject) realm.getJsonParseFunctionObject();
                assert source != null;
                TruffleString jsonString = Strings.fromJavaString(source.getCharacters().toString());
                Object jsonObj = JSFunction.callInFunctionRealm(JSArguments.create(Undefined.instance, parse, jsonString));

                JSObject moduleBuiltin = createModuleBuiltin(realm, jsonObj, true, source);
                log("adding to cache ", normalizedPath);
                commonJSCache.put(normalizedPath, moduleBuiltin);
                return moduleBuiltin;
            }
            throw fail(jsonFile.toString());
        } catch (SecurityException | UnsupportedOperationException | IllegalArgumentException e) {
            throw Errors.createErrorFromException(e);
        }
    }

    @TruffleBoundary
    static JSException fail(String moduleIdentifier) {
        return JSException.create(JSErrorType.TypeError, "Cannot load module: '" + moduleIdentifier + "'");
    }

    @TruffleBoundary
    private static JSException fail(String moduleIdentifier, @Nullable String extraMessage) {
        if (extraMessage == null) {
            return fail(moduleIdentifier);
        }
        return JSException.create(JSErrorType.TypeError, "Cannot load module: '" + moduleIdentifier + "': " + extraMessage);
    }

    private static JSObject createModuleBuiltin(JSRealm realm, Object exports, boolean loaded, Source source) {
        JSObject module = JSOrdinary.create(realm.getContext(), realm);
        JSObjectUtil.putDataProperty(module, Strings.EXPORTS_PROPERTY_NAME, exports, JSAttributes.getDefault());
        JSObjectUtil.putDataProperty(module, Strings.LOADED_PROPERTY_NAME, loaded, JSAttributes.getDefault());
        JSObjectUtil.putHiddenProperty(module, MODULE_SOURCE_KEY, source);
        return module;
    }

    private static void addJSModuleProperties(JSObject module, TruffleString filename) {
        JSObjectUtil.putDataProperty(module, Strings.ID_PROPERTY_NAME, filename, JSAttributes.getDefault());
        JSObjectUtil.putDataProperty(module, Strings.FILENAME_PROPERTY_NAME, filename, JSAttributes.getDefault());
    }

    private static JSObject createRequireBuiltin(JSRealm realm, JSObject moduleBuiltin, TruffleString fileNameBuiltin, @Nullable ModuleParser parser) {
        JSFunctionObject mainRequire = (JSFunctionObject) realm.getCommonJSRequireFunctionObject();
        Object mainResolve = JSObject.get(mainRequire, Strings.RESOLVE_PROPERTY_NAME);
        JSFunctionData functionData = JSFunction.getFunctionData(mainRequire);
        JSObject newRequire = JSFunction.create(realm, functionData);
        if (parser != null) {
            JSObjectUtil.putHiddenProperty(newRequire, MODULE_PARSER_KEY, parser);
            if (mainResolve instanceof JSFunctionObject resolve && JSFunction.getFunctionData(resolve).isBuiltin()) {
                var boundResolve = JSFunction.create(realm, JSFunction.getFunctionData(resolve));
                JSObjectUtil.putHiddenProperty(boundResolve, RESOLVE_REQUIRE_KEY, newRequire);
                mainResolve = boundResolve;
            }
        }
        JSObjectUtil.putDataProperty(newRequire, Strings.MODULE_PROPERTY_NAME, moduleBuiltin, JSAttributes.getDefault());
        JSObjectUtil.putDataProperty(newRequire, Strings.RESOLVE_PROPERTY_NAME, mainResolve, JSAttributes.getDefault());
        // XXX(db) Here, we store the current filename in the (new) require builtin.
        // In this way, we avoid managing a shadow stack to track the current require's parent.
        // In Node.js, this is done using a (closed) level variable.
        JSObjectUtil.putDataProperty(newRequire, Strings.FILENAME_VAR_NAME, fileNameBuiltin, JSAttributes.getDefault());
        return newRequire;
    }

    private static JSObject createExportsBuiltin(JSRealm realm) {
        return JSOrdinary.create(realm.getContext(), realm);
    }

    private static JSObject createEnvObject(JSRealm realm, JSContext context) {
        JSObject env = JSOrdinary.create(context, realm);
        JSObjectUtil.putDataProperty(env, Strings.ENV_PROPERTY_NAME, JSOrdinary.create(context, realm));
        return env;
    }

    private static boolean isNodeBinFile(TruffleFile maybeModule) {
        return hasExtension(Objects.requireNonNull(maybeModule.getName()), NODE_EXT);
    }

    private static boolean isJsFile(TruffleFile maybeModule) {
        return hasExtension(Objects.requireNonNull(maybeModule.getName()), JS_EXT);
    }

    private static boolean isCjsFile(TruffleFile maybeModule) {
        return hasExtension(Objects.requireNonNull(maybeModule.getName()), CJS_EXT);
    }

    private static boolean isMjsFile(TruffleFile maybeModule) {
        return hasExtension(Objects.requireNonNull(maybeModule.getName()), MJS_EXT);
    }

    private static boolean isJsonFile(TruffleFile maybeModule) {
        return hasExtension(Objects.requireNonNull(maybeModule.getName()), JSON_EXT);
    }

    private static boolean fileExists(TruffleFile modulePath) {
        return modulePath.isRegularFile();
    }

    private static TruffleFile getModuleResolutionEntryPath(JSDynamicObject currentRequire, JSRealm realm, @Nullable ModuleParser parser) {
        TruffleLanguage.Env env = realm.getEnv();
        if (JSDynamicObject.isJSDynamicObject(currentRequire)) {
            Object maybeFilename = JSObject.get(currentRequire, Strings.FILENAME_VAR_NAME);
            if (maybeFilename instanceof TruffleString str) {
                String fileName = Strings.toJavaString(str);
                if (parser != null || isFile(env, fileName)) {
                    TruffleFile maybeParent = getParent(env, fileName);
                    if (maybeParent != null) {
                        return maybeParent;
                    }
                }
            }
            // dirname not a string. Use default cwd.
        }
        // This is not a nested `require()` call, so we use the default cwd.
        return getModuleResolveCurrentWorkingDirectory(realm);
    }

    private static @Nullable TruffleFile getParent(TruffleLanguage.Env env, String fileName) {
        return env.getPublicTruffleFile(fileName).getParent();
    }

    private static boolean isFile(TruffleLanguage.Env env, String fileName) {
        return env.getPublicTruffleFile(fileName).exists();
    }

    private static boolean hasExtension(String fileName, String ext) {
        return fileName.endsWith(ext);
    }

    @Override
    public boolean isCallerSensitive() {
        return true;
    }
}
