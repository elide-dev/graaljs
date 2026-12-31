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
package com.oracle.truffle.js.runtime;

import static com.oracle.truffle.api.CompilerDirectives.SLOWPATH_PROBABILITY;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;

import org.graalvm.collections.Pair;
import org.graalvm.home.HomeFinder;
import org.graalvm.options.OptionValues;
import org.graalvm.polyglot.Context;
import org.graalvm.shadowed.com.ibm.icu.text.DateFormat;
import org.graalvm.shadowed.com.ibm.icu.text.SimpleDateFormat;
import org.graalvm.shadowed.com.ibm.icu.text.TimeZoneFormat;
import org.graalvm.shadowed.com.ibm.icu.text.TimeZoneNames;
import org.graalvm.shadowed.com.ibm.icu.util.Calendar;
import org.graalvm.shadowed.com.ibm.icu.util.GregorianCalendar;
import org.graalvm.shadowed.com.ibm.icu.util.TimeZone;
import org.graalvm.shadowed.com.ibm.icu.util.ULocale;
import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.TruffleLanguage.ContextReference;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.HeapIsolationException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.nodes.LanguageInfo;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.object.Shape;
import com.oracle.truffle.api.profiles.InlinedBranchProfile;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.api.JSClock;
import com.oracle.truffle.js.builtins.AbstractModuleSourcePrototype;
import com.oracle.truffle.js.builtins.AsyncIteratorPrototypeBuiltins;
import com.oracle.truffle.js.builtins.AsyncIteratorHelperPrototypeBuiltins;
import com.oracle.truffle.js.builtins.AtomicsBuiltins;
import com.oracle.truffle.js.builtins.ConsoleBuiltins;
import com.oracle.truffle.js.builtins.ConstructorBuiltins;
import com.oracle.truffle.js.builtins.CryptoBuiltins;
import com.oracle.truffle.js.builtins.DatePrototypeBuiltins;
import com.oracle.truffle.js.builtins.DebugBuiltins;
import com.oracle.truffle.js.builtins.ErrorFunctionBuiltins;
import com.oracle.truffle.js.builtins.GlobalBuiltins;
import com.oracle.truffle.js.builtins.IteratorHelperPrototypeBuiltins;
import com.oracle.truffle.js.builtins.IteratorPrototypeBuiltins;
import com.oracle.truffle.js.builtins.JSBuiltinsContainer;
import com.oracle.truffle.js.builtins.JavaBuiltins;
import com.oracle.truffle.js.builtins.MLEBuiltins;
import com.oracle.truffle.js.builtins.ObjectFunctionBuiltins;
import com.oracle.truffle.js.builtins.OperatorsBuiltins;
import com.oracle.truffle.js.builtins.PerformanceBuiltins;
import com.oracle.truffle.js.builtins.PolyglotBuiltins;
import com.oracle.truffle.js.builtins.ReflectBuiltins;
import com.oracle.truffle.js.builtins.RegExpBuiltins;
import com.oracle.truffle.js.builtins.RegExpStringIteratorPrototypeBuiltins;
import com.oracle.truffle.js.builtins.commonjs.GlobalCommonJSRequireBuiltins;
import com.oracle.truffle.js.builtins.commonjs.NpmCompatibleESModuleLoader;
import com.oracle.truffle.js.builtins.foreign.ForeignIterablePrototypeBuiltins;
import com.oracle.truffle.js.builtins.foreign.ForeignIteratorPrototypeBuiltins;
import com.oracle.truffle.js.builtins.json.JSON;
import com.oracle.truffle.js.builtins.json.TruffleJSONParser;
import com.oracle.truffle.js.builtins.temporal.TemporalNowBuiltins;
import com.oracle.truffle.js.builtins.testing.PolyglotInternalBuiltins;
import com.oracle.truffle.js.builtins.testing.RealmFunctionBuiltins;
import com.oracle.truffle.js.builtins.web.JSTextDecoder;
import com.oracle.truffle.js.builtins.web.JSTextEncoder;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.JavaScriptBaseNode;
import com.oracle.truffle.js.nodes.function.JSBuiltin;
import com.oracle.truffle.js.nodes.promise.CreateResolvingFunctionNode;
import com.oracle.truffle.js.nodes.promise.PromiseReactionJobNode;
import com.oracle.truffle.js.runtime.JSContext.BuiltinFunctionKey;
import com.oracle.truffle.js.runtime.array.TypedArray;
import com.oracle.truffle.js.runtime.array.TypedArrayFactory;
import com.oracle.truffle.js.runtime.builtins.Builtin;
import com.oracle.truffle.js.runtime.builtins.JSAdapter;
import com.oracle.truffle.js.runtime.builtins.JSArray;
import com.oracle.truffle.js.runtime.builtins.JSArrayBuffer;
import com.oracle.truffle.js.runtime.builtins.JSArrayBufferView;
import com.oracle.truffle.js.runtime.builtins.JSArrayIterator;
import com.oracle.truffle.js.runtime.builtins.JSArrayObject;
import com.oracle.truffle.js.runtime.builtins.JSAsyncDisposableStack;
import com.oracle.truffle.js.runtime.builtins.JSAsyncIterator;
import com.oracle.truffle.js.runtime.builtins.JSBigInt;
import com.oracle.truffle.js.runtime.builtins.JSBoolean;
import com.oracle.truffle.js.runtime.builtins.JSConstructor;
import com.oracle.truffle.js.runtime.builtins.JSDataView;
import com.oracle.truffle.js.runtime.builtins.JSDate;
import com.oracle.truffle.js.runtime.builtins.JSDisposableStack;
import com.oracle.truffle.js.runtime.builtins.JSError;
import com.oracle.truffle.js.runtime.builtins.JSFinalizationRegistry;
import com.oracle.truffle.js.runtime.builtins.JSFunction;
import com.oracle.truffle.js.runtime.builtins.JSFunctionData;
import com.oracle.truffle.js.runtime.builtins.JSFunctionFactory;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.builtins.JSGlobal;
import com.oracle.truffle.js.runtime.builtins.JSIterator;
import com.oracle.truffle.js.runtime.builtins.JSMap;
import com.oracle.truffle.js.runtime.builtins.JSMapIterator;
import com.oracle.truffle.js.runtime.builtins.JSMath;
import com.oracle.truffle.js.runtime.builtins.JSNumber;
import com.oracle.truffle.js.runtime.builtins.JSObjectFactory;
import com.oracle.truffle.js.runtime.builtins.JSObjectPrototype;
import com.oracle.truffle.js.runtime.builtins.JSObjectPrototypeObject;
import com.oracle.truffle.js.runtime.builtins.JSOrdinary;
import com.oracle.truffle.js.runtime.builtins.JSPromise;
import com.oracle.truffle.js.runtime.builtins.JSProxy;
import com.oracle.truffle.js.runtime.builtins.JSRegExp;
import com.oracle.truffle.js.runtime.builtins.JSSet;
import com.oracle.truffle.js.runtime.builtins.JSSetIterator;
import com.oracle.truffle.js.runtime.builtins.JSShadowRealm;
import com.oracle.truffle.js.runtime.builtins.JSSharedArrayBuffer;
import com.oracle.truffle.js.runtime.builtins.JSString;
import com.oracle.truffle.js.runtime.builtins.JSStringIterator;
import com.oracle.truffle.js.runtime.builtins.JSSymbol;
import com.oracle.truffle.js.runtime.builtins.JSTest262;
import com.oracle.truffle.js.runtime.builtins.JSTestV8;
import com.oracle.truffle.js.runtime.builtins.JSWeakMap;
import com.oracle.truffle.js.runtime.builtins.JSWeakRef;
import com.oracle.truffle.js.runtime.builtins.JSWeakSet;
import com.oracle.truffle.js.runtime.builtins.JSWorker;
import com.oracle.truffle.js.runtime.builtins.JSWrapForValidAsyncIterator;
import com.oracle.truffle.js.runtime.builtins.JSWrapForValidIterator;
import com.oracle.truffle.js.runtime.builtins.asynccontext.JSAsyncContext;
import com.oracle.truffle.js.runtime.builtins.asynccontext.JSAsyncContextSnapshot;
import com.oracle.truffle.js.runtime.builtins.asynccontext.JSAsyncContextVariable;
import com.oracle.truffle.js.runtime.builtins.intl.JSCollator;
import com.oracle.truffle.js.runtime.builtins.intl.JSCollatorObject;
import com.oracle.truffle.js.runtime.builtins.intl.JSDateTimeFormat;
import com.oracle.truffle.js.runtime.builtins.intl.JSDateTimeFormatObject;
import com.oracle.truffle.js.runtime.builtins.intl.JSDisplayNames;
import com.oracle.truffle.js.runtime.builtins.intl.JSDurationFormat;
import com.oracle.truffle.js.runtime.builtins.intl.JSIntl;
import com.oracle.truffle.js.runtime.builtins.intl.JSListFormat;
import com.oracle.truffle.js.runtime.builtins.intl.JSLocale;
import com.oracle.truffle.js.runtime.builtins.intl.JSNumberFormat;
import com.oracle.truffle.js.runtime.builtins.intl.JSPluralRules;
import com.oracle.truffle.js.runtime.builtins.intl.JSRelativeTimeFormat;
import com.oracle.truffle.js.runtime.builtins.intl.JSSegmenter;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalDuration;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalInstant;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalPlainDate;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalPlainDateTime;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalPlainMonthDay;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalPlainTime;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalPlainYearMonth;
import com.oracle.truffle.js.runtime.builtins.temporal.JSTemporalZonedDateTime;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssembly;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyException;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyGlobal;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyInstance;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyMemory;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyMemoryGrowCallback;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyMemoryNotifyCallback;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyMemoryWaitCallback;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyModule;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyStringLengthCheckCallback;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyTable;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyTag;
import com.oracle.truffle.js.runtime.builtins.wasm.JSWebAssemblyTagObject;
import com.oracle.truffle.js.runtime.builtins.wasm.WebAssemblyType;
import com.oracle.truffle.js.runtime.interop.DynamicScopeWrapper;
import com.oracle.truffle.js.runtime.interop.JSInteropUtil;
import com.oracle.truffle.js.runtime.interop.TopScopeObject;
import com.oracle.truffle.js.runtime.java.JavaImporter;
import com.oracle.truffle.js.runtime.java.JavaPackage;
import com.oracle.truffle.js.runtime.objects.Accessor;
import com.oracle.truffle.js.runtime.objects.DefaultESModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSAttributes;
import com.oracle.truffle.js.runtime.objects.JSDynamicObject;
import com.oracle.truffle.js.runtime.objects.JSModuleLoader;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.runtime.objects.JSObjectUtil;
import com.oracle.truffle.js.runtime.objects.Null;
import com.oracle.truffle.js.runtime.objects.PropertyDescriptor;
import com.oracle.truffle.js.runtime.objects.PropertyProxy;
import com.oracle.truffle.js.runtime.objects.Undefined;
import com.oracle.truffle.js.runtime.util.DebugJSAgent;
import com.oracle.truffle.js.runtime.util.IntlUtil;
import com.oracle.truffle.js.runtime.util.LRUCache;
import com.oracle.truffle.js.runtime.util.PrintWriterWrapper;
import com.oracle.truffle.js.runtime.util.SimpleArrayList;
import com.oracle.truffle.js.runtime.util.StableContextOptionValue;
import com.oracle.truffle.js.runtime.util.TRegexUtil;
import com.oracle.truffle.js.runtime.util.TRegexUtil.TRegexCompiledRegexAccessor;
import com.oracle.truffle.js.runtime.util.TemporalConstants;

/**
 * Container for JavaScript globals (i.e. an ECMAScript 6 Realm object).
 */
@SuppressFBWarnings(value = "AT", justification = "JSRealm mutable state is accessed by the owning JavaScript agent; these fields are not cross-thread synchronization primitives.")
@Bind.DefaultExpression("get($node)")
public class JSRealm {

    public static final TruffleString POLYGLOT_CLASS_NAME = Strings.constant("Polyglot");
    // used for non-public properties of Polyglot
    public static final TruffleString REFLECT_CLASS_NAME = Strings.constant("Reflect");
    public static final TruffleString ATOMICS_CLASS_NAME = Strings.constant("Atomics");
    public static final TruffleString REALM_BUILTIN_CLASS_NAME = Strings.constant("Realm");
    public static final TruffleString ARGUMENTS_NAME = Strings.ARGUMENTS;
    public static final TruffleString JAVA_CLASS_NAME = Strings.constant("Java");
    public static final TruffleString DEBUG_CLASS_NAME = Strings.constant("Debug");
    public static final TruffleString CONSOLE_CLASS_NAME = Strings.constant("Console");
    public static final TruffleString SYMBOL_ITERATOR_NAME = Strings.constant("[Symbol.iterator]");
    public static final TruffleString INTL_LEGACY_CONSTRUCTED_SYMBOL = Strings.constant("IntlLegacyConstructedSymbol");
    public static final TruffleString MLE_CLASS_NAME = Strings.constant("MLE");

    private static final TruffleString GRAALVM_VERSION = Strings.fromJavaString(HomeFinder.getInstance().getVersion());

    private static final ContextReference<JSRealm> REFERENCE = ContextReference.create(JavaScriptLanguage.class);

    private final JSContext context;
    private final JSContextOptions contextOptions;

    @CompilationFinal private JSDynamicObject globalObject;

    private final JSFunctionObject objectConstructor;
    private final JSObjectPrototypeObject objectPrototype;
    private final JSFunctionObject functionConstructor;
    private final JSFunctionObject functionPrototype;

    private final JSFunctionObject arrayConstructor;
    private final JSArrayObject arrayPrototype;
    private final JSFunctionObject booleanConstructor;
    private final JSDynamicObject booleanPrototype;
    private final JSFunctionObject numberConstructor;
    private final JSDynamicObject numberPrototype;
    private final @Nullable JSFunctionObject bigIntConstructor;
    private final @Nullable JSDynamicObject bigIntPrototype;
    private final JSFunctionObject stringConstructor;
    private final JSDynamicObject stringPrototype;
    private final JSFunctionObject regExpConstructor;
    private final JSDynamicObject regExpPrototype;
    private final JSFunctionObject collatorConstructor;
    private final JSDynamicObject collatorPrototype;
    private final JSFunctionObject numberFormatConstructor;
    private final JSDynamicObject numberFormatPrototype;
    private final JSFunctionObject pluralRulesConstructor;
    private final JSDynamicObject pluralRulesPrototype;
    private final JSFunctionObject listFormatConstructor;
    private final JSDynamicObject listFormatPrototype;
    private final JSFunctionObject dateTimeFormatConstructor;
    private final JSDynamicObject dateTimeFormatPrototype;
    private final JSFunctionObject relativeTimeFormatConstructor;
    private final JSDynamicObject relativeTimeFormatPrototype;
    private final JSFunctionObject segmenterConstructor;
    private final JSDynamicObject segmenterPrototype;
    private final JSFunctionObject displayNamesConstructor;
    private final JSDynamicObject displayNamesPrototype;
    private final JSFunctionObject localeConstructor;
    private final JSDynamicObject localePrototype;
    private final @Nullable JSFunctionObject durationFormatConstructor;
    private final @Nullable JSDynamicObject durationFormatPrototype;
    private final JSFunctionObject dateConstructor;
    private final JSDynamicObject datePrototype;
    @CompilationFinal(dimensions = 1) private final JSFunctionObject[] errorConstructors;
    @CompilationFinal(dimensions = 1) private final JSDynamicObject[] errorPrototypes;
    @CompilationFinal private @Nullable JSConstructor callSiteClass;

    private final JSDynamicObject foreignArrayPrototype;
    private final JSDynamicObject foreignDatePrototype;
    private final JSDynamicObject foreignMapPrototype;
    private final JSDynamicObject foreignStringPrototype;
    private final JSDynamicObject foreignNumberPrototype;
    private final JSDynamicObject foreignBooleanPrototype;
    private final JSDynamicObject foreignErrorPrototype;
    private final JSDynamicObject foreignFunctionPrototype;
    private final JSDynamicObject foreignObjectPrototype;

    /**
     * Foreign prototypes registered by the embedder ({@link #registerForeignPrototype}), keyed by
     * interop meta-object identity. Replaced (copy-on-write) on every change.
     */
    private ForeignPrototypeEntry[] foreignPrototypeEntries = ForeignPrototypeEntry.EMPTY;
    /** Whether any key of {@link #foreignPrototypeEntries} is an unwrapped host class. */
    private boolean foreignPrototypeHostKeys;

    private record ForeignPrototypeEntry(Object key, JSDynamicObject prototype) {
        static final ForeignPrototypeEntry[] EMPTY = new ForeignPrototypeEntry[0];
    }

    private final Shape initialRegExpPrototypeShape;
    private final JSObjectFactory.@Nullable RealmData objectFactories;

    private final @Nullable JSFunctionObject temporalPlainTimeConstructor;
    private final @Nullable JSDynamicObject temporalPlainTimePrototype;
    private final @Nullable JSFunctionObject temporalPlainDateConstructor;
    private final @Nullable JSDynamicObject temporalPlainDatePrototype;
    private final @Nullable JSFunctionObject temporalPlainDateTimeConstructor;
    private final @Nullable JSDynamicObject temporalPlainDateTimePrototype;
    private final @Nullable JSFunctionObject temporalDurationConstructor;
    private final @Nullable JSDynamicObject temporalDurationPrototype;
    private final @Nullable JSFunctionObject temporalPlainYearMonthConstructor;
    private final @Nullable JSDynamicObject temporalPlainYearMonthPrototype;
    private final @Nullable JSFunctionObject temporalPlainMonthDayConstructor;
    private final @Nullable JSDynamicObject temporalPlainMonthDayPrototype;
    private final @Nullable JSFunctionObject temporalInstantConstructor;
    private final @Nullable JSDynamicObject temporalInstantPrototype;
    private final @Nullable JSFunctionObject temporalZonedDateTimeConstructor;
    private final @Nullable JSDynamicObject temporalZonedDateTimePrototype;

    // ES6:
    private final @Nullable JSFunctionObject symbolConstructor;
    private final @Nullable JSDynamicObject symbolPrototype;
    private final @Nullable JSFunctionObject mapConstructor;
    private final @Nullable JSDynamicObject mapPrototype;
    private final @Nullable JSFunctionObject setConstructor;
    private final @Nullable JSDynamicObject setPrototype;
    private final @Nullable JSFunctionObject weakRefConstructor;
    private final @Nullable JSDynamicObject weakRefPrototype;
    private final @Nullable JSFunctionObject weakMapConstructor;
    private final @Nullable JSDynamicObject weakMapPrototype;
    private final @Nullable JSFunctionObject weakSetConstructor;
    private final @Nullable JSDynamicObject weakSetPrototype;

    private final JSDynamicObject mathObject;
    private @Nullable JSDynamicObject realmBuiltinObject;
    private @Nullable Object evalFunctionObject;
    private final Object applyFunctionObject;
    private final Object callFunctionObject;
    private final Object objectToStringFunctionObject;
    private final Object errorToStringFunctionObject;
    private @Nullable Object reflectApplyFunctionObject;
    private @Nullable Object reflectConstructFunctionObject;
    private @Nullable Object commonJSRequireFunctionObject;

    /**
     * The optional globals defined during context pre-initialization, if
     * {@link JSContextOptions#PREINIT_OPTIONAL_GLOBALS} is set; null otherwise and once patched.
     */
    private @Nullable EnumSet<OptionalGlobal> preinitOptionalGlobals;
    private @Nullable Object jsonParseFunctionObject;

    private final JSFunctionObject arrayBufferConstructor;
    private final JSDynamicObject arrayBufferPrototype;
    private final @Nullable JSFunctionObject sharedArrayBufferConstructor;
    private final @Nullable JSDynamicObject sharedArrayBufferPrototype;

    @CompilationFinal(dimensions = 1) private final JSFunctionObject[] typedArrayConstructors;
    @CompilationFinal(dimensions = 1) private final JSDynamicObject[] typedArrayPrototypes;
    private final JSFunctionObject dataViewConstructor;
    private final JSDynamicObject dataViewPrototype;
    private final @Nullable JSFunctionObject jsAdapterConstructor;
    private final @Nullable JSDynamicObject jsAdapterPrototype;
    private final @Nullable JSFunctionObject javaImporterConstructor;
    private final @Nullable JSDynamicObject javaImporterPrototype;
    private final @Nullable JSFunctionObject proxyConstructor;
    private final @Nullable JSDynamicObject proxyPrototype;
    private final @Nullable JSFunctionObject finalizationRegistryConstructor;
    private final @Nullable JSDynamicObject finalizationRegistryPrototype;
    private final @Nullable JSFunctionObject disposableStackConstructor;
    private final @Nullable JSDynamicObject disposableStackPrototype;
    private final @Nullable JSFunctionObject asyncDisposableStackConstructor;
    private final @Nullable JSDynamicObject asyncDisposableStackPrototype;

    private final @Nullable JSFunctionObject iteratorConstructor;
    private final JSDynamicObject iteratorPrototype;
    private final @Nullable JSDynamicObject wrapForIteratorPrototype;
    private final @Nullable JSDynamicObject wrapForAsyncIteratorPrototype;
    private final @Nullable JSDynamicObject arrayIteratorPrototype;
    private final @Nullable JSDynamicObject setIteratorPrototype;
    private final @Nullable JSDynamicObject mapIteratorPrototype;
    private final @Nullable JSDynamicObject asyncIteratorHelperPrototype;
    private final @Nullable JSDynamicObject iteratorHelperPrototype;
    private final JSDynamicObject segmentsPrototype;
    private final JSDynamicObject segmentIteratorPrototype;
    private final @Nullable JSDynamicObject stringIteratorPrototype;
    private final @Nullable JSDynamicObject regExpStringIteratorPrototype;
    private final JSDynamicObject enumerateIteratorPrototype;
    private final JSDynamicObject forInIteratorPrototype;

    private final @Nullable JSFunctionObject generatorFunctionConstructor;
    private final @Nullable JSDynamicObject generatorFunctionPrototype;
    private final @Nullable JSDynamicObject generatorObjectPrototype;

    private final @Nullable JSFunctionObject asyncFunctionConstructor;
    private final @Nullable JSDynamicObject asyncFunctionPrototype;

    private final @Nullable JSFunctionObject asyncIteratorConstructor;
    private final @Nullable JSDynamicObject asyncIteratorPrototype;
    private final @Nullable JSDynamicObject asyncFromSyncIteratorPrototype;
    private final @Nullable JSDynamicObject asyncGeneratorObjectPrototype;
    private final @Nullable JSFunctionObject asyncGeneratorFunctionConstructor;
    private final @Nullable JSDynamicObject asyncGeneratorFunctionPrototype;

    private final JSFunctionObject throwTypeErrorFunction;
    private final Accessor throwerAccessor;

    private final @Nullable JSFunctionObject promiseConstructor;
    private final @Nullable JSDynamicObject promisePrototype;
    /** Promise combinator function objects, null when unavailable in the selected ECMAScript version. */
    private @Nullable JSFunctionObject promiseAllFunctionObject;
    private @Nullable JSFunctionObject promiseAllSettledFunctionObject;
    private @Nullable JSFunctionObject promiseAllKeyedFunctionObject;
    private @Nullable JSFunctionObject promiseAllSettledKeyedFunctionObject;
    /** Promise.resolve function object, null in ES5 mode. */
    private @Nullable JSFunctionObject promiseResolveFunctionObject;
    @CompilationFinal private @Nullable JSFunctionObject promiseReactionJob;
    @CompilationFinal private @Nullable JSFunctionObject preparedThenableJob;
    private @Nullable Object unhandledPromiseRejectionHandler;

