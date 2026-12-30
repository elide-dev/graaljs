package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.JSObject;

/** File resolution tests. TS_BUN and TS_ELIDE optionally select local comparison binaries. */
final class ResolutionTest {
    private static final String OXC = "application/typescript";
    private static final List<String> EXTENSIONS = List.of(".mts", ".ts", ".mjs", ".js");

    private static void write(Path dir, String file, String code) throws IOException {
        var path = dir.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, code);
    }

    // Each candidate reports its actual filename. Typed candidates must use the TS parser.
    private static void candidate(Path dir, String file) throws IOException {
        String annotation = file.endsWith(".ts") || file.endsWith(".mts") ? ": string" : "";
        write(dir, file, "const name" + annotation + " = '" + file + "'; export default name;");
    }

    private static void fixtures(Path dir) throws IOException {
        for (int i = 0; i < EXTENSIONS.size(); i++) {
            for (String extension : EXTENSIONS.subList(i, EXTENSIONS.size())) {
                candidate(dir, "file" + i + extension);
                candidate(dir, "dir" + i + "/index" + extension);
            }
        }
        for (String file : List.of("literal", "literal.mts", "file3/index.mts", "existing.js", "existing.ts", "jsFallback.ts",
                        "jsFallback.mts", "mtsOnly.mts", "existing.mjs", "existing.mts", "mjsFallback.mts", "mjsFallback.ts", "onlyTs.ts")) {
            candidate(dir, file);
        }
        write(dir, "explicit.ts", """
                        import js from './existing.js';
                        import ts from './jsFallback.js';
                        import mjs from './existing.mjs';
                        import mts from './mjsFallback.mjs';
                        export default [js, ts, mjs, mts].join(',');
                        """);
        write(dir, "order.ts", """
                        import literal from './literal';
                        import a from './file0';
                        import b from './file1';
                        import c from './file2';
                        import d from './file3';
                        import e from './dir0';
                        import f from './dir1';
                        import g from './dir2';
                        import h from './dir3';
                        import mts from './mtsOnly.js';
                        export default [literal, a, b, c, d, e, f, g, h, mts].join(',');
                        """);
        for (String name : List.of("suffix.js.mts", "suffix.js.ts", "suffix.ts", "directory.mts", "directory/index.ts")) {
            candidate(dir, name);
        }
        write(dir, "collisions.ts", """
                        import suffix from './suffix.js';
                        import directory from './directory/';
                        export default suffix + ',' + directory;
                        """);
        write(dir, "elision.ts", """
                        import unused from './does-not-exist.ts';
                        import * as unusedNamespace from './does-not-exist.ts';
                        import { type Unavailable } from './does-not-exist.ts';
                        import { type Another, default as chosen, absent } from './existing.ts';
                        import { shadowed } from './does-not-exist.ts';
                        const pick = (shadowed: string) => shadowed;
                        export default pick(chosen);
                        """);
        write(dir, "missing.ts", "import './onlyTs.mjs';");
        for (String subdir : List.of("left", "right")) {
            candidate(dir, subdir + "/value.ts");
            write(dir, subdir + "/index.ts", "export { default } from './value';");
        }
        write(dir, "state.ts", """
                        globalThis.loads = (globalThis.loads || 0) + 1;
                        export const token = (x: number) => x;
                        """);
        write(dir, "bridge.js", """
                        import { root } from './entry.ts';
                        export { token } from './state';
                        export function readRoot() { return root; }
                        """);
        write(dir, "entry.ts", """
                        import left from './left';
                        import right from './right';
                        import { token, readRoot } from './bridge.js';
                        import { token as fallback } from './state.js';
                        import { token as oxc } from './state.ts';
                        export const root = {};
                        export default [left, right, token === oxc, fallback === oxc, globalThis.loads, readRoot() === root].join(',');
                        """);
        write(dir, "child.ts", "export const main: boolean = import.meta.main;");
        write(dir, "child.mjs", "export const main = import.meta.main;");
        write(dir, "meta.mts", """
                        import { main as typed } from './child.ts';
                        import { main as js } from './child.mjs';
                        import { read as self } from './meta.mts';
                        export function read() { return import.meta; }
                        const meta = self();
                        const flags = Object.getOwnPropertyDescriptor(meta, 'main');
                        if (meta !== import.meta || !meta.url.startsWith('file:')) throw new Error("wrong entry record");
                        if (!flags.writable || !flags.enumerable || !flags.configurable) throw new Error("wrong main descriptor");
                        export default [meta.main, typed, js].join(',');
                        delete meta.main;
                        if ('main' in read()) throw new Error("restored a deleted main flag");
                        """);
    }

    private static void compare(Context context, Path dir, String file, String expected, boolean uriOnly) throws IOException {
        Path path = dir.resolve(file);
        Source source = uriOnly ? Source.newBuilder("ts", Files.readString(path), file).uri(path.toUri()).mimeType(OXC).buildLiteral()
                        : Source.newBuilder("ts", path.toFile()).mimeType(OXC).build();
        String actual = context.eval(source).getMember("default").asString();
        if (!expected.equals(actual)) {
            throw new AssertionError(file + " expected " + expected + " got " + actual);
        }
    }

    private static void checkMissing(Context context, Path dir) throws IOException {
        var source = Source.newBuilder("ts", dir.resolve("missing.ts").toFile()).mimeType(OXC).build();
        try {
            context.eval(source);
            throw new AssertionError("A missing .mjs must not resolve to .ts");
        } catch (PolyglotException error) {
            if (!error.isGuestException() || error.isInternalError() || !Objects.requireNonNull(error.getMessage()).contains("onlyTs.mjs")) {
                throw new AssertionError(error);
            }
        }
    }

    private static void hostMetadata(boolean bci) {
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
            context.initialize("js");
            context.enter();
            try {
                JSRealm.get(null).getContext().setImportMetaInitializer((meta, module) -> JSObject.set(meta, Strings.constant("custom"), 42));
            } finally {
                context.leave();
            }
            var source = Source.newBuilder("ts", "export default import.meta.custom === 42 && !('main' in import.meta);", "host.mts").mimeType(OXC).buildLiteral();
            if (!context.eval(source).getMember("default").asBoolean()) {
                throw new AssertionError("Overrode host import.meta initializer");
            }
        }
    }

    // Bun 1.5.0 covers the full matrix. The Elide 1.7.0 loader shares the explicit-suffix cases.
    static void reference(Path dir, String variable, String file, String expected) throws IOException {
        String binary = System.getenv(variable);
        if (binary == null || binary.isBlank()) {
            return;
        }
        write(dir, "reference.ts", "import result from './" + file + "'; console.log(result);");
        var runner = variable.equals("TS_BUN") ? new ProcessBuilder(binary, "--no-install", "./reference.ts")
                        : new ProcessBuilder(binary, "--no-env", "--no-properties", "./reference.ts");
        var output = dir.resolve("reference.log");
        var process = runner.directory(dir.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                throw new AssertionError(variable + " timed out on " + file);
            }
            String result = Files.readString(output).strip();
            if (process.exitValue() != 0 || !result.equals(expected)) {
                throw new AssertionError(variable + " " + file + " expected " + expected + " got " + result);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            process.destroyForcibly();
        }
        System.out.println("PASS " + variable + " module resolution " + file);
    }

    static void run(boolean bci) throws IOException {
        Path dir = Files.createTempDirectory(Path.of("/tmp"), "graaljs-ts-resolution-");
        String explicit = "existing.js,jsFallback.ts,existing.mjs,mjsFallback.mts";
        String order = "literal,file0.mts,file1.ts,file2.mjs,file3.js,dir0/index.mts,dir1/index.ts,dir2/index.mjs,dir3/index.js,mtsOnly.mts";
        String collisions = "suffix.js.mts,directory/index.ts";
        String graph = "left/value.ts,right/value.ts,true,true,1,true";
        try {
            fixtures(dir);
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                            .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
                compare(context, dir, "explicit.ts", explicit, false);
                compare(context, dir, "order.ts", order, false);
                compare(context, dir, "entry.ts", graph, true);
                compare(context, dir, "meta.mts", "true,false,false", true);
                compare(context, dir, "collisions.ts", collisions, false);
                compare(context, dir, "elision.ts", "existing.ts", false);
                checkMissing(context, dir);
            }
            hostMetadata(bci);
            if (!bci) {
                reference(dir, "TS_BUN", "explicit.ts", explicit);
                reference(dir, "TS_BUN", "order.ts", order);
                reference(dir, "TS_BUN", "entry.ts", graph);
                reference(dir, "TS_BUN", "collisions.ts", collisions);
                reference(dir, "TS_BUN", "elision.ts", "existing.ts");
                reference(dir, "TS_ELIDE", "explicit.ts", explicit);
            }
        } finally {
            try (var paths = Files.walk(dir)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS Oxc module resolution, extension order, URI entry identity and mixed JS dependencies, js.bci=" + bci);
    }
}
