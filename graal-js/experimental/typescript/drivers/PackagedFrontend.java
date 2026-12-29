import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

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
    }
}
