package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.jspecify.annotations.Nullable;

import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.builtins.commonjs.NpmCompatibleESModuleLoader;
import com.oracle.truffle.js.runtime.JSEngine;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.AbstractModuleRecord;
import com.oracle.truffle.js.runtime.objects.ScriptOrModule;
import com.oracle.truffle.js.runtime.objects.SyntheticModuleRecord;

/** A host-supplied scheme, module type and locale key. Both JS and TS use the same realm loader. */
final class HostImportTest {
    private static final class Loader extends NpmCompatibleESModuleLoader {
        private static final TruffleString LOCALE = Strings.constant("locale");
        private static final TruffleString MESSAGES = Strings.constant("messages");
        private final List<String> evaluations;

        Loader(JSRealm realm, List<String> evaluations) {
            super(realm);
            this.evaluations = evaluations;
        }

        @Override
        public boolean supportsImportAttribute(TruffleString key) {
            return Strings.equals(key, LOCALE);
        }

        @Override
        protected @Nullable AbstractModuleRecord resolveCustomModule(@Nullable ScriptOrModule referrer, ModuleRequest request) {
            String specifier = request.specifier().toJavaStringUncached();
            if (!specifier.equals("app:greeting")) {
                return null;
            }
            var attributes = request.attributes();
            if (attributes.size() != 2 || !MESSAGES.equals(attributes.get(Strings.TYPE)) || !attributes.containsKey(LOCALE)) {
                throw new AssertionError(request);
            }
            var key = new CanonicalModuleKey(specifier, attributes);
            var record = lookupLoadedModule(key);
            if (record == null) {
                var source = com.oracle.truffle.api.source.Source.newBuilder("js", "", specifier).build();
                var locale = attributes.get(LOCALE);
                record = new SyntheticModuleRecord(realm.getContext(), source, locale, List.of(Strings.DEFAULT), module -> {
                    evaluations.add(locale.toJavaStringUncached());
                    module.setSyntheticModuleExport(Strings.DEFAULT, Objects.requireNonNull(module.getHostDefined()));
                });
                insertLoadedModule(referrer, request, source, key, record);
            }
            return record;
        }
    }

    private static Context.Builder context(boolean bci) {
        return Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                        .option("js.module-loader-factory", "handler").option("js.import-attributes", "true")
                        .option("js.esm-eval-returns-exports", "true");
    }

    private static void imports(boolean bci) {
        try (var ts = context(bci).allowIO(IOAccess.NONE).build()) {
            var entry = Source.newBuilder("ts", """
                            import * as first from 'app:greeting' with { type: 'messages', locale: 'fr', ignore: 'x' };
                            export * as second from 'app:greeting' with { 'locale': 'fr', type: 'messages' };
                            const third = await import('app:greeting', { with: { locale: 'en', type: 'messages' } });
                            export { first, third };
                            """, "host.mts").mimeType("application/typescript").buildLiteral();
            var exports = ts.eval(entry);
            var first = exports.getMember("first");
            var third = exports.getMember("third");
            var js = ts.eval(Source.newBuilder("js", """
                            export default await import('app:greeting', {with: {type: 'messages', locale: 'fr'}});
                            """, "entry.mjs").buildLiteral());
            if (!first.equals(exports.getMember("second")) || !first.equals(js.getMember("default")) || first.equals(third) ||
                            !"fr".equals(first.getMember("default").asString()) || !"en".equals(third.getMember("default").asString())) {
                throw new AssertionError(exports);
            }
        }
    }

    private static void fallback(Context ts, Path dir) throws IOException {
        Files.writeString(dir.resolve("fallback.mjs"), "globalThis.fallbackRan = true;");
        var mismatch = Files.writeString(dir.resolve("mismatch.mts"), "import './fallback.mjs' with { type: 'messages', locale: 'fr' };");
        try {
            ts.eval(Source.newBuilder("ts", mismatch.toFile()).build());
            throw new AssertionError("Unexpected module type accepted by fallback loader");
        } catch (PolyglotException e) {
            if (!e.isGuestException() || !Objects.requireNonNull(e.getMessage()).contains("TypeError") || !ts.eval("js", "globalThis.fallbackRan === undefined").asBoolean()) {
                throw e;
            }
        }
    }

    private static void require(Context ts, Path dir) throws IOException {
        Files.writeString(dir.resolve("catalog.mts"), """
                        export * as messages from 'app:greeting' with { type: 'messages', locale: 'fr', ignored: 'x' };
                        """);
        Files.writeString(dir.resolve("wait.mts"), "await 0;");
        Files.writeString(dir.resolve("async.mts"), """
                        import 'app:greeting' with { type: 'messages', locale: 'de' };
                        import './wait.mts';
                        """);
        var entry = Files.writeString(dir.resolve("host.cts"), "module.exports = (name: string) => require(name);");
        var require = ts.eval(Source.newBuilder("ts", entry.toFile()).build());
        var result = require.execute("./catalog.mts").getMember("messages");
        if (!"fr".equals(result.getMember("default").asString())) {
            throw new AssertionError(result);
        }
        try {
            require.execute("./async.mts");
            throw new AssertionError("Expected async preflight rejection");
        } catch (PolyglotException e) {
            Value error = e.getGuestObject();
            if (!e.isGuestException() || error == null || !error.hasMember("code") || !"ERR_REQUIRE_ASYNC_MODULE".equals(error.getMember("code").asString())) {
                throw e;
            }
        }
    }

    static void run(boolean bci, Path dir) throws IOException {
        var original = JSEngine.getModuleLoaderFactory();
        var evaluations = new ArrayList<String>();
        JSEngine.setModuleLoaderFactory(realm -> new Loader(realm, evaluations));
        try {
            imports(bci);
            if (!evaluations.equals(List.of("fr", "en"))) {
                throw new AssertionError(evaluations);
            }
            evaluations.clear();
            try (var ts = context(bci).allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                            .option("js.commonjs-require", "true").option("js.commonjs-require-cwd", dir.toString()).build()) {
                fallback(ts, dir);
                require(ts, dir);
                if (!evaluations.equals(List.of("fr"))) {
                    throw new AssertionError("Synchronous preflight ran a dependency " + evaluations);
                }
            }
        } finally {
            JSEngine.setModuleLoaderFactory(original);
        }
    }
}
