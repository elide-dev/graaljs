package com.oracle.truffle.js.typescript;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Exercise inline type erasure against the JS module loader without granting filesystem access. */
final class MixedSpecifierTest {
    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static Source source(TypeScript.Mode mode, String name, String text) {
        String mime = mode == TypeScript.Mode.TYPED ? "application/typescript+typed" : "application/typescript+strip";
        return Source.newBuilder("ts", text, name).mimeType(mime).buildLiteral();
    }

    private static String module(String text) {
        return "data:text/javascript;base64," + Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void metadata() {
        String text = "/* 🚀 */ import { type /* keep, 🚀 */ Shape as Box /*,*/ , value, type Tail //,\r\n , } from 'dep';\n" +
                        "export { type Box as Hidden, value as π };\u2028" +
                        "export { value, type Gone /* } , */ } from 'other';";
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        var strip = TypeScript.parse(text, TypeScript.Mode.STRIP, false);
        check(typed.module() && strip.module() && strip.types().isEmpty(), strip);
        String js = typed.javascript();
        check(js.equals(strip.javascript()) && text.length() == js.length(), js);
        for (String kept : List.of("/* keep, 🚀 */", "/*,*/", "//,\r\n", "/* } , */", "value as π", "\u2028", "from 'other'")) {
            check(js.startsWith(kept, text.indexOf(kept)), js);
        }
        for (String erased : List.of("Shape", "Box", "Tail", "Hidden", "Gone")) {
            check(!js.contains(erased), js);
        }
        var roots = typed.types().stream().filter(node -> node.parent() == -1).toList();
        check(roots.stream().map(TypeScript.TypeNode::kind).toList().equals(
                        List.of("ImportSpecifier", "ImportSpecifier", "ExportSpecifier", "ExportSpecifier")), roots);
        check(roots.stream().map(TypeScript.TypeNode::ownerKind).toList().equals(
                        List.of("ImportDeclaration", "ImportDeclaration", "ExportNamedDeclaration", "ExportFromDeclaration")), roots);
        check(roots.stream().map(node -> node.span().text(text)).toList().equals(
                        List.of("type /* keep, 🚀 */ Shape as Box", "type Tail", "type Box as Hidden", "type Gone")), roots);
        check(typed.types().get(1).parent() == 0 && typed.types().get(1).span().text(text).equals("Shape"), typed.types());
        check(roots.get(2).owner().text(text).equals("export { type Box as Hidden, value as π };"), roots);
    }

    private static void evaluate(Context ts, TypeScript.Mode mode) {
        var erased = """
                        let n = 41
                        import { type Ghost, type Other as Alias } from 'missing-1';
                        export { type Ghost, type Alias };
                        export { type Gone } from 'missing-2';
                        (n += 1)
                        n
                        """;
        var script = TypeScript.parse(erased, mode, false);
        check(!script.module() && TypeScript.parse(erased, mode, true).module(), script);
        check(ts.eval(source(mode, "all-types.cts", erased)).asInt() == 42, script);
        if (mode == TypeScript.Mode.TYPED) {
            check(script.types().stream().filter(node -> node.parent() == -1).map(TypeScript.TypeNode::kind).toList().equals(
                            List.of("ImportDeclaration", "ExportNamedDeclaration", "ExportFromDeclaration")), script.types());
        }

        String dep = module("globalThis.trace.push('dep'); export default 20; export const value = 22; export const type = 42;");
        String body = """
                        import d, { type /*,*/ Ghost as T /*,*/, value as n, type A, type B, type as actual, type C, } from '%1$s';
                        import other, { type Removed, } from '%1$s';
                        import { type Never } from 'no-side-effects';
                        export { type T as Hidden, type A, n as π, type B, actual as type, type C };
                        export { type Gone, value as another, type End // bogus comma ,
                            , } from '%1$s';
                        export { type Ignored } from 'no-reexport';
                        import {} from '%2$s';
                        export {} from '%3$s';
                        export const answer = d + n;
                        export default other;
                        """.formatted(dep, module("globalThis.trace.push('import');"), module("globalThis.trace.push('export');"));
        ts.eval("js", "globalThis.trace = [];");
        var ns = ts.eval(source(mode, "mixed.ts", body));
        check(ns.getMemberKeys().equals(Set.of("π", "type", "another", "answer", "default")), ns.getMemberKeys());
        check(ns.getMember("π").asInt() == 22 && ns.getMember("another").asInt() == 22, ns);
        check(ns.getMember("answer").asInt() == 42 && ns.getMember("type").asInt() == 42 && ns.getMember("default").asInt() == 20, ns);
        check(ts.eval("js", "trace.join(',')").asString().equals("dep,import,export"), "wrong module requests");

        try {
            ts.eval(source(mode, "missing.ts", "import {type Ghost, missing} from '" + dep + "'; export { missing };"));
            throw new AssertionError("Missing value binding was erased");
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isInternalError() && Objects.requireNonNull(e.getMessage()).contains("Could not resolve indirect export entry"), e);
        }
        try {
            ts.parse(source(mode, "bad.ts", "import { type A as, value } from 'bad';"));
            throw new AssertionError("Malformed import was erased");
        } catch (PolyglotException e) {
            check(e.isSyntaxError() && !e.isInternalError(), e);
        }
    }

    static void run(boolean bci) {
        metadata();
        for (var mode : TypeScript.Mode.values()) {
            try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build()) {
                evaluate(ts, mode);
            }
        }
        System.out.println("PASS mixed and all-type specifiers in strip and typed modes, js.bci=" + bci);
    }
}