    private final JSDynamicObject ordinaryHasInstanceFunction;
    // Unlike well-known symbols, the ECMA-402 [[FallbackSymbol]] is realm-specific.
    private final Symbol intlFallbackSymbol;

    @CompilationFinal private @Nullable JSDynamicObject javaPackageToPrimitiveFunction;

    private final JSDynamicObject arrayProtoValuesIterator;
    private final @Nullable JSFunctionObject arrayIteratorNextMethod;
    @CompilationFinal private JSFunctionObject typedArrayConstructor;
    @CompilationFinal private JSDynamicObject typedArrayPrototype;

    @CompilationFinal private @Nullable JSObject cryptoObject;

    private @Nullable JSDynamicObject preinitIntlObject;
    private @Nullable JSDynamicObject preinitConsoleBuiltinObject;
    private @Nullable JSFunctionObject preinitCryptoFunctionObject;
    private @Nullable JSObject preinitCryptoObject;
    private @Nullable JSObject preinitPerformanceObject;
    private @Nullable JSObject performanceObject;

    private volatile @Nullable Map<Object, JSArrayObject> templateRegistry;
    private volatile @Nullable Map<Object, JSArrayObject> dedentMap;

    private final JSDynamicObject globalScope;

    private final @Nullable JSDynamicObject scriptEngineImportScope;

    @CompilationFinal private TopScopeObject topScope;

    private TruffleLanguage.Env truffleLanguageEnv;

    /**
     * True while calling Error.prepareStackTrace via the stack property of an error object.
     */
    private boolean preparingStackTrace;

    /**
     * Slot for Realm-specific data of the embedder of the JS engine.
     */
    private @Nullable Object embedderData;

    /** Support for RegExp.$1. */
    private @Nullable Object staticRegexResult;
    private TruffleString staticRegexResultInputString = Strings.EMPTY_STRING;
    private @Nullable Object staticRegexResultCompiledRegex;
    private boolean staticRegexResultInvalidated;
    private long staticRegexResultFromIndex;
    private @Nullable TruffleString staticRegexResultOriginalInputString;

    private final JSFunctionObject abstractModuleSourceConstructor;
    private final JSDynamicObject abstractModuleSourcePrototype;

    /** WebAssembly support, resolved from the wasm language on first use. */
    @CompilationFinal private @Nullable WasmFunctions wasmFunctions;
    @CompilationFinal private @Nullable JSWebAssemblyTagObject wasmJSTag;

    private final @Nullable JSDynamicObject webAssemblyObject;
    private final @Nullable JSFunctionObject webAssemblyGlobalConstructor;
    private final @Nullable JSDynamicObject webAssemblyGlobalPrototype;
    private final @Nullable JSFunctionObject webAssemblyInstanceConstructor;
    private final @Nullable JSDynamicObject webAssemblyInstancePrototype;
    private final @Nullable JSFunctionObject webAssemblyMemoryConstructor;
    private final @Nullable JSDynamicObject webAssemblyMemoryPrototype;
    private final @Nullable JSFunctionObject webAssemblyModuleConstructor;
    private final @Nullable JSDynamicObject webAssemblyModulePrototype;
    private final @Nullable JSFunctionObject webAssemblyTableConstructor;
    private final @Nullable JSDynamicObject webAssemblyTablePrototype;
    private final @Nullable JSFunctionObject webAssemblyTagConstructor;
    private final @Nullable JSDynamicObject webAssemblyTagPrototype;
    private final @Nullable JSFunctionObject webAssemblyExceptionConstructor;
    private final @Nullable JSDynamicObject webAssemblyExceptionPrototype;

    private final @Nullable JSFunctionObject shadowRealmConstructor;
    private final @Nullable JSDynamicObject shadowRealmPrototype;

    private final @Nullable JSFunctionObject workerConstructor;
    private final @Nullable JSDynamicObject workerPrototype;

    private final @Nullable JSFunctionObject asyncContextSnapshotConstructor;
    private final @Nullable JSDynamicObject asyncContextSnapshotPrototype;
    private final @Nullable JSFunctionObject asyncContextVariableConstructor;
    private final @Nullable JSDynamicObject asyncContextVariablePrototype;

    /** Foreign object prototypes. */
    private final JSDynamicObject foreignIterablePrototype;
    private final JSDynamicObject foreignIteratorPrototype;

    private final @Nullable JSFunctionObject textDecoderConstructor;
    private final @Nullable JSDynamicObject textDecoderPrototype;
    private final @Nullable JSFunctionObject textEncoderConstructor;
    private final @Nullable JSDynamicObject textEncoderPrototype;

    /**
     * Local time zone ID. Initialized lazily. May be reinitialized by {@link #setLocalTimeZone}.
     */
    private @Nullable ZoneId localTimeZoneId;
    private @Nullable TimeZone localTimeZone;

    // local time zone independent formats; initialized once
    @CompilationFinal private @Nullable DateFormat jsDateFormat;
    @CompilationFinal private @Nullable DateFormat jsDateFormatBeforeYear0;
    @CompilationFinal private @Nullable DateFormat jsDateFormatAfterYear9999;
    @CompilationFinal private @Nullable DateFormat jsDateFormatISO;
    // local time zone dependent formats; may be reset multiple times
    private @Nullable DateFormat jsShortDateFormat;
    private @Nullable DateFormat jsShortDateLocalFormat;
    private @Nullable DateFormat jsShortTimeFormat;
    private @Nullable DateFormat jsShortTimeLocalFormat;
    private @Nullable DateFormat jsDateToStringFormat;

    private record LocaleCacheEntry<T>(Object locales, T value) {
        private LocaleCacheEntry {
            assert locales == Undefined.instance || locales instanceof TruffleString;
        }

        private static <T> @Nullable T lookup(@Nullable LocaleCacheEntry<T> entry, Object locales, TruffleString.EqualNode equalsNode) {
            assert locales == Undefined.instance || locales instanceof TruffleString;
            if (entry != null && (entry.locales() == locales ||
                            (entry.locales() instanceof TruffleString cachedLocale && locales instanceof TruffleString locale && Strings.equals(equalsNode, cachedLocale, locale)))) {
                return entry.value();
            }
            return null;
        }
    }

    /** String.prototype.localeCompare collator with undefined options for the last cacheable locale. */
    private @Nullable LocaleCacheEntry<JSCollatorObject> collatorCache;

    public enum DateTimeFormatCacheType {
        DATE,
        TIME,
        DATE_TIME
    }

    /** Date.prototype.toLocale*String formatters with undefined options, one locale per type. */
    private LocaleCacheEntry<JSDateTimeFormatObject> @Nullable [] dateTimeFormatCache;

    public static final long NANOSECONDS_PER_MILLISECOND = 1000000;
    public static final long NANOSECONDS_PER_SECOND = 1000 * NANOSECONDS_PER_MILLISECOND;
    private @Nullable SplittableRandom splittableRandom;
    private long seededRandomState;
    private long nanoToZeroTimeOffset;
    private @Nullable TruffleJSONParser jsonParser;

    @TruffleBoundary
    public Object parseJSON(TruffleString input) {
        // Loan the parser only while this realm owns it. A nested parse gets a separate parser.
        TruffleJSONParser parser = jsonParser;
        jsonParser = null;
        if (parser == null) {
            parser = new TruffleJSONParser(getContext());
        }
        try {
            return parser.parse(input, this);
        } finally {
            // parse clears the input reference even on a syntax error.
            jsonParser = parser;
        }
    }

    private record RealmSources(JSClock clock, @Nullable LongSupplier randomSeeds) {
    }

    // One-shot handoff during build/initialize. Consumed on this thread and restored in finally.
    @SuppressWarnings("TruffleStaticContextState")
    private static final ThreadLocal<RealmSources> INITIAL_SOURCES = new ThreadLocal<>();
    private @Nullable RealmSources sources;
    private long nanoTimeOrigin;

    /**
     * This {@link Random} field stores an instance of {@link SecureRandom}. This is to avoid making
     * `SecureRandom` reachable (and with that the {@link java.security} package) when
     * {@link ImageBuildTimeOptionsSupport#ALLOW_IO} is set to 'false'.
     */
    private @Nullable Random secureRandom;

    private final Charset charset;
    private final PrintWriterWrapper outputWriter;
    private final PrintWriterWrapper errorWriter;

    private final JSConsoleUtil consoleUtil;
    private @Nullable JSModuleLoader moduleLoader;
    private long lastAsyncEvaluationOrder;

    /**
     * ECMA2017 8.7 Agent object.
     */
    @CompilationFinal private @Nullable JSAgent agent;

    /**
     * List of realms (for V8 Realm built-in). The list is available in top-level realm only (not in
     * child realms).
     */
    private @Nullable List<@Nullable JSRealm> realmList;

    /**
     * Parent realm (for a child realm) or {@code null} for a top-level realm.
     */
    private final @Nullable JSRealm parentRealm;

    /**
     * Currently active realm in this context.
     */
    private @Nullable JSRealm currentRealm;

    /**
     * Current realm (as returned by {@code Realm.current()} V8 built-in). Not always the same as
     * {@link #currentRealm}.
     */
    private JSRealm v8RealmCurrent = this;

    /**
     * Value shared across V8 realms ({@code Realm.shared}).
     */
    Object v8RealmShared = Undefined.instance;

    /**
     * Used to the pass call site source location for caller sensitive built-in functions.
     */
    private @Nullable JavaScriptBaseNode callNode;

    /**
     * Per-realm CommonJs `require` cache.
     */
    private final @Nullable Map<TruffleFile, JSObject> commonJSRequireCache;

    /**
     * Stack of receivers of (Typed)Array.prototype.join. Used to avoid cyclic calls.
     */
    private final SimpleArrayList<Object> joinStack = new SimpleArrayList<>();

    /**
     * Cache of least recently compiled compiled regular expressions.
     */
    private @Nullable Map<Source, Object> compiledRegexCache;

    /**
     * Private MLE-only custom Path resolution callback for ESM.
     */
    private @Nullable Object customEsmPathMappingCallback;

    /**
     * Helper field for PromiseHook.TYPE_INIT event (stores the parent promise).
     */
    private @Nullable JSDynamicObject parentPromise;

    /** 0 = Number, 1 = BigInt, 2 = String. */
    private int operatorCounter = 3;

