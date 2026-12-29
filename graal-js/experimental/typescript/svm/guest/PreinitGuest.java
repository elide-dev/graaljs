package com.oracle.truffle.js.typescript.guest;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.JSEngine;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.JSObject;
import com.oracle.truffle.js.typescript.TypeScript;

/** Downstream-style image feature and an entry point that distinguishes adoption from fallback. */
public final class PreinitGuest {
    private PreinitGuest() {
    }

    public static final class Register implements Feature {
        @Override
        public void afterRegistration(AfterRegistrationAccess access) {
            System.load(System.getProperty("graaljs.test.hostLibrary"));
            // Build tools can inspect TSX before creating a context. No dependency is available.
            var analysis = TypeScript.analyze("import type { View } from 'missing'; /*a*/ export const x: View = <p/>;", "view.tsx");
            if (analysis.comments().size() != 1 || analysis.types().isEmpty() || !analysis.references().getFirst().typeOnly()) {
                throw new AssertionError("Hosted TSX analysis failed");
            }
            JSEngine.setRealmInitializedHook(PreinitGuest::install);
        }
    }

    private record Internal(com.oracle.truffle.api.source.Source source, CallTarget target) {
    }

    private static void install(JSRealm realm) {
        if (realm != JavaScriptLanguage.getCurrentJSRealm()) {
            throw new AssertionError("Realm not entered");
        }
        if (realm.getEnv().isPreInitialization()) {
            var source = com.oracle.truffle.api.source.Source.newBuilder("js", "globalThis.internalResult = bakedAnswer;", "internal.js").internal(true).build();
            realm.setEmbedderData(new Internal(source, realm.getEnv().parsePublic(source)));
            JSObject.set(realm.getGlobalObject(), Strings.constant("bakedAnswer"), 42);
        }
    }

    private static void verifyInternalSource(Context guest) {
        if (guest.eval("js", "'internalResult' in globalThis").asBoolean()) {
            throw new AssertionError("Parsing executed the internal source");
        }
        guest.enter();
        try {
            var realm = JavaScriptLanguage.getCurrentJSRealm();
            if (!(realm.getEmbedderData() instanceof Internal internal) || realm.getEnv().parsePublic(internal.source()) != internal.target()) {
                throw new AssertionError("Internal source or call target lost across patching");
            }
            internal.target().call();
        } finally {
            guest.leave();
        }
        check(guest.eval("js", "internalResult").asInt());
    }

    public static void main(String[] args) {
        var trace = new ByteArrayOutputStream();
        try (var guest = Context.newBuilder("js", "ts").allowExperimentalOptions(true).logHandler(trace)
                        .option("ts.type-hints", "true").option("engine.TraceSourceCacheDetails", "true")
                        .option("engine.CompileOnly", "bakedAdd").option("engine.MultiTier", "false")
                        .option("engine.TraceCompilation", "true").option("engine.BackgroundCompilation", "false")
                        .option("engine.SingleTierCompilationThreshold", "100").option("engine.CompilationFailureAction", "Throw").build()) {
            if (args[0].equals("js")) {
                check(guest.eval("js", "bakedAnswer").asInt());
            }
            var add = guest.eval(Source.newBuilder("ts", "function bakedAdd(n: number): number { return n + bakedAnswer; } bakedAdd", "baked.tsx").buildLiteral());
            verifyInternalSource(guest);
            for (int i = 0; i < 2000; i++) {
                check(add.execute(0).asInt());
            }
            if (!"x42".equals(add.execute("x").asString())) {
                throw new AssertionError("Guard failed to retire");
            }
            check(guest.eval(Source.newBuilder("ts", "enum Fresh { A = 42 } Fresh.A", "fresh.ts").mimeType("application/typescript").buildLiteral()).asInt());
        }
        String log = trace.toString(StandardCharsets.UTF_8);
        if (log.lines().noneMatch(line -> line.contains("source-cache-hit") && line.contains("baked.tsx")) ||
                        log.lines().noneMatch(line -> line.contains("source-cache-miss") && line.contains("fresh.ts")) ||
                        log.lines().noneMatch(line -> line.contains("opt done") && line.contains("bakedAdd") && line.contains("Tier 2"))) {
            throw new AssertionError("Expected a baked TSX cache hit, a fresh TS parse and Tier 2 compilation\n" + log);
        }
        try (var next = Context.newBuilder("js", "ts").allowExperimentalOptions(true).build()) {
            if (next.eval("js", "'bakedAnswer' in globalThis").asBoolean()) {
                throw new AssertionError("Baked state leaked into a fresh context");
            }
        }
        System.out.println("PASS cached TSX, Tier 2 and pre-initialized realm with " + args[0] + " entry and fresh TypeScript parse");
    }

    private static void check(int result) {
        if (result != 42) {
            throw new AssertionError(result);
        }
    }
}
