package com.oracle.truffle.js.typescript;

import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import com.oracle.js.parser.TokenType;
import com.oracle.js.parser.ir.CallNode;
import com.oracle.js.parser.ir.ExpressionStatement;
import com.oracle.js.parser.ir.UnaryNode;

/** Compare construction, receiver selection and type ownership with the JS parser and Oxc. */
final class ConstructorTest {
    private static final List<String> PROGRAMS = List.of(
                    """
                    function Box<T>(x: T) {
                        this.value = x;
                        this.read = () => this.value;
                        return 0;
                    }
                    const item = new Box<number>(42);
                    item.read() === 42 && Object.getPrototypeOf(item) === Box.prototype
                    """,
                    """
                    let trace = 0;
                    function replace(x, y) { trace = trace * 10 + 4; return { total: x + y }; }
                    function key() { trace = trace * 10 + 1; return 'replace'; }
                    function arg(n) { trace = trace * 10 + n; return 21; }
                    const registry = {replace};
                    new registry[key()]<number>(arg(2), arg(3)).total === 42 && trace === 1234
                    """,
                    "function Factory() { return Box; } new new Factory()(42).value === 42",
                    "function id<T>(x: T): T { return x; } new (id<typeof Box>(Box))<number>(id<number>(42)).value === 42",
                    "id<Box<number>>(new Box<number>(42)).read() === 42",
                    "const empty = new Set<number>; empty.size === 0",
                    "new(Map)<string, number>([['answer', 42]]).get('answer') === 42",
                    "new Array<number>(1, 2, 3).length === 3",
                    "new Date(42).getTime() === 42",
                    "new Error('problem').message === 'problem'",
                    "Object.getPrototypeOf(new(Object)) === Object.prototype");

    private static void check(boolean test, Object detail) {
        if (!test) {
            throw new AssertionError(detail);
        }
    }

    private static Source oxc(String text) {
        return Source.newBuilder("ts", text, "constructor.ts").mimeType("application/typescript").buildLiteral();
    }

    private static OxcProgram parse(String text) {
        var source = com.oracle.truffle.api.source.Source.newBuilder("ts", text, "constructor.ts").build();
        var ir = OxcProgram.parse(source);
        var expected = TypeScript.parse(text, TypeScript.Mode.TYPED, false).types();
        check(ir.types().equals(expected), "Oxc types " + ir.types() + " expected " + expected);
        return ir;
    }

    private static void positions() {
        String text = "/* 🚀 */ new\r\n  π.Box<Map<string, number>>(get<number>(42))";
        var ir = parse(text);
        var owner = ir.types().getFirst();
        check(owner.ownerKind().equals("NewExpression") && owner.owner().text(text).equals(text.substring(text.indexOf("new"))), owner);
        var statement = (ExpressionStatement) ir.root().getBody().getStatements().getFirst();
        var expression = (UnaryNode) statement.getExpression();
        var call = (CallNode) expression.getExpression();
        check(expression.tokenType() == TokenType.NEW && call.isNew() && call.getLineNumber() == 2, call);
        check(expression.getStart() == owner.owner().start() && expression.getFinish() == text.length(), expression);
        check(call.getStart() == expression.getStart() && call.getFinish() == expression.getFinish(), call);
        check(call.getFunction().getStart() == text.indexOf("π") && call.getFunction().getFinish() == text.indexOf('<'), call);
        check(call.getArgs().size() == 1 && call.getArgs().getFirst().getStart() == text.indexOf("get"), call);
    }

    private static void failure(Context ts, String text, String error) {
        try {
            ts.eval(oxc(text));
            throw new AssertionError("Expected " + error + " for " + text);
        } catch (PolyglotException e) {
            check(e.isGuestException() && !e.isInternalError() && Objects.requireNonNull(e.getMessage()).contains(error), e);
        }
    }

    static void run(boolean bci) {
        positions();
        try (var ts = Context.newBuilder("js", "ts").allowExperimentalOptions(true)
                        .option("js.bci", Boolean.toString(bci)).option("js.esm-eval-returns-exports", "true").build();
                        var js = Context.newBuilder("js").allowExperimentalOptions(true).option("js.bci", Boolean.toString(bci)).build()) {
            for (String text : PROGRAMS) {
                parse(text);
                var stripped = TypeScript.parse(text, TypeScript.Mode.STRIP, false);
                check(js.eval("js", stripped.javascript()).asBoolean(), text);
                check(ts.eval(oxc(text)).asBoolean(), text);
            }
            var exports = ts.eval(oxc("export default await new Promise<number>(resolve => resolve(42));"));
            check(exports.getMember("default").asInt() == 42, exports);
            failure(ts, "const arrow = () => 42; new arrow<number>()", "TypeError");
            failure(ts, "new missing()", "ReferenceError");
            failure(ts, "function Thrower() { throw new TypeError('boom'); } new Thrower", "boom");
            for (String text : List.of("new Box(...)", "new Box<number>(...)", "new obj?.Box()", "new Box<number>(")) {
                try {
                    ts.parse(oxc(text));
                    throw new AssertionError("Unexpected Oxc support for " + text);
                } catch (PolyglotException e) {
                    check(e.isSyntaxError() && !e.isInternalError(), e);
                }
            }
        }
        System.out.println("PASS constructors, invocation order, source positions and Oxc metadata, js.bci=" + bci);
    }
}
