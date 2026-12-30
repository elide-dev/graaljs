package com.oracle.truffle.js.typescript;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.polyglot.Context;

import com.oracle.truffle.js.runtime.JSEngine;

/** Run in an isolated JVM so the pre-initialized engine and image properties cannot leak. */
public final class PreinitTest {
    private PreinitTest() {
    }

    public static void main(String[] args) throws Exception {
        var holder = Class.forName("org.graalvm.polyglot.Engine$ImplHolder");
        var preinitialize = holder.getDeclaredMethod("preInitializeEngine");
        var reset = holder.getDeclaredMethod("resetPreInitializedEngine");
        preinitialize.setAccessible(true);
        reset.setAccessible(true);
        String mode = args[0];
        boolean changed = mode.equals("changed");
        boolean failed = mode.equals("failed");
        if (changed) {
            System.load(args[1]);
            Path source = Files.writeString(Path.of("baked.tsx"), "const answer: number = 42; answer");
            System.setProperty("polyglot.image-build-time.PreinitializeSources", "ts:" + source.toAbsolutePath());
        }
        System.setProperty("polyglot.image-build-time.PreinitializeContexts", changed || failed ? "ts" : mode);
        var calls = new AtomicInteger();
        var previous = JSEngine.getRealmInitializedHook();
        JSEngine.setRealmInitializedHook(realm -> {
            if (failed) {
                throw new IllegalStateException("aborted bake");
            }
            calls.addAndGet(realm.getEnv().isPreInitialization() ? 1 : 10);
        });
        try {
            try {
                preinitialize.invoke(null);
            } catch (InvocationTargetException e) {
                if (!failed || e.getCause() == null || !e.getCause().toString().contains("aborted bake")) {
                    throw e;
                }
                System.out.println("PASS failed realm hook aborted pre-initialization");
                return;
            } finally {
                System.clearProperty("polyglot.image-build-time.PreinitializeContexts");
                System.clearProperty("polyglot.image-build-time.PreinitializeSources");
            }
            if (calls.get() != 1) {
                throw new AssertionError("Missing or repeated JS pre-initialization " + calls);
            }
            try (var context = Context.newBuilder("js", "ts").option("ts.mode", "typed").option("ts.config-directory", "runtime").build()) {
                boolean fresh = context.initialize("ts");
                if (fresh != changed || context.initialize("js") || calls.get() != (changed ? 11 : 1)) {
                    throw new AssertionError("Unexpected adoption: " + mode + ", fresh=" + fresh + ", hook=" + calls);
                }
                context.enter();
                try {
                    var env = TypeScriptLanguage.environment();
                    if (env == null || env.isPreInitialization() || !"typed".equals(env.getOptions().get(TypeScriptLanguage.MODE)) ||
                                    !"runtime".equals(env.getOptions().get(TypeScriptLanguage.DIRECTORY))) {
                        throw new AssertionError("Stale TypeScript environment");
                    }
                } finally {
                    context.leave();
                }
                if (changed && context.eval("ts", "const value: number = 42; value").asInt() != 42) {
                    throw new AssertionError("Fresh TypeScript context did not execute");
                }
            }
        } finally {
            JSEngine.setRealmInitializedHook(previous);
            reset.invoke(null);
        }
        System.out.println("PASS pre-initialization " + mode);
    }
}
