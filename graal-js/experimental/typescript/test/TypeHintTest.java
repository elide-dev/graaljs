package com.oracle.truffle.js.typescript;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.IOAccess;

import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.TypeHint;
import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.bytecode.BytecodeConfig;
import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.js.nodes.arguments.AccessIndexedArgumentNode;
import com.oracle.truffle.js.nodes.bytecode.JSBytecodeRootNode;
import com.oracle.truffle.js.nodes.unary.TypeHintNode;
import com.oracle.truffle.js.runtime.JSRealm;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.builtins.JSFunctionObject;
import com.oracle.truffle.js.runtime.objects.JSObject;

/** An annotation can select a guard at entry. It must never change the value a function receives. */
final class TypeHintTest {
    private static final String DIRECT = """
                    function typed(this: object, π: number, s: string, b: boolean, n: bigint) {
                        return [π, s, b, n];
                    }
                    """;
    private static final Source SHARED = Source.newBuilder("ts", DIRECT + """
                    type Alias = number;
                    function excluded<T>(x, y: Alias, z: T, u: number | string, v: unknown, w?: boolean) { return x; }
                    function mixed(x: Alias, n: number, y: number | null) { return n; }
                    function defaults(x: number, y: number = x) { return y; }
                    function patterns(x: string, {y}: {y: number}) { return x + y; }
                    function rest(...args: string[]) { return args.length; }
                    function outer(x: number) { return function inner(x) { return [x, typeof x]; }; }
                    globalThis.inner = outer(5);
                    globalThis.arrow = (s: string) => () => s;
                    globalThis.saved = arrow("saved");
                    function mapped(x: number) { arguments[0] = 'changed'; return x; }
                    function mutate(x: number) { x = 'changed'; return arguments[0]; }
                    typed(42, "hi", true, 7n);
                    excluded(1); mixed(1, 2, 3); defaults(2); patterns("x", {y: 1}); rest(); inner(1);
                    """, "hints.ts").mimeType("application/typescript").buildLiteral();

    private static final String VERIFY = """
                    (() => {
                        const sentinel = {valueOf(){throw new Error('coercion')}, toString(){throw new Error('coercion')}};
                        const symbol = Symbol();
                        for (const args of [[42, "hi", false, 42n], [-0, "", true, 0n], [NaN, "a", false, -1n],
                                            [2 ** 40, "b", true, 7n], [Math.PI, "c", true, 42n],
                                            ["wrong", sentinel, 1, symbol], [null, 2, sentinel, 0], [],
                                            [42, "again", true, 8n]]) {
                            const result = typed(...args);
                            if (result.length !== 4 || !result.every((v, i) => Object.is(v, args[i]))) return false;
                        }
                        let count = 0;
                        const captured = arrow((count++, sentinel));
                        return count === 1 && captured() === sentinel && saved() === "saved" &&
                            inner("shadow").join() === "shadow,string" && excluded(sentinel) === sentinel &&
                            mixed(1, sentinel, null) === sentinel && defaults("default") === "default" && patterns(40, {y: 2}) === 42 && rest(1, 2) === 2 &&
                            mapped(1) === "changed" && mutate(1) === "changed" && typed.length === 4;
                    })()
                    """;

    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    // Inspect live translated functions. A passing value test alone could mean all hints were dropped.
    static RootNode guards(String name, boolean bci, int expected) {
        var fn = (JSFunctionObject) JSObject.get(JSRealm.get(null).getGlobalObject(), Strings.fromJavaString(name));
        var root = fn.getFunctionData().getRootNode();
        check(root != null && (root instanceof JSBytecodeRootNode) == bci, name);
        int count = 0;
        if (root instanceof JSBytecodeRootNode bytecode) {
            for (var instruction : bytecode.getBytecodeNode().getInstructions()) {
                if (instruction.getDescriptor().getOperationClass() == JSBytecodeRootNode.GuardType.class) {
                    count++;
                }
            }
        } else {
            count = NodeUtil.findAllNodeInstances(root, AccessIndexedArgumentNode.Hinted.class).size();
            count += NodeUtil.findAllNodeInstances(root, TypeHintNode.class).size();
        }
        check(count == expected, name + " expected " + expected + " guards, found " + count);
        assert root != null;
        return root;
    }

