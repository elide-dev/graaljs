package com.oracle.truffle.js.typescript;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;

import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.runtime.JSConfig;

/** Optional local coverage check. Parse a list of files without linking or executing any of them. */
final class CorpusTest {
    public static void main(String[] args) throws Exception {
        int failed = 0;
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
                        TypeScript.declarations(code);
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
        System.out.println("Parsed " + counts + ", rejected " + failed);
        if (failed != 0 || counts.isEmpty()) {
            throw new AssertionError("Expected a nonempty corpus with no failed parses");
        }
    }
}
