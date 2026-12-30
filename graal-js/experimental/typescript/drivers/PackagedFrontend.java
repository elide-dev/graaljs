import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** Run outside the frontend package with just the published JARs on the class or module path. */
public final class PackagedFrontend {
    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            System.load(Path.of(args[1]).toAbsolutePath().toString());
        }
        try (var context = Context.newBuilder().allowExperimentalOptions(true).option("js.esm-eval-returns-exports", "true").build()) {
            if (context.eval("js", "6 * 7").asInt() != 42) {
                throw new AssertionError("JavaScript initialization");
            }
            boolean expectTypeScript = !args[0].equals("js");
            if (context.getEngine().getLanguages().containsKey("ts") != expectTypeScript) {
                throw new AssertionError(context.getEngine().getLanguages());
            }
            if (!expectTypeScript) {
                return;
            }
            for (var entry : Map.of("view.tsx", "application/typescript+tsx", "view.jsx", "application/javascript+jsx",
                            "app.ts", "application/typescript", "app.cts", "application/typescript", "app.mts", "application/typescript+module").entrySet()) {
                var file = Files.createFile(Path.of(entry.getKey())).toFile();
                if (!entry.getValue().equals(Source.findMimeType(file)) || !"ts".equals(Source.findLanguage(file))) {
                    throw new AssertionError(file);
                }
            }
            if (args[0].equals("discovery")) {
                return;
            }
            var entry = Source.newBuilder("ts", "enum V { X = 42 } export const result: number = V.X;", "app.ts").mimeType("text/typescript").build();
            if (context.eval(entry).getMember("result").asInt() != 42) {
                throw new AssertionError("Oxc AST execution");
            }
            for (String mime : new String[]{"application/typescript+tsx", "application/javascript+jsx"}) {
                context.parse(Source.newBuilder("ts", "export default <div/>", "view").mimeType(mime).build());
            }
        }
        fileEntries();
        syntaxErrors();
    }

    private static void fileEntries() throws IOException {
        var cts = Files.writeString(Path.of("app.cts"), "const n: number = 42; module.exports = n;").toFile();
        var jsx = Files.writeString(Path.of("view.jsx"), "export default <div id={42} />;").toFile();
        var runtime = Files.createDirectory(Path.of("runtime"));
        Files.writeString(runtime.resolve("jsx-runtime.mts"), "export const jsx = (tag, props) => tag + props.id;");
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                        .option("js.commonjs-require", "true").option("js.esm-eval-returns-exports", "true")
                        .option("ts.config", "{\"compilerOptions\":{\"jsxImportSource\":\"./runtime\"}}").build()) {
            if (context.eval(Source.newBuilder(Source.findLanguage(cts), cts).build()).asInt() != 42) {
                throw new AssertionError("CommonJS TypeScript entry");
            }
            var exports = context.eval(Source.newBuilder(Source.findLanguage(jsx), jsx).build());
            if (!"div42".equals(exports.getMember("default").asString())) {
                throw new AssertionError("JSX entry");
            }
        }
    }

    private static void syntaxErrors() throws IOException {
        String broken = "const ok: number = 1;\nconst bad: = ok;\n";
        try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.esm-eval-returns-exports", "true")
                        .allowPolyglotAccess(PolyglotAccess.newBuilder().allowEval("js", "ts").build())
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build()) {
            // Check both Oxc and explicit erasure, including the default snippet path.
            for (String mime : new String[]{"application/typescript", "application/typescript+strip", null}) {
                var source = Source.newBuilder("ts", broken, "broken.ts").mimeType(mime).buildLiteral();
                expectSyntaxError(source, () -> context.parse(source));
                expectSyntaxError(source, () -> context.eval(source));
            }

            if (context.eval("js", "Polyglot.eval('ts', 'enum Answer { Yes = 42 } Answer.Yes')").asInt() != 42) {
                throw new AssertionError("TypeScript snippet from JavaScript");
            }
            var evaluate = context.eval("js", """
                            globalThis.checkedMessage = e => {
                                if (!(e instanceof SyntaxError) || e.name !== 'SyntaxError') throw new Error('Wrong error: ' + e);
                                return e.message;
                            };
                            source => {
                                try { Polyglot.eval('ts', source); }
                                catch (e) { return checkedMessage(e); }
                                throw new Error('Invalid TypeScript accepted');
                            }
                            """);
            checkDiagnostic(evaluate.execute(broken).asString(), "");

            Files.writeString(Path.of("broken.ts"), broken, StandardOpenOption.CREATE_NEW);
            var importer = Files.writeString(Path.of("catch.mts"), "export default await import('./broken.ts').catch(checkedMessage);",
                            StandardOpenOption.CREATE_NEW);
            var exports = context.eval(Source.newBuilder("ts", importer.toFile()).build());
            checkDiagnostic(exports.getMember("default").asString(), "broken.ts");
        }
    }

    private static void expectSyntaxError(Source source, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Invalid TypeScript accepted: " + source);
        } catch (PolyglotException error) {
            var location = error.getSourceLocation();
            if (!error.isGuestException() || !error.isSyntaxError() || !Objects.requireNonNull(error.getMessage()).startsWith("SyntaxError: ") ||
                            location == null || !source.equals(location.getSource()) || location.getStartLine() != 2 || location.getStartColumn() != 12 ||
                            !location.getCharacters().toString().equals("=")) {
                throw new AssertionError("Expected a SyntaxError at the assignment token, got " + location, error);
            }
            checkDiagnostic(error.getMessage(), source.getName());
        }
    }

    // Displayed columns are zero-based. Prefixes can include an absolute path or a synthetic eval name.
    private static void checkDiagnostic(String message, String file) {
        String diagnostic = String.join(System.lineSeparator(), file + ":2:11 Unexpected token", "const bad: = ok;", "           ^");
        if (!message.stripTrailing().endsWith(diagnostic)) {
            throw new AssertionError(message);
        }
    }
}