    private static void parameters(boolean enabled) {
        var input = com.oracle.truffle.api.source.Source.newBuilder("ts", DIRECT, "signature.ts").build();
        var program = OxcProgram.parse(input, false, false);
        var declaration = (VarNode) program.root().getBody().getStatements().getFirst();
        var fn = (FunctionNode) declaration.getInit();
        var hints = Objects.requireNonNull(fn).getParameters().stream().map(IdentNode::getTypeHint).toList();
        check(hints.equals(enabled ? List.of(TypeHint.NUMBER, TypeHint.STRING, TypeHint.BOOLEAN, TypeHint.BIGINT)
                        : List.of(TypeHint.NONE, TypeHint.NONE, TypeHint.NONE, TypeHint.NONE)), hints);
        check(program.types().equals(OxcProgram.parse(input).types()), "guards changed detached facts");
    }

    private static void exercise(Context context, boolean bci, boolean enabled) {
        context.eval(SHARED);
        RootNode root;
        context.enter();
        try {
            parameters(enabled);
            root = guards("typed", bci, enabled ? 4 : 0);
            guards("mixed", bci, enabled ? 1 : 0);
            guards("outer", bci, enabled ? 1 : 0);
            guards("arrow", bci, enabled ? 1 : 0);
            guards("defaults", bci, enabled ? 2 : 0);
            guards("patterns", bci, enabled ? 1 : 0);
            for (String name : List.of("excluded", "rest", "inner")) {
                guards(name, bci, 0);
            }
            for (String mode : List.of("strip", "typed")) {
                var source = Source.newBuilder("ts", "function erased(x: number) { return x; } erased(42);", "erased.ts")
                                .mimeType("application/typescript+" + mode).buildLiteral();
                check(context.eval(source).asInt() == 42, mode);
                guards("erased", bci, 0);
            }
            check(context.eval("js", VERIFY).asBoolean(), "mismatched parameter values");
        } finally {
            context.leave();
        }
        if (root instanceof JSBytecodeRootNode bytecode) {
            // Instrumentation may run outside the original context. It must reuse the captured options.
            check(bytecode.getRootNodes().update(BytecodeConfig.COMPLETE), "expected instrumentation reparse");
            context.enter();
            try {
                guards("typed", true, enabled ? 4 : 0);
                guards("inner", true, 0);
                check(context.eval("js", VERIFY).asBoolean(), "lost live closure after reparse");
            } finally {
                context.leave();
            }
        }
    }

    private static void dependency(Context context, Source entry, boolean bci, boolean enabled) {
        context.eval(entry);
        context.enter();
        try {
            var root = guards("dependency", bci, enabled ? 1 : 0);
            if (root instanceof JSBytecodeRootNode bytecode) {
                bytecode.getRootNodes().update(BytecodeConfig.COMPLETE);
                guards("dependency", true, enabled ? 1 : 0);
            }
            check(context.eval("js", "dependency('a') === 'a1' && dependency(41) === 42").asBoolean(), "dependency guard");
        } finally {
            context.leave();
        }
    }

    private static Context.Builder context(Engine engine, boolean bci) {
        return Context.newBuilder("js", "ts").engine(engine).allowExperimentalOptions(true)
                        .option("js.bci", bci ? "default" : "false")
                        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build());
    }

    static void run(boolean bci) throws IOException {
        Path dir = Files.createTempDirectory("graaljs-ts-hints-");
        Path module = dir.resolve("dependency.mts");
        Path main = dir.resolve("main.mts");
        // Keep the default-off assertion independent of the suite-wide hints-on run.
        try (var engine = Engine.newBuilder("js", "ts").useSystemProperties(false).build();
                        var enabled = context(engine, bci).option("ts.type-hints", "true").build();
                        var defaults = context(engine, bci).build()) {
            Files.writeString(module, "export function inc(x: number) { return x + 1; }");
            Files.writeString(main, "import { inc } from './dependency'; globalThis.dependency = inc; inc(1);");
            var entry = Source.newBuilder("ts", main.toFile()).mimeType("application/typescript").build();
            exercise(enabled, bci, true);
            exercise(defaults, bci, false);
            dependency(defaults, entry, bci, false);
            dependency(enabled, entry, bci, true);
        } finally {
            Files.deleteIfExists(main);
            Files.deleteIfExists(module);
            Files.deleteIfExists(dir);
        }
        System.out.println("PASS experimental parameter guards, mismatches, context isolation and reparsing, js.bci=" + bci);
    }
}
