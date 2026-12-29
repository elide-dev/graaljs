package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

/** Only Oxc-resolved declarations lacking a runtime binding may disappear from local exports. */
final class TypeExportTest {
    private static Source source(String name, String text) {
        return Source.newBuilder("ts", text, name + ".mts").mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    static void run(boolean bci) {
        for (boolean verbatim : List.of(false, true)) {
            try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                            .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true")
                            .option("ts.config", "{\"compilerOptions\":{\"verbatimModuleSyntax\":" + verbatim + "}}").build()) {
                var mixed = ts.eval(source("mixed", """
                                export { T as Renamed, π, Alias, type Hidden, Ghost, Local, Default, NS, answer };
                                import type { Type as T, Hidden } from './missing.ts';
                                import type Default from './missing-default.ts';
                                import type * as NS from './missing-ns.ts';
                                import { type Ghost } from './missing-inline.ts';
                                import type Alias = require('./missing-require.ts');
                                interface π { n: number }
                                type Local = π;
                                const answer: number = 42;
                                export default Local;
                                """));
                check(mixed.getMemberKeys().equals(Set.of("answer")) && mixed.getMember("answer").asInt() == 42, mixed);
                var merged = ts.eval(source("merged", """
                                interface Value { n: number }
                                const Value = { n: 42 };
                                declare function absent(): void;
                                declare const ambient: number;
                                function fn(n: number): number;
                                function fn(n: number) { return n; }
                                class Actual {}
                                export { Value, Actual as default, fn, ambient, absent };
                                """));
                check(merged.getMemberKeys().equals(Set.of("Value", "default", "fn")), merged.getMemberKeys());
                check(merged.getMember("fn").execute(merged.getMember("Value").getMember("n")).asInt() == 42, merged);
                check(merged.getMember("default").getMember("name").asString().equals("Actual"), merged);
                var empty = ts.eval(source("empty", "import type { X } from './missing.ts'; export { X as Gone }; export default X;"));
                check(empty.getMemberKeys().isEmpty(), empty);
                var live = ts.eval(source("live", """
                                import { x, type Ghost } from 'data:text/javascript,export%20const%20x%3D42';
                                export { Ghost, x };
                                export default x;
                                """));
                check(live.getMemberKeys().equals(Set.of("default", "x")) && live.getMember("x").asInt() == 42, live);
                try {
                    ts.parse(source("unresolved", "type T = number; export { T, missing };"));
                    throw new AssertionError("Unresolved export was erased");
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS type-only, unresolved and merged local exports, js.bci=" + bci);
    }
}
