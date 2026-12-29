package com.oracle.truffle.js.typescript;

import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.TemplateLiteralNode;

/** Compare tagged and untagged template values, evaluation order and source ranges with ordinary JavaScript. */
final class TemplateTest {
    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "template.ts").mimeType("application/typescript").buildLiteral();
    }

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void ranges() {
        String text = "`🚀${ 42 }${3}tail`";
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "template.ts").build();
        var statement = (ExpressionStatement) OxcProgram.parse(input).root().getBody().getStatements().getFirst();
        var literal = (TemplateLiteralNode.UntaggedTemplateLiteralNode) statement.getExpression();
        check(literal.getStart() == 0 && literal.getFinish() == text.length(), literal);
        var spans = literal.getExpressions().stream().map(part -> text.substring(part.getStart(), part.getFinish())).toList();
        check(spans.equals(List.of("`🚀${", "42", "}${", "3", "}tail`")), spans);
    }

    private static void coercion(Context context) {
        var render = context.eval(oxc("make => `a${make(1)}${make(2)}b`"));
        var order = context.eval("js", """
                        render => {
                            const events = [];
                            const result = render(i => {
                                events.push('read' + i);
                                return { [Symbol.toPrimitive](hint) { events.push(hint + i); return i; } };
                            });
                            return [result, ...events].join(',');
                        }
                        """);
        String result = order.execute(render).asString();
        check(result.equals("a12b,read1,string1,read2,string2"), result);
        var abrupt = context.eval("js", """
                        render => {
                            let reads = 0;
                            try {
                                render(() => { reads++; return Symbol(); });
                            } catch (error) {
                                return error instanceof TypeError && reads === 1;
                            }
                            return false;
                        }
                        """);
        check(abrupt.execute(render).asBoolean(), "a Symbol must throw before the next substitution");
    }

    private static void tagged(Context context) {
        String text = "String.raw<number>`π${ 42 }\\n`";
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "tagged.ts").build();
        var program = OxcProgram.parse(input);
        var statement = (ExpressionStatement) program.root().getBody().getStatements().getFirst();
        var call = (CallNode) statement.getExpression();
        var literal = (TemplateLiteralNode.TaggedTemplateLiteralNode) call.getArgs().getFirst();
        check(call.isTaggedTemplateLiteral() && call.getStart() == 0 && call.getFinish() == text.length(), call);
        check(text.substring(literal.getStart(), literal.getFinish()).equals("`π${ 42 }\\n`"), literal);
        check(text.substring(call.getArgs().get(1).getStart(), call.getArgs().get(1).getFinish()).equals("42"), call);
        var spans = literal.getRawStrings().stream().map(part -> text.substring(part.getStart(), part.getFinish())).toList();
        check(spans.equals(List.of("`π${", "}\\n`")), spans);
        check(program.types().stream().anyMatch(t -> t.span().text(text).equals("number")), program.types());
        check(context.eval(oxc(text)).asString().equals("π42\\n"), text);

        for (String code : List.of(
                        "String.raw``", "String.raw`abc`", "String.raw`π${1}🚀${2}`",
                        "String.raw`\\n\\t\\x41\\u{1f680}\\`\\${raw}`", "String.raw`a\r\nb\rc\\\r\nd`",
                        "String.raw`\\8${String.raw`\\xGG`}\\u{110000}`",
                        "(s => JSON.stringify([s, s.raw]))`π\\n${42}\\\r\n\\t`",
                        "(s => JSON.stringify([s, s.raw]))`\\8${42}\\xGG${42}\\u{110000}`")) {
            String expected = context.eval("js", code).asString();
            String actual = context.eval(oxc(code)).asString();
            check(expected.equals(actual), code + " expected " + expected + " got " + actual);
        }
        var apply = context.eval(oxc("((get: Factory, next: Producer) => get().tag<number>`a${next()}${next()}b`)"));
        var probe = context.eval("js", """
                        run => {
                            const events = [];
                            const token = Symbol();
                            const host = {
                                get tag() {
                                    events.push('tag');
                                    return function (strings, a, b) {
                                        events.push('call');
                                        return this === host && a === token && b === token && strings.join('/') === 'a//b';
                                    };
                                }
                            };
                            const result = run(() => { events.push('get'); return host; }, () => { events.push('arg'); return token; });
                            return result && events.join() === 'get,tag,arg,arg,call';
                        }
                        """);
        check(probe.execute(apply).asBoolean(), "tag receiver, order and uncoerced symbols");
        var site = context.eval(oxc("() => (s => s)`a\\n${42}b`"));
        var distinct = context.eval(oxc("() => (s => s)`a\\n${42}b` /* distinct site */"));
        var identity = context.eval("js", """
                        (site, distinct) => {
                            const strings = site();
                            return Object.isFrozen(strings) && Object.isFrozen(strings.raw) &&
                                   strings === site() && strings !== distinct() && strings[0] === 'a\\n' && strings.raw[0] === 'a\\\\n';
                        }
                        """);
        check(identity.execute(site, distinct).asBoolean(), "template site identity and frozen raw strings");
        check(context.eval(oxc("(undefined => (s => typeof s[0])`\\8`)(42)")).asString().equals("undefined"), "invalid escape with shadowed undefined");
    }

    static void run(Context context) {
        ranges();
        tagged(context);
        for (String code : List.of(
                        "``", "`plain 🚀`", "`${1 + 2}${3}${-0}`", "`${false}/${null}/${undefined}`",
                        "`before ${`inner ${42}`} after`", "`line\r\nbreak\rafter`", "`\\\n`",
                        "`escaped \\` and \\${raw}`", "`\\n\\t\\x41\\u0042\\u{1f680}\\0`",
                        "`\\x41bcd${42}\\u{1F680}\\n`", "`\\u0061${1}\\r${2}\\t`",
                        "('a\\'b\\x21')", "(\"quoted \\\" and \\\\ \u03c0\")", "('a\\\r\nb')", "('\\\n')",
                        "('${literal} `\\n\\u{1F680}\\t\\0')", "`${'\\x41bcd'}${'\\n'}`")) {
            String expected = context.eval("js", code).asString();
            String actual = context.eval(oxc(code)).asString();
            check(expected.equals(actual), code);
        }
        check(context.eval(oxc("`\\uD800`.charCodeAt(0)")).asInt() == 0xd800, "escaped lone surrogate");
        check(context.eval(oxc("('\\uDC00').charCodeAt(0)")).asInt() == 0xdc00, "escaped low surrogate");
        check(context.eval(oxc("('\\z')")).asString().equals("z"), "identity escape borrowed from source");
        check(context.eval(oxc("((s: string) => `Hello, ${s}!`)('world')")).asString().equals("Hello, world!"), "typed arrow");
        var stable = context.eval(oxc("() => ['source π🚀', 'cooked\\nπ', `plain template`]"));
        for (int i = 0; i < 16; i++) {
            context.eval(oxc("('overwrite\\t" + i + "')"));
        }
        var values = stable.execute();
        check(values.getArrayElement(0).asString().equals("source π🚀"), "borrowed literal expired");
        check(values.getArrayElement(1).asString().equals("cooked\nπ"), "cooked literal expired");
        check(values.getArrayElement(2).asString().equals("plain template"), "template expired");
        coercion(context);
        for (String invalid : List.of("tag?.`x`", "tag`x${1}", "`\\8`", "`\\xGG`", "`\\u{110000}`", "`${`", "('\\xGG')", "('\\u{110000}')")) {
            try {
                context.parse(oxc(invalid));
                throw new AssertionError("Unexpected template acceptance " + invalid);
            } catch (PolyglotException error) {
                check(error.isSyntaxError() && !error.isInternalError(), error);
            }
        }
        System.out.println("PASS tagged and untagged template values, spans, cooked escapes and coercion order");
    }
}
