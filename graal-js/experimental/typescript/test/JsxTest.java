package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

/** A local JSX runtime makes calls, arguments, import elision and ordering directly observable. */
final class JsxTest {
    private static final String CONFIG = """
                    {"compilerOptions":{"jsx":"react-jsx","jsxImportSource":"./runtime"}}
                    """;
    private static final String APP = """
                    import {Card} from './card';
                    const UI = { Views: { Box: 'box' } };
                    const jsx = 40, jsxs = 1, Fragment = 1;
                    const value = <><Card<number> data-x={jsx + jsxs + Fragment} enabled title="&quot;π&amp;&#x1F680;" />
                         {/* no child */}
                         <UI.Views.Box key={3}> A  B&amp;
                             C </UI.Views.Box>
                         <svg:path x:y="&copy;" />
                         <div {...{key: 0}} key="last">text<i /></div>
                         <div key="first" {...{key: 1}} />
                    </>;
                    export default JSON.stringify(value);
                    """;
    private static final String EXPECTED = """
                    ["many","fragment",{"children":[["one","Card",{"data-x":42,"enabled":true,"title":"\\"π&🚀"},null],["one","box",{"children":" A  B& C "},3],["one","svg:path",{"x:y":"©"},null],["classic","div",{"key":"last"},"text",["one","i",{},null]],["one","div",{"key":1},"first"]]},null]
                    """.strip();

    private static void check(boolean ok, Object reason) {
        if (!ok) {
            throw new AssertionError(reason);
        }
    }

    private static void fixtures(Path dir) throws IOException {
        Files.writeString(dir.resolve("tsconfig.json"), CONFIG);
        Files.writeString(dir.resolve("app.tsx"), APP);
        Files.writeString(dir.resolve("card.mts"), "export function Card<T>() {}");
        var runtime = Files.createDirectory(dir.resolve("runtime"));
        Files.writeString(runtime.resolve("jsx-runtime.mts"), """
                        export const Fragment = 'fragment';
                        export function jsx(type, props, key) { return ['one', typeof type === 'function' ? type.name : type, props, key]; }
                        export function jsxs(type, props, key) { return ['many', type, props, key]; }
                        """);
        Files.writeString(runtime.resolve("jsx-dev-runtime.mts"), """
                        import {jsx, jsxs} from './jsx-runtime';
                        export {Fragment} from './jsx-runtime';
                        export function jsxDEV(type, props, key, many) { return (many ? jsxs : jsx)(type, props, key); }
                        """);
        Files.writeString(runtime.resolve("index.mts"), "export function createElement(...args) { return ['classic', ...args]; }");
    }

    static void run(boolean bci) throws IOException {
        Path dir = Files.createTempDirectory("graaljs-tsx-");
        try {
            fixtures(dir);
            if (!bci) {
                ResolutionTest.reference(dir, "TS_BUN", "app.tsx", EXPECTED);
            }
            var config = TypeScriptConfig.parse(CONFIG);
            try (var context = Context.newBuilder("js", "ts").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci))
                            .option("js.esm-eval-returns-exports", "true").options(config.options(dir.toString()))
                            .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build()).build()) {
                for (String name : List.of("app", "app.jsx", "app.tsx")) {
                    var path = Files.writeString(dir.resolve("entry-" + name + ".mts"), "export {default} from './" + name + "'");
                    var source = Source.newBuilder("ts", path.toFile()).mimeType("application/typescript").build();
                    var result = context.eval(source).getMember("default").asString();
                    check(EXPECTED.equals(result), result);
                }
                var test = Files.writeString(dir.resolve("test.tsx"), """
                                const x = <test attr=<b/> __proto__={{n:42}}>{...[1,2]}{/* comment */}</test>;
                                const one = <a value="&nope; &#x110000; &#xD800;"/>;
                                class C { Item = "item"; view(){ return <this.Item />; } }
                                export default x[0] === 'many' && x[2].attr[1] === 'b' && x[2].children.join() === '1,2'
                                    && Object.hasOwn(x[2], '__proto__') && x[2].__proto__.n === 42
                                    && one[2].value === '&nope; &#x110000; ' + String.fromCharCode(0xd800)
                                    && new C().view()[1] === 'item';
                                """);
                check(context.eval(Source.newBuilder("ts", test.toFile()).build()).getMember("default").asBoolean(), "TSX entry");
                checkGrammars(context, dir, bci);
                for (String code : List.of("<a></b>", "const t = <a x={} />", "const t = <a key />", "const x = <number>42")) {
                    invalid(context, code, "invalid.tsx");
                }
                invalid(context, "<a/>", "plain.ts");
                var plain = Source.newBuilder("ts", "export default <number>42", "plain.ts").mimeType("application/typescript").buildLiteral();
                check(context.eval(plain).getMember("default").asInt() == 42, "TS angle assertion");
            }
            try (var isolated = Context.newBuilder("js", "ts").build()) {
                var source = Source.newBuilder("ts", APP, "isolated.tsx").buildLiteral();
                isolated.parse(source);
                try {
                    isolated.eval(source);
                    throw new AssertionError("JSX runtime bypassed the context filesystem");
                } catch (PolyglotException e) {
                    check(!e.isInternalError() && !e.isSyntaxError(), e);
                }
            }
        } finally {
            try (var files = Files.walk(dir)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
        System.out.println("PASS JSX and TSX grammars, automatic runtime, import source, components, children and keys bci=" + bci);
    }

    private static void checkGrammars(Context context, Path dir, boolean bci) throws IOException {
        for (String code : List.of("const n: number = 1; export default <i>{n}</i>", "export default <Card<number> />")) {
            invalid(context, Source.newBuilder("ts", code, "view.jsx").buildLiteral());
            invalid(context, Source.newBuilder("ts", code, "view.tsx").mimeType("application/javascript+jsx").buildLiteral());
            context.parse(Source.newBuilder("ts", code, "view.jsx").mimeType("application/typescript+tsx").buildLiteral());
        }
        // JavaScript must run an imported module even when its named binding goes unused.
        Files.writeString(dir.resolve("setup.mts"), "globalThis.setup = 'loaded'; export const unused = true;");
        for (String file : List.of("imports.tsx", "imports.jsx")) {
            var entry = Files.writeString(dir.resolve(file), """
                            import {unused} from './setup.mts';
                            const item = <i />;
                            export default item[1] + ':' + (globalThis.setup ?? 'elided');
                            """);
            String expected = file.endsWith(".jsx") ? "i:loaded" : "i:elided";
            if (!bci) {
                ResolutionTest.reference(dir, "TS_BUN", file, expected);
            }
            var result = context.eval(Source.newBuilder("ts", entry.toFile()).build()).getMember("default").asString();
            check(expected.equals(result), file + " " + result);
        }
    }

    private static void invalid(Context context, String text, String name) {
        invalid(context, Source.newBuilder("ts", text, name).mimeType("application/typescript").buildLiteral());
    }

    private static void invalid(Context context, Source source) {
        try {
            context.parse(source);
            throw new AssertionError("Accepted " + source.getCharacters());
        } catch (PolyglotException error) {
            check(error.isSyntaxError() && !error.isInternalError(), error);
        }
    }
}
