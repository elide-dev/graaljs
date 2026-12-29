package com.oracle.truffle.js.typescript;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.runtime.JSConfig;

/** Optional local coverage check. Parse or eagerly translate files without linking or executing them. */
final class CorpusTest {
    private record Translator(Context context, boolean bci, boolean hints) implements AutoCloseable {
        static Translator create(boolean bci, boolean hints) {
            var context = Context.newBuilder("ts", "js").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("ts.type-hints", Boolean.toString(hints))
                        .option("js.lazy-translation", "false").option("js.import-attributes", "true")
                        .option("js.explicit-resource-management", "true").option("js.commonjs-require", "true")
                        .option("js.commonjs-require-cwd", Path.of("").toAbsolutePath().toString())
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build();
            return new Translator(context, bci, hints);
        }

        void translate(org.graalvm.polyglot.Source input, boolean expectError) {
            try {
                context.parse(input);
            } catch (PolyglotException error) {
                if (!error.isSyntaxError()) {
                    throw error;
                }
                if (expectError) {
                    return;
                }
                throw new IllegalArgumentException(options() + " " + error.getMessage(), error);
            }
            if (expectError) {
                throw new IllegalArgumentException(options() + " expected a syntax error");
            }
        }

        private String options() {
            return "js.bci=" + bci + ", ts.type-hints=" + hints;
        }

        @Override
        public void close() {
            context.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            check(List.of(), false);
        } else if (args.length == 1 && (args[0].equals("--translate") || args[0].equals("--reject"))) {
            try (var ast = Translator.create(false, false); var astHints = Translator.create(false, true);
                            var bci = Translator.create(true, false); var bciHints = Translator.create(true, true)) {
                check(List.of(ast, astHints, bci, bciHints), args[0].equals("--reject"));
            }
        } else {
            throw new IllegalArgumentException("Expected --corpus [--translate | --reject]");
        }
    }

    private static void declaration(String code, boolean expectError) {
        try {
            TypeScript.declarations(code);
        } catch (IllegalArgumentException diagnostic) {
            if (expectError) {
                return;
            }
            throw diagnostic;
        }
        if (expectError) {
            throw new IllegalArgumentException("Expected a declaration syntax error");
        }
    }

    private static void check(List<Translator> translators, boolean expectError) throws Exception {
        int failed = 0;
        int checks = 0;
        var counts = new TreeMap<String, Integer>();
        try (var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String entry;
            while ((entry = lines.readLine()) != null) {
                if (entry.isBlank()) {
                    continue;
                }
                var file = Path.of(entry);
                String name = file.getFileName().toString();
                String extension = name.substring(name.lastIndexOf('.') + 1);
                boolean declaration = name.endsWith(".d.ts") || name.endsWith(".d.mts") || name.endsWith(".d.cts");
                if (!("ts".equals(extension) || "tsx".equals(extension) || "mts".equals(extension) || "cts".equals(extension))) {
                    throw new IllegalArgumentException("Not a TypeScript file " + file);
                }
                String code = Files.readString(file);
                try {
                    if (declaration) {
                        declaration(code, expectError);
                    } else if (!translators.isEmpty()) {
                        var input = org.graalvm.polyglot.Source.newBuilder("ts", file.toFile()).content(code)
                                        .mimeType("application/typescript").cached(false).build();
                        for (var translator : translators) {
                            translator.translate(input, expectError);
                            checks++;
                        }
                    } else {
                        var input = Source.newBuilder("ts", code, name).cached(false).build();
                        OxcProgram.parseForHost(input, true, false, JSConfig.AnnexB, null);
                    }
                    counts.merge((declaration ? "d." : "") + extension, 1, Integer::sum);
                } catch (TypeScriptSyntaxError | IllegalArgumentException ex) {
                    System.err.println(file + " " + ex.getMessage());
                    failed++;
                }
            }
        }
        System.out.println((expectError ? "Rejected " : "Parsed ") + counts + ", unexpected results " + failed);
        if (!translators.isEmpty()) {
            System.out.println("Eager checks across AST and bytecode with hints off and on = " + checks);
        }
        if (failed != 0 || counts.isEmpty()) {
            throw new AssertionError("Expected a nonempty corpus with no unexpected results");
        }
    }
}
