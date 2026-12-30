package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

public final class Spike {
    private static Source oxc(String text, String name) {
        return Source.newBuilder("ts", text, name).mimeType("application/typescript").buildLiteral();
    }

    private static Source source(String name, String text, TypeScript.Mode mode) {
        String mime = mode == TypeScript.Mode.TYPED ? "application/typescript+typed" : "application/typescript+strip";
        return Source.newBuilder("ts", text, name).mimeType(mime).buildLiteral();
    }

    public static void main(String[] args) throws IOException {
        if (args[0].equals("--bench-file")) {
            var file = Path.of(args[2]);
            ParseBench.measure(Boolean.parseBoolean(args[1]), Files.readString(file), Integer.parseInt(args[3]), file.getFileName().toString());
            return;
        }
        if (args[0].equals("--bench") || args[0].equals("--bench-functions")) {
            ParseBench.run(Boolean.parseBoolean(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]), args[0].equals("--bench-functions"));
            return;
        }
        Path file = Path.of(args[0]);
        if (args.length >= 2 && args[1].equals("--entry")) {
            var entry = file.toRealPath();
            var builder = Context.newBuilder("js", "ts").allowExperimentalOptions(true);
            if (args.length == 4 && args[2].equals("--tsconfig")) {
                Path config = Path.of(args[3]).toRealPath();
                builder.option("ts.config", Files.readString(config)).option("ts.config-directory", Objects.requireNonNull(config.getParent()).toString());
            } else if (args.length != 2) {
                throw new IllegalArgumentException("Expected file --entry [--tsconfig path]");
            }
            try (var context = builder
                            .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
                            .option("js.commonjs-require", "true").option("js.commonjs-require-cwd", Objects.requireNonNull(entry.getParent()).toString())
                            .option("js.esm-eval-returns-exports", "true").build()) {
                var source = Source.newBuilder("ts", entry.toFile()).mimeType("application/typescript").build();
                context.eval(source);
            }
            return;
        }
        TypeScript.Mode mode = args.length == 2 && args[1].equals("--strip") ? TypeScript.Mode.STRIP : TypeScript.Mode.TYPED;
        if (args.length == 2 && args[1].equals("--inspect")) {
            String text = Files.readString(file);
            String name = file.getFileName().toString();
            boolean declarations = name.endsWith(".d.ts") || name.endsWith(".d.mts") || name.endsWith(".d.cts");
            var types = declarations ? TypeScript.declarations(text)
                            : OxcProgram.parseForHost(com.oracle.truffle.api.source.Source.newBuilder("ts", text, name).build(),
                                            true, false, com.oracle.truffle.js.runtime.JSConfig.AnnexB, null).types();
            for (int i = 0; i < types.size(); i++) {
                var node = types.get(i);
                System.out.printf("%d parent=%d %s [%d,%d) %s%n", i, node.parent(), node.kind(),
                                node.span().start(), node.span().end(), node.span().text(text));
            }
            if (!declarations) {
                TypeScript.hints(types).forEach(System.out::println);
            }
            return;
        }
        try (var context = Context.newBuilder("js", "ts").build()) {
            String text = Files.readString(file);
            String name = file.getFileName().toString();
            if (args.length > 2 || args.length == 2 && !args[1].equals("--strip") && !args[1].equals("--typed")) {
                throw new IllegalArgumentException("Expected file [--strip | --typed | --inspect | --entry]");
            }
            var input = args.length == 1 ? oxc(text, name) : source(name, text, mode);
            System.out.println(context.eval(input));
        }
    }
}
