---
layout: docs
toc_group: js
link_title: Multithreading
permalink: /reference-manual/js/Multithreading/
---

# Multithreading

Running JavaScript on GraalVM supports multithreading.
Depending on the usage scenario, threads can be used to execute parallel JavaScript code using multiple [`Context`](https://www.graalvm.org/sdk/javadoc/org/graalvm/polyglot/Context.html) objects, or multiple [Worker](https://nodejs.org/api/worker_threads.html) threads.

## Multithreading with Java and JavaScript

Multithreading is supported when running JavaScript in the context of Java interoperability.
The basic model of multithreaded execution supported by GraalVM is a "share-nothing" model that should be familiar to any JavaScript developer:
1. An arbitrary number of JavaScript `Context`s can be created, but they should be used by one thread at a time.
2. Concurrent access to JavaScript objects is not allowed: any JavaScript object cannot be accessed by more than one thread at a time.
3. Concurrent access to Java objects is allowed: any Java object can be accessed by any Java or JavaScript thread, concurrently.

A JavaScript `Context` cannot be accessed by two or more threads, concurrently, but it is possible to access the same `Context` from multiple threads using proper syncronization, to ensure that concurrent access never happens.

### Examples

The GraalJS [unit tests](https://github.com/graalvm/graaljs/tree/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading) contain several examples of multithreaded Java/JavaScript interactions.
The most notable ones describe how:
1. [Multiple `Context` objects can be executed in multiple threads](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading/ConcurrentAccess.java).
2. [JavaScript values created by one thread can be used from another thread when proper synchronization is used](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading/SingleThreadAccess.java).
3. [A `Context` can be accessed from multiple threads when proper synchronization is used](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading/ConcurrentAccess.java).
4. [Java concurrency can be used from JavaScript](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading/ForkJoinTest.java).
5. [Java objects can be accessed by multiple JavaScript threads, concurrently](https://github.com/graalvm/graaljs/blob/master/graal-js/src/com.oracle.truffle.js.test.threading/src/com/oracle/truffle/js/test/threading/SharedJavaObjects.java).

### Reusing Host Promise Jobs in Elide GraalJS

If your embedder uses the GraalJS runtime API to schedule the same private host callable repeatedly, you can prepare it once.
The callable must be a `JSFunctionObject` from the supplied `JSRealm`.
It receives `undefined` as its receiver and no arguments.
Leave the call frame's argument slots unchanged.

The following example schedules two separate turns while the owning polyglot context is entered.

```java
JSContext js = realm.getContext();
JSContext.PreparedPromiseJob job = js.preparePromiseJob(realm, hostFunction);
js.enqueuePreparedPromiseJob(realm, job);
js.enqueuePreparedPromiseJob(realm, job);
```

Each insertion retains its place in the queue, including an insertion made by the running job.
GraalJS checks custom routing on every insertion.
If a custom queue declines the job, the owning agent runs it on its ordinary queue.
Use the handle only with the original context, realm, and agent.
Use `job.isOwnedBy(realm)` to check the registration realm and its current agent before reusing a handle.
Use `job.getCallable()` to recover the original callable without holding a second reference.
If you replace the agent, prepare a new handle.

A short-lived controller can extend `JSContext.PreparedPromiseJob` and call `super(realm, hostFunction)` in its constructor.
This stores the prepared state in the controller and allocates only one additional array for all turns.
The controller and the callable must have the same lifetime.
For jobs that capture different state on each insertion, use `js.enqueuePromiseJob(realm, function)`.

### Related Documentation

* [Java Interoperability](JavaInteroperability.md)