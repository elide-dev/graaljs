package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.Lexer.RegexToken;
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
import com.oracle.truffle.js.runtime.JSException;
import com.oracle.truffle.js.runtime.RegexCompilerInterface;
import com.oracle.truffle.js.runtime.objects.JSModuleData;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Detached GraalJS parser tree and Oxc type information. No native references escape parse(). */
record OxcProgram(FunctionNode root, List<TypeNode> types, boolean commonJS, boolean needsImportAttributes,
                boolean needsExplicitResourceManagement, Options options, List<RegexToken> regexes) {
    private static final int AUTO = 0;
    private static final int MODULE = 1;
    private static final int SCRIPT = 2;
    private static final int COMMON_JS = 4;
    private static final int VERBATIM = 8;
    private static final int JSX = 64;

    // Bytecode instrumentation can request a reparse outside the originating context.
    // Capture only immutable parser settings, never the context, workspace or arena.
    record Options(boolean verbatim, boolean annexB, String jsxImportSource, boolean typeHints) {
        static Options forSource(Source input, boolean verbatim, boolean annexB, OxcWorkspace pool) {
            String jsx = null;
            if (isJSX(input)) {
                jsx = (pool == null ? TypeScriptConfig.DEFAULT.compilerOptions() : TypeScriptLanguage.paths().options()).jsxImportSource();
            }
            var env = pool == null ? null : TypeScriptLanguage.environment();
            return new Options(verbatim, annexB, jsx, env != null && env.getOptions().get(TypeScriptLanguage.TYPE_HINTS));
        }
    }

    CallTarget translate(Source input) {
        var language = JavaScriptLanguage.getCurrentLanguage();
        var context = language.getJSContext();
        // The root may outlive translation. Capture only retained metadata, never this IR tree.
        var retained = types;
        var program = root.isModule()
                        ? GraalJSEvaluator.createModuleScript(translateModule(context, input), (data, loader) -> TypeScriptModuleRecord.entry(data, loader, retained))
                        : translateScript(context, input);
        if (commonJS) {
            program = CommonJSRequireBuiltin.createModuleScript(context, input, program, TypeScriptCommonJS.INSTANCE);
        }
        return language.createParsedProgram(context, program);
    }

    private void checkOptions(JSContext context) {
        if (!regexes.isEmpty() && context.getLanguageOptions().validateRegExpLiterals()) {
            try {
                for (var regex : regexes) {
                    RegexCompilerInterface.validate(context, regex.getExpression(), regex.getOptions(), context.getParserOptions().ecmaScriptVersion());
                }
            } catch (JSException error) {
                throw new TypeScriptSyntaxError(error.getRawMessage());
            }
        }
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
        if (needsExplicitResourceManagement && !context.getParserOptions().explicitResourceManagement()) {
            throw new TypeScriptSyntaxError("Explicit resource management is disabled");
        }
    }

    ScriptNode translateScript(JSContext context, Source input) {
        checkOptions(context);
        boolean wrap = commonJS;
        Options settings = options;
        return JavaScriptTranslator.translateParsedScript(NodeFactory.getInstance(context), new TypeScriptResolver.Script(context, input), root,
                        () -> parseEntry(input, wrap, settings, null).root());
    }

    JSModuleData translateModule(JSContext context, Source input) {
        checkOptions(context);
        Options settings = options;
        var data = new TypeScriptResolver.ModuleData(root.getModule(), context, input);
        return JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, root, () -> parse(input, MODULE, settings, null).root());
    }

    static OxcProgram parse(Source input) {
        return parseForHost(input, false, false, JSConfig.AnnexB, null);
    }

    static boolean isJSX(Source input) {
        String name = fileName(input);
        return name.endsWith(".tsx") || name.endsWith(".jsx") || "application/typescript+tsx".equals(input.getMimeType()) ||
                        "application/javascript+jsx".equals(input.getMimeType());
    }

    static String fileName(Source input) {
        if (input.getPath() != null) {
            return input.getPath();
        }
        var uri = input.getURI();
        return "file".equalsIgnoreCase(uri.getScheme()) && uri.getPath() != null ? uri.getPath() : input.getName();
    }

    static OxcProgram parse(Source input, boolean commonJS, boolean verbatim) {
        return parseForHost(input, commonJS, verbatim, JavaScriptLanguage.getCurrentLanguage().getJSContext().isOptionAnnexB(), TypeScriptLanguage.workspace());
    }

    static OxcProgram parseForHost(Source input, boolean commonJS, boolean verbatim, boolean annexB, OxcWorkspace pool) {
        return parseEntry(input, commonJS, Options.forSource(input, verbatim, annexB, pool), pool);
    }

    private static OxcProgram parseEntry(Source input, boolean commonJS, Options options, OxcWorkspace pool) {
        String name = fileName(input);
        if (isJSX(input)) {
            return parse(input, MODULE, options, pool);
        }
        if ("application/typescript+module".equals(input.getMimeType())) {
            if (name.endsWith(".cts")) {
                var result = parse(input, SCRIPT, options, pool);
                if (!result.root().isModule()) {
                    throw new TypeScriptSyntaxError("ES module syntax in " + name);
                }
                return result;
            }
            return parse(input, MODULE, options, pool);
        }
        int goal = name.endsWith(".mts") ? MODULE : name.endsWith(".cts") ? SCRIPT : AUTO;
        return parse(input, commonJS && goal != MODULE ? goal | COMMON_JS : goal, options, pool);
    }

    static OxcProgram parseDependency(Source input, boolean verbatim) {
        var pool = TypeScriptLanguage.workspace();
        return parse(input, MODULE, Options.forSource(input, verbatim, false, pool), pool);
    }

    private static OxcProgram parse(Source input, int goal, Options options, OxcWorkspace pool) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        try {
            int flags = goal | (options.verbatim() ? VERBATIM : 0) | (options.jsxImportSource() != null ? JSX : 0);
            var result = OxcParse.program(input, text, flags, (goal & COMMON_JS) != 0, options, pool);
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
