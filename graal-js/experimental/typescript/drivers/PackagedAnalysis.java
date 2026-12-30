import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.js.typescript.TypeScript;
import com.oracle.truffle.js.typescript.TypeScript.ModuleReference;
import com.oracle.truffle.js.typescript.TypeScript.ReferenceKind;
import com.oracle.truffle.js.typescript.TypeScriptConfig;

/** An external tooling client. No engine, context, module loader, JSX runtime or guest execution. */
public final class PackagedAnalysis {
    public static void main(String[] args) {
        System.load(args[0]);
        var options = TypeScriptConfig.parse("""
                        {"compilerOptions":{"baseUrl":"π","paths":{"alias/*":["first/*","second/*"]}}}
                        """).compilerOptions();
        equal("π", options.baseUrl());
        equal(List.of("first/*", "second/*"), options.paths().get("alias/*"));
        String source = "/* 🪐 */\r\n" + """
                        import type { A } from 'types';
                        import { type B, unused } from 'missing'; // keep
                        import value from 'th\\x72ee' with { type: 'text' };
                        import 'setup';
                        export { type X } from 'four';
                        export * from 'five';
                        export const view = (tag: string) => <div>{tag}</div>;
                        throw new Error('never run');
                        import('dynamic');
                        """;
        var result = TypeScript.analyze(source, "view.tsx");
        equal(true, result.module());
        equal(List.of("types", "missing", "three", "setup", "four", "five"),
                        result.references().stream().map(ModuleReference::specifier).toList());
        equal(List.of(true, false, false, false, true, false), result.references().stream().map(ModuleReference::typeOnly).toList());
        equal(ReferenceKind.IMPORT, result.references().getFirst().kind());
        equal(ReferenceKind.RE_EXPORT, result.references().getLast().kind());
        equal("'th\\x72ee'", result.references().get(2).literal().text(source));
        equal("import value from 'th\\x72ee' with { type: 'text' };", result.references().get(2).statement().text(source));
        equal(List.of("/* 🪐 */", "// keep"), result.comments().stream().map(range -> range.text(source)).toList());

        equal(true, TypeScript.analyze("const x = <></>;", "view.jsx").module());
        try {
            TypeScript.analyze("const n: number = 1; export default <i>{n}</i>", "view.jsx");
            throw new AssertionError("JSX accepted a TypeScript annotation");
        } catch (TypeScript.AnalysisException error) {
            equal(true, error.offset() >= 0);
        }
        equal(true, TypeScript.analyze("", "empty.mts").module());
        var cjs = TypeScript.analyze("import M = require('abc'); export = M;", "module.cts");
        equal(false, cjs.module());
        equal(ReferenceKind.IMPORT_EQUALS, cjs.references().getFirst().kind());
        equal("abc", cjs.references().getFirst().specifier());
        equal(true, TypeScript.analyze("import {type Item} from 'types'", "input.ts").references().getFirst().typeOnly());
        equal(true, TypeScript.analyze("export type * from 'types'", "input.mts").references().getFirst().typeOnly());
        var escaped = TypeScript.analyze("import '\\u{1f31f}/á'; import '\\ud800';", "input.mts");
        equal("🌟/á", escaped.references().getFirst().specifier());
        equal("\ud800", escaped.references().getLast().specifier());
        String bad = "const π = '😀';\r\nconst x =";
        try {
            TypeScript.analyze(bad, "bad.ts");
            throw new AssertionError("expected a parser diagnostic");
        } catch (TypeScript.AnalysisException error) {
            equal(bad.length(), error.offset());
        }
        var large = TypeScript.analyze("import 'x'; // 💡\r\n".repeat(4096), "multichunk.mts");
        equal(4096, large.comments().size());
        equal(4096, large.references().size());
        // Inspect lazy type records after the original arena has been released and other parses have run.
        var keyword = result.types().stream().filter(t -> t.kind().equals("TSStringKeyword")).findFirst().orElseThrow();
        equal("string", keyword.span().text(source));
        equal("TSTypeAnnotation", result.types().get(keyword.parent()).kind());
        for (List<?> list : List.of(result.types(), result.references(), result.comments())) {
            try {
                list.clear();
                throw new AssertionError("mutable analysis result");
            } catch (UnsupportedOperationException expected) {
                // Immutable.
            }
        }
    }

    private static void equal(Object expected, @Nullable Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }
}
