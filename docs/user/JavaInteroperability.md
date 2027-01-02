---
layout: docs
toc_group: js
link_title: Java Interoperability
permalink: /reference-manual/js/JavaInteroperability/
---

# Java Interoperability

This documentation shows you how to enable interoperability with Java and possible JavaScript-to-Java embedding scenarios.

## Enabling Java Interoperability

As of GraalVM for JDK 21, all necessary artifacts can be downloaded directly from Maven Central.
All artifacts relevant to embedders can be found in the Maven dependency group [`org.graalvm.polyglot`](https://central.sonatype.com/namespace/org.graalvm.polyglot).
Learn more about the dependency setup in the [Getting Started guide](README.md).

## Polyglot Context

The preferred method of embedding JavaScript in Java is via `Context`.
For that, a new `org.graalvm.polyglot.Context` is built with the `hostAccess` option allowing access and a `hostClassLookup` predicate defining the Java classes you allow access to:
```java
Context context = Context.newBuilder("js")
    .allowHostAccess(HostAccess.ALL)
    //allows access to all Java classes
    .allowHostClassLookup(className -> true)
    .build();
context.eval("js", jsSourceCode);
```

See the [Guide to Embedding Languages](https://www.graalvm.org/reference-manual/embed-languages/) on how to interact with a guest language such as JavaScript from a Java host application.

### Control guest time in the Elide fork

Starting in Elide .23, use `org.graalvm.polyglot.GuestClock` with `Context.Builder.guestClock`.
The JavaScript-specific clock factory has been removed. If the host needs eager initialization, call `context.initialize("js")` after building the context.
The following example advances time by two seconds between guest turns.

```java
var elapsed = new java.util.concurrent.atomic.AtomicLong();
var clock = new org.graalvm.polyglot.GuestClock() {
    public long epochNanos() { return 1_700_000_000_000_000_000L + elapsed.get(); }
    public long monotonicNanos() { return elapsed.get(); }
    public void sleepNanos(long nanos) { elapsed.addAndGet(nanos); }
};
try (Context context = Context.newBuilder("js").guestClock(clock).option("js.performance", "true").build()) {
    context.eval("js", "Date.now()"); // 1700000000000
    elapsed.addAndGet(2_000_000_000L);
    context.eval("js", "performance.now()"); // 2000
}
```

The wall clock supplies nanoseconds since the Unix epoch for `Date`, `Intl.DateTimeFormat`, and `Temporal.Now` when enabled.
The monotonic clock can start at any value and must never move backwards.
Each realm samples both clocks at initialization or restoration to establish its performance origin.
The `js.timer-resolution` option still applies.
Host timeouts, scheduling, and randomness remain independent of guest time.
Without a guest clock, JavaScript uses system clocks. Test262 agent sleep delegates to `sleepNanos` when configured.
An embedder clock must be thread-safe and must never reenter the context.

To reproduce `Math.random()` during debugging, pass a thread-safe `LongSupplier` to `Context.Builder.randomSeedSupplier`.
The clock and seed settings are independent. A reused builder retains each setting until you replace it or pass `null` to reset it.
Each realm requests one seed at initialization or restoration, including child realms and workers.
Each then draws from its own generator without further calls to the supplier.

```java
var seeds = new java.util.concurrent.atomic.AtomicLong(42);
try (Context context = Context.newBuilder("js").randomSeedSupplier(seeds::getAndIncrement).build()) {
    context.eval("js", "Math.random()");
}
```

To repeat a run, reset the seed sequence and create realms in the same order.
The seeded stream matches Java's `SplittableRandom(seed).nextDouble()` sequence.
The realm stores its current position in one 64-bit field, so a checkpoint that preserves the realm also preserves the next draw.
Calling the internal `JSRealm.getSplittableRandom()` accessor materializes a Java generator and prevents this compact representation.
The supplier leaves cryptographic randomness unchanged.

### Route Promise jobs between realms in the Elide fork

A host that provides separate microtask queues can override `JSAgent.getPromiseReactionFallbackQueue(oppositeHandler, registrationContext)`.
GraalJS calls this hook at registration when a reaction can run without a handler and the opposite branch has a callable handler.
The host can identify the opposite callback's queue without invoking the callback.
Return an opaque queue token or `null` for ordinary routing.
Avoid retaining the callback or its captured values in the token.

Override `JSAgent.hasCustomPromiseJobQueue()` to return true while custom queues are active.
The agent will receive a separate callable for each reaction, even if the registering realm had an empty async context.
Override `routePromiseJob(job, reaction, then)` to inspect the reaction or thenable callback at enqueue time.
Both metadata arguments are null for other jobs.
Return false to keep a job on the ordinary agent queue.
Return true only after accepting a job that the host will invoke once with an undefined receiver and no arguments.
The host can run that job at its next checkpoint with `JSFunction.call(JSArguments.createZeroArg(Undefined.instance, job))` in the entered context.

For reactions, use the selected handler's queue when `PromiseReactionRecord.getHandler()` is present.
Otherwise use `getFallbackQueue()` if present, then the recorded registration context.
A host whose default queue is represented by `null` can return a dedicated token to select that queue explicitly.
This matters when a child registers a reaction and the opposite handler belongs to its parent.
The forwarding job still propagates the original value or rejection without calling the opposite handler.
Both missing handlers preserve the registration context.

When custom queues, promise hooks, and async context data are absent, GraalJS can reuse one thenable job function per realm.
Each queued adoption has its own arguments.
Hosts that drain the agent queue in compiled code can recognize this case with `CreateResolvingFunctionNode.isPreparedThenableJobTarget(target)`.
Guard direct calls by target identity and forward the original arguments unchanged through `JSFunction.callDirectInFunctionRealm`.
The existing `PromiseReactionJobNode.isReactionJobTarget` check continues to exclude thenable jobs.

## ScriptEngine (JSR 223)

JavaScript running on a GraalVM JDK is fully compatible with JSR 223 and supports the `ScriptEngine API`.
Internally, the GraalVM's JavaScript ScriptEngine wraps a polyglot `Context` instance:
```java
ScriptEngine eng = new ScriptEngineManager()
    .getEngineByName("graal.js");
Object fn = eng.eval("(function() { return this; })");
Invocable inv = (Invocable) eng;
Object result = inv.invokeMethod(fn, "call", fn);
```

See the [ScriptEngine guide](ScriptEngine.md) for more details on how to use it from GraalJS.

## Access Java from JavaScript

GraalVM provides a set of features to allow interoperability from `JavaScript` to `Java`.
While Rhino, Nashorn, and GraalJS have a mostly comparable overall feature set, they differ in exact syntax, and, partly, semantics.

### Class Access

To access a Java class, GraalJS supports the `Java.type(typeName)` function:
```js
var FileClass = Java.type('java.io.File');
```

If the host class lookup is allowed (`allowHostClassLookup`), the `java` global property is available by default.
Existing code accessing, for example, `java.io.File`, should be rewritten to use the `Java.type(name)` function:
```js
// GraalJS (and Nashorn) compliant syntax
var FileClass = Java.type("java.io.File");
// Backwards-compatible syntax
var FileClass = java.io.File;
```

GraalJS provides `Packages`, `java`, and similar global properties for compatibility.
However, explicitly accessing the required class with `Java.type` is preferred whenever possible for two reasons:
1. It resolves the class in one step instead of trying to resolve each property as a class.
2. `Java.type` immediately throws a `TypeError` if the class cannot be found or is not accessible, rather than silently treating an unresolved name as a package.

The `js.java-package-globals` flag can be used to deactivate the global fields of Java packages (set to `false` to avoid creation of the fields; default is `true`).

### Constructing Java Objects

A Java object can be constructed with JavaScript's `new` keyword:
```js
var FileClass = Java.type('java.io.File');
var file = new FileClass("myFile.md");
```

### Field and Method Access

The static fields of a Java class, or the fields of a Java object, can be accessed like JavaScript properties:
```js
var JavaPI = Java.type('java.lang.Math').PI;
```

Java methods can be called like JavaScript functions:
```js
var file = new (Java.type('java.io.File'))("test.md");
var fileName = file.getName();
```

### Conversion of Method Arguments

JavaScript is defined to operate on the `double` number type.
GraalJS might internally use additional Java data types for performance reasons (for example, the `int` type).

When calling Java methods, a value conversion might be required.
This happens when the Java method expects a `long` parameter, and an `int` is provided from GraalJS (`type widening`).
If this conversion causes a lossy conversion, a `TypeError` is thrown:
```java
//Java
void longArg   (long arg1);
void doubleArg (double arg2);
void intArg    (int arg3);
```
```js
//JavaScript
javaObject.longArg(1);     //widening, OK
javaObject.doubleArg(1);   //widening, OK
javaObject.intArg(1);      //match, OK

javaObject.longArg(1.1);   //lossy conversion, TypeError!
javaObject.doubleArg(1.1); //match, OK
javaObject.intArg(1.1);    //lossy conversion, TypeError!
```

Note how the argument values have to fit into the parameter types.
You can override this behavior using custom [target type mappings](https://www.graalvm.org/truffle/javadoc/org/graalvm/polyglot/HostAccess.Builder.html#targetTypeMapping-java.lang.Class-java.lang.Class-java.util.function.Predicate-java.util.function.Function-).

### Method Selection

Java allows overloading of methods by argument types.
When calling from JavaScript to Java, the method with the narrowest available type that the actual argument can be converted to without loss is selected:
```java
//Java
void foo(int arg);
void foo(short arg);
void foo(double arg);
void foo(long arg);
```
```js
//JavaScript
javaObject.foo(1);              // will call foo(short);
javaObject.foo(Math.pow(2,16)); // will call foo(int);
javaObject.foo(1.1);            // will call foo(double);
javaObject.foo(Math.pow(2,32)); // will call foo(long);
```

To override this behavior, an explicit method overload can be selected using the `javaObject['methodName(paramTypes)']` syntax.
Parameter types need to be comma-separated without spaces, and object types need to be fully qualified (for example, `'get(java.lang.String,java.lang.String[])'`).
Note that this is different from Nashorn which allows extra spaces and simple names.
In the example above, one might always want to call, for example, `foo(long)`, even when `foo(short)` can be reached with lossless conversion (`foo(1)`):
```js
javaObject['foo(int)'](1);
javaObject['foo(long)'](1);
javaObject['foo(double)'](1);
```

Note that the argument values still have to fit into the parameter types.
You can override this behavior using custom [target type mappings](https://www.graalvm.org/truffle/javadoc/org/graalvm/polyglot/HostAccess.Builder.html#targetTypeMapping-java.lang.Class-java.lang.Class-java.util.function.Predicate-java.util.function.Function-).

An explicit method selection can also be useful when the method overloads are ambiguous and cannot be automatically resolved as well as when you want to override the default choice:
```java
//Java
void sort(List<Object> array, Comparator<Object> callback);
void sort(List<Integer> array, IntBinaryOperator callback);
void consumeArray(List<Object> array);
void consumeArray(Object[] array);
```
```js
//JavaScript
var array = [3, 13, 3, 7];
var compare = (x, y) => (x < y) ? -1 : ((x == y) ? 0 : 1);

// throws TypeError: Multiple applicable overloads found
javaObject.sort(array, compare);
// explicitly select sort(List, Comparator)
javaObject['sort(java.util.List,java.util.Comparator)'](array, compare);

// will call consumeArray(List)
javaObject.consumeArray(array);
// explicitly select consumeArray(Object[])
javaObject['consumeArray(java.lang.Object[])'](array);
```

Note that there is currently no way to explicitly select constructor overloads.
Future versions of GraalJS might lift that restriction.

### Package Access

GraalJS provides a `Packages` global property:
```shell
> Packages.java.io.File
JavaClass[java.io.File]
```

### Array Access

GraalJS supports the creation of Java arrays from JavaScript code.
Both the patterns suggested by Rhino and Nashorn are supported:
```js
//Rhino pattern
var JArray = Java.type('java.lang.reflect.Array');
var JString = Java.type('java.lang.String');
var sarr = JArray.newInstance(JString, 5);
```
```js
// Nashorn pattern
var IntArray = Java.type("int[]");
var iarr = new IntArray(5);
```

The arrays created are Java types, but can be used in JavaScript code:
```js
iarr[0] = iarr[iarr.length] * 2;
```

### Map Access

In GraalJS you can create and access Java Maps, for example, `java.util.HashMap`:
```js
var HashMap = Java.type('java.util.HashMap');
var map = new HashMap();
map.put('someKey', 'someValue');
map.get('someKey');
```

GraalJS supports iterating over such maps:
```js
for (var [key, value] of map.entries()) {
    print(key);
    print(value);
}
```

### List Access

In GraalJS you can create and access Java Lists, for example, `java.util.ArrayList`:
```js
var ArrayList = Java.type('java.util.ArrayList');
var list = new ArrayList();
list.add(42);
list.add('foo');
list.add({});

for (var element of list) {
    print(element);
}
```

### String Access

GraalJS can create Java strings with Java interoperability.
The length of the string can be queried with the `length` property (note that `length` is a value property and cannot be called as a function):
```js
var javaString = new (Java.type('java.lang.String'))("Java");
javaString.length === 4;
```

Note that GraalJS uses Java strings internally to represent JavaScript strings, so the above code and the JavaScript string literal `"Java"` are actually not distinguishable.

### Iterating Properties

Properties (fields and methods) of Java classes and Java objects can be listed with a JavaScript `Object.keys()` function:
```
var m = Java.type('java.lang.Math');
for (var key of Object.keys(m)) { print(key); }
> E
> PI
> TAU
> abs
> sin
> ...
```

## Access to JavaScript Objects from Java

JavaScript objects are exposed to Java code as instances of `com.oracle.truffle.api.interop.java.TruffleMap`.
This class implements Java's `Map` interface.

### JavaImporter

The `JavaImporter` feature is available only in Nashorn compatibility mode (with the `js.nashorn-compat` option).

### Console Output of Java Classes and Java Objects

GraalJS provides both `print` and `console.log`.

GraalJS provides a `print` built-in function compatible with Nashorn.

The `console.log` is provided by Node.js directly.
It does not provide special treatment of interop objects.
Note that the default implementation of `console.log` on GraalJS is just an alias for `print`, and Node's implementation is only available when running on Node.js.

### Exceptions

Exceptions thrown in Java code can be caught in JavaScript code.
They are represented as Java objects:
```js
try {
    Java.type('java.lang.Class')
    .forName("nonexistent");
} catch (e) {
    print(e.getMessage());
}
```

### Custom Prototypes for Foreign Objects

By default, GraalJS selects the prototype of a foreign object, such as a Java object or a `TruffleObject` of another language, from its interop traits.
For example, an object with array elements inherits from a foreign array prototype that inherits from `Array.prototype`.
Interop has no notion of symbol-keyed members, so a foreign object cannot provide `Symbol.dispose`, `Symbol.asyncIterator`, `Symbol.toStringTag`, or other well-known symbol methods by itself.

With the experimental option `js.foreign-prototype-registry`, you can assign a JavaScript prototype to all foreign objects that have a given interop meta-object (the value of `InteropLibrary.getMetaObject`).
The option adds the function `Graal.registerForeignPrototype(metaObjectOrInstance, prototype)`:

* The first argument is a foreign meta-object, or a foreign object whose meta-object is used.
  Meta-objects are compared by identity, except for Java classes, which are compared by the class they represent.
* The second argument is the prototype, or `null` to remove the registration.
* A registered prototype takes precedence over the trait-based prototype.
  To keep the trait-based behavior, for example array methods and `length` for foreign arrays, let the registered prototype inherit from the trait-based prototype.
* Registrations apply to the current realm only, so contexts that share an engine can register different prototypes.
* `Object.prototype.toString` uses the `Symbol.toStringTag` of a registered prototype.

For example, with `--js.foreign-prototype-registry --js.explicit-resource-management`:
```js
// table is a foreign object with array elements and a close() member
const proto = Object.create(Object.getPrototypeOf(table), {
    [Symbol.toStringTag]: {value: 'Table'},
    [Symbol.dispose]: {value() { this.close(); }},
    [Symbol.asyncIterator]: {value: async function*() { yield* this; }},
});
Graal.registerForeignPrototype(table, proto);

{
    using t = table;
    t.map(row => row.length);             // array methods still work
    Object.prototype.toString.call(t);    // "[object Table]"
}                                         // calls t[Symbol.dispose]()
```

Language and tool implementations that have access to the JavaScript realm can register a prototype from Java with `JSRealm.registerForeignPrototype(Object metaObject, JSDynamicObject prototype)`, which does not require the option.
The realm provides the trait-based prototypes, for example `JSRealm.getForeignArrayPrototype()` and `JSRealm.getForeignObjectPrototype()`, to inherit from.
Registrations made during context pre-initialization are kept in the pre-initialized realm.
As long as no prototype is registered, foreign prototype lookup is not affected.

## Promises

GraalJS provides support for interoperability between JavaScript `Promise` objects and Java.
Java objects can be exposed to JavaScript code as _thenable_ objects, allowing JavaScript code to `await` Java objects.
Moreover, JavaScript `Promise` objects are regular JavaScript objects, and can be accessed from Java using the mechanisms described in this document.
This allows Java code to be called back from JavaScript when a JavaScript promise is resolved or rejected.

### Creating JavaScript `Promise` Objects That Can Be Resolved from Java

JavaScript applications can create `Promise` objects delegating to Java the resolution of the `Promise` instance.
This can be achieved from JavaScript by using a Java object as the ["executor"](https://developer.mozilla.org/en-US/docs/Web/JavaScript/Reference/Global_Objects/Promise) function of the JavaScript `Promise`.
For example, Java objects implementing the following functional interface can be used to create new `Promise` objects:
```java
@FunctionalInterface
public interface PromiseExecutor {
    void onPromiseCreation(Value onResolve, Value onReject);
}
```

Any Java object implementing `PromiseExecutor` can be used to create a JavaScript `Promise`:
```java
// `javaExecutable` is a Java object implementing the `PromiseExecutor` interface
var myPromise = new Promise(javaExecutable).then(...);
```

JavaScript `Promise` objects can be created not only using functional interfaces, but also using any other Java object that can be executed by GraalJS (for example, any Java object implementing the Polyglot [ProxyExecutable](https://www.graalvm.org/truffle/javadoc/org/graalvm/polyglot/proxy/ProxyExecutable.html) interface).
More detailed example usages are available in the GraalJS [unit tests](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test/src/com/oracle/truffle/js/test/interop/AsyncInteropTest.java).

### Using `await` with Java Objects

JavaScript applications can use the `await` expression with Java objects.
This can be useful when Java and JavaScript have to interact with asynchronous events.
To expose a Java object to GraalJS as a _thenable_ object, the Java object should implement a method called `then()` having the following signature:
```java
void then(Value onResolve, Value onReject);
```

When `await` is used with a Java object implementing `then()`, GraalJS will treat the object as a JavaScript `Promise`.
The `onResolve` and `onReject` arguments are executable `Value` objects that should be used by the Java code to resume or abort the JavaScript `await` expression associated with the corresponding Java object.
More detailed example usages are available in the GraalJS [unit tests](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test/src/com/oracle/truffle/js/test/interop/AsyncInteropTest.java).

### Using JavaScript Promises from Java

`Promise` objects created in JavaScript can be exposed to Java code like any other JavaScript object.
Java code can access such objects like normal `Value` objects, with the possibility to register new promise resolution functions using the `Promise`'s default `then()` and `catch()` functions.
As an example, the following Java code registers a Java callback to be executed when a JavaScript promise resolves:
```java
Value jsPromise = context.eval(ID, "Promise.resolve(42);");
Consumer<Object> javaThen = (value)
    -> System.out.println("Resolved from JavaScript: " + value);
jsPromise.invokeMember("then", javaThen);
```

More detailed example usages are available in the GraalJS [unit tests](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test/src/com/oracle/truffle/js/test/interop/AsyncInteropTest.java).

## Multithreading

GraalJS supports multithreading when used in combination with Java.
More details about the GraalJS multithreading model can be found in the [Multithreading](Multithreading.md) documentation.

## Extending Java classes

GraalJS provides support for extending Java classes and interfaces using the `Java.extend` function.
Note that host access has to be enabled in a [polyglot context](#polyglot-context) for this feature to be available.

### Java.extend

`Java.extend(types...)` returns a generated adapter Java class object that extends the specified Java class and/or interfaces.
For example:
```js
var Ext = Java.extend(Java.type("some.AbstractClass"),
                      Java.type("some.Interface1"),
                      Java.type("some.Interface2"));
var impl = new Ext({
  superclassMethod: function() {/*...*/},
  interface1Method: function() {/*...*/},
  interface2Method: function() {/*...*/},
  toString() {return "MyClass";}
});
impl.superclassMethod();
```

Super methods can be called via `Java.super(adapterInstance)`.
See a combined example:
```js
var sw = new (Java.type("java.io.StringWriter"));
var FilterWriterAdapter = Java.extend(Java.type("java.io.FilterWriter"));
var fw = new FilterWriterAdapter(sw, {
    write: function(s, off, len) {
        s = s.toUpperCase();
        if (off === undefined) {
            fw_super.write(s, 0, s.length)
        } else {
            fw_super.write(s, off, len)
        }
    }
});
var fw_super = Java.super(fw);
fw.write("abcdefg");
fw.write("h".charAt(0));
fw.write("**ijk**", 2, 3);
fw.write("***lmno**", 3, 4);
print(sw); // ABCDEFGHIJKLMNO
```

Note that in the `nashorn-compat` mode, you can also extend interfaces and abstract classes using a new operator on a type object of an interface or an abstract class:
```js
// --experimental-options --js.nashorn-compat
var JFunction = Java.type('java.util.function.Function');
 var sqFn = new JFunction({
   apply: function(x) { return x * x; }
});
sqFn.apply(6); // 36
```

### Related Documentation

* [Guide to Embedding Languages](https://www.graalvm.org/reference-manual/embed-languages/)
* [GraalJS Compatibility](JavaScriptCompatibility.md)
* [Multithreading Support](Multithreading.md)