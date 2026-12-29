package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.builtins.commonjs.CommonJSRequireBuiltin;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.NodeFactory;
import com.oracle.truffle.js.nodes.ScriptNode;
import com.oracle.truffle.js.parser.GraalJSEvaluator;
import com.oracle.truffle.js.parser.JavaScriptTranslator;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.runtime.JSContext;
import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Direct Oxc to GraalJS parser IR. No native references escape parse(). */
record DirectIR(FunctionNode root, List<TypeNode> types, boolean commonJS, boolean needsImportAttributes, boolean verbatim) {
    // The Linux x86-64 seam returns an arena, a record pointer and a u64 count.
    private static final MemoryLayout OUTPUTS = MemoryLayout.structLayout(ADDRESS, ADDRESS, JAVA_LONG);
    private static final int AUTO = 0;
    private static final int MODULE = 1;
    private static final int SCRIPT = 2;
    private static final int COMMON_JS = 4;
    private static final int VERBATIM = 8;

    CallTarget translate(Source input) {
        var language = JavaScriptLanguage.getCurrentLanguage();
        var context = language.getJSContext();
        // The root may outlive translation. Capture only retained metadata, never this IR tree.
        var retained = types;
        var program = root.isModule()
                        ? GraalJSEvaluator.createModuleScript(translateModule(context, input), (data, loader) -> new TypeScriptModuleRecord(data, loader, null, retained))
                        : translateScript(context, input);
        if (commonJS) {
            program = CommonJSRequireBuiltin.createModuleScript(context, input, program, TypeScriptCommonJS.INSTANCE);
        }
        return language.createParsedProgram(context, program);
    }

    private void checkOptions(JSContext context) {
        if (root.isScript() && context.getParserOptions().strict()) {
            throw new TypeScriptSyntaxError("Direct IR does not support forced strict mode");
        }
        if (context.getEcmaScriptVersion() < JSConfig.ECMAScript2021 || context.getParserOptions().constAsVar()) {
            throw new TypeScriptSyntaxError("Direct IR requires ES2021 or later with lexical const");
        }
        if (root.isModule() && root.isAsync() && !context.getParserOptions().topLevelAwait()) {
            throw new TypeScriptSyntaxError("Top-level await is disabled");
        }
        if (needsImportAttributes && !context.getParserOptions().importAttributes()) {
            throw new TypeScriptSyntaxError("Import attributes are disabled");
        }
    }

    ScriptNode translateScript(JSContext context, Source input) {
        checkOptions(context);
        boolean wrap = commonJS;
        boolean preserve = verbatim;
        return JavaScriptTranslator.translateParsedScript(NodeFactory.getInstance(context), new TypeScriptResolver.Script(context, input), root, () -> parse(input, wrap, preserve).root());
    }

    JSModuleData translateModule(JSContext context, Source input) {
        checkOptions(context);
        boolean preserve = verbatim;
        var data = new TypeScriptResolver.ModuleData(root.getModule(), context, input);
        return JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, root, () -> parseDependency(input, preserve).root());
    }

    static DirectIR parse(Source input) {
        return parse(input, false, false);
    }

    static String fileName(Source input) {
        if (input.getPath() != null) {
            return input.getPath();
        }
        var uri = input.getURI();
        return "file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null ? uri.getPath() : input.getName();
    }

    static DirectIR parse(Source input, boolean commonJS, boolean verbatim) {
        String name = fileName(input);
        if ("application/typescript+module".equals(input.getMimeType())) {
            if (name.endsWith(".cts")) {
                var result = parse(input, SCRIPT, verbatim);
                if (!result.root().isModule()) {
                    throw new TypeScriptSyntaxError("ES module syntax in " + name);
                }
                return result;
            }
            return parseDependency(input, verbatim);
        }
        int goal = name.endsWith(".mts") ? MODULE : name.endsWith(".cts") ? SCRIPT : AUTO;
        return parse(input, commonJS && goal != MODULE ? goal | COMMON_JS : goal, verbatim);
    }

    static DirectIR parseDependency(Source input, boolean verbatim) {
        return parse(input, MODULE, verbatim);
    }

    private static DirectIR parse(Source input, int goal, boolean verbatim) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        TypeScript.Native.load();
        try (var scope = Arena.ofConfined()) {
            TypeScript.validate(text);
            var code = scope.allocateFrom(text);
            int bytes = Math.toIntExact(code.byteSize() - 1);
            // Give the native function independent out-pointers into one aligned allocation.
            var outputs = scope.allocate(OUTPUTS);
            var data = outputs.asSlice(ADDRESS.byteSize(), ADDRESS);
            var length = outputs.asSlice(2 * ADDRESS.byteSize(), JAVA_LONG);
            int status = lower(code, bytes, verbatim ? goal | VERBATIM : goal, outputs, data, length);
            if (status != 0 && status != 1 && status != 2) {
                throw new IllegalStateException("Native TypeScript failure " + status);
            }
            if (status != 0) {
                throw new TypeScriptSyntaxError(input.getName() + (status == 1 ? " invalid TypeScript" : " unsupported direct IR syntax"));
            }
            var handle = outputs.get(ADDRESS, 0);
            require(!handle.equals(MemorySegment.NULL));
            try {
                var records = data.get(ADDRESS, 0);
                long count = length.get(JAVA_LONG, 0);
                // One module header (even in an empty file), plus at most two records per byte.
                require(count >= 0 && count <= 1 + 2L * bytes && !records.equals(MemorySegment.NULL));
                long size = Math.multiplyExact(count, IrOp_LAYOUT.byteSize());
                var ops = records.reinterpret(size, scope, null);
                var result = new IRDecoder(input, text, new TypeScript.Offsets(text, bytes), ops).program((goal & COMMON_JS) != 0, verbatim);
                if ((goal & ~COMMON_JS) == SCRIPT) {
                    require(!result.root().isModule() || result.root().isAsync());
                } else if (goal == MODULE) {
                    require(result.root().isModule());
                }
                return result;
            } finally {
                release(handle);
            }
        } catch (IllegalArgumentException ex) {
            throw new TypeScriptSyntaxError(ex.getMessage());
        } catch (RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalStateException(ex);
        }
    }

    static DirectIR decode(Source input, String text, TypeScript.Offsets offsets, MemorySegment ops) {
        return new IRDecoder(input, text, offsets, ops).program(false, false);
    }
}
