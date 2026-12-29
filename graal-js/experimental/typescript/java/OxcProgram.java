package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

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

/** Detached GraalJS parser tree and Oxc type information. No native references escape parse(). */
record OxcProgram(FunctionNode root, List<TypeNode> types, boolean commonJS, boolean needsImportAttributes, boolean verbatim) {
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
            throw new TypeScriptSyntaxError("The TypeScript frontend does not support forced strict mode");
        }
        if (context.getEcmaScriptVersion() < JSConfig.ECMAScript2021 || context.getParserOptions().constAsVar()) {
            throw new TypeScriptSyntaxError("The TypeScript frontend requires ES2021 or later with lexical const");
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
        return JavaScriptTranslator.translateParsedScript(NodeFactory.getInstance(context), new TypeScriptResolver.Script(context, input), root, () -> parse(input, wrap, preserve, null).root());
    }

    JSModuleData translateModule(JSContext context, Source input) {
        checkOptions(context);
        boolean preserve = verbatim;
        var data = new TypeScriptResolver.ModuleData(root.getModule(), context, input);
        return JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, root, () -> parse(input, MODULE, preserve, null).root());
    }

    static OxcProgram parse(Source input) {
        return parse(input, false, false, null);
    }

    static String fileName(Source input) {
        if (input.getPath() != null) {
            return input.getPath();
        }
        var uri = input.getURI();
        return "file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null ? uri.getPath() : input.getName();
    }

    static OxcProgram parse(Source input, boolean commonJS, boolean verbatim) {
        return parse(input, commonJS, verbatim, TypeScriptLanguage.workspace());
    }

    private static OxcProgram parse(Source input, boolean commonJS, boolean verbatim, OxcWorkspace pool) {
        String name = fileName(input);
        if ("application/typescript+module".equals(input.getMimeType())) {
            if (name.endsWith(".cts")) {
                var result = parse(input, SCRIPT, verbatim, pool);
                if (!result.root().isModule()) {
                    throw new TypeScriptSyntaxError("ES module syntax in " + name);
                }
                return result;
            }
            return parse(input, MODULE, verbatim, pool);
        }
        int goal = name.endsWith(".mts") ? MODULE : name.endsWith(".cts") ? SCRIPT : AUTO;
        return parse(input, commonJS && goal != MODULE ? goal | COMMON_JS : goal, verbatim, pool);
    }

    static OxcProgram parseDependency(Source input, boolean verbatim) {
        return parse(input, MODULE, verbatim, TypeScriptLanguage.workspace());
    }

    private static OxcProgram parse(Source input, int goal, boolean verbatim, OxcWorkspace pool) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        try {
            var result = OxcParse.program(input, text, verbatim ? goal | VERBATIM : goal, (goal & COMMON_JS) != 0, verbatim, pool);
            if ((goal & ~COMMON_JS) == SCRIPT) {
                require(!result.root().isModule() || result.root().isAsync());
            } else if (goal == MODULE) {
                require(result.root().isModule());
            }
            return result;
        } catch (IllegalArgumentException ex) {
            throw new TypeScriptSyntaxError(ex.getMessage());
        }
    }
}
