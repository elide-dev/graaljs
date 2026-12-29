package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Parse the Node corpus as individual sources. Never link or execute fixture code. */
final class NodeFixturesTest {
    private enum Mode {
        STRIP("application/typescript+strip"),
        TYPED("application/typescript+typed"),
        OXC("application/typescript");

        final String mime;

        Mode(String mime) {
            this.mime = mime;
        }
    }

    // Keep the original smoke checks mandatory even if the fixture tree is incomplete.
    private static final Set<String> REQUIRED = Set.of(
                    "ts/test-typescript.ts", "ts/test-union-types.ts", "ts/test-import-types.ts",
                    "ts/test-empty-file.ts", "ts/test-export-foo.ts", "mts/test-mts-export-foo.mts",
                    "cts/test-cts-export-foo.cts", "ts/test-commonjs-parsing.ts", "ts/test-whitespacing.ts");
    private static final Set<String> REJECTED = Set.of(
                    "ts/test-enums.ts", "ts/test-namespaces.ts", "ts/test-parameter-properties.ts",
                    "ts/test-experimental-decorators.ts", "ts/test-invalid-syntax.ts", "cts/test-cts-but-module-syntax.cts");

    private static boolean rejects(Mode mode, String name) {
        if (mode == Mode.OXC) {
            return name.equals("ts/test-invalid-syntax.ts") || name.equals("cts/test-cts-but-module-syntax.cts");
        }
        return REJECTED.contains(name);
    }

    private static boolean matches(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".ts") || name.endsWith(".cts") || name.endsWith(".mts");
    }

    private static boolean parse(Context context, Mode mode, String name, String text) {
        Source source = Source.newBuilder("ts", text, name).mimeType(mode.mime).cached(false).buildLiteral();
        try {
            if (!context.parse(source).canExecute()) {
                throw new AssertionError(mode + " returned no executable for " + name);
            }
        } catch (PolyglotException error) {
            if (error.isInternalError() || !error.isSyntaxError()) {
                throw new AssertionError(mode + " unexpected parser failure in " + name, error);
            }
            if (rejects(mode, name)) {
                return false;
            }
            throw new AssertionError(mode + " unexpectedly rejected " + name, error);
        }
        if (rejects(mode, name)) {
            throw new AssertionError(mode + " unexpectedly accepted " + name);
        }
        return true;
    }

    static void run(Context context, boolean bci) throws IOException {
        String configured = System.getenv("NODE_TS_FIXTURES");
        if (configured == null || configured.isBlank()) {
            return;
        }
        Path root = Path.of(configured).toRealPath();
        var missing = new HashSet<>(REQUIRED);
        missing.addAll(REJECTED);
        Mode[] modes = Mode.values();
        int[] accepted = new int[modes.length];
        int total = 0;
        try (var files = Files.find(root, Integer.MAX_VALUE, (path, attrs) -> attrs.isRegularFile() && matches(path))) {
            for (Path path : files.sorted().toList()) {
                String name = root.relativize(path).toString().replace('\\', '/');
                String text = Files.readString(path);
                missing.remove(name);
                total++;
                for (Mode mode : modes) {
                    if (parse(context, mode, name, text)) {
                        accepted[mode.ordinal()]++;
                    }
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new AssertionError("Missing Node TypeScript fixtures under " + root + " " + missing);
        }
        for (Mode mode : modes) {
            int passed = accepted[mode.ordinal()];
            System.out.printf("PASS Node parse-only %s, %d accepted, %d syntax errors, %d total, js.bci=%s%n", mode, passed, total - passed, total, bci);
        }
    }
}