    @SuppressWarnings("this-escape")
    protected JSRealm(JSContext context, TruffleLanguage.Env env, @Nullable JSRealm parentRealm) {
        this.context = context;
        this.contextOptions = JSContextOptions.fromOptionValues(context.getLanguage().getSandboxPolicy(), env.getOptions());
        this.truffleLanguageEnv = env;

        if (!env.isPreInitialization()) {
            context.updateStableOptions(contextOptions, StableContextOptionValue.UpdateKind.UPDATE);
        }

        this.parentRealm = parentRealm;
        if (parentRealm == null) {
            // top-level realm
            this.currentRealm = this;
        } else {
            this.currentRealm = null;
            this.agent = parentRealm.agent;
        }

        // need to build Function and Function.proto in a weird order to avoid circular dependencies
        this.objectPrototype = JSObjectPrototype.create(context);

        this.functionPrototype = JSFunction.createFunctionPrototype(this, objectPrototype);

        this.objectFactories = context.newObjectFactoryRealmData();

        this.throwTypeErrorFunction = createThrowTypeErrorFunction(false);
        JSFunctionObject throwerFunction = createThrowTypeErrorFunction(true);
        this.throwerAccessor = new Accessor(throwerFunction, throwerFunction);

        if (context.isOptionAnnexB()) {
            putProtoAccessorProperty(this);
        }

        this.globalObject = JSGlobal.create(this, objectPrototype);
        this.globalScope = JSGlobal.createGlobalScope(context);
        if (context.getLanguageOptions().scriptEngineGlobalScopeImport()) {
            this.scriptEngineImportScope = JSOrdinary.createWithNullPrototypeInit(context);
        } else {
            this.scriptEngineImportScope = null;
        }
        this.topScope = createTopScope();

        this.objectConstructor = createObjectConstructor(this, objectPrototype);
        JSObjectUtil.putDataProperty(this.objectPrototype, JSObject.CONSTRUCTOR, objectConstructor, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putFunctionsFromContainer(this, this.objectPrototype, JSObjectPrototype.BUILTINS);
        this.functionConstructor = JSFunction.createFunctionConstructor(this);
        JSFunction.fillFunctionPrototype(this);

        this.applyFunctionObject = JSDynamicObject.getRequired(getFunctionPrototype(), Strings.APPLY);
        this.callFunctionObject = JSDynamicObject.getRequired(getFunctionPrototype(), Strings.CALL);
        this.objectToStringFunctionObject = JSDynamicObject.getRequired(getObjectPrototype(), Strings.TO_STRING);

        JSConstructor ctor;
        ctor = JSArray.createConstructor(this);
        this.arrayConstructor = ctor.getFunctionObject();
        this.arrayPrototype = (JSArrayObject) ctor.getPrototype();
        ctor = JSBoolean.createConstructor(this);
        this.booleanConstructor = ctor.getFunctionObject();
        this.booleanPrototype = ctor.getPrototype();
        ctor = JSNumber.createConstructor(this);
        this.numberConstructor = ctor.getFunctionObject();
        this.numberPrototype = ctor.getPrototype();
        ctor = JSString.createConstructor(this);
        this.stringConstructor = ctor.getFunctionObject();
        this.stringPrototype = ctor.getPrototype();
        ctor = JSRegExp.createConstructor(this);
        this.regExpConstructor = ctor.getFunctionObject();
        this.regExpPrototype = ctor.getPrototype();
        ctor = JSDate.createConstructor(this);
        this.dateConstructor = ctor.getFunctionObject();
        this.datePrototype = ctor.getPrototype();
        this.initialRegExpPrototypeShape = this.regExpPrototype.getShape();
        int ecmaScriptVersion = context.getLanguageOptions().ecmaScriptVersion();
        boolean es6 = ecmaScriptVersion >= JSConfig.ECMAScript2015;
        if (es6) {
            ctor = JSSymbol.createConstructor(this);
            this.symbolConstructor = ctor.getFunctionObject();
            this.symbolPrototype = ctor.getPrototype();
            ctor = JSMap.createConstructor(this);
            this.mapConstructor = ctor.getFunctionObject();
            this.mapPrototype = ctor.getPrototype();
            ctor = JSSet.createConstructor(this);
            this.setConstructor = ctor.getFunctionObject();
            this.setPrototype = ctor.getPrototype();
            ctor = JSWeakMap.createConstructor(this);
            this.weakMapConstructor = ctor.getFunctionObject();
            this.weakMapPrototype = ctor.getPrototype();
            ctor = JSWeakSet.createConstructor(this);
            this.weakSetConstructor = ctor.getFunctionObject();
            this.weakSetPrototype = ctor.getPrototype();
            ctor = JSProxy.createConstructor(this);
            this.proxyConstructor = ctor.getFunctionObject();
            this.proxyPrototype = ctor.getPrototype();
            ctor = JSPromise.createConstructor(this);
            this.promiseConstructor = ctor.getFunctionObject();
            this.promisePrototype = ctor.getPrototype();
        } else {
            this.symbolConstructor = null;
            this.symbolPrototype = null;
            this.mapConstructor = null;
            this.mapPrototype = null;
            this.setConstructor = null;
            this.setPrototype = null;
            this.weakMapConstructor = null;
            this.weakMapPrototype = null;
            this.weakSetConstructor = null;
            this.weakSetPrototype = null;
            this.proxyConstructor = null;
            this.proxyPrototype = null;
            this.promiseConstructor = null;
            this.promisePrototype = null;
        }

        this.errorConstructors = new JSFunctionObject[JSErrorType.errorTypes().length];
        this.errorPrototypes = new JSDynamicObject[JSErrorType.errorTypes().length];
        initializeErrorConstructors();
        this.errorToStringFunctionObject = JSDynamicObject.getRequired(getErrorPrototype(JSErrorType.Error), Strings.TO_STRING);
        if (env.isPreInitialization()) {
            // Keep the structured stack helpers in the image for preinitialized realms.
            this.callSiteClass = JSError.createCallSiteConstructor(this);
        }

        ctor = JSArrayBuffer.createConstructor(this);
        this.arrayBufferConstructor = ctor.getFunctionObject();
        this.arrayBufferPrototype = ctor.getPrototype();
        this.typedArrayConstructors = new JSFunctionObject[TypedArrayFactory.NUMBER_OF_ELEMENT_TYPES];
        this.typedArrayPrototypes = new JSDynamicObject[TypedArrayFactory.NUMBER_OF_ELEMENT_TYPES];
        initializeTypedArrayConstructors();
        ctor = JSDataView.createConstructor(this);
        this.dataViewConstructor = ctor.getFunctionObject();
        this.dataViewPrototype = ctor.getPrototype();

        if (contextOptions.isBigInt()) {
            ctor = JSBigInt.createConstructor(this);
            this.bigIntConstructor = ctor.getFunctionObject();
            this.bigIntPrototype = ctor.getPrototype();
        } else {
            this.bigIntConstructor = null;
            this.bigIntPrototype = null;
        }

        if (context.getLanguageOptions().iteratorHelpers()) {
            assert ecmaScriptVersion >= JSConfig.ECMAScript2018;
            ctor = JSIterator.createConstructor(this);
            this.iteratorConstructor = ctor.getFunctionObject();
            this.iteratorPrototype = ctor.getPrototype();

            this.wrapForIteratorPrototype = JSWrapForValidIterator.INSTANCE.createPrototype(this, iteratorConstructor);
            this.iteratorHelperPrototype = createIteratorHelperPrototype();
        } else {
            this.iteratorPrototype = createIteratorPrototype();

            this.iteratorConstructor = null;
            this.wrapForIteratorPrototype = null;
            this.iteratorHelperPrototype = null;
        }

        if (context.getLanguageOptions().asyncIteratorHelpers()) {
            ctor = JSAsyncIterator.createConstructor(this);
            this.asyncIteratorPrototype = ctor.getPrototype();
            this.asyncIteratorConstructor = ctor.getFunctionObject();
            this.wrapForAsyncIteratorPrototype = JSWrapForValidAsyncIterator.INSTANCE.createPrototype(this, asyncIteratorConstructor);
            this.asyncIteratorHelperPrototype = createAsyncIteratorHelperPrototype();
        } else {
            if (ecmaScriptVersion >= JSConfig.ECMAScript2018) {
                this.asyncIteratorPrototype = JSFunction.createAsyncIteratorPrototype(this);
            } else {
                this.asyncIteratorPrototype = null;
            }
            this.asyncIteratorConstructor = null;
            this.wrapForAsyncIteratorPrototype = null;
            this.asyncIteratorHelperPrototype = null;
        }

        this.arrayIteratorPrototype = es6 ? JSArrayIterator.INSTANCE.createPrototype(this, iteratorConstructor) : null;
        this.arrayIteratorNextMethod = arrayIteratorPrototype != null ? (JSFunctionObject) JSDynamicObject.getOrDefault(arrayIteratorPrototype, Strings.NEXT, null) : null;
        this.setIteratorPrototype = es6 ? JSSetIterator.INSTANCE.createPrototype(this, iteratorConstructor) : null;
        this.mapIteratorPrototype = es6 ? JSMapIterator.INSTANCE.createPrototype(this, iteratorConstructor) : null;
        this.stringIteratorPrototype = es6 ? JSStringIterator.INSTANCE.createPrototype(this, iteratorConstructor) : null;
        this.regExpStringIteratorPrototype = ecmaScriptVersion >= JSConfig.ECMAScript2019 ? createRegExpStringIteratorPrototype() : null;

        this.intlFallbackSymbol = Symbol.create(INTL_LEGACY_CONSTRUCTED_SYMBOL);
        ctor = JSCollator.createConstructor(this);
        this.collatorConstructor = ctor.getFunctionObject();
        this.collatorPrototype = ctor.getPrototype();
        ctor = JSNumberFormat.createConstructor(this);
        this.numberFormatConstructor = ctor.getFunctionObject();
        this.numberFormatPrototype = ctor.getPrototype();
        ctor = JSDateTimeFormat.createConstructor(this);
        this.dateTimeFormatConstructor = ctor.getFunctionObject();
        this.dateTimeFormatPrototype = ctor.getPrototype();
        ctor = JSPluralRules.createConstructor(this);
        this.pluralRulesConstructor = ctor.getFunctionObject();
        this.pluralRulesPrototype = ctor.getPrototype();
        ctor = JSListFormat.createConstructor(this);
        this.listFormatConstructor = ctor.getFunctionObject();
        this.listFormatPrototype = ctor.getPrototype();
        ctor = JSRelativeTimeFormat.createConstructor(this);
        this.relativeTimeFormatConstructor = ctor.getFunctionObject();
        this.relativeTimeFormatPrototype = ctor.getPrototype();
        ctor = JSSegmenter.createConstructor(this);
        this.segmenterConstructor = ctor.getFunctionObject();
        this.segmenterPrototype = ctor.getPrototype();
        this.segmentsPrototype = JSSegmenter.createSegmentsPrototype(this);
        this.segmentIteratorPrototype = JSSegmenter.createSegmentIteratorPrototype(this);
        ctor = JSDisplayNames.createConstructor(this);
        this.displayNamesConstructor = ctor.getFunctionObject();
        this.displayNamesPrototype = ctor.getPrototype();
        ctor = JSLocale.createConstructor(this);
        this.localeConstructor = ctor.getFunctionObject();
        this.localePrototype = ctor.getPrototype();

        if (ecmaScriptVersion >= JSConfig.ECMAScript2025) {
            ctor = JSDurationFormat.createConstructor(this);
            this.durationFormatConstructor = ctor.getFunctionObject();
            this.durationFormatPrototype = ctor.getPrototype();
        } else {
            this.durationFormatConstructor = null;
            this.durationFormatPrototype = null;
        }

        if (es6) {
            ctor = JSFunction.createGeneratorFunctionConstructor(this);
            this.generatorFunctionConstructor = ctor.getFunctionObject();
            this.generatorFunctionPrototype = ctor.getPrototype();
            this.generatorObjectPrototype = (JSDynamicObject) JSDynamicObject.getRequired(generatorFunctionPrototype, JSObject.PROTOTYPE);
        } else {
            this.generatorFunctionConstructor = null;
            this.generatorFunctionPrototype = null;
            this.generatorObjectPrototype = null;
        }
        this.enumerateIteratorPrototype = JSFunction.createEnumerateIteratorPrototype(this);
        this.forInIteratorPrototype = JSFunction.createForInIteratorPrototype(this);
        var valuesIterator = (JSDynamicObject) JSDynamicObject.getOrDefault(getArrayPrototype(), Symbol.SYMBOL_ITERATOR, Undefined.instance);
        assert valuesIterator != null;
        this.arrayProtoValuesIterator = valuesIterator;

        if (context.isOptionSharedArrayBuffer()) {
            ctor = JSSharedArrayBuffer.createConstructor(this);
            this.sharedArrayBufferConstructor = ctor.getFunctionObject();
            this.sharedArrayBufferPrototype = ctor.getPrototype();
        } else {
            this.sharedArrayBufferConstructor = null;
            this.sharedArrayBufferPrototype = null;
        }

        this.mathObject = JSMath.create(this);

        if (ecmaScriptVersion >= JSConfig.ECMAScript2017) {
            ctor = JSFunction.createAsyncFunctionConstructor(this);
            this.asyncFunctionConstructor = ctor.getFunctionObject();
            this.asyncFunctionPrototype = ctor.getPrototype();
        } else {
            this.asyncFunctionConstructor = null;
            this.asyncFunctionPrototype = null;
        }

        if (ecmaScriptVersion >= JSConfig.ECMAScript2018) {
            this.asyncFromSyncIteratorPrototype = JSFunction.createAsyncFromSyncIteratorPrototype(this);
            ctor = JSFunction.createAsyncGeneratorFunctionConstructor(this);
            this.asyncGeneratorFunctionConstructor = ctor.getFunctionObject();
            this.asyncGeneratorFunctionPrototype = ctor.getPrototype();
            this.asyncGeneratorObjectPrototype = (JSDynamicObject) JSDynamicObject.getRequired(asyncGeneratorFunctionPrototype, JSObject.PROTOTYPE);
        } else {
            this.asyncFromSyncIteratorPrototype = null;
            this.asyncGeneratorFunctionConstructor = null;
            this.asyncGeneratorFunctionPrototype = null;
            this.asyncGeneratorObjectPrototype = null;
        }

        if (ecmaScriptVersion >= JSConfig.ECMAScript2021) {
            ctor = JSWeakRef.createConstructor(this);
            this.weakRefConstructor = ctor.getFunctionObject();
            this.weakRefPrototype = ctor.getPrototype();

            ctor = JSFinalizationRegistry.createConstructor(this);
            this.finalizationRegistryConstructor = ctor.getFunctionObject();
            this.finalizationRegistryPrototype = ctor.getPrototype();
        } else {
            this.weakRefConstructor = null;
            this.weakRefPrototype = null;
            this.finalizationRegistryConstructor = null;
            this.finalizationRegistryPrototype = null;
        }

        if (env.isPreInitialization() || context.isOptionExplicitResourceManagement()) {
            ctor = JSDisposableStack.createConstructor(this);
            this.disposableStackConstructor = ctor.getFunctionObject();
            this.disposableStackPrototype = ctor.getPrototype();

            ctor = JSAsyncDisposableStack.createConstructor(this);
            this.asyncDisposableStackConstructor = ctor.getFunctionObject();
            this.asyncDisposableStackPrototype = ctor.getPrototype();
        } else {
            this.disposableStackConstructor = null;
            this.disposableStackPrototype = null;
            this.asyncDisposableStackConstructor = null;
            this.asyncDisposableStackPrototype = null;
        }

        this.ordinaryHasInstanceFunction = JSFunction.createOrdinaryHasInstanceFunction(this);

        boolean nashornCompat = context.isOptionNashornCompatibilityMode();
        if (nashornCompat) {
            ctor = JSAdapter.createConstructor(this);
            this.jsAdapterConstructor = ctor.getFunctionObject();
            this.jsAdapterPrototype = ctor.getPrototype();
            ctor = JavaImporter.createConstructor(this);
            this.javaImporterConstructor = ctor.getFunctionObject();
            this.javaImporterPrototype = ctor.getPrototype();
        } else {
            this.jsAdapterConstructor = null;
            this.jsAdapterPrototype = null;
            this.javaImporterConstructor = null;
            this.javaImporterPrototype = null;
        }

        this.charset = getCharsetImpl();
        this.outputWriter = new PrintWriterWrapper(env.out(), true, charset);
        this.errorWriter = new PrintWriterWrapper(env.err(), true, charset);
        this.consoleUtil = new JSConsoleUtil();

        if (context.getLanguageOptions().commonJSRequire()) {
            this.commonJSRequireCache = new HashMap<>();
        } else {
            this.commonJSRequireCache = null;
        }

        ctor = createAbstractModuleSourcePrototype();
        this.abstractModuleSourceConstructor = ctor.getFunctionObject();
        this.abstractModuleSourcePrototype = ctor.getPrototype();

        if (context.getLanguageOptions().webAssembly()) {
            ensureWasmLanguageAvailable();
            this.webAssemblyObject = JSWebAssembly.create(this);
            ctor = JSWebAssemblyModule.createConstructor(this);
            this.webAssemblyModuleConstructor = ctor.getFunctionObject();
            this.webAssemblyModulePrototype = ctor.getPrototype();
            ctor = JSWebAssemblyInstance.createConstructor(this);
            this.webAssemblyInstanceConstructor = ctor.getFunctionObject();
            this.webAssemblyInstancePrototype = ctor.getPrototype();
            ctor = JSWebAssemblyMemory.createConstructor(this);
            this.webAssemblyMemoryConstructor = ctor.getFunctionObject();
            this.webAssemblyMemoryPrototype = ctor.getPrototype();
            ctor = JSWebAssemblyTable.createConstructor(this);
            this.webAssemblyTableConstructor = ctor.getFunctionObject();
            this.webAssemblyTablePrototype = ctor.getPrototype();
            ctor = JSWebAssemblyGlobal.createConstructor(this);
            this.webAssemblyGlobalConstructor = ctor.getFunctionObject();
            this.webAssemblyGlobalPrototype = ctor.getPrototype();
            ctor = JSWebAssemblyTag.createConstructor(this);
            this.webAssemblyTagConstructor = ctor.getFunctionObject();
            this.webAssemblyTagPrototype = ctor.getPrototype();
            ctor = JSWebAssemblyException.createConstructor(this);
            this.webAssemblyExceptionConstructor = ctor.getFunctionObject();
            this.webAssemblyExceptionPrototype = ctor.getPrototype();
        } else {
            this.webAssemblyObject = null;
            this.webAssemblyGlobalConstructor = null;
            this.webAssemblyGlobalPrototype = null;
            this.webAssemblyInstanceConstructor = null;
            this.webAssemblyInstancePrototype = null;
            this.webAssemblyMemoryConstructor = null;
            this.webAssemblyMemoryPrototype = null;
            this.webAssemblyModuleConstructor = null;
            this.webAssemblyModulePrototype = null;
            this.webAssemblyTableConstructor = null;
            this.webAssemblyTablePrototype = null;
            this.webAssemblyTagConstructor = null;
            this.webAssemblyTagPrototype = null;
            this.webAssemblyExceptionConstructor = null;
            this.webAssemblyExceptionPrototype = null;
        }

        this.foreignIterablePrototype = createForeignIterablePrototype();
        this.foreignIteratorPrototype = createForeignIteratorPrototype();

        if (context.isOptionTemporal()) {
            ctor = JSTemporalPlainTime.createConstructor(this);
            this.temporalPlainTimeConstructor = ctor.getFunctionObject();
            this.temporalPlainTimePrototype = ctor.getPrototype();
            ctor = JSTemporalPlainDate.createConstructor(this);
            this.temporalPlainDateConstructor = ctor.getFunctionObject();
            this.temporalPlainDatePrototype = ctor.getPrototype();

            ctor = JSTemporalPlainDateTime.createConstructor(this);
            this.temporalPlainDateTimeConstructor = ctor.getFunctionObject();
            this.temporalPlainDateTimePrototype = ctor.getPrototype();

            ctor = JSTemporalDuration.createConstructor(this);
            this.temporalDurationConstructor = ctor.getFunctionObject();
            this.temporalDurationPrototype = ctor.getPrototype();

            ctor = JSTemporalPlainYearMonth.createConstructor(this);
            this.temporalPlainYearMonthConstructor = ctor.getFunctionObject();
            this.temporalPlainYearMonthPrototype = ctor.getPrototype();

            ctor = JSTemporalPlainMonthDay.createConstructor(this);
            this.temporalPlainMonthDayConstructor = ctor.getFunctionObject();
            this.temporalPlainMonthDayPrototype = ctor.getPrototype();

            ctor = JSTemporalInstant.createConstructor(this);
            this.temporalInstantConstructor = ctor.getFunctionObject();
            this.temporalInstantPrototype = ctor.getPrototype();

            ctor = JSTemporalZonedDateTime.createConstructor(this);
            this.temporalZonedDateTimeConstructor = ctor.getFunctionObject();
            this.temporalZonedDateTimePrototype = ctor.getPrototype();
        } else {
            this.temporalPlainTimeConstructor = null;
            this.temporalPlainTimePrototype = null;
            this.temporalPlainDateConstructor = null;
            this.temporalPlainDatePrototype = null;
            this.temporalPlainDateTimeConstructor = null;
            this.temporalPlainDateTimePrototype = null;
            this.temporalDurationConstructor = null;
            this.temporalDurationPrototype = null;
            this.temporalPlainYearMonthConstructor = null;
            this.temporalPlainYearMonthPrototype = null;
            this.temporalPlainMonthDayConstructor = null;
            this.temporalPlainMonthDayPrototype = null;
            this.temporalInstantConstructor = null;
            this.temporalInstantPrototype = null;
            this.temporalZonedDateTimeConstructor = null;
            this.temporalZonedDateTimePrototype = null;
        }

        if (context.getLanguageOptions().shadowRealm()) {
            ctor = JSShadowRealm.createConstructor(this);
            this.shadowRealmConstructor = ctor.getFunctionObject();
            this.shadowRealmPrototype = ctor.getPrototype();
        } else {
            this.shadowRealmConstructor = null;
            this.shadowRealmPrototype = null;
        }
        if (context.getLanguageOptions().worker()) {
            ctor = JSWorker.createConstructor(this);
            this.workerConstructor = ctor.getFunctionObject();
            this.workerPrototype = ctor.getPrototype();
        } else {
            this.workerConstructor = null;
            this.workerPrototype = null;
        }
        if (context.getLanguageOptions().asyncContext()) {
            ctor = JSAsyncContextSnapshot.createConstructor(this);
            this.asyncContextSnapshotConstructor = ctor.getFunctionObject();
            this.asyncContextSnapshotPrototype = ctor.getPrototype();
            ctor = JSAsyncContextVariable.createConstructor(this);
            this.asyncContextVariableConstructor = ctor.getFunctionObject();
            this.asyncContextVariablePrototype = ctor.getPrototype();
        } else {
            this.asyncContextSnapshotConstructor = null;
            this.asyncContextSnapshotPrototype = null;
            this.asyncContextVariableConstructor = null;
            this.asyncContextVariablePrototype = null;
        }

        if (contextOptions.isTextEncoding()) {
            ctor = JSTextDecoder.createConstructor(this);
            this.textDecoderConstructor = ctor.getFunctionObject();
            this.textDecoderPrototype = ctor.getPrototype();
            ctor = JSTextEncoder.createConstructor(this);
            this.textEncoderConstructor = ctor.getFunctionObject();
            this.textEncoderPrototype = ctor.getPrototype();
        } else {
            this.textDecoderConstructor = null;
            this.textDecoderPrototype = null;
            this.textEncoderConstructor = null;
            this.textEncoderPrototype = null;
        }

        // always create, regardless of context.isOptionForeignObjectPrototype()
        // we use them in some scenarios even when option is turned off
        this.foreignArrayPrototype = JSOrdinary.createInit(this, this.arrayPrototype);
        this.foreignDatePrototype = JSOrdinary.createInit(this, this.datePrototype);
        // mapPrototype can be null in ES5 mode
        this.foreignMapPrototype = JSOrdinary.createInit(this, this.mapPrototype == null ? Null.instance : this.mapPrototype);
        this.foreignStringPrototype = JSOrdinary.createInit(this, this.stringPrototype);
        this.foreignNumberPrototype = JSOrdinary.createInit(this, this.numberPrototype);
        this.foreignBooleanPrototype = JSOrdinary.createInit(this, this.booleanPrototype);
        this.foreignErrorPrototype = JSError.createForeignErrorPrototype(this);
        this.foreignFunctionPrototype = JSOrdinary.createInit(this, this.functionPrototype);
        this.foreignObjectPrototype = context.getLanguageOptions().foreignObjectPrototypeMode() == JSContextOptions.ForeignObjectPrototypeMode.SPECIALIZED_ONLY ? this.objectPrototype
                        : JSOrdinary.createInit(this, this.objectPrototype);
    }

    private void initializeTypedArrayConstructors() {
        JSConstructor taConst = JSArrayBufferView.createTypedArrayConstructor(this);
        typedArrayConstructor = taConst.getFunctionObject();
        typedArrayPrototype = taConst.getPrototype();

        for (TypedArrayFactory factory : TypedArray.factories()) {
            if (!factory.isEnabled(context)) {
                continue;
            }
            JSConstructor constructor = JSArrayBufferView.createConstructor(this, factory, taConst);
            typedArrayConstructors[factory.getFactoryIndex()] = constructor.getFunctionObject();
            typedArrayPrototypes[factory.getFactoryIndex()] = constructor.getPrototype();
        }
    }

    private void initializeErrorConstructors() {
        for (JSErrorType type : JSErrorType.errorTypes()) {
            JSConstructor errorConstructor = JSError.createErrorConstructor(this, type);
            errorConstructors[type.ordinal()] = errorConstructor.getFunctionObject();
            errorPrototypes[type.ordinal()] = errorConstructor.getPrototype();
        }
    }

    public final JSContext getContext() {
        return context;
    }

    public static JSRealm getMain(@Nullable Node node) {
        return REFERENCE.get(node);
    }

    public static JSRealm get(@Nullable Node node) {
        JSRealm mainRealm = REFERENCE.get(node);
        assert mainRealm.currentRealm != null;
        // We can skip the indirection as long as the single realm assumption is valid.
        // In the interpreter, checking the assumption would incur more overhead than the
        // indirection, so we do that only in compiled code.
        if (CompilerDirectives.inCompiledCode()) {
            if (CompilerDirectives.isPartialEvaluationConstant(node) && node != null) {
                if (JavaScriptLanguage.get(node).getJSContext().isSingleRealm()) {
                    assert mainRealm == mainRealm.currentRealm;
                    return mainRealm;
                }
                if (CompilerDirectives.isPartialEvaluationConstant(mainRealm) && node.getRootNode() instanceof JavaScriptRootNode root) {
                    return root.profileRealm(mainRealm, mainRealm.currentRealm);
                }
            }
        } else {
            assert mainRealm.currentRealm == mainRealm || !JavaScriptLanguage.get(node).getJSContext().isSingleRealm();
            if (mainRealm.currentRealm != mainRealm) {
                reportChildRealm(node);
            }
        }
        return mainRealm.currentRealm;
    }

    // A profile guard can deoptimize back to the lookup or transition that triggered it.
    // Record the child on interpreter reentry even if execution skipped the compiled guard.
    private static void reportChildRealm(@Nullable Node node) {
        if (node != null && node.getRootNode() instanceof JavaScriptRootNode root) {
            root.reportChildRealm();
        }
    }

    private boolean allowEnterLeave(@Nullable Node node, JSRealm otherRealm) {
        assert isMainRealm() && getMain(node) == this;
        // single realm assumption must be invalidated before an attempt to enter another realm
        assert !JavaScriptLanguage.get(node).getJSContext().isSingleRealm() || currentRealm == otherRealm;
        return true;
    }

    public JSRealm enterRealm(@Nullable Node node, JSRealm childRealm) {
        assert allowEnterLeave(node, childRealm);
        // Keep the enter/restore pair out of compiled paths that have only used the main
        // realm. The first real transition invalidates the profile before changing any state.
        if (CompilerDirectives.inInterpreter() || CompilerDirectives.isPartialEvaluationConstant(node)) {
            reportChildRealm(node);
        }
        assert this.currentRealm != null;
        JSRealm prev = this.currentRealm;
        this.currentRealm = childRealm;
        return prev;
    }

    public void leaveRealm(@Nullable Node node, JSRealm prevRealm) {
        assert allowEnterLeave(node, prevRealm);
        this.currentRealm = prevRealm;
    }

    public final JSFunctionObject lookupFunction(JSBuiltinsContainer container, Object key) {
        assert JSRuntime.isPropertyKey(key);
        Builtin builtin = Objects.requireNonNull(container.lookupFunctionByKey(key));
        JSFunctionData functionData = builtin.createFunctionData(context);
        return JSFunction.create(this, functionData);
    }

    public final JSFunctionObject lookupFunctionWithPrototype(JSBuiltinsContainer container, Object key, JSDynamicObject prototype, JSFunctionFactory factory) {
        assert JSRuntime.isPropertyKey(key);
        Builtin builtin = Objects.requireNonNull(container.lookupFunctionByKey(key));
        JSFunctionData functionData = builtin.createFunctionData(context);
        return JSFunction.createWithPrototype(factory, this, functionData, prototype);
    }

    public final Accessor lookupAccessor(JSBuiltinsContainer container, Object key) {
        Pair<JSBuiltin, JSBuiltin> pair = container.lookupAccessorByKey(key);
        JSBuiltin getterBuiltin = pair.getLeft();
        JSBuiltin setterBuiltin = pair.getRight();
        JSFunctionObject getterFunction = null;
        JSFunctionObject setterFunction = null;
        if (getterBuiltin != null) {
            JSFunctionData functionData = getterBuiltin.createFunctionData(context);
            getterFunction = JSFunction.create(this, functionData);
        }
        if (setterBuiltin != null) {
            JSFunctionData functionData = setterBuiltin.createFunctionData(context);
            setterFunction = JSFunction.create(this, functionData);
        }
        return new Accessor(getterFunction, setterFunction);
    }

    public static JSFunctionObject createObjectConstructor(JSRealm realm, JSDynamicObject objectPrototype) {
        JSContext context = realm.getContext();
        JSFunctionObject objectConstructor = realm.lookupFunction(ConstructorBuiltins.BUILTINS, JSOrdinary.CLASS_NAME);
        JSObjectUtil.putConstructorPrototypeProperty(objectConstructor, objectPrototype);
        JSObjectUtil.putFunctionsFromContainer(realm, objectConstructor, ObjectFunctionBuiltins.BUILTINS);
        if (context.isOptionNashornCompatibilityMode()) {
            JSObjectUtil.putFunctionsFromContainer(realm, objectConstructor, ObjectFunctionBuiltins.BUILTINS_NASHORN_COMPAT);
        }
        return objectConstructor;
    }

    public final JSFunctionObject getErrorConstructor(JSErrorType type) {
        return errorConstructors[type.ordinal()];
    }

    public final JSDynamicObject getErrorPrototype(JSErrorType type) {
        return errorPrototypes[type.ordinal()];
    }

    public final JSDynamicObject getGlobalObject() {
        return globalObject;
    }

    public final void setGlobalObject(JSDynamicObject global) {
        context.getGlobalObjectPristineAssumption().invalidate();
        this.globalObject = global;
        this.topScope = createTopScope();
    }

    private TopScopeObject createTopScope() {
        return new TopScopeObject(new Object[]{scriptEngineImportScope, new DynamicScopeWrapper(globalScope), globalObject});
    }

    public final void dispose() {
        this.globalObject = Undefined.instance;
        this.topScope = TopScopeObject.empty();
    }

    public final JSFunctionObject getObjectConstructor() {
        return objectConstructor;
    }

    public final JSDynamicObject getObjectPrototype() {
        return objectPrototype;
    }

    public final JSFunctionObject getFunctionConstructor() {
        return functionConstructor;
    }

    public final JSDynamicObject getFunctionPrototype() {
        return functionPrototype;
    }

    public final JSFunctionObject getArrayConstructor() {
        return arrayConstructor;
    }

    public final JSDynamicObject getArrayPrototype() {
        return arrayPrototype;
    }

    public final JSFunctionObject getBooleanConstructor() {
        return booleanConstructor;
    }

    public final JSDynamicObject getBooleanPrototype() {
        return booleanPrototype;
    }

    public final JSFunctionObject getNumberConstructor() {
        return numberConstructor;
    }

    public final JSDynamicObject getNumberPrototype() {
        return numberPrototype;
    }

    public final JSFunctionObject getBigIntConstructor() {
        assert bigIntConstructor != null;
        return bigIntConstructor;
    }

    public final JSDynamicObject getBigIntPrototype() {
        assert bigIntPrototype != null;
        return bigIntPrototype;
    }

    public final JSFunctionObject getStringConstructor() {
        return stringConstructor;
    }

    public final JSDynamicObject getStringPrototype() {
        return stringPrototype;
    }

    public final JSFunctionObject getRegExpConstructor() {
        return regExpConstructor;
    }

    public final JSDynamicObject getRegExpPrototype() {
        return regExpPrototype;
    }

    public final JSFunctionObject getCollatorConstructor() {
        return collatorConstructor;
    }

    public final JSDynamicObject getCollatorPrototype() {
        return collatorPrototype;
    }

    public final JSFunctionObject getNumberFormatConstructor() {
        return numberFormatConstructor;
    }

    public final JSDynamicObject getNumberFormatPrototype() {
        return numberFormatPrototype;
    }

    public final JSFunctionObject getPluralRulesConstructor() {
        return pluralRulesConstructor;
    }

    public final JSDynamicObject getPluralRulesPrototype() {
        return pluralRulesPrototype;
    }

    public final JSFunctionObject getListFormatConstructor() {
        return listFormatConstructor;
    }

    public final JSDynamicObject getListFormatPrototype() {
        return listFormatPrototype;
    }

    public final JSFunctionObject getRelativeTimeFormatConstructor() {
        return relativeTimeFormatConstructor;
    }

    public final JSDynamicObject getRelativeTimeFormatPrototype() {
        return relativeTimeFormatPrototype;
    }

    public final JSFunctionObject getDateTimeFormatConstructor() {
        return dateTimeFormatConstructor;
    }

    public final JSDynamicObject getDateTimeFormatPrototype() {
        return dateTimeFormatPrototype;
    }

    public final JSFunctionObject getDateConstructor() {
        return dateConstructor;
    }

    public final JSDynamicObject getDatePrototype() {
        return datePrototype;
    }

    public final JSFunctionObject getSegmenterConstructor() {
        return segmenterConstructor;
    }

    public final JSDynamicObject getSegmenterPrototype() {
        return segmenterPrototype;
    }

    public final JSFunctionObject getDisplayNamesConstructor() {
        return displayNamesConstructor;
    }

    public final JSDynamicObject getDisplayNamesPrototype() {
        return displayNamesPrototype;
    }

    public final JSFunctionObject getLocaleConstructor() {
        return localeConstructor;
    }

    public final JSDynamicObject getLocalePrototype() {
        return localePrototype;
    }

    public final JSFunctionObject getDurationFormatConstructor() {
        assert durationFormatConstructor != null;
        return durationFormatConstructor;
    }

    public final JSDynamicObject getDurationFormatPrototype() {
        assert durationFormatPrototype != null;
        return durationFormatPrototype;
    }

    public final JSFunctionObject getSymbolConstructor() {
        assert symbolConstructor != null;
        return symbolConstructor;
    }

    public final JSDynamicObject getSymbolPrototype() {
        assert symbolPrototype != null;
        return symbolPrototype;
    }

    public final JSFunctionObject getMapConstructor() {
        assert mapConstructor != null;
        return mapConstructor;
    }

    public final JSDynamicObject getMapPrototype() {
        assert mapPrototype != null;
        return mapPrototype;
    }

    public final JSFunctionObject getSetConstructor() {
        assert setConstructor != null;
        return setConstructor;
    }

    public final JSDynamicObject getSetPrototype() {
        assert setPrototype != null;
        return setPrototype;
    }

    public final JSFunctionObject getWeakRefConstructor() {
        assert weakRefConstructor != null;
        return weakRefConstructor;
    }

    public final JSDynamicObject getWeakRefPrototype() {
        assert weakRefPrototype != null;
        return weakRefPrototype;
    }

    public final JSFunctionObject getFinalizationRegistryConstructor() {
        assert finalizationRegistryConstructor != null;
        return finalizationRegistryConstructor;
    }

    public final JSDynamicObject getFinalizationRegistryPrototype() {
        assert finalizationRegistryPrototype != null;
        return finalizationRegistryPrototype;
    }

    public final JSFunctionObject getDisposableStackConstructor() {
        assert disposableStackConstructor != null;
        return disposableStackConstructor;
    }

    public final JSDynamicObject getDisposableStackPrototype() {
        assert disposableStackPrototype != null;
        return disposableStackPrototype;
    }

    public final JSFunctionObject getAsyncDisposableStackConstructor() {
        assert asyncDisposableStackConstructor != null;
        return asyncDisposableStackConstructor;
    }

    public final JSDynamicObject getAsyncDisposableStackPrototype() {
        assert asyncDisposableStackPrototype != null;
        return asyncDisposableStackPrototype;
    }

    public final JSFunctionObject getWeakMapConstructor() {
        assert weakMapConstructor != null;
        return weakMapConstructor;
    }

    public final JSDynamicObject getWeakMapPrototype() {
        assert weakMapPrototype != null;
        return weakMapPrototype;
    }

    public final JSFunctionObject getWeakSetConstructor() {
        assert weakSetConstructor != null;
        return weakSetConstructor;
    }

    public final JSDynamicObject getWeakSetPrototype() {
        assert weakSetPrototype != null;
        return weakSetPrototype;
    }

    public final Shape getInitialRegExpPrototypeShape() {
        return initialRegExpPrototypeShape;
    }

    public final JSFunctionObject getArrayBufferConstructor() {
        return arrayBufferConstructor;
    }

    public final JSDynamicObject getArrayBufferPrototype() {
        return arrayBufferPrototype;
    }

    public final JSFunctionObject getSharedArrayBufferConstructor() {
        assert context.isOptionSharedArrayBuffer();
        assert sharedArrayBufferConstructor != null;
        return sharedArrayBufferConstructor;
    }

    public final JSDynamicObject getSharedArrayBufferPrototype() {
        assert context.isOptionSharedArrayBuffer();
        assert sharedArrayBufferPrototype != null;
        return sharedArrayBufferPrototype;
    }

    public final JSFunctionObject getArrayBufferViewConstructor(TypedArrayFactory factory) {
        return typedArrayConstructors[factory.getFactoryIndex()];
    }

    public final JSDynamicObject getArrayBufferViewPrototype(TypedArrayFactory factory) {
        return typedArrayPrototypes[factory.getFactoryIndex()];
    }

    public final JSFunctionObject getDataViewConstructor() {
        return dataViewConstructor;
    }

    public final JSDynamicObject getDataViewPrototype() {
        return dataViewPrototype;
    }

    public final JSFunctionObject getTypedArrayConstructor() {
        return typedArrayConstructor;
    }

    public final JSDynamicObject getTypedArrayPrototype() {
        return typedArrayPrototype;
    }

    public final @Nullable JSDynamicObject getRealmBuiltinObject() {
        return realmBuiltinObject;
    }

    public final JSFunctionObject getProxyConstructor() {
        assert proxyConstructor != null;
        return proxyConstructor;
    }

    public final JSDynamicObject getProxyPrototype() {
        assert proxyPrototype != null;
        return proxyPrototype;
    }

    public final JSFunctionObject getGeneratorFunctionConstructor() {
        assert generatorFunctionConstructor != null;
        return generatorFunctionConstructor;
    }

    public final JSDynamicObject getGeneratorFunctionPrototype() {
        assert generatorFunctionPrototype != null;
        return generatorFunctionPrototype;
    }

    public final JSFunctionObject getAsyncFunctionConstructor() {
        assert asyncFunctionConstructor != null;
        return asyncFunctionConstructor;
    }

    public final JSDynamicObject getAsyncFunctionPrototype() {
        assert asyncFunctionPrototype != null;
        return asyncFunctionPrototype;
    }

    public final JSFunctionObject getAsyncGeneratorFunctionConstructor() {
        assert asyncGeneratorFunctionConstructor != null;
        return asyncGeneratorFunctionConstructor;
    }

    public final JSDynamicObject getAsyncGeneratorFunctionPrototype() {
        assert asyncGeneratorFunctionPrototype != null;
        return asyncGeneratorFunctionPrototype;
    }

    public final JSDynamicObject getEnumerateIteratorPrototype() {
        return enumerateIteratorPrototype;
    }

    public final JSDynamicObject getForInIteratorPrototype() {
        return forInIteratorPrototype;
    }

    public final JSDynamicObject getGeneratorObjectPrototype() {
        assert generatorObjectPrototype != null;
        return generatorObjectPrototype;
    }

    public final JSDynamicObject getAsyncGeneratorObjectPrototype() {
        assert asyncGeneratorObjectPrototype != null;
        return asyncGeneratorObjectPrototype;
    }

    public final JSFunctionObject getJavaImporterConstructor() {
        assert javaImporterConstructor != null;
        return javaImporterConstructor;
    }

    public final JSDynamicObject getJavaImporterPrototype() {
        assert javaImporterPrototype != null;
        return javaImporterPrototype;
    }

    public final JSDynamicObject getJavaPackageToPrimitiveFunction() {
        assert javaPackageToPrimitiveFunction != null;
        return javaPackageToPrimitiveFunction;
    }

    public final JSFunctionObject getTemporalPlainTimeConstructor() {
        assert temporalPlainTimeConstructor != null;
        return temporalPlainTimeConstructor;
    }

    public final JSDynamicObject getTemporalPlainTimePrototype() {
        assert temporalPlainTimePrototype != null;
        return temporalPlainTimePrototype;
    }

    public final JSFunctionObject getTemporalPlainDateConstructor() {
        assert temporalPlainDateConstructor != null;
        return temporalPlainDateConstructor;
    }

    public final JSDynamicObject getTemporalPlainDatePrototype() {
        assert temporalPlainDatePrototype != null;
        return temporalPlainDatePrototype;
    }

    public final JSFunctionObject getTemporalPlainDateTimeConstructor() {
        assert temporalPlainDateTimeConstructor != null;
        return temporalPlainDateTimeConstructor;
    }

    public final JSDynamicObject getTemporalPlainDateTimePrototype() {
        assert temporalPlainDateTimePrototype != null;
        return temporalPlainDateTimePrototype;
    }

    public final JSFunctionObject getTemporalDurationConstructor() {
        assert temporalDurationConstructor != null;
        return temporalDurationConstructor;
    }

    public final JSDynamicObject getTemporalDurationPrototype() {
        assert temporalDurationPrototype != null;
        return temporalDurationPrototype;
    }

    public final JSFunctionObject getTemporalPlainYearMonthConstructor() {
        assert temporalPlainYearMonthConstructor != null;
        return temporalPlainYearMonthConstructor;
    }

    public JSDynamicObject getTemporalPlainYearMonthPrototype() {
        assert temporalPlainYearMonthPrototype != null;
        return temporalPlainYearMonthPrototype;
    }

    public JSFunctionObject getTemporalPlainMonthDayConstructor() {
        assert temporalPlainMonthDayConstructor != null;
        return temporalPlainMonthDayConstructor;
    }

    public JSDynamicObject getTemporalPlainMonthDayPrototype() {
        assert temporalPlainMonthDayPrototype != null;
        return temporalPlainMonthDayPrototype;
    }

    public JSFunctionObject getTemporalInstantConstructor() {
        assert temporalInstantConstructor != null;
        return temporalInstantConstructor;
    }

    public JSDynamicObject getTemporalInstantPrototype() {
        assert temporalInstantPrototype != null;
        return temporalInstantPrototype;
    }

    public JSFunctionObject getTemporalZonedDateTimeConstructor() {
        assert temporalZonedDateTimeConstructor != null;
        return temporalZonedDateTimeConstructor;
    }

    public JSDynamicObject getTemporalZonedDateTimePrototype() {
        assert temporalZonedDateTimePrototype != null;
        return temporalZonedDateTimePrototype;
    }

    public final JSDynamicObject getForeignArrayPrototype() {
        return foreignArrayPrototype;
    }

    public final JSDynamicObject getForeignDatePrototype() {
        return foreignDatePrototype;
    }

    public JSDynamicObject getForeignMapPrototype() {
        return foreignMapPrototype;
    }

    public JSDynamicObject getForeignStringPrototype() {
        return foreignStringPrototype;
    }

    public JSDynamicObject getForeignNumberPrototype() {
        return foreignNumberPrototype;
    }

    public JSDynamicObject getForeignBooleanPrototype() {
        return foreignBooleanPrototype;
    }

    public JSDynamicObject getForeignErrorPrototype() {
        return foreignErrorPrototype;
    }

    public JSDynamicObject getForeignFunctionPrototype() {
        return foreignFunctionPrototype;
    }

    public JSDynamicObject getForeignObjectPrototype() {
        return foreignObjectPrototype;
    }

    /**
     * Registers {@code prototype} as the JS prototype of all non-JS objects in this realm whose
     * interop meta-object ({@link InteropLibrary#getMetaObject}) is {@code metaObject}. A
     * registered prototype takes precedence over the trait-based foreign prototypes (e.g.,
     * {@link #getForeignArrayPrototype()}); to keep the trait-based behavior, the registered
     * prototype should inherit from the appropriate foreign prototype.
     * <p>
     * Meta-objects are compared by identity, except for host objects, which are compared by their
     * unwrapped host class. Registrations are per realm, and survive context pre-initialization
     * together with the realm. Passing {@code null} as {@code prototype} removes the registration.
     *
     * @param metaObject the interop meta-object of the objects that get the prototype
     * @param prototype the prototype, or {@code null} to remove the registration
     */
    @TruffleBoundary
    public void registerForeignPrototype(Object metaObject, @Nullable JSDynamicObject prototype) {
        Objects.requireNonNull(metaObject, "metaObject");
        if (metaObject instanceof JSDynamicObject) {
            throw new IllegalArgumentException("metaObject must not be a JavaScript object");
        }
        Object hostClass = getHostClass(metaObject);
        boolean hostKey = hostClass != null;
        Object key = hostClass != null ? hostClass : metaObject;
        ForeignPrototypeEntry[] entries = foreignPrototypeEntries;
        List<ForeignPrototypeEntry> newEntries = new ArrayList<>(entries.length + 1);
        boolean newHostKeys = false;
        for (ForeignPrototypeEntry entry : entries) {
            if (entry.key() != key) {
                newEntries.add(entry);
                newHostKeys |= isHostKey(entry.key());
            }
        }
        if (prototype != null) {
            newEntries.add(new ForeignPrototypeEntry(key, prototype));
            newHostKeys |= hostKey;
            context.invalidateForeignPrototypeRegistryUnusedAssumption();
        }
        foreignPrototypeHostKeys = newHostKeys;
        foreignPrototypeEntries = newEntries.toArray(ForeignPrototypeEntry.EMPTY);
    }

    private static boolean isHostKey(Object key) {
        return key instanceof Class<?>;
    }

    /**
     * Whether this realm has any foreign prototype registered with
     * {@link #registerForeignPrototype}.
     */
    public boolean hasRegisteredForeignPrototypes() {
        return foreignPrototypeEntries.length != 0;
    }

    /**
     * Returns the prototype registered for the interop meta-object {@code metaObject}, or
     * {@code null} if none.
     */
    public @Nullable JSDynamicObject getRegisteredForeignPrototype(Object metaObject) {
        ForeignPrototypeEntry[] entries = foreignPrototypeEntries;
        for (int i = 0; i < entries.length; i++) {
            if (entries[i].key() == metaObject) {
                return entries[i].prototype();
            }
        }
        if (foreignPrototypeHostKeys) {
            return getRegisteredForeignPrototypeForHostObject(metaObject);
        }
        return null;
    }

    @TruffleBoundary
    private @Nullable JSDynamicObject getRegisteredForeignPrototypeForHostObject(Object metaObject) {
        Object hostClass = getHostClass(metaObject);
        if (hostClass != null) {
            for (ForeignPrototypeEntry entry : foreignPrototypeEntries) {
                if (entry.key() == hostClass) {
                    return entry.prototype();
                }
            }
        }
        return null;
    }

    /**
     * Returns the host class wrapped by a host meta-object, or {@code null}. Host meta-objects are
     * not identity-stable (a new wrapper may be returned for every
     * {@link InteropLibrary#getMetaObject} call), so they are keyed by the class.
     */
    private static @Nullable Object getHostClass(Object metaObject) {
        InteropLibrary interop = InteropLibrary.getUncached(metaObject);
        if (interop.isHostObject(metaObject)) {
            try {
                Object hostObject = interop.asHostObject(metaObject);
                if (hostObject instanceof Class<?>) {
                    return hostObject;
                }
            } catch (UnsupportedMessageException | HeapIsolationException e) {
                // not a host class
            }
        }
        return null;
    }

    public final Map<Object, JSArrayObject> getTemplateRegistry() {
        if (templateRegistry == null) {
            createTemplateRegistry();
        }
        assert templateRegistry != null;
        return templateRegistry;
    }

    @TruffleBoundary
    private void createTemplateRegistry() {
        if (templateRegistry == null) {
            templateRegistry = new WeakHashMap<>();
        }
    }

    public final Map<Object, JSArrayObject> getDedentMap() {
        if (dedentMap == null) {
            createDedentMap();
        }
        assert dedentMap != null;
        return dedentMap;
    }

    @TruffleBoundary
    private void createDedentMap() {
        if (dedentMap == null) {
            dedentMap = new WeakHashMap<>();
        }
    }

    public final Object getEvalFunctionObject() {
        assert evalFunctionObject != null;
        return evalFunctionObject;
    }

    public final Object getApplyFunctionObject() {
        return applyFunctionObject;
    }

    public final Object getCallFunctionObject() {
        return callFunctionObject;
    }

    public final Object getObjectToStringFunctionObject() {
        return objectToStringFunctionObject;
    }

    public final Object getErrorToStringFunctionObject() {
        return errorToStringFunctionObject;
    }

    public final @Nullable Object getReflectApplyFunctionObject() {
        return reflectApplyFunctionObject;
    }

    public final @Nullable Object getReflectConstructFunctionObject() {
        return reflectConstructFunctionObject;
    }

    public final Object getCommonJSRequireFunctionObject() {
        assert commonJSRequireFunctionObject != null;
        return commonJSRequireFunctionObject;
    }

    public final Object getJsonParseFunctionObject() {
        assert jsonParseFunctionObject != null;
        return jsonParseFunctionObject;
    }

    public final JSFunctionObject getPromiseAllFunctionObject() {
        assert promiseAllFunctionObject != null;
        return promiseAllFunctionObject;
    }

    public final JSFunctionObject getPromiseAllSettledFunctionObject() {
        assert promiseAllSettledFunctionObject != null;
        return promiseAllSettledFunctionObject;
    }

    public final JSFunctionObject getPromiseAllKeyedFunctionObject() {
        assert promiseAllKeyedFunctionObject != null;
        return promiseAllKeyedFunctionObject;
    }

    public final JSFunctionObject getPromiseAllSettledKeyedFunctionObject() {
        assert promiseAllSettledKeyedFunctionObject != null;
        return promiseAllSettledKeyedFunctionObject;
    }

    public final JSFunctionObject getPromiseResolveFunctionObject() {
        assert promiseResolveFunctionObject != null;
        return promiseResolveFunctionObject;
    }

    /** Reactions without host bindings can share one internal function per realm. */
    final JSFunctionObject getPromiseReactionJob() {
        JSFunctionObject job = promiseReactionJob;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, job == null)) {
            // Shared code can see an uninitialized job once per realm.
            enterOncePerContextBranch();
            job = createPromiseReactionJob();
        }
        return job;
    }

    @TruffleBoundary
    private JSFunctionObject createPromiseReactionJob() {
        JSFunctionData data = context.getOrCreateBuiltinFunctionData(BuiltinFunctionKey.PromiseReactionJob, PromiseReactionJobNode::createPromiseReactionJobImpl);
        return promiseReactionJob = JSFunction.create(this, data);
    }

    final JSFunctionObject getPreparedThenableJob() {
        JSFunctionObject job = preparedThenableJob;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, job == null)) {
            enterOncePerContextBranch();
            job = createPreparedThenableJob();
        }
        return job;
    }

    @TruffleBoundary
    private JSFunctionObject createPreparedThenableJob() {
        JSFunctionData data = context.getOrCreateBuiltinFunctionData(BuiltinFunctionKey.PreparedThenableJob, CreateResolvingFunctionNode::createPreparedThenableJobImpl);
        return preparedThenableJob = JSFunction.create(this, data);
    }

    public final @Nullable Object getUnhandledPromiseRejectionHandler() {
        return unhandledPromiseRejectionHandler;
    }

    private static void putProtoAccessorProperty(final JSRealm realm) {
        JSContext context = realm.getContext();
        assert context.protoGetterFunctionData != null && context.protoSetterFunctionData != null;
        JSDynamicObject getProto = JSFunction.create(realm, context.protoGetterFunctionData);
        JSDynamicObject setProto = JSFunction.create(realm, context.protoSetterFunctionData);

        // ES6 draft annex, B.2.2 Additional Properties of the Object.prototype Object
        JSObjectUtil.putBuiltinAccessorProperty(realm.getObjectPrototype(), JSObject.PROTO, getProto, setProto);
    }

    public final JSFunctionObject getThrowTypeErrorFunction() {
        assert throwTypeErrorFunction != null;
        return throwTypeErrorFunction;
    }

    public final Accessor getThrowerAccessor() {
        assert throwerAccessor != null;
        return throwerAccessor;
    }

    public JSFunctionObject getIteratorConstructor() {
        assert iteratorConstructor != null;
        return iteratorConstructor;
    }

    public JSFunctionObject getAsyncIteratorConstructor() {
        assert asyncIteratorConstructor != null;
        return asyncIteratorConstructor;
    }

    public JSDynamicObject getIteratorPrototype() {
        return iteratorPrototype;
    }

    public JSDynamicObject getWrapForIteratorPrototype() {
        assert wrapForIteratorPrototype != null;
        return wrapForIteratorPrototype;
    }

    public JSDynamicObject getWrapForAsyncIteratorPrototype() {
        assert wrapForAsyncIteratorPrototype != null;
        return wrapForAsyncIteratorPrototype;
    }

    public JSDynamicObject getAsyncIteratorPrototype() {
        assert asyncIteratorPrototype != null;
        return asyncIteratorPrototype;
    }

    public JSDynamicObject getAsyncFromSyncIteratorPrototype() {
        assert asyncFromSyncIteratorPrototype != null;
        return asyncFromSyncIteratorPrototype;
    }

    public JSDynamicObject getArrayIteratorPrototype() {
        assert arrayIteratorPrototype != null;
        return arrayIteratorPrototype;
    }

    public JSDynamicObject getSetIteratorPrototype() {
        assert setIteratorPrototype != null;
        return setIteratorPrototype;
    }

    public JSDynamicObject getMapIteratorPrototype() {
        assert mapIteratorPrototype != null;
        return mapIteratorPrototype;
    }

    public JSDynamicObject getIteratorHelperPrototype() {
        assert iteratorHelperPrototype != null;
        return iteratorHelperPrototype;
    }

    public JSDynamicObject getAsyncIteratorHelperPrototype() {
        assert asyncIteratorHelperPrototype != null;
        return asyncIteratorHelperPrototype;
    }

    public JSDynamicObject getStringIteratorPrototype() {
        assert stringIteratorPrototype != null;
        return stringIteratorPrototype;
    }

    public JSDynamicObject getRegExpStringIteratorPrototype() {
        assert regExpStringIteratorPrototype != null;
        return regExpStringIteratorPrototype;
    }

    public JSDynamicObject getSegmentsPrototype() {
        return segmentsPrototype;
    }

    public JSDynamicObject getSegmentIteratorPrototype() {
        return segmentIteratorPrototype;
    }

    /**
     * Creates the %ThrowTypeError% function object. It is used where a function is needed that
     * always throws a TypeError, including getters and setters for restricted (i.e. deprecated)
     * function and arguments object properties (namely, 'caller', 'callee', 'arguments') that may
     * not be accessed in strict mode.
     */
    private JSFunctionObject createThrowTypeErrorFunction(boolean restrictedProperty) {
        CompilerAsserts.neverPartOfCompilation();
        JSFunctionObject thrower = JSFunction.create(this, restrictedProperty ? context.throwTypeErrorRestrictedPropertyFunctionData : context.throwTypeErrorFunctionData);
        thrower.preventExtensions(true);
        thrower.setIntegrityLevel(true, true);
        return thrower;
    }

    public JSFunctionObject getPromiseConstructor() {
        assert promiseConstructor != null;
        return promiseConstructor;
    }

    public JSDynamicObject getPromisePrototype() {
        assert promisePrototype != null;
        return promisePrototype;
    }

    public final JSObjectFactory.RealmData getObjectFactories() {
        assert objectFactories != null;
        return objectFactories;
    }

    public final JSFunctionObject getShadowRealmConstructor() {
        assert shadowRealmConstructor != null;
        return shadowRealmConstructor;
    }

    public final JSDynamicObject getShadowRealmPrototype() {
        assert shadowRealmPrototype != null;
        return shadowRealmPrototype;
    }

    public final JSFunctionObject getWorkerConstructor() {
        assert workerConstructor != null;
        return workerConstructor;
    }

    public final JSDynamicObject getWorkerPrototype() {
        assert workerPrototype != null;
        return workerPrototype;
    }

    public final JSFunctionObject getAsyncContextSnapshotConstructor() {
        assert asyncContextSnapshotConstructor != null;
        return asyncContextSnapshotConstructor;
    }

    public final JSDynamicObject getAsyncContextSnapshotPrototype() {
        assert asyncContextSnapshotPrototype != null;
        return asyncContextSnapshotPrototype;
    }

    public final JSFunctionObject getAsyncContexVariableConstructor() {
        assert asyncContextVariableConstructor != null;
        return asyncContextVariableConstructor;
    }

    public final JSDynamicObject getAsyncContextVariablePrototype() {
        assert asyncContextVariablePrototype != null;
        return asyncContextVariablePrototype;
    }

    public final JSContextOptions getContextOptions() {
        return contextOptions;
    }

    public void setupGlobals() {
        CompilerAsserts.neverPartOfCompilation("do not setup globals from compiled code");
        long time = context.getLanguageOptions().profileTime() ? System.nanoTime() : 0L;

        JSDynamicObject global = getGlobalObject();
        putGlobalProperty(JSOrdinary.CLASS_NAME, getObjectConstructor());
        putGlobalProperty(JSFunction.CLASS_NAME, getFunctionConstructor());
        putGlobalProperty(JSArray.CLASS_NAME, getArrayConstructor());
        putGlobalProperty(JSString.CLASS_NAME, getStringConstructor());
        putGlobalProperty(JSDate.CLASS_NAME, getDateConstructor());
        putGlobalProperty(JSNumber.CLASS_NAME, getNumberConstructor());
        putGlobalProperty(JSBoolean.CLASS_NAME, getBooleanConstructor());
        putGlobalProperty(JSRegExp.CLASS_NAME, getRegExpConstructor());
        putGlobalProperty(JSMath.CLASS_NAME, mathObject);
        putGlobalProperty(JSON.CLASS_NAME, JSON.create(this));

        JSObjectUtil.putDataProperty(global, Strings.NAN, Double.NaN);
        JSObjectUtil.putDataProperty(global, Strings.INFINITY, Double.POSITIVE_INFINITY);
        JSObjectUtil.putDataProperty(global, Undefined.NAME, Undefined.instance);

        JSObjectUtil.putFunctionsFromContainer(this, global, GlobalBuiltins.GLOBAL_FUNCTIONS);

        this.evalFunctionObject = JSObject.get(global, JSGlobal.EVAL_NAME);
        JSDynamicObject jsonBuiltin = (JSDynamicObject) JSObject.get(global, JSON.CLASS_NAME);
        this.jsonParseFunctionObject = JSObject.get(jsonBuiltin, Strings.PARSE);

        boolean webassembly = getContextOptions().isWebAssembly();
        for (JSErrorType type : JSErrorType.errorTypes()) {
            switch (type) {
                case CompileError:
                case LinkError:
                case RuntimeError:
                    if (webassembly) {
                        assert webAssemblyObject != null;
                        JSObjectUtil.putDataProperty(webAssemblyObject, Strings.fromJavaString(type.name()), getErrorConstructor(type), JSAttributes.getDefaultNotEnumerable());
                    }
                    break;
                case AggregateError:
                    if (context.getEcmaScriptVersion() >= JSConfig.ECMAScript2021) {
                        putGlobalProperty(Strings.fromJavaString(type.name()), getErrorConstructor(type));
                    }
                    break;
                case SuppressedError:
                    break;
                default:
                    putGlobalProperty(Strings.fromJavaString(type.name()), getErrorConstructor(type));
                    break;
            }
        }

        putGlobalProperty(JSArrayBuffer.CLASS_NAME, getArrayBufferConstructor());
        for (TypedArrayFactory factory : TypedArray.factories()) {
            if (!factory.isEnabled(context)) {
                continue;
            }
            putGlobalProperty(factory.getName(), getArrayBufferViewConstructor(factory));
        }
        putGlobalProperty(JSDataView.CLASS_NAME, getDataViewConstructor());

        if (getContextOptions().isBigInt()) {
            putGlobalProperty(JSBigInt.CLASS_NAME, getBigIntConstructor());
        }

        if (context.isOptionNashornCompatibilityMode()) {
            initGlobalNashornExtensions();
            removeNashornIncompatibleBuiltins();
        }
        if (getContextOptions().isScriptEngineGlobalScopeImport()) {
            TruffleString builtin = Strings.IMPORT_SCRIPT_ENGINE_GLOBAL_BINDINGS;
            assert scriptEngineImportScope != null;
            JSObjectUtil.putDataProperty(scriptEngineImportScope, builtin, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, builtin),
                            JSAttributes.notConfigurableNotEnumerableNotWritable());
        }
        if (getContextOptions().isPolyglotBuiltin() && (getEnv().isPolyglotEvalAllowed(null) || getEnv().isPolyglotBindingsAccessAllowed())) {
            setupPolyglot();
        }
        if (getContextOptions().isDebugBuiltin()) {
            putGlobalProperty(Strings.fromJavaString(getContextOptions().getDebugPropertyName()), createDebugObject());
        }
        if (context.isOptionMleBuiltin()) {
            putGlobalProperty(Strings.fromJavaString(JSContextOptions.MLE_PROPERTY_NAME), createMleObject());
        }
        if (getContextOptions().isTest262Mode()) {
            addTest262Global();
        }
        if (getContextOptions().isTestV8Mode()) {
            putGlobalProperty(JSTestV8.CLASS_NAME, JSTestV8.create(this));
        }
        if (getContextOptions().isV8RealmBuiltin()) {
            initRealmBuiltinObject();
        }
        if (context.getEcmaScriptVersion() >= 6) {
            Object parseInt = JSObject.get(global, Strings.PARSE_INT);
            Object parseFloat = JSObject.get(global, Strings.PARSE_FLOAT);
            putProperty(getNumberConstructor(), Strings.PARSE_INT, parseInt);
            putProperty(getNumberConstructor(), Strings.PARSE_FLOAT, parseFloat);

            putGlobalProperty(JSMap.CLASS_NAME, getMapConstructor());
            putGlobalProperty(JSSet.CLASS_NAME, getSetConstructor());
            putGlobalProperty(JSWeakMap.CLASS_NAME, getWeakMapConstructor());
            putGlobalProperty(JSWeakSet.CLASS_NAME, getWeakSetConstructor());
            putGlobalProperty(JSSymbol.CLASS_NAME, getSymbolConstructor());
            setupPredefinedSymbols(getSymbolConstructor());
            if (context.getEcmaScriptVersion() >= JSConfig.StagingECMAScriptVersion) {
                JSObjectUtil.putDataProperty(getFunctionPrototype(), Symbol.SYMBOL_METADATA, Null.instance, JSAttributes.notConfigurableNotEnumerableNotWritable());
            }

            JSDynamicObject reflectObject = createReflect();
            putGlobalProperty(REFLECT_CLASS_NAME, reflectObject);
            this.reflectApplyFunctionObject = JSObject.get(reflectObject, Strings.APPLY);
            this.reflectConstructFunctionObject = JSObject.get(reflectObject, Strings.CONSTRUCT);

            putGlobalProperty(JSProxy.CLASS_NAME, getProxyConstructor());
            putGlobalProperty(JSPromise.CLASS_NAME, getPromiseConstructor());
            this.promiseAllFunctionObject = (JSFunctionObject) JSObject.get(getPromiseConstructor(), Strings.ALL);
            if (context.getEcmaScriptVersion() >= JSConfig.ECMAScript2020) {
                this.promiseAllSettledFunctionObject = (JSFunctionObject) JSObject.get(getPromiseConstructor(), Strings.ALL_SETTLED);
            }
            if (context.getEcmaScriptVersion() >= JSConfig.StagingECMAScriptVersion) {
                this.promiseAllKeyedFunctionObject = (JSFunctionObject) JSObject.get(getPromiseConstructor(), Strings.ALL_KEYED);
                this.promiseAllSettledKeyedFunctionObject = (JSFunctionObject) JSObject.get(getPromiseConstructor(), Strings.ALL_SETTLED_KEYED);
            }
            this.promiseResolveFunctionObject = (JSFunctionObject) JSObject.get(getPromiseConstructor(), Strings.RESOLVE);
        }
        if (getContextOptions().isIteratorHelpers()) {
            putGlobalProperty(JSIterator.CLASS_NAME, getIteratorConstructor());
        }
        if (getContextOptions().isAsyncIteratorHelpers()) {
            putGlobalProperty(JSAsyncIterator.CLASS_NAME, getAsyncIteratorConstructor());
        }

        if (context.isOptionSharedArrayBuffer()) {
            putGlobalProperty(JSSharedArrayBuffer.CLASS_NAME, getSharedArrayBufferConstructor());
        }
        if (getContextOptions().isAtomics()) {
            putGlobalProperty(ATOMICS_CLASS_NAME, createAtomics());
        }
        if (context.getEcmaScriptVersion() >= JSConfig.ECMAScript2019) {
            putGlobalProperty(Strings.GLOBAL_THIS, global);
        }
        if (context.getEcmaScriptVersion() >= JSConfig.ECMAScript2021) {
            putGlobalProperty(JSWeakRef.CLASS_NAME, getWeakRefConstructor());
            putGlobalProperty(JSFinalizationRegistry.CLASS_NAME, getFinalizationRegistryConstructor());
        }
        if (getContextOptions().isGraalBuiltin()) {
            putGraalObject();
        }
        if (webassembly) {
            assert webAssemblyObject != null;
            putGlobalProperty(JSWebAssembly.CLASS_NAME, webAssemblyObject);
            assert webAssemblyGlobalConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyGlobalConstructor), webAssemblyGlobalConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyInstanceConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyInstanceConstructor), webAssemblyInstanceConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyMemoryConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyMemoryConstructor), webAssemblyMemoryConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyModuleConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyModuleConstructor), webAssemblyModuleConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyTableConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyTableConstructor), webAssemblyTableConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyTagConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyTagConstructor), webAssemblyTagConstructor, JSAttributes.getDefaultNotEnumerable());
            assert webAssemblyExceptionConstructor != null;
            JSObjectUtil.putDataProperty(webAssemblyObject, JSFunction.getName(webAssemblyExceptionConstructor), webAssemblyExceptionConstructor, JSAttributes.getDefaultNotEnumerable());
        }
        if (getContextOptions().isOperatorOverloading()) {
            JSObjectUtil.putFunctionsFromContainer(this, global, OperatorsBuiltins.BUILTINS);
        }
        if (context.isOptionTemporal()) {
            addTemporalGlobals();
        }
        if (getContextOptions().isShadowRealm()) {
            putGlobalProperty(JSShadowRealm.CLASS_NAME, getShadowRealmConstructor());
        }
        if (getContextOptions().isWorker()) {
            putGlobalProperty(JSWorker.CLASS_NAME, getWorkerConstructor());
        }
        if (getContextOptions().isAsyncContext()) {
            putGlobalProperty(JSAsyncContext.CLASS_NAME, JSAsyncContext.create(this));
        }
        if (getContextOptions().isTextEncoding()) {
            assert textEncoderConstructor != null && textDecoderConstructor != null;
            putGlobalProperty(JSTextEncoder.CLASS_NAME, textEncoderConstructor);
            putGlobalProperty(JSTextDecoder.CLASS_NAME, textDecoderConstructor);
        }

        if (context.getLanguageOptions().profileTime()) {
            getOutputWriter().println("SetupGlobals: " + (System.nanoTime() - time) / 1000000);
        }
    }

    private void initGlobalNashornExtensions() {
        assert getContext().isOptionNashornCompatibilityMode();
        assert jsAdapterConstructor != null;
        putGlobalProperty(JSAdapter.CLASS_NAME, jsAdapterConstructor);
        putGlobalProperty(Strings.EXIT, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.EXIT));
        if (!getContextOptions().isShell()) {
            putGlobalProperty(Strings.QUIT, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.QUIT));
        } // else 'quit' built-in will be defined together with GLOBAL_SHELL built-ins
        putGlobalProperty(Strings.PARSE_TO_JSON, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.PARSE_TO_JSON));
    }

    private void removeNashornIncompatibleBuiltins() {
        assert getContext().isOptionNashornCompatibilityMode();

        // Nashorn has no join method on TypedArrays
        JSObject.delete(typedArrayPrototype, Strings.JOIN);
    }

    private void addPrintGlobals() {
        if (getContextOptions().isPrint()) {
            putGlobalProperty(Strings.PRINT, lookupFunction(GlobalBuiltins.GLOBAL_PRINT, Strings.PRINT));
            putGlobalProperty(Strings.PRINT_ERR, lookupFunction(GlobalBuiltins.GLOBAL_PRINT, Strings.PRINT_ERR));
        }
    }

    @TruffleBoundary
    private void addCommonJSGlobals() {
        if (getContextOptions().isCommonJSRequire()) {
            validateCommonJSRequireCwd();
            defineCommonJSGlobals();
        }
    }

    /** Checks the CommonJS root folder option against the run-time file system. */
    @TruffleBoundary
    private void validateCommonJSRequireCwd() {
        String cwdOption = getContextOptions().getRequireCwd();
        try {
            if (!cwdOption.isEmpty()) {
                TruffleFile cwdFile = getEnv().getPublicTruffleFile(cwdOption);
                if (!cwdFile.exists()) {
                    throw Errors.createError("Invalid CommonJS root folder: " + cwdOption);
                }
            }
        } catch (SecurityException | UnsupportedOperationException | IllegalArgumentException se) {
            throw Errors.createError("Access denied to CommonJS root folder: " + cwdOption);
        }
    }

    @TruffleBoundary
    private void defineCommonJSGlobals() {
        // Define `require` and other globals in global scope.
        JSBuiltinsContainer builtins = GlobalCommonJSRequireBuiltins.GLOBAL_COMMONJS_REQUIRE_EXTENSIONS;
        JSDynamicObject requireFunction = lookupFunction(builtins, Strings.REQUIRE_PROPERTY_NAME);
        JSDynamicObject resolveFunction = lookupFunction(builtins, Strings.RESOLVE_PROPERTY_NAME);
        JSObject.set(requireFunction, Strings.RESOLVE_PROPERTY_NAME, resolveFunction);
        putGlobalProperty(Strings.REQUIRE_PROPERTY_NAME, requireFunction);
        JSDynamicObject dirnameGetter = lookupFunction(builtins, GlobalCommonJSRequireBuiltins.GlobalRequire.dirnameGetter.getKey());
        JSObject.defineOwnProperty(getGlobalObject(), Strings.DIRNAME_VAR_NAME, PropertyDescriptor.createAccessor(dirnameGetter, Undefined.instance, false, false));
        JSDynamicObject filenameGetter = lookupFunction(builtins, GlobalCommonJSRequireBuiltins.GlobalRequire.filenameGetter.getKey());
        JSObject.defineOwnProperty(getGlobalObject(), Strings.FILENAME_VAR_NAME, PropertyDescriptor.createAccessor(filenameGetter, Undefined.instance, false, false));
        // Changing these flags after installing other globals can replay the later shape transitions.
        boolean configurable = getContextOptions().isCommonJSConfigurableModuleExports();
        JSDynamicObject moduleGetter = lookupFunction(builtins, GlobalCommonJSRequireBuiltins.GlobalRequire.globalModuleGetter.getKey());
        JSObject.defineOwnProperty(getGlobalObject(), Strings.MODULE_PROPERTY_NAME, PropertyDescriptor.createAccessor(moduleGetter, Undefined.instance, false, configurable));
        JSDynamicObject exportsGetter = lookupFunction(builtins, GlobalCommonJSRequireBuiltins.GlobalRequire.globalExportsGetter.getKey());
        JSObject.defineOwnProperty(getGlobalObject(), Strings.EXPORTS_PROPERTY_NAME, PropertyDescriptor.createAccessor(exportsGetter, Undefined.instance, false, configurable));
        this.commonJSRequireFunctionObject = requireFunction;
    }

    private void addLoadGlobals() {
        if (getContextOptions().isLoad()) {
            putGlobalProperty(Strings.LOAD, lookupFunction(GlobalBuiltins.GLOBAL_LOAD, Strings.LOAD));
            putGlobalProperty(Strings.LOAD_WITH_NEW_GLOBAL, lookupFunction(GlobalBuiltins.GLOBAL_LOAD, Strings.LOAD_WITH_NEW_GLOBAL));
        }
    }

    private void addCryptoGlobal() {
        if (getContextOptions().isCrypto()) {
            JSFunctionObject theCryptoFunctionObject = preinitCryptoFunctionObject;
            JSObject theCryptoObject = preinitCryptoObject;
            if (theCryptoFunctionObject == null) {
                assert theCryptoObject == null;
                JSObject cryptoPrototype = CryptoBuiltins.createCryptoPrototype(this);
                theCryptoFunctionObject = CryptoBuiltins.createCryptoFunction(this, cryptoPrototype);
                theCryptoObject = CryptoBuiltins.createCryptoObject(this, cryptoPrototype);
            }
            assert theCryptoObject != null;
            putGlobalProperty(CryptoBuiltins.FUNCTION_NAME, theCryptoFunctionObject);
            putGlobalProperty(CryptoBuiltins.OBJECT_NAME, theCryptoObject);
            cryptoObject = theCryptoObject;
        }
    }

    public final boolean isCryptoObject(Object object) {
        return cryptoObject == object;
    }

    private void addPerformanceGlobal() {
        if (getContextOptions().isPerformance()) {
            JSObject performanceObj = preinitPerformanceObject != null ? preinitPerformanceObject : PerformanceBuiltins.createPerformanceObject(this);
            var performancePrototype = JSObject.getPrototype(performanceObj);
            var performanceConstructor = (JSFunctionObject) JSDynamicObject.getRequired(performancePrototype, JSObject.CONSTRUCTOR);
            this.performanceObject = performanceObj;
            putGlobalProperty(PerformanceBuiltins.FUNCTION_NAME, performanceConstructor);
            putGlobalProperty(PerformanceBuiltins.OBJECT_NAME, performanceObj);
        }
    }

    public final @Nullable Object getPerformanceObject() {
        return performanceObject;
    }

    /**
     * Add optional global properties. Used by initializeContext and patchContext.
     */
    public void addOptionalGlobals() {
        assert !getEnv().isPreInitialization();

        EnumSet<OptionalGlobal> preinitialized = preinitOptionalGlobals;
        if (preinitialized != null) {
            preinitOptionalGlobals = null;
            patchOptionalGlobals(preinitialized);
            return;
        }

        addGlobalGlobal();
        addShellGlobals();
        addScriptingGlobals();
        addIntlGlobal();
        addLoadGlobals();
        addConsoleGlobals();
        addPrintGlobals();
        addCryptoGlobal();
        addPerformanceGlobal();
        addStackTraceAPI();
        addExplicitResourceManagement();

        if (isJavaInteropEnabled()) {
            setupJavaInterop();
        }
        addCommonJSGlobals();
    }

    private void addTest262Global() {
        putGlobalProperty(JSTest262.GLOBAL_PROPERTY_NAME, JSTest262.create(this));
    }

    private void addStackTraceAPI() {
        if (getContextOptions().isStackTraceAPI()) {
            JSFunctionObject errorConstructor = getErrorConstructor(JSErrorType.Error);
            JSObjectUtil.putFunctionFromContainer(this, errorConstructor, ErrorFunctionBuiltins.BUILTINS, ErrorFunctionBuiltins.ErrorFunction.captureStackTrace.getKey());
            JSObjectUtil.putDataProperty(errorConstructor, JSError.STACK_TRACE_LIMIT_PROPERTY_NAME, JSContextOptions.STACK_TRACE_LIMIT.getValue(getOptions()), JSAttributes.getDefault());
        }
    }

    private void addExplicitResourceManagement() {
        if (getContextOptions().isExplicitResourceManagement()) {
            putGlobalProperty(Strings.fromJavaString(JSErrorType.SuppressedError.name()), getErrorConstructor(JSErrorType.SuppressedError));
            putGlobalProperty(JSDisposableStack.CLASS_NAME, getDisposableStackConstructor());
            putGlobalProperty(JSAsyncDisposableStack.CLASS_NAME, getAsyncDisposableStackConstructor());

            putSymbolProperty(getSymbolConstructor(), Strings.DISPOSE, Symbol.SYMBOL_DISPOSE);
            putSymbolProperty(getSymbolConstructor(), Strings.ASYNC_DISPOSE, Symbol.SYMBOL_ASYNC_DISPOSE);

            JSObjectUtil.putFunctionFromContainer(this, getIteratorPrototype(), IteratorPrototypeBuiltins.BUILTINS, Symbol.SYMBOL_DISPOSE);
            JSObjectUtil.putFunctionFromContainer(this, getAsyncIteratorPrototype(), AsyncIteratorPrototypeBuiltins.BUILTINS, Symbol.SYMBOL_ASYNC_DISPOSE);
        }
    }

    /**
     * Optional globals that context pre-initialization can define
     * ({@link JSContextOptions#PREINIT_OPTIONAL_GLOBALS}), in the order {@link #addOptionalGlobals()}
     * defines them. Scripting and Java interop globals depend on the run-time environment, so they
     * are always defined when the context is patched.
     */
    private enum OptionalGlobal {
        GLOBAL,
        SHELL,
        INTL,
        LOAD,
        CONSOLE,
        PRINT,
        CRYPTO,
        PERFORMANCE,
        STACK_TRACE_API,
        EXPLICIT_RESOURCE_MANAGEMENT,
        COMMONJS
    }

    /**
     * Defines the enabled optional globals during context pre-initialization, so that patching the
     * context does not add them to the (large) global object again.
     */
    private void preinitializeOptionalGlobals() {
        EnumSet<OptionalGlobal> defined = EnumSet.noneOf(OptionalGlobal.class);
        for (OptionalGlobal global : OptionalGlobal.values()) {
            if (isOptionalGlobalEnabled(global)) {
                defineOptionalGlobal(global);
                defined.add(global);
            }
        }
        preinitOptionalGlobals = defined;
    }

    /**
     * Brings the optional globals defined during context pre-initialization in line with the
     * run-time options: defines the newly enabled ones and removes the disabled ones. Then defines
     * the globals that depend on the run-time environment.
     */
    private void patchOptionalGlobals(EnumSet<OptionalGlobal> preinitialized) {
        boolean addedGlobal = false;
        for (OptionalGlobal global : OptionalGlobal.values()) {
            boolean enabled = isOptionalGlobalEnabled(global);
            boolean defined = preinitialized.contains(global);
            if (enabled && !defined) {
                defineOptionalGlobal(global);
                addedGlobal |= global != OptionalGlobal.STACK_TRACE_API;
            } else if (enabled && addedGlobal && global == OptionalGlobal.EXPLICIT_RESOURCE_MANAGEMENT) {
                // Keep the disposal constructors after globals such as print in property order.
                removeOptionalGlobal(global);
                defineOptionalGlobal(global);
            } else if (!enabled && defined) {
                removeOptionalGlobal(global);
            }
        }
        if (preinitialized.contains(OptionalGlobal.STACK_TRACE_API) && getContextOptions().isStackTraceAPI()) {
            // Error.stackTraceLimit starts at the run-time js.stack-trace-limit.
            Properties.putUncached(getErrorConstructor(JSErrorType.Error), JSError.STACK_TRACE_LIMIT_PROPERTY_NAME, JSContextOptions.STACK_TRACE_LIMIT.getValue(getOptions()));
        }
        addScriptingGlobals();
        if (isJavaInteropEnabled()) {
            setupJavaInterop();
        }
        if (getContextOptions().isCommonJSRequire()) {
            validateCommonJSRequireCwd();
        }
    }

    private boolean isOptionalGlobalEnabled(OptionalGlobal global) {
        JSContextOptions options = getContextOptions();
        return switch (global) {
            case GLOBAL -> options.isGlobalProperty();
            case SHELL -> options.isShell();
            case INTL -> context.isOptionIntl402();
            case LOAD -> options.isLoad();
            case CONSOLE -> options.isConsole();
            case PRINT -> options.isPrint();
            case CRYPTO -> options.isCrypto();
            case PERFORMANCE -> options.isPerformance();
            case STACK_TRACE_API -> options.isStackTraceAPI();
            case EXPLICIT_RESOURCE_MANAGEMENT -> options.isExplicitResourceManagement();
            case COMMONJS -> options.isCommonJSRequire();
        };
    }

    private void defineOptionalGlobal(OptionalGlobal global) {
        switch (global) {
            case GLOBAL -> addGlobalGlobal();
            case SHELL -> addShellGlobals();
            case INTL -> addIntlGlobal();
            case LOAD -> addLoadGlobals();
            case CONSOLE -> addConsoleGlobals();
            case PRINT -> addPrintGlobals();
            case CRYPTO -> addCryptoGlobal();
            case PERFORMANCE -> addPerformanceGlobal();
            case STACK_TRACE_API -> addStackTraceAPI();
            case EXPLICIT_RESOURCE_MANAGEMENT -> addExplicitResourceManagement();
            case COMMONJS -> defineCommonJSGlobals();
        }
    }

    private void removeOptionalGlobal(OptionalGlobal global) {
        switch (global) {
            case GLOBAL -> removeGlobalProperty(Strings.GLOBAL);
            case SHELL -> GlobalBuiltins.GLOBAL_SHELL.forEachBuiltin((Builtin builtin) -> removeGlobalProperty(builtin.getKey()));
            case INTL -> removeGlobalProperty(JSIntl.CLASS_NAME);
            case LOAD -> {
                removeGlobalProperty(Strings.LOAD);
                removeGlobalProperty(Strings.LOAD_WITH_NEW_GLOBAL);
            }
            case CONSOLE -> removeGlobalProperty(Strings.CONSOLE);
            case PRINT -> {
                removeGlobalProperty(Strings.PRINT);
                removeGlobalProperty(Strings.PRINT_ERR);
            }
            case CRYPTO -> {
                removeGlobalProperty(CryptoBuiltins.FUNCTION_NAME);
                removeGlobalProperty(CryptoBuiltins.OBJECT_NAME);
                cryptoObject = null;
            }
            case PERFORMANCE -> {
                removeGlobalProperty(PerformanceBuiltins.FUNCTION_NAME);
                removeGlobalProperty(PerformanceBuiltins.OBJECT_NAME);
                performanceObject = null;
            }
            case STACK_TRACE_API -> {
                JSFunctionObject errorConstructor = getErrorConstructor(JSErrorType.Error);
                Properties.removeKeyUncached(errorConstructor, ErrorFunctionBuiltins.ErrorFunction.captureStackTrace.getKey());
                Properties.removeKeyUncached(errorConstructor, JSError.STACK_TRACE_LIMIT_PROPERTY_NAME);
            }
            case EXPLICIT_RESOURCE_MANAGEMENT -> {
                removeGlobalProperty(Strings.fromJavaString(JSErrorType.SuppressedError.name()));
                removeGlobalProperty(JSDisposableStack.CLASS_NAME);
                removeGlobalProperty(JSAsyncDisposableStack.CLASS_NAME);
                Properties.removeKeyUncached(getSymbolConstructor(), Strings.DISPOSE);
                Properties.removeKeyUncached(getSymbolConstructor(), Strings.ASYNC_DISPOSE);
                Properties.removeKeyUncached(getIteratorPrototype(), Symbol.SYMBOL_DISPOSE);
                Properties.removeKeyUncached(getAsyncIteratorPrototype(), Symbol.SYMBOL_ASYNC_DISPOSE);
            }
            case COMMONJS -> {
                removeGlobalProperty(Strings.REQUIRE_PROPERTY_NAME);
                removeGlobalProperty(Strings.DIRNAME_VAR_NAME);
                removeGlobalProperty(Strings.FILENAME_VAR_NAME);
                removeGlobalProperty(Strings.MODULE_PROPERTY_NAME);
                removeGlobalProperty(Strings.EXPORTS_PROPERTY_NAME);
                commonJSRequireFunctionObject = null;
            }
        }
    }

    /** Removes a global property regardless of its attributes (e.g. non-configurable). */
    private void removeGlobalProperty(Object key) {
        Properties.removeKeyUncached(getGlobalObject(), key);
    }

    private void addGlobalGlobal() {
        if (getContextOptions().isGlobalProperty()) {
            putGlobalProperty(Strings.GLOBAL, getGlobalObject());
        }
    }

    private void addShellGlobals() {
        if (getContextOptions().isShell()) {
            GlobalBuiltins.GLOBAL_SHELL.forEachBuiltin((Builtin builtin) -> {
                JSFunctionData functionData = builtin.createFunctionData(getContext());
                putGlobalProperty(builtin.getKey(), JSFunction.create(JSRealm.this, functionData), builtin.getAttributeFlags());
            });
        }
    }

    private void addIntlGlobal() {
        if (context.isOptionIntl402()) {
            putGlobalProperty(JSIntl.CLASS_NAME, preinitIntlObject != null ? preinitIntlObject : createIntlObject());
        }
    }

    private void addTemporalGlobals() {
        assert context.isOptionTemporal();
        JSObject temporalObject = JSOrdinary.createInit(this);
        JSObjectUtil.putToStringTag(temporalObject, TemporalConstants.TEMPORAL);

        int flags = JSAttributes.configurableNotEnumerableWritable();
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalPlainTime.CLASS_NAME, getTemporalPlainTimeConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalPlainDate.CLASS_NAME, getTemporalPlainDateConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalPlainDateTime.CLASS_NAME, getTemporalPlainDateTimeConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalDuration.CLASS_NAME, getTemporalDurationConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalPlainYearMonth.CLASS_NAME, getTemporalPlainYearMonthConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalPlainMonthDay.CLASS_NAME, getTemporalPlainMonthDayConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalInstant.CLASS_NAME, getTemporalInstantConstructor(), flags);
        JSObjectUtil.putDataProperty(temporalObject, JSTemporalZonedDateTime.CLASS_NAME, getTemporalZonedDateTimeConstructor(), flags);

        JSObject nowObject = JSOrdinary.createInit(this);

        JSObjectUtil.putDataProperty(temporalObject, TemporalConstants.NOW, nowObject, flags);
        JSObjectUtil.putFunctionsFromContainer(this, nowObject, TemporalNowBuiltins.BUILTINS);
        JSObjectUtil.putToStringTag(nowObject, TemporalConstants.TEMPORAL_NOW_TO_STRING_TAG);

        putGlobalProperty(TemporalConstants.TEMPORAL, temporalObject);

        // Date.prototype.toTemporalInstant
        Object toTemporalInstantFn = lookupFunction(DatePrototypeBuiltins.BUILTINS, Strings.TO_TEMPORAL_INSTANT);
        JSObjectUtil.putDataProperty(getDatePrototype(), Strings.TO_TEMPORAL_INSTANT, toTemporalInstantFn, JSAttributes.getDefaultNotEnumerable());
    }

    private JSDynamicObject createIntlObject() {
        JSObject intlObject = JSIntl.create(this);
        JSFunctionObject collatorFn = getCollatorConstructor();
        JSFunctionObject numberFormatFn = getNumberFormatConstructor();
        JSFunctionObject dateTimeFormatFn = getDateTimeFormatConstructor();
        JSFunctionObject pluralRulesFn = getPluralRulesConstructor();
        JSFunctionObject listFormatFn = getListFormatConstructor();
        JSFunctionObject relativeTimeFormatFn = getRelativeTimeFormatConstructor();
        JSFunctionObject segmenterFn = getSegmenterConstructor();
        JSFunctionObject displayNamesFn = getDisplayNamesConstructor();
        JSFunctionObject localeFn = getLocaleConstructor();
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(collatorFn), collatorFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(numberFormatFn), numberFormatFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(dateTimeFormatFn), dateTimeFormatFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(pluralRulesFn), pluralRulesFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(listFormatFn), listFormatFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(relativeTimeFormatFn), relativeTimeFormatFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(segmenterFn), segmenterFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(displayNamesFn), displayNamesFn, JSAttributes.getDefaultNotEnumerable());
        JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(localeFn), localeFn, JSAttributes.getDefaultNotEnumerable());
        if (getContextOptions().getEcmaScriptVersion() >= JSConfig.ECMAScript2025) {
            JSFunctionObject durationFormatFn = getDurationFormatConstructor();
            JSObjectUtil.putDataProperty(intlObject, JSFunction.getName(durationFormatFn), durationFormatFn, JSAttributes.getDefaultNotEnumerable());
        }
        return intlObject;
    }

    private void putGraalObject() {
        JSObject graalObject = JSOrdinary.createInit(this);
        int flags = JSAttributes.notConfigurableEnumerableNotWritable();
        JSContextOptions options = getContextOptions();
        int esVersion = options.getEcmaScriptVersion();
        esVersion = (esVersion > JSConfig.ECMAScript6 ? esVersion + JSConfig.ECMAScriptVersionYearDelta : esVersion);
        JSObjectUtil.putDataProperty(graalObject, Strings.LANGUAGE, Strings.fromJavaString(JavaScriptLanguage.NAME), flags);
        assert GRAALVM_VERSION != null;
        JSObjectUtil.putDataProperty(graalObject, Strings.VERSION_GRAAL_VM, GRAALVM_VERSION, flags);
        JSObjectUtil.putDataProperty(graalObject, Strings.VERSION_ECMA_SCRIPT, esVersion, flags);
        JSObjectUtil.putDataProperty(graalObject, Strings.IS_GRAAL_RUNTIME, JSFunction.create(this, isGraalRuntimeFunction(context)), flags);
        if (options.getUnhandledRejectionsMode() == JSContextOptions.UnhandledRejectionsTrackingMode.HANDLER) {
            JSFunctionObject registerFunction = JSFunction.create(this, setUnhandledPromiseRejectionHandlerFunction(context));
            JSObjectUtil.putDataProperty(graalObject, Strings.SET_UNHANDLED_PROMISE_REJECTION_HANDLER, registerFunction, flags);
        }
        if (options.isForeignPrototypeRegistry()) {
            JSFunctionObject registerFunction = JSFunction.create(this, registerForeignPrototypeFunction(context));
            JSObjectUtil.putDataProperty(graalObject, Strings.REGISTER_FOREIGN_PROTOTYPE, registerFunction, flags);
        }
        putGlobalProperty(Strings.GRAAL, graalObject);
    }

    private static JSFunctionData setUnhandledPromiseRejectionHandlerFunction(JSContext context) {
        return context.getOrCreateBuiltinFunctionData(BuiltinFunctionKey.SetUnhandledPromiseRejectionHandler, (c) -> {
            return JSFunctionData.createCallOnly(c, new JavaScriptRootNode(c.getLanguage(), null, null) {
                @Override
                public Object execute(VirtualFrame frame) {
                    Object[] args = frame.getArguments();
                    Object handler = null;
                    if (JSArguments.getUserArgumentCount(args) > 0) {
                        Object arg = JSArguments.getUserArgument(args, 0);
                        if (JSRuntime.isCallable(arg)) {
                            handler = arg;
                        } else if (!JSRuntime.isNullOrUndefined(arg)) {
                            throw Errors.createTypeError("Value provided for the unhandled promise rejection handler is not callable");
                        }
                    }
                    getRealm().unhandledPromiseRejectionHandler = handler;
                    return Undefined.instance;
                }
            }.getCallTarget(), 0, Strings.SET_UNHANDLED_PROMISE_REJECTION_HANDLER);
        });
    }

    private static JSFunctionData registerForeignPrototypeFunction(JSContext context) {
        return context.getOrCreateBuiltinFunctionData(BuiltinFunctionKey.RegisterForeignPrototype, (c) -> {
            return JSFunctionData.createCallOnly(c, new JavaScriptRootNode(c.getLanguage(), null, null) {
                @Override
                public Object execute(VirtualFrame frame) {
                    Object[] args = frame.getArguments();
                    Object target = JSArguments.getUserArgumentCount(args) > 0 ? JSArguments.getUserArgument(args, 0) : Undefined.instance;
                    Object prototype = JSArguments.getUserArgumentCount(args) > 1 ? JSArguments.getUserArgument(args, 1) : Undefined.instance;
                    registerForeignPrototypeImpl(getRealm(), target, prototype);
                    return Undefined.instance;
                }
            }.getCallTarget(), 2, Strings.REGISTER_FOREIGN_PROTOTYPE);
        });
    }

    /**
     * Implements {@code Graal.registerForeignPrototype(metaObjectOrInstance, prototype)}. The first
     * argument is a non-JS meta-object, or a non-JS object whose meta-object is used.
     */
    @TruffleBoundary
    private static void registerForeignPrototypeImpl(JSRealm realm, Object target, Object prototype) {
        if (!JSRuntime.isForeignObject(target)) {
            throw Errors.createTypeError("registerForeignPrototype: the first argument must be a non-JavaScript object or meta-object");
        }
        if (!(prototype instanceof JSObject) && prototype != Null.instance) {
            throw Errors.createTypeError("registerForeignPrototype: the prototype must be an object or null");
        }
        InteropLibrary interop = InteropLibrary.getUncached(target);
        Object metaObject;
        if (interop.isMetaObject(target)) {
            metaObject = target;
        } else if (interop.hasMetaObject(target)) {
            try {
                metaObject = interop.getMetaObject(target);
            } catch (UnsupportedMessageException e) {
                throw Errors.createTypeErrorInteropException(target, e, "getMetaObject", null);
            }
        } else {
            throw Errors.createTypeError("registerForeignPrototype: the first argument has no meta-object");
        }
        realm.registerForeignPrototype(metaObject, prototype == Null.instance ? null : (JSObject) prototype);
    }

    private static JSFunctionData isGraalRuntimeFunction(JSContext context) {
        return context.getOrCreateBuiltinFunctionData(BuiltinFunctionKey.IsGraalRuntime, (c) -> {
            return JSFunctionData.createCallOnly(context, new JavaScriptRootNode(context.getLanguage(), null, null) {
                @Override
                public Object execute(VirtualFrame frame) {
                    return isGraalRuntime();
                }

                @TruffleBoundary
                private boolean isGraalRuntime() {
                    return Truffle.getRuntime().getName().contains("Graal");
                }
            }.getCallTarget(), 0, Strings.IS_GRAAL_RUNTIME);
        });
    }

    /**
     * Convenience method for defining global data properties with default attributes.
     */
    private void putGlobalProperty(TruffleString key, Object value) {
        putGlobalProperty(key, value, JSAttributes.getDefaultNotEnumerable());
    }

    private void putGlobalProperty(Object key, Object value, int attributes) {
        JSObjectUtil.putDataProperty(getGlobalObject(), key, value, attributes);
    }

    private static void putProperty(JSDynamicObject receiver, Object key, Object value) {
        JSObjectUtil.putDataProperty(receiver, key, value, JSAttributes.getDefaultNotEnumerable());
    }

    private static void setupPredefinedSymbols(JSDynamicObject symbolFunction) {
        putSymbolProperty(symbolFunction, Strings.HAS_INSTANCE, Symbol.SYMBOL_HAS_INSTANCE);
        putSymbolProperty(symbolFunction, Strings.IS_CONCAT_SPREADABLE, Symbol.SYMBOL_IS_CONCAT_SPREADABLE);
        putSymbolProperty(symbolFunction, Strings.ITERATOR, Symbol.SYMBOL_ITERATOR);
        putSymbolProperty(symbolFunction, Strings.ASYNC_ITERATOR, Symbol.SYMBOL_ASYNC_ITERATOR);
        putSymbolProperty(symbolFunction, Strings.MATCH, Symbol.SYMBOL_MATCH);
        putSymbolProperty(symbolFunction, Strings.MATCH_ALL, Symbol.SYMBOL_MATCH_ALL);
        putSymbolProperty(symbolFunction, Strings.REPLACE, Symbol.SYMBOL_REPLACE);
        putSymbolProperty(symbolFunction, Strings.SEARCH, Symbol.SYMBOL_SEARCH);
        putSymbolProperty(symbolFunction, Strings.SPECIES, Symbol.SYMBOL_SPECIES);
        putSymbolProperty(symbolFunction, Strings.SPLIT, Symbol.SYMBOL_SPLIT);
        putSymbolProperty(symbolFunction, Strings.TO_STRING_TAG, Symbol.SYMBOL_TO_STRING_TAG);
        putSymbolProperty(symbolFunction, Strings.TO_PRIMITIVE, Symbol.SYMBOL_TO_PRIMITIVE);
        putSymbolProperty(symbolFunction, Strings.UNSCOPABLES, Symbol.SYMBOL_UNSCOPABLES);
        putSymbolProperty(symbolFunction, Strings.METADATA, Symbol.SYMBOL_METADATA);
    }

    private static void putSymbolProperty(JSDynamicObject symbolFunction, TruffleString name, Symbol symbol) {
        Properties.putConstantUncached(symbolFunction, name, symbol, JSAttributes.notConfigurableNotEnumerableNotWritable());
    }

    /**
     * Is Java interop enabled in this Context.
     */
    public boolean isJavaInteropEnabled() {
        return getEnv() != null && getEnv().isHostLookupAllowed();
    }

    private void setupJavaInterop() {
        assert isJavaInteropEnabled();
        JSObject java = JSObjectUtil.createOrdinaryPrototypeObject(this);
        JSObjectUtil.putToStringTag(java, JAVA_CLASS_NAME);
        JSObjectUtil.putFunctionsFromContainer(this, java, JavaBuiltins.BUILTINS);
        if (context.isOptionNashornCompatibilityMode()) {
            JSObjectUtil.putFunctionsFromContainer(this, java, JavaBuiltins.BUILTINS_NASHORN_COMPAT);
        }
        putGlobalProperty(JAVA_CLASS_NAME, java);

        if (getEnv() != null && getEnv().isHostLookupAllowed()) {
            if (JSContextOptions.JAVA_PACKAGE_GLOBALS.getValue(getEnv().getOptions())) {
                javaPackageToPrimitiveFunction = JavaPackage.createToPrimitiveFunction(context, this);
                putGlobalProperty(Strings.UC_PACKAGES, JavaPackage.createInit(this, Strings.EMPTY_STRING));
                putGlobalProperty(Strings.JAVA, JavaPackage.createInit(this, Strings.JAVA));
                putGlobalProperty(Strings.JAVAFX, JavaPackage.createInit(this, Strings.JAVAFX));
                putGlobalProperty(Strings.JAVAX, JavaPackage.createInit(this, Strings.JAVAX));
                putGlobalProperty(Strings.COM, JavaPackage.createInit(this, Strings.COM));
                putGlobalProperty(Strings.ORG, JavaPackage.createInit(this, Strings.ORG));
                putGlobalProperty(Strings.EDU, JavaPackage.createInit(this, Strings.EDU));

                // JavaImporter can only be used with Package objects.
                if (context.isOptionNashornCompatibilityMode()) {
                    putGlobalProperty(JavaImporter.CLASS_NAME, getJavaImporterConstructor());
                }
            }
        }
    }

    private void setupPolyglot() {
        JSObject polyglotObject = JSObjectUtil.createOrdinaryPrototypeObject(this);
        JSObjectUtil.putFunctionsFromContainer(this, polyglotObject, PolyglotBuiltins.BUILTINS);
        if (getContextOptions().isPolyglotEvalFile()) {
            JSObjectUtil.putDataProperty(polyglotObject, Strings.EVAL_FILE, lookupFunction(PolyglotBuiltins.BUILTINS, Strings.EVAL_FILE), JSAttributes.getDefaultNotEnumerable());
        }
        if (getContextOptions().isDebugBuiltin()) {
            JSObjectUtil.putFunctionsFromContainer(this, polyglotObject, PolyglotInternalBuiltins.BUILTINS);
        }
        putGlobalProperty(POLYGLOT_CLASS_NAME, polyglotObject);
    }

    private void addConsoleGlobals() {
        if (getContextOptions().isConsole()) {
            putGlobalProperty(Strings.CONSOLE, preinitConsoleBuiltinObject != null ? preinitConsoleBuiltinObject : createConsoleObject());
        }
    }

    private JSDynamicObject createConsoleObject() {
        JSObject console = JSOrdinary.createInit(this);
        JSObjectUtil.putFunctionsFromContainer(this, console, ConsoleBuiltins.BUILTINS);
        return console;
    }

    /**
     * Creates the %IteratorPrototype% object as specified in ES6 25.1.2.
     */
    private JSDynamicObject createIteratorPrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this, this.getObjectPrototype());
        JSObjectUtil.putDataProperty(prototype, Symbol.SYMBOL_ITERATOR, createIteratorPrototypeSymbolIteratorFunction(this), JSAttributes.getDefaultNotEnumerable());
        return prototype;
    }

    private static JSDynamicObject createIteratorPrototypeSymbolIteratorFunction(JSRealm realm) {
        return JSFunction.create(realm, realm.getContext().getSymbolIteratorThisGetterFunctionData());
    }

    private JSDynamicObject createIteratorHelperPrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this, this.iteratorPrototype);
        JSObjectUtil.putFunctionsFromContainer(this, prototype, IteratorHelperPrototypeBuiltins.BUILTINS);
        JSObjectUtil.putToStringTag(prototype, IteratorHelperPrototypeBuiltins.TO_STRING_TAG);
        return prototype;
    }

    private JSDynamicObject createAsyncIteratorHelperPrototype() {
        assert this.asyncIteratorPrototype != null;
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this, this.asyncIteratorPrototype);
        JSObjectUtil.putFunctionsFromContainer(this, prototype, AsyncIteratorHelperPrototypeBuiltins.BUILTINS);
        JSObjectUtil.putToStringTag(prototype, AsyncIteratorHelperPrototypeBuiltins.TO_STRING_TAG);
        return prototype;
    }

    /**
     * Creates the %RegExpStringIteratorPrototype% object.
     */
    private JSDynamicObject createRegExpStringIteratorPrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this, this.iteratorPrototype);
        JSObjectUtil.putFunctionsFromContainer(this, prototype, RegExpStringIteratorPrototypeBuiltins.BUILTINS);
        JSObjectUtil.putToStringTag(prototype, JSString.REGEXP_ITERATOR_CLASS_NAME);
        return prototype;
    }

    /**
     * Creates the prototype object of foreign iterables.
     */
    private JSDynamicObject createForeignIterablePrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this);
        JSObjectUtil.putFunctionsFromContainer(this, prototype, ForeignIterablePrototypeBuiltins.BUILTINS);
        return prototype;
    }

    private JSDynamicObject createForeignIteratorPrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this, this.iteratorPrototype);
        JSObjectUtil.putFunctionsFromContainer(this, prototype, ForeignIteratorPrototypeBuiltins.BUILTINS);
        return prototype;
    }

    private JSConstructor createAbstractModuleSourcePrototype() {
        JSObject prototype = JSObjectUtil.createOrdinaryPrototypeObject(this);
        JSFunctionObject constructor = lookupFunction(ConstructorBuiltins.BUILTINS, ConstructorBuiltins.Constructor.AbstractModuleSource.getKey());
        JSObjectUtil.putConstructorPrototypeProperty(constructor, prototype);
        JSObjectUtil.putConstructorProperty(prototype, constructor);
        JSObjectUtil.putAccessorsFromContainer(this, prototype, AbstractModuleSourcePrototype.BUILTINS);
        return new JSConstructor(constructor, prototype);
    }

    public JSFunctionObject getAbstractModuleSourceConstructor() {
        return abstractModuleSourceConstructor;
    }

    public JSDynamicObject getAbstractModuleSourcePrototype() {
        return abstractModuleSourcePrototype;
    }

    public JSDynamicObject getArrayProtoValuesIterator() {
        return arrayProtoValuesIterator;
    }

    public @Nullable JSFunctionObject getArrayIteratorNextMethod() {
        return arrayIteratorNextMethod;
    }

    private JSDynamicObject createReflect() {
        JSObject obj = JSObjectUtil.createOrdinaryPrototypeObject(this, this.getObjectPrototype());
        JSObjectUtil.putToStringTag(obj, REFLECT_CLASS_NAME);
        JSObjectUtil.putFunctionsFromContainer(this, obj, ReflectBuiltins.BUILTINS);
        return obj;
    }

    private JSDynamicObject createAtomics() {
        JSObject obj = JSObjectUtil.createOrdinaryPrototypeObject(this, this.getObjectPrototype());
        JSObjectUtil.putToStringTag(obj, ATOMICS_CLASS_NAME);
        JSObjectUtil.putFunctionsFromContainer(this, obj, AtomicsBuiltins.BUILTINS);
        if (getContextOptions().isAtomicsWaitAsync()) {
            JSObjectUtil.putFunctionFromContainer(this, obj, AtomicsBuiltins.BUILTINS, AtomicsBuiltins.Atomics.waitAsync.getKey());
        }
        return obj;
    }

    public final JSFunctionObject getCallSiteConstructor() {
        return getCallSiteClass().getFunctionObject();
    }

    public final JSDynamicObject getCallSitePrototype() {
        return getCallSiteClass().getPrototype();
    }

    // Ordinary stack strings do not need CallSite objects or their prototype methods.
    private JSConstructor getCallSiteClass() {
        JSConstructor ctor = callSiteClass;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, ctor == null)) {
            enterOncePerContextBranch();
            ctor = initializeCallSiteClass();
        }
        return ctor;
    }

    @TruffleBoundary
    private JSConstructor initializeCallSiteClass() {
        return callSiteClass = JSError.createCallSiteConstructor(this);
    }

    public final JSDynamicObject getGlobalScope() {
        return globalScope;
    }

    public @Nullable JSDynamicObject getScriptEngineImportScope() {
        return scriptEngineImportScope;
    }

    public Object getTopScopeObject() {
        return topScope;
    }

    /**
     * Adds several objects to the global object, in case scripting mode is enabled (for Nashorn
     * compatibility). This includes an {@code $OPTIONS} property that exposes several options to
     * the script, an {@code $ARG} array with arguments to the script, an {@code $ENV} object with
     * environment variables, and an {@code $EXEC} function to execute external code.
     */
    private void addScriptingGlobals() {
        CompilerAsserts.neverPartOfCompilation();

        if (getContext().getParserOptions().scripting()) {
            // $OPTIONS
            String timezone = getLocalTimeZoneId().getId();
            JSDynamicObject timezoneObj = JSOrdinary.create(context, this);
            JSObjectUtil.putDataProperty(timezoneObj, Strings.CAPS_ID, Strings.fromJavaString(timezone), JSAttributes.configurableEnumerableWritable());

            JSDynamicObject optionsObj = JSOrdinary.create(context, this);
            JSObjectUtil.putDataProperty(optionsObj, Strings._TIMEZONE, timezoneObj, JSAttributes.configurableEnumerableWritable());
            JSObjectUtil.putDataProperty(optionsObj, Strings._SCRIPTING, true, JSAttributes.configurableEnumerableWritable());
            JSObjectUtil.putDataProperty(optionsObj, Strings._COMPILE_ONLY, false, JSAttributes.configurableEnumerableWritable());

            putGlobalProperty(Strings.$_OPTIONS, optionsObj, JSAttributes.configurableNotEnumerableWritable());

            // $ARG
            JSDynamicObject arguments = JSArray.createConstant(context, this, Strings.fromJavaStringArray(getEnv().getApplicationArguments()));

            putGlobalProperty(Strings.$_ARG, arguments, JSAttributes.configurableNotEnumerableWritable());

            // $ENV
            JSDynamicObject envObj = JSOrdinary.create(context, this);
            Map<String, String> sysenv = getEnv().getEnvironment();
            for (Map.Entry<String, String> entry : sysenv.entrySet()) {
                JSObjectUtil.defineDataProperty(context, envObj, Strings.fromJavaString(entry.getKey()), Strings.fromJavaString(entry.getValue()), JSAttributes.configurableEnumerableWritable());
            }

            putGlobalProperty(Strings.DOLLAR_ENV, envObj, JSAttributes.configurableNotEnumerableWritable());

            // $EXEC
            putGlobalProperty(Strings.$_EXEC, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.EXEC));
            putGlobalProperty(Strings.READ_FULLY, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.READ_FULLY));
            putGlobalProperty(Strings.READ_LINE, lookupFunction(GlobalBuiltins.GLOBAL_NASHORN_EXTENSIONS, Strings.READ_LINE));

            // $OUT, $ERR, $EXIT
            putGlobalProperty(Strings.$_EXIT, Undefined.instance);
            putGlobalProperty(Strings.$_OUT, Undefined.instance);
            putGlobalProperty(Strings.$_ERR, Undefined.instance);
        }
    }

    public void setRealmBuiltinObject(JSDynamicObject realmBuiltinObject) {
        if (this.realmBuiltinObject == null && realmBuiltinObject != null) {
            this.realmBuiltinObject = realmBuiltinObject;
            putGlobalProperty(REALM_BUILTIN_CLASS_NAME, realmBuiltinObject);
        }
    }

    public void initRealmBuiltinObject() {
        assert getContextOptions().isV8RealmBuiltin();
        setRealmBuiltinObject(createRealmBuiltinObject());
    }

    private JSObject createRealmBuiltinObject() {
        JSObject obj = JSOrdinary.createInit(this);
        JSObjectUtil.putToStringTag(obj, REALM_BUILTIN_CLASS_NAME);
        JSObjectUtil.putProxyProperty(obj, REALM_SHARED_NAME, REALM_SHARED_PROXY, JSAttributes.getDefault());
        JSObjectUtil.putFunctionsFromContainer(this, obj, RealmFunctionBuiltins.BUILTINS);
        return obj;
    }

    private JSObject createDebugObject() {
        JSObject obj = JSOrdinary.createInit(this);
        JSObjectUtil.putToStringTag(obj, DEBUG_CLASS_NAME);
        JSObjectUtil.putFunctionsFromContainer(this, obj, DebugBuiltins.BUILTINS);
        return obj;
    }

    private JSObject createMleObject() {
        JSObject obj = JSOrdinary.createInit(this);
        JSObjectUtil.putToStringTag(obj, MLE_CLASS_NAME);
        JSObjectUtil.putFunctionsFromContainer(this, obj, MLEBuiltins.BUILTINS);
        return obj;
    }

    private void addStaticRegexResultProperties() {
        if (context.isOptionRegexpStaticResult()) {
            if (context.isOptionNashornCompatibilityMode()) {
                putRegExpStaticPropertyAccessor(null, Strings.INPUT);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpMultiLine, JSRegExp.MULTILINE);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastMatch, JSRegExp.LAST_MATCH);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastParen, JSRegExp.LAST_PAREN);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLeftContext, JSRegExp.LEFT_CONTEXT);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpRightContext, JSRegExp.RIGHT_CONTEXT);
            } else {
                putRegExpStaticPropertyAccessor(null, Strings.INPUT);
                putRegExpStaticPropertyAccessor(null, Strings.INPUT, JSRegExp.$_);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastMatch, JSRegExp.LAST_MATCH);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastMatch, JSRegExp.LAST_MATCH, JSRegExp.$_AMPERSAND);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastParen, JSRegExp.LAST_PAREN);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLastParen, JSRegExp.LAST_PAREN, JSRegExp.$_PLUS);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLeftContext, JSRegExp.LEFT_CONTEXT);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpLeftContext, JSRegExp.LEFT_CONTEXT, JSRegExp.$_BACKTICK);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpRightContext, JSRegExp.RIGHT_CONTEXT);
                putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExpRightContext, JSRegExp.RIGHT_CONTEXT, JSRegExp.$_SQUOT);
            }
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$1, JSRegExp.$_1);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$2, JSRegExp.$_2);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$3, JSRegExp.$_3);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$4, JSRegExp.$_4);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$5, JSRegExp.$_5);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$6, JSRegExp.$_6);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$7, JSRegExp.$_7);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$8, JSRegExp.$_8);
            putRegExpStaticPropertyAccessor(BuiltinFunctionKey.RegExp$9, JSRegExp.$_9);
        }
    }

    private void putRegExpStaticPropertyAccessor(@Nullable BuiltinFunctionKey builtinKey, TruffleString getterName) {
        putRegExpStaticPropertyAccessor(builtinKey, getterName, getterName);
    }

    private void putRegExpStaticPropertyAccessor(@Nullable BuiltinFunctionKey builtinKey, TruffleString getterName, TruffleString propertyName) {
        Pair<JSBuiltin, JSBuiltin> pair = RegExpBuiltins.BUILTINS.lookupAccessorByKey(getterName);
        JSBuiltin getterBuiltin = pair.getLeft();
        JSDynamicObject getter = JSFunction.create(this, getterBuiltin.createFunctionData(context));

        JSDynamicObject setter;
        JSBuiltin setterBuiltin = pair.getRight();
        if (setterBuiltin != null) {
            assert Strings.equals(propertyName, Strings.INPUT) || Strings.equals(propertyName, JSRegExp.$_);
            setter = JSFunction.create(this, setterBuiltin.createFunctionData(context));
        } else if (context.isOptionV8CompatibilityMode()) {
            // set empty setter for V8 compatibility, see testv8/mjsunit/regress/regress-5566.js
            TruffleString setterName = Strings.concat(Strings.SET_SPC, getterName);
            assert builtinKey != null;
            JSFunctionData setterData = context.getOrCreateBuiltinFunctionData(builtinKey,
                            (c) -> JSFunctionData.createCallOnly(c, context.getEmptyFunctionCallTarget(), 1, setterName));
            setter = JSFunction.create(this, setterData);
        } else {
            setter = Undefined.instance;
        }

        // https://github.com/tc39/proposal-regexp-legacy-features#additional-properties-of-the-regexp-constructor
        int propertyAttributes = context.isOptionNashornCompatibilityMode() ? JSAttributes.notConfigurableEnumerableWritable() : JSAttributes.configurableNotEnumerableWritable();
        JSObjectUtil.putBuiltinAccessorProperty(regExpConstructor, propertyName, getter, setter, propertyAttributes);
    }

    public void setArguments(TruffleString[] arguments) {
        JSObjectUtil.defineDataProperty(context, getGlobalObject(), ARGUMENTS_NAME, JSArray.createConstant(context, this, arguments),
                        context.isOptionV8CompatibilityMode() ? JSAttributes.getDefault() : JSAttributes.getDefaultNotEnumerable());
    }

    public final JSDynamicObject getOrdinaryHasInstanceFunction() {
        return ordinaryHasInstanceFunction;
    }

    public final Symbol getIntlFallbackSymbol() {
        return intlFallbackSymbol;
    }

    public final JSFunctionObject getJSAdapterConstructor() {
        assert jsAdapterConstructor != null;
        return jsAdapterConstructor;
    }

    public final JSDynamicObject getJSAdapterPrototype() {
        assert jsAdapterPrototype != null;
        return jsAdapterPrototype;
    }

    public final TruffleLanguage.Env getEnv() {
        return truffleLanguageEnv;
    }

    public boolean patchContext(TruffleLanguage.Env newEnv, boolean preinitializedWithRealmHook) {
        CompilerAsserts.neverPartOfCompilation();
        Objects.requireNonNull(newEnv, "New env cannot be null.");

        boolean patchTest262 = getContextOptions().isTest262Mode() != newEnv.getOptions().get(JSContextOptions.TEST262_MODE);
        if (patchTest262) {
            // A realm hook can retain the default agent in prepared host jobs. Re-run the
            // hook on a fresh realm if the agent would change, or if $262 is already present.
            boolean canReplaceAgent = agent instanceof MainJSAgent && !preinitializedWithRealmHook;
            if (getContextOptions().isTest262Mode() || JSObject.hasOwnProperty(getGlobalObject(), JSTest262.GLOBAL_PROPERTY_NAME) ||
                            !(canReplaceAgent || agent instanceof DebugJSAgent)) {
                return false;
            }
        }

        truffleLanguageEnv = newEnv;
        getContext().setAllocationReporter(newEnv);
        var policy = getContext().getLanguage().getSandboxPolicy();
        getContextOptions().setOptionValues(policy, newEnv.getOptions());
        getContext().patchLanguageAndParserOptions(JSLanguageOptions.fromContextOptions(policy, contextOptions));
        getContext().updateStableOptions(contextOptions, StableContextOptionValue.UpdateKind.PATCH);

        if (patchTest262) {
            // The Test262 builtins require a DebugJSAgent. Keep an embedder's subclass and its
            // preinitialized state. Use the normal factory for the default agent so the runtime
            // blocking policy and promise rejection tracker are honored.
            if (agent instanceof MainJSAgent) {
                setAgent(context.createAgent());
            }
            addTest262Global();
        }

        setOutputStreamsFromEnv(newEnv);

        // During context pre-initialization, optional globals are not added to global
        // environment. During context-patching time, we are obliged to call addOptionalGlobals
        // to add any necessary globals.
        addOptionalGlobals();

        addArgumentsFromEnv(newEnv);

        // Reflect any changes to the timezone option.
        if (localTimeZoneId != null) {
            localTimeZoneId = getTimeZoneFromEnv();
        }
        collatorCache = null;
        dateTimeFormatCache = null;
        initTimeOffsetAndRandom();

        // Patch the RegExp constructor's static result properties
        addStaticRegexResultProperties();

        // A shared call site may already have returned its cached Symbol to another realm.
        // Adopting this realm must not make that Symbol available again.
        if (!getContext().isMultiContext()) {
            getContext().resetSymbolUsageMarker();
        }

        return true;
    }

    public void initialize() {
        CompilerAsserts.neverPartOfCompilation();
        if (getEnv().isPreInitialization()) {
            preinitializeObjects();
            return;
        }

        setOutputStreamsFromEnv(getEnv());

        addOptionalGlobals();

        addArgumentsFromEnv(getEnv());

        initTimeOffsetAndRandom();

        addStaticRegexResultProperties();
    }

    private void setOutputStreamsFromEnv(TruffleLanguage.Env newEnv) {
        if (newEnv.out() != outputWriter.getDelegate()) {
            setOutputWriter(newEnv.out());
        }
        if (newEnv.err() != errorWriter.getDelegate()) {
            setErrorWriter(newEnv.err());
        }
    }

    private void preinitializeObjects() {
        preinitIntlObject = createIntlObject();
        preinitConsoleBuiltinObject = createConsoleObject();
        JSObject cryptoPrototype = CryptoBuiltins.createCryptoPrototype(this);
        preinitCryptoFunctionObject = CryptoBuiltins.createCryptoFunction(this, cryptoPrototype);
        preinitCryptoObject = CryptoBuiltins.createCryptoObject(this, cryptoPrototype);
        preinitPerformanceObject = PerformanceBuiltins.createPerformanceObject(this);
        if (getContextOptions().isPreinitOptionalGlobals()) {
            preinitializeOptionalGlobals();
        }
    }

    private void addArgumentsFromEnv(TruffleLanguage.Env newEnv) {
        String[] applicationArguments = newEnv.getApplicationArguments();
        if (getContextOptions().isGlobalArguments()) {
            TruffleString[] args = new TruffleString[applicationArguments.length];
            for (int i = 0; i < args.length; i++) {
                args[i] = Strings.fromJavaString(applicationArguments[i]);
            }
            setArguments(args);
        }
    }

    @TruffleBoundary
    public JSRealm createChildRealm() {
        JSRealm childRealm = context.createRealm(getEnv(), this);
        childRealm.initialize();
        return childRealm;
    }

    public boolean isPreparingStackTrace() {
        return preparingStackTrace;
    }

    public void setPreparingStackTrace(boolean preparingStackTrace) {
        this.preparingStackTrace = preparingStackTrace;
    }

    public final TruffleContext getTruffleContext() {
        return getEnv().getContext();
    }

    public final @Nullable Object getEmbedderData() {
        return embedderData;
    }

    public final void setEmbedderData(Object embedderData) {
        this.embedderData = embedderData;
    }

    public Object getStaticRegexResult(JSContext ctx, Node node, TRegexUtil.InvokeExecMethodNode invokeExec) {
        CompilerAsserts.partialEvaluationConstant(ctx);
        assert ctx.isOptionRegexpStaticResult();
        if (staticRegexResultCompiledRegex != null && ctx.getRegExpStaticResultUnusedAssumption().isValid()) {
            // switch from lazy to eager static RegExp result
            ctx.getRegExpStaticResultUnusedAssumption().invalidate();
            assert staticRegexResultOriginalInputString != null;
            staticRegexResult = TRegexCompiledRegexAccessor.exec(staticRegexResultCompiledRegex, staticRegexResultOriginalInputString, staticRegexResultFromIndex, node, invokeExec);
        }
        if (staticRegexResult == null) {
            staticRegexResult = ctx.getTRegexEmptyResult();
        }
        return staticRegexResult;
    }

    /**
     * To allow virtualization of TRegex RegexResults, we want to avoid storing the last result
     * globally. Instead, we store the values needed to calculate the result on demand, under the
     * assumption that this non-standard feature is often not used at all.
     */
    public void setStaticRegexResult(JSContext ctx, Object compiledRegex, TruffleString input, long fromIndex, @Nullable Object result) {
        CompilerAsserts.partialEvaluationConstant(ctx);
        assert ctx.isOptionRegexpStaticResult();
        staticRegexResultInvalidated = false;
        staticRegexResultCompiledRegex = compiledRegex;
        staticRegexResultInputString = input;
        staticRegexResultOriginalInputString = input;
        if (ctx.getRegExpStaticResultUnusedAssumption().isValid()) {
            staticRegexResultFromIndex = fromIndex;
        } else {
            assert result != null && TRegexUtil.InteropReadBooleanMemberNode.getUncached().execute(null, result, TRegexUtil.Props.RegexResult.IS_MATCH);
            staticRegexResult = result;
        }
    }

    public void invalidateStaticRegexResult() {
        staticRegexResultInvalidated = true;
    }

    public boolean isRegexResultInvalidated() {
        return staticRegexResultInvalidated;
    }

    public @Nullable Object getStaticRegexResultCompiledRegex() {
        return staticRegexResultCompiledRegex;
    }

    public TruffleString getStaticRegexResultInputString() {
        return staticRegexResultInputString;
    }

    public void setStaticRegexResultInputString(TruffleString inputString) {
        staticRegexResultInputString = inputString;
    }

    public @Nullable TruffleString getStaticRegexResultOriginalInputString() {
        return staticRegexResultOriginalInputString;
    }

    public OptionValues getOptions() {
        return getEnv().getOptions();
    }

    /**
     * Returns the environment's output stream as a PrintWriter.
     */
    public final PrintWriter getOutputWriter() {
        return outputWriter;
    }

    /**
     * Returns the environment's error stream as a PrintWriter.
     */
    public final PrintWriter getErrorWriter() {
        return errorWriter;
    }

    private void setOutputWriter(OutputStream stream) {
        this.outputWriter.setDelegate(stream);
    }

    private void setErrorWriter(OutputStream stream) {
        this.errorWriter.setDelegate(stream);
    }

    /**
     * The current time in nanoseconds precision with the configured timer resolution.
     * Counted from the start of the application, as required by Node.js' `performance.now()`.
     */
    public long nanoTime() {
        long ns = getNanoTime() + nanoToZeroTimeOffset;
        return updateResolution(ns);
    }

    @TruffleBoundary
    private long getNanoTime() {
        return sources == null ? System.nanoTime() : sources.clock().monotonicNanos();
    }

    /**
     * The current time in nanoseconds precision with the configured timer resolution. Wall clock
     * time, to be in the same range as ECMAScript's `Date.now()`.
     */
    public long nanoTimeWallClock() {
        return updateResolution(readEpochNanos());
    }

    @TruffleBoundary
    private long readEpochNanos() {
        if (sources != null) {
            return sources.clock().epochNanos();
        }
        Instant instant = Instant.now();
        return instant.getEpochSecond() * NANOSECONDS_PER_SECOND + instant.getNano();
    }

    public long nanoTimeOrigin() {
        return nanoTimeOrigin;
    }

    private long updateResolution(long nanos) {
        long resolution = getContext().getTimerResolution();
        assert resolution > 0;
        return Math.floorDiv(nanos, resolution) * resolution;
    }

    @TruffleBoundary
    public long currentTimeMillis() {
        return Math.floorDiv(nanoTimeWallClock(), NANOSECONDS_PER_MILLISECOND);
    }

    public JSConsoleUtil getConsoleUtil() {
        return consoleUtil;
    }

    public JSModuleLoader getModuleLoader() {
        if (moduleLoader == null) {
            createModuleLoader();
        }
        assert moduleLoader != null;
        return moduleLoader;
    }

    @TruffleBoundary
    private synchronized void createModuleLoader() {
        if (moduleLoader == null) {
            JSModuleLoader loader = null;
            switch (getContextOptions().getModuleLoaderFactoryMode()) {
                case HANDLER -> loader = loadCustomModuleLoaderOrFallBack();
                case DEFAULT -> loader = createStandardModuleLoader(this);
            }
            assert loader != null;
            moduleLoader = loader;
        }
    }

    private JSModuleLoader loadCustomModuleLoaderOrFallBack() {
        JSModuleLoaderFactory fac = JSEngine.getModuleLoaderFactory();
        if (fac == null) {
            return createStandardModuleLoader(this);
        }
        var loader = fac.createLoader(this);
        if (loader == null) {
            return createStandardModuleLoader(this);
        }
        return loader;
    }

    private static JSModuleLoader createStandardModuleLoader(JSRealm realm) {
        if (realm.getContextOptions().isCommonJSRequire()) {
            return NpmCompatibleESModuleLoader.create(realm);
        }
        return DefaultESModuleLoader.create(realm);
    }

    public final JSAgent getAgent() {
        assert agent != null;
        return agent;
    }

    public void setAgent(JSAgent newAgent) {
        CompilerAsserts.neverPartOfCompilation("Assigning agent to context in compiled code");
        this.agent = Objects.requireNonNull(newAgent, "agent");
    }

    public TimeZone getLocalTimeZone() {
        TimeZone timeZone = localTimeZone;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, timeZone == null)) {
            timeZone = getICUTimeZoneFromEnv();
        }
        return timeZone;
    }

    @TruffleBoundary
    private TimeZone getICUTimeZoneFromEnv() {
        return IntlUtil.getICUTimeZone(getLocalTimeZoneId(), getContext());
    }

    public ZoneId getLocalTimeZoneId() {
        ZoneId id = localTimeZoneId;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, id == null)) {
            id = getTimeZoneFromEnv();
            localTimeZoneId = id;
        }
        return id;
    }

    @TruffleBoundary
    private ZoneId getTimeZoneFromEnv() {
        OptionValues options = getEnv().getOptions();
        String zoneId = JSContextOptions.TIME_ZONE.getValue(options);
        if (!zoneId.isEmpty()) {
            try {
                return ZoneId.of(zoneId);
            } catch (DateTimeException e) {
                // The time zone ID should have already been validated by the OptionType.
                throw CompilerDirectives.shouldNotReachHere(e);
            }
        }
        return getEnv().getTimeZone();
    }

    @SuppressWarnings("TruffleHostInterop") // Host-only factory for an embedder-supplied clock.
    public static Context createContextWithClock(Context.Builder builder, JSClock clock) {
        return createContextWithClock(builder, clock, null);
    }

    @SuppressWarnings("TruffleHostInterop") // Host-only factory for an embedder-supplied clock.
    public static Context createContextWithClock(Context.Builder builder, JSClock clock, @Nullable LongSupplier randomSeeds) {
        // A restored realm is patched during build(), a fresh one during initialize().
        RealmSources previous = INITIAL_SOURCES.get();
        INITIAL_SOURCES.set(new RealmSources(Objects.requireNonNull(clock), randomSeeds));
        try {
            Context context = builder.build();
            try {
                context.initialize(JavaScriptLanguage.ID);
                return context;
            } catch (RuntimeException | Error e) {
                context.close();
                throw e;
            }
        } finally {
            if (previous == null) {
                INITIAL_SOURCES.remove();
            } else {
                INITIAL_SOURCES.set(previous);
            }
        }
    }

    /** Workers initialize independent realms with the embedder's clock and seed source. */
    public TruffleContext createAgentContext() {
        var builder = getEnv().newInnerContextBuilder().inheritAllAccess(true);
        if (sources != null) {
            builder.config(RealmSources.class.getName(), sources);
        }
        return builder.build();
    }

    private void initTimeOffsetAndRandom() {
        assert !getEnv().isPreInitialization();

        if (getContextOptions().isCrypto()) {
            secureRandom = CryptoBuiltins.getSecureRandomInstance();
        }
        if (parentRealm != null) {
            sources = parentRealm.sources;
        } else {
            // Truffle leaves the config null for an inner context built without config entries.
            Map<String, Object> config = getEnv().getConfig();
            if (config != null && config.get(RealmSources.class.getName()) instanceof RealmSources inherited) {
                sources = inherited;
            } else {
                sources = INITIAL_SOURCES.get();
                INITIAL_SOURCES.remove();
            }
        }
        LongSupplier randomSeeds = sources == null ? null : sources.randomSeeds();
        if (randomSeeds == null) {
            splittableRandom = new SplittableRandom();
        } else {
            splittableRandom = null;
            seededRandomState = randomSeeds.getAsLong();
        }
        nanoToZeroTimeOffset = -getNanoTime();
        nanoTimeOrigin = nanoTimeWallClock();
    }

    public final SecureRandom getSecureRandom() {
        assert secureRandom != null;
        return (SecureRandom) secureRandom;
    }

    /**
     * Materialize the generator only if a caller explicitly requests it. Subsequent JavaScript
     * draws must share the same generator with that caller.
     */
    public final SplittableRandom getSplittableRandom() {
        if (splittableRandom == null) {
            splittableRandom = new SplittableRandom(seededRandomState);
        }
        return splittableRandom;
    }

    public final double nextRandomDouble() {
        if (splittableRandom != null) {
            return splittableRandom.nextDouble();
        }
        // Keep the seeded stream in the realm as one checkpointable word. SplitMix64 with a
        // fixed increment and the upper 53 bits matches new SplittableRandom(seed).nextDouble().
        seededRandomState += 0x9e3779b97f4a7c15L;
        long bits = seededRandomState;
        bits = (bits ^ (bits >>> 30)) * 0xbf58476d1ce4e5b9L;
        bits = (bits ^ (bits >>> 27)) * 0x94d049bb133111ebL;
        bits ^= bits >>> 31;
        return (bits >>> 11) * 0x1.0p-53;
    }

    public @Nullable JSRealm getParent() {
        return parentRealm;
    }

    public boolean isMainRealm() {
        return getParent() == null;
    }

    public @Nullable JavaScriptBaseNode getCallNode() {
        return callNode;
    }

    public void setCallNode(@Nullable JavaScriptBaseNode callNode) {
        this.callNode = callNode;
    }

    void initRealmList() {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm();
        realmList = new ArrayList<>();
    }

    void addToRealmList(JSRealm newRealm) {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm();
        assert realmList != null;
        assert !realmList.contains(newRealm);
        realmList.add(newRealm);
    }

    public @Nullable JSRealm getFromRealmList(int idx) {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm();
        assert realmList != null;
        return (0 <= idx && idx < realmList.size()) ? realmList.get(idx) : null;
    }

    public void setInRealmList(int idx, JSRealm realm) {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm() && realmList != null;
        realmList.set(idx, realm);
    }

    public int getIndexFromRealmList(JSRealm rlm) {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm();
        assert realmList != null;
        return realmList.indexOf(rlm);
    }

    public void removeFromRealmList(int idx) {
        CompilerAsserts.neverPartOfCompilation();
        assert isMainRealm() && realmList != null;
        realmList.set(idx, null);
    }

    public JSRealm getCurrentV8Realm() {
        assert isMainRealm();
        return v8RealmCurrent;
    }

    public void setCurrentV8Realm(JSRealm realm) {
        assert isMainRealm();
        v8RealmCurrent = realm;
    }

    private static final TruffleString REALM_SHARED_NAME = Strings.SHARED;
    private static final PropertyProxy REALM_SHARED_PROXY = new RealmSharedPropertyProxy();

    public void registerCustomEsmPathMappingCallback(Object callback) {
        assert context.isOptionMleBuiltin();
        assert JSRuntime.isCallableForeign(callback);
        this.customEsmPathMappingCallback = callback;
    }

    public @Nullable TruffleString getCustomEsmPathMapping(@Nullable TruffleString refPath, TruffleString specifier) {
        CompilerAsserts.neverPartOfCompilation();
        if (getContext().isOptionMleBuiltin() && customEsmPathMappingCallback != null) {
            Object[] args = new Object[]{JSRuntime.toJSNull(refPath), specifier};
            Object custom = JSInteropUtil.call(customEsmPathMappingCallback, args);
            InteropLibrary interopLibrary = InteropLibrary.getUncached();
            if (interopLibrary.isString(custom)) {
                return Strings.interopAsTruffleString(custom);
            } else {
                throw Errors.createError("Cannot load ES module: " + specifier);
            }
        }
        return null;
    }

    private static final class RealmSharedPropertyProxy extends PropertyProxy {
        @Override
        public Object get(JSDynamicObject store) {
            return topLevelRealm().v8RealmShared;
        }

        @Override
        public boolean set(JSDynamicObject store, Object value) {
            topLevelRealm().v8RealmShared = value;
            return true;
        }

        private static JSRealm topLevelRealm() {
            return JSRealm.getMain(null);
        }
    }

    public boolean joinStackPush(Object o, Node node, InlinedBranchProfile growProfile) {
        InteropLibrary interop = (o instanceof JSObject) ? null : InteropLibrary.getFactory().getUncached(o);
        for (int i = 0; i < joinStack.size(); i++) {
            Object element = joinStack.get(i);
            if ((interop == null) ? (o == element) : interop.isIdentical(o, element, InteropLibrary.getFactory().getUncached(element))) {
                return false;
            }
        }
        joinStack.add(o, node, growProfile);
        return true;
    }

    public void joinStackPop() {
        joinStack.pop();
    }

    public final Map<TruffleFile, JSObject> getCommonJSRequireCache() {
        assert getContextOptions().isCommonJSRequire();
        assert commonJSRequireCache != null;
        return commonJSRequireCache;
    }

    private LanguageInfo ensureWasmLanguageAvailable() {
        LanguageInfo wasmLanguageInfo = truffleLanguageEnv.getInternalLanguages().get("wasm");
        if (wasmLanguageInfo == null || !truffleLanguageEnv.isPolyglotBindingsAccessAllowed()) {
            throw new IllegalStateException("""
                            WebAssembly API enabled but "wasm" language cannot be accessed! \
                            Make sure the "wasm" language is found on the module path and one of the permitted languages when creating the Context, \
                            and that both polyglot eval and bindings access are allowed for "js" and "wasm" \
                            using `contextBuilder.allowPolyglotAccess(PolyglotAccess.ALL)` or more restricted PolyglotAccess.\
                            """);
        }
        return wasmLanguageInfo;
    }

    public Object getWASMModuleInstantiate() {
        return wasm().moduleInstantiate;
    }

    public Object getWASMModuleExports() {
        return wasm().moduleExports;
    }

    public Object getWASMModuleImports() {
        return wasm().moduleImports;
    }

    public Object getWASMCustomSections() {
        return wasm().customSections;
    }

    public Object getWASMTableAlloc() {
        return wasm().tableAlloc;
    }

    public Object getWASMTableGrow() {
        return wasm().tableGrow;
    }

    public Object getWASMTableRead() {
        return wasm().tableRead;
    }

    public Object getWASMTableWrite() {
        return wasm().tableWrite;
    }

    public Object getWASMTableLength() {
        return wasm().tableLength;
    }

    public Object getWASMFuncType() {
        return wasm().funcType;
    }

    public Object getWASMIsArray() {
        return wasm().isArray;
    }

    public Object getWASMIsStruct() {
        return wasm().isStruct;
    }

    public Object getWASMIsFunc() {
        return wasm().isFunc;
    }

    public Object getWASMMemAlloc() {
        return wasm().memAlloc;
    }

    public Object getWASMMemGrow() {
        return wasm().memGrow;
    }

    public Object getWASMMemMax() {
        return wasm().memMax;
    }

    public Object getWASMMemHasAddressType64() {
        return wasm().memHasAddressType64;
    }

    public Object getWASMGlobalAlloc() {
        return wasm().globalAlloc;
    }

    public Object getWASMGlobalRead() {
        return wasm().globalRead;
    }

    public Object getWASMGlobalWrite() {
        return wasm().globalWrite;
    }

    public Object getWASMInstanceExport() {
        return wasm().instanceExport;
    }

    public Object getWASMEmbedderDataGet() {
        return wasm().embedderDataGet;
    }

    public Object getWASMEmbedderDataSet() {
        return wasm().embedderDataSet;
    }

    /**
     * Returns the function that views a wasm memory as a {@code ByteBuffer}, or {@code null} if
     * WebAssembly is disabled: interop buffer conversion falls back without it, as it did before
     * wasm was initialized lazily.
     */
    public @Nullable Object getWASMMemAsByteBuffer() {
        if (!context.getLanguageOptions().webAssembly()) {
            return null;
        }
        return wasm().memAsByteBuffer;
    }

    public Object getWasmRefNull() {
        return wasm().refNull;
    }

    public Object getWASMTagAlloc() {
        return wasm().tagAlloc;
    }

    public Object getWASMTagType() {
        return wasm().tagType;
    }

    public Object getWASMExnAlloc() {
        return wasm().exnAlloc;
    }

    public Object getWASMExnTag() {
        return wasm().exnTag;
    }

    private WasmFunctions wasm() {
        WasmFunctions functions = wasmFunctions;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, functions == null)) {
            enterOncePerContextBranch();
            functions = initializeWasm();
        }
        return functions;
    }

    /**
     * Initializes the wasm language on first use rather than with the realm, so that a
     * pre-initialized context holds no wasm context (which cannot be patched).
     */
    @TruffleBoundary
    private synchronized WasmFunctions initializeWasm() {
        WasmFunctions functions = wasmFunctions;
        if (functions == null) {
            assert context.getLanguageOptions().webAssembly();
            truffleLanguageEnv.initializeLanguage(ensureWasmLanguageAvailable());
            Object wasmObject = truffleLanguageEnv.importSymbol("WebAssembly");
            try {
                InteropLibrary wasmInterop = InteropLibrary.getUncached(wasmObject);
                functions = new WasmFunctions(wasmInterop, wasmObject);
                InteropLibrary settersInterop = InteropLibrary.getUncached();
                settersInterop.execute(wasmInterop.readMember(wasmObject, "mem_set_grow_callback"), new JSWebAssemblyMemoryGrowCallback(this));
                settersInterop.execute(wasmInterop.readMember(wasmObject, "mem_set_notify_callback"), new JSWebAssemblyMemoryNotifyCallback(this, context));
                settersInterop.execute(wasmInterop.readMember(wasmObject, "mem_set_wait_callback"), new JSWebAssemblyMemoryWaitCallback(this, context));
                settersInterop.execute(wasmInterop.readMember(wasmObject, "js_string_set_length_check_callback"), new JSWebAssemblyStringLengthCheckCallback());
            } catch (InteropException ex) {
                throw Errors.shouldNotReachHere(ex);
            }
            wasmFunctions = functions;
        }
        return functions;
    }

    private static final class WasmFunctions {
        final Object tableAlloc;
        final Object tableGrow;
        final Object tableRead;
        final Object tableWrite;
        final Object tableLength;
        final Object funcType;
        final Object isArray;
        final Object isStruct;
        final Object isFunc;
        final Object memAlloc;
        final Object memGrow;
        final Object memMax;
        final Object memHasAddressType64;
        final Object globalAlloc;
        final Object globalRead;
        final Object globalWrite;
        final Object moduleInstantiate;
        final Object moduleExports;
        final Object moduleImports;
        final Object customSections;
        final Object instanceExport;
        final Object embedderDataGet;
        final Object embedderDataSet;
        final Object memAsByteBuffer;
        final Object refNull;
        final Object tagAlloc;
        final Object tagType;
        final Object exnAlloc;
        final Object exnTag;

        WasmFunctions(InteropLibrary interop, Object wasmObject) throws InteropException {
            tableAlloc = interop.readMember(wasmObject, "table_alloc");
            tableGrow = interop.readMember(wasmObject, "table_grow");
            tableRead = interop.readMember(wasmObject, "table_read");
            tableWrite = interop.readMember(wasmObject, "table_write");
            tableLength = interop.readMember(wasmObject, "table_size");
            funcType = interop.readMember(wasmObject, "func_type");
            isArray = interop.readMember(wasmObject, "is_array");
            isStruct = interop.readMember(wasmObject, "is_struct");
            isFunc = interop.readMember(wasmObject, "is_func");
            memAlloc = interop.readMember(wasmObject, "mem_alloc");
            memGrow = interop.readMember(wasmObject, "mem_grow");
            memMax = interop.readMember(wasmObject, "mem_max");
            memHasAddressType64 = interop.readMember(wasmObject, "mem_has_address_type_64");
            globalAlloc = interop.readMember(wasmObject, "global_alloc");
            globalRead = interop.readMember(wasmObject, "global_read");
            globalWrite = interop.readMember(wasmObject, "global_write");
            moduleInstantiate = interop.readMember(wasmObject, "module_instantiate");
            moduleExports = interop.readMember(wasmObject, "module_exports");
            moduleImports = interop.readMember(wasmObject, "module_imports");
            customSections = interop.readMember(wasmObject, "custom_sections");
            instanceExport = interop.readMember(wasmObject, "instance_export");
            embedderDataGet = interop.readMember(wasmObject, "embedder_data_get");
            embedderDataSet = interop.readMember(wasmObject, "embedder_data_set");
            memAsByteBuffer = interop.readMember(wasmObject, "mem_as_byte_buffer");
            refNull = interop.readMember(wasmObject, "ref_null");
            tagAlloc = interop.readMember(wasmObject, "tag_alloc");
            tagType = interop.readMember(wasmObject, "tag_type");
            exnAlloc = interop.readMember(wasmObject, "exn_alloc");
            exnTag = interop.readMember(wasmObject, "exn_tag");
        }
    }

    public JSWebAssemblyTagObject getJSTagObj() {
        JSWebAssemblyTagObject jsTag = wasmJSTag;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, jsTag == null)) {
            enterOncePerContextBranch();
            jsTag = createWasmJSTag();
        }
        return jsTag;
    }

    public Object getJSTagAddr() {
        return getJSTagObj().getWasmTag();
    }

    /**
     * Creates this realm's WebAssembly.JSTag (a Tag with type (param externref)).
     */
    @TruffleBoundary
    private JSWebAssemblyTagObject createWasmJSTag() {
        try {
            Object tag = InteropLibrary.getUncached().execute(getWASMTagAlloc(), "(externref)");
            return wasmJSTag = JSWebAssemblyTag.create(context, this, tag, new WebAssemblyType[]{WebAssemblyType.externref});
        } catch (InteropException e) {
            throw CompilerDirectives.shouldNotReachHere("tag_alloc", e);
        }
    }

    public JSFunctionObject getWebAssemblyModuleConstructor() {
        assert webAssemblyModuleConstructor != null;
        return webAssemblyModuleConstructor;
    }

    public JSDynamicObject getWebAssemblyModulePrototype() {
        assert webAssemblyModulePrototype != null;
        return webAssemblyModulePrototype;
    }

    public JSDynamicObject getWebAssemblyInstancePrototype() {
        assert webAssemblyInstancePrototype != null;
        return webAssemblyInstancePrototype;
    }

    public JSDynamicObject getWebAssemblyMemoryPrototype() {
        assert webAssemblyMemoryPrototype != null;
        return webAssemblyMemoryPrototype;
    }

    public JSDynamicObject getWebAssemblyTablePrototype() {
        assert webAssemblyTablePrototype != null;
        return webAssemblyTablePrototype;
    }

    public JSDynamicObject getWebAssemblyGlobalPrototype() {
        assert webAssemblyGlobalPrototype != null;
        return webAssemblyGlobalPrototype;
    }

    public JSDynamicObject getWebAssemblyTagPrototype() {
        assert webAssemblyTagPrototype != null;
        return webAssemblyTagPrototype;
    }

    public JSDynamicObject getWebAssemblyExceptionPrototype() {
        assert webAssemblyExceptionPrototype != null;
        return webAssemblyExceptionPrototype;
    }

    public JSDynamicObject getTextDecoderPrototype() {
        assert textDecoderPrototype != null;
        return textDecoderPrototype;
    }

    public JSDynamicObject getTextEncoderPrototype() {
        assert textEncoderPrototype != null;
        return textEncoderPrototype;
    }

    public JSDynamicObject getForeignIterablePrototype() {
        return foreignIterablePrototype;
    }

    public JSDynamicObject getForeignIteratorPrototype() {
        return foreignIteratorPrototype;
    }

    public @Nullable JSCollatorObject getCachedCollator(Object locales, TruffleString.EqualNode equalsNode) {
        return LocaleCacheEntry.lookup(collatorCache, locales, equalsNode);
    }

    public void setCachedCollator(Object locales, JSCollatorObject collator) {
        collatorCache = new LocaleCacheEntry<>(locales, collator);
    }

    public @Nullable JSDateTimeFormatObject getCachedDateTimeFormat(DateTimeFormatCacheType type, Object locales, TruffleString.EqualNode equalsNode) {
        LocaleCacheEntry<JSDateTimeFormatObject> entry = dateTimeFormatCache == null ? null : dateTimeFormatCache[type.ordinal()];
        return LocaleCacheEntry.lookup(entry, locales, equalsNode);
    }

    public void setCachedDateTimeFormat(DateTimeFormatCacheType type, Object locales, JSDateTimeFormatObject formatter) {
        if (dateTimeFormatCache == null) {
            @SuppressWarnings("unchecked")
            var cache = (LocaleCacheEntry<JSDateTimeFormatObject>[]) new LocaleCacheEntry<?>[DateTimeFormatCacheType.values().length];
            dateTimeFormatCache = cache;
        }
        dateTimeFormatCache[type.ordinal()] = new LocaleCacheEntry<>(locales, formatter);
    }

    public DateFormat getJSDateISOFormat(double time) {
        long milliseconds = (long) time;
        if (milliseconds < -62167219200000L) {
            if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, jsDateFormatBeforeYear0 == null)) {
                enterOncePerContextBranch();
                jsDateFormatBeforeYear0 = createDateFormat("uuuuuu-MM-dd'T'HH:mm:ss.SSS'Z'", false);
            }
            return jsDateFormatBeforeYear0;
        } else if (milliseconds >= 253402300800000L) {
            if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, jsDateFormatAfterYear9999 == null)) {
                enterOncePerContextBranch();
                jsDateFormatAfterYear9999 = createDateFormat("+uuuuuu-MM-dd'T'HH:mm:ss.SSS'Z'", false);
            }
            return jsDateFormatAfterYear9999;
        } else {
            if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, jsDateFormat == null)) {
                enterOncePerContextBranch();
                jsDateFormat = createDateFormat("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", false);
            }
            return jsDateFormat;
        }
    }

    public DateFormat getJSDateUTCFormat() {
        DateFormat dateFormat = jsDateFormatISO;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            enterOncePerContextBranch();
            jsDateFormatISO = dateFormat = createDateFormat("EEE, dd MMM uuuu HH:mm:ss 'GMT'", false);
        }
        return dateFormat;
    }

    public DateFormat getJSShortDateFormat() {
        DateFormat dateFormat = jsShortDateFormat;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            jsShortDateFormat = dateFormat = createDateFormat("EEE MMM dd uuuu", true);
        }
        return dateFormat;
    }

    public DateFormat getJSShortDateLocalFormat() {
        DateFormat dateFormat = jsShortDateLocalFormat;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            jsShortDateLocalFormat = dateFormat = createDateFormat("uuuu-MM-dd", true);
        }
        return dateFormat;
    }

    public DateFormat getJSShortTimeFormat() {
        DateFormat dateFormat = jsShortTimeFormat;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            jsShortTimeFormat = dateFormat = createDateFormat(appendTimeZoneNameFormat("HH:mm:ss 'GMT'xx"), true);
        }
        return dateFormat;
    }

    public DateFormat getJSShortTimeLocalFormat() {
        DateFormat dateFormat = jsShortTimeLocalFormat;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            // no UTC
            jsShortTimeLocalFormat = dateFormat = createDateFormat("HH:mm:ss", true);
        }
        return dateFormat;
    }

    public DateFormat getDateToStringFormat() {
        DateFormat dateFormat = jsDateToStringFormat;
        if (CompilerDirectives.injectBranchProbability(SLOWPATH_PROBABILITY, dateFormat == null)) {
            jsDateToStringFormat = dateFormat = createDateFormat(appendTimeZoneNameFormat("EEE MMM dd uuuu HH:mm:ss 'GMT'xx"), true);
        }
        return dateFormat;
    }

    @TruffleBoundary
    private String appendTimeZoneNameFormat(String format) {
        String timeZoneNameFormat = getContext().isOptionV8CompatibilityMode() ? "zzzz" : "z";
        return format + " (" + timeZoneNameFormat + ")";
    }

    @TruffleBoundary
    private DateFormat createDateFormat(String pattern, boolean local) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
        format.setTimeZone(local ? getLocalTimeZone() : TimeZone.GMT_ZONE);

        // TZDBTimeZoneNames provides short names only => do not use it when
        // long names are needed
        if (!pattern.contains("zzzz")) {
            TimeZoneFormat tzFormat = format.getTimeZoneFormat().cloneAsThawed();
            tzFormat.setTimeZoneNames(TimeZoneNames.getTZDBInstance(ULocale.US));
            format.setTimeZoneFormat(tzFormat);
        }

        Calendar calendar = format.getCalendar();
        if (calendar instanceof GregorianCalendar) {
            // Ensure that Gregorian calendar is used for all dates.
            // GregorianCalendar used by SimpleDateFormat is using
            // Julian calendar for dates before 1582 otherwise.
            ((GregorianCalendar) calendar).setGregorianChange(new Date(Long.MIN_VALUE));
        }
        return format;
    }

    @TruffleBoundary
    public void setLocalTimeZone(@Nullable String tzId) {
        ZoneId newZoneId;
        TimeZone newTimeZone;
        try {
            if (tzId != null) {
                newZoneId = ZoneId.of(tzId);
                newTimeZone = IntlUtil.getICUTimeZone(tzId, getContext());
            } else {
                // Reset to default time zone (fields are reinitialized on next use).
                newZoneId = null;
                newTimeZone = null;
            }
        } catch (DateTimeException e) {
            // If new time zone is invalid/unknown, do not update anything.
            return;
        }
        localTimeZoneId = newZoneId;
        localTimeZone = newTimeZone;

        // Clear local time zone dependent date/time formats, so that they are updated on next use.
        jsDateToStringFormat = null;
        jsShortTimeFormat = null;
        jsShortTimeLocalFormat = null;
        jsShortDateFormat = null;
        jsShortDateLocalFormat = null;
        dateTimeFormatCache = null;
    }

    /**
     * Used in lazy initialization branch of compilation final fields that are set once per context.
     * Transfers to interpreter if this branch is entered with a single constant context.
     */
    private void enterOncePerContextBranch() {
        if (CompilerDirectives.isPartialEvaluationConstant(this)) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
        }
    }

    public Charset getCharset() {
        return charset;
    }

    @TruffleBoundary
    private Charset getCharsetImpl() {
        String name = getContextOptions().getCharset();
        if (name.isEmpty()) {
            return Charset.defaultCharset();
        } else {
            return Charset.forName(name);
        }
    }

    public long nextAsyncEvaluationOrder() {
        return ++lastAsyncEvaluationOrder;
    }

    @TruffleBoundary
    public void putCachedCompiledRegex(Source regexSource, Object compiledRegex) {
        int regexCacheSize = getContextOptions().getRegexCacheSize();
        if (regexCacheSize > 0) {
            if (compiledRegexCache == null) {
                compiledRegexCache = new LRUCache<>(regexCacheSize);
            }
            compiledRegexCache.put(regexSource, compiledRegex);
        }
    }

    @TruffleBoundary
    public @Nullable Object getCachedCompiledRegex(Source regexSource) {
        int regexCacheSize = getContextOptions().getRegexCacheSize();
        if (regexCacheSize > 0) {
            if (compiledRegexCache != null) {
                return compiledRegexCache.get(regexSource);
            }
        }
        return null;
    }

    public void storeParentPromise(JSDynamicObject promise) {
        parentPromise = promise;
    }

    public JSDynamicObject fetchParentPromise() {
        JSDynamicObject parent = parentPromise;
        if (parent == null) {
            parent = Undefined.instance;
        } else {
            parentPromise = null;
        }
        return parent;
    }

    public int getOperatorCounter() {
        assert isMainRealm();
        return operatorCounter;
    }

    public void incOperatorCounter() {
        assert isMainRealm();
        operatorCounter++;
    }
}
