package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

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
    private static final int TSX = 64;
    static final int JSX = 256;

    // Bytecode instrumentation can request a reparse outside the originating context.
    // Capture only immutable parser settings, never the context, workspace or arena.
    record Options(boolean verbatim, boolean annexB, @Nullable String jsxImportSource, boolean typeHints) {
        static Options forSource(Source input, boolean verbatim, boolean annexB, @Nullable OxcWorkspace pool) {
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
                throw new TypeScriptSyntaxError(Objects.requireNonNullElse(error.getRawMessage(), "Invalid regular expression"));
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
        var data = new TypeScriptResolver.ModuleData(Objects.requireNonNull(root.getModule()), context, input);
        return JavaScriptTranslator.translateParsedModule(NodeFactory.getInstance(context), data, root, () -> parse(input, MODULE, settings, null).root());
    }

    static OxcProgram parse(Source input) {
        return parseForHost(input, false, false, JSConfig.AnnexB, null);
    }

    static boolean isJSX(Source input) {
        return jsxFlag(fileName(input), input.getMimeType()) != 0;
    }

    private static int jsxFlag(String name, @Nullable String mime) {
        // Explicit JSX MIME types also select the grammar for in-memory sources.
        if ("application/javascript+jsx".equals(mime)) {
            return JSX;
        }
        if ("application/typescript+tsx".equals(mime)) {
            return TSX;
        }
        return name.endsWith(".jsx") ? JSX : name.endsWith(".tsx") ? TSX : 0;
    }

    private static int entryGoal(String name, boolean commonJS) {
        int goal = name.endsWith(".mts") ? MODULE : name.endsWith(".cts") ? SCRIPT : AUTO;
        return commonJS && goal != MODULE ? goal | COMMON_JS : goal;
    }

    static int analysisFlags(String name) {
        if (name.endsWith(".d.ts") || name.endsWith(".d.mts") || name.endsWith(".d.cts")) {
            throw new IllegalArgumentException("Use TypeScript.declarations for declaration files");
        }
        // Tools inspect the source as written, including unused imports.
        int jsx = jsxFlag(name, null);
        return VERBATIM | (jsx == 0 ? entryGoal(name, true) : MODULE | jsx);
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

    static OxcProgram parseForHost(Source input, boolean commonJS, boolean verbatim, boolean annexB, @Nullable OxcWorkspace pool) {
        return parseEntry(input, commonJS, Options.forSource(input, verbatim, annexB, pool), pool);
    }

    private static OxcProgram parseEntry(Source input, boolean commonJS, Options options, @Nullable OxcWorkspace pool) {
        if (options.jsxImportSource() != null) {
            return parse(input, MODULE, options, pool);
        }
        String name = fileName(input);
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
        return parse(input, entryGoal(name, commonJS), options, pool);
    }

    static OxcProgram parseDependency(Source input, boolean verbatim) {
        var pool = TypeScriptLanguage.workspace();
        return parse(input, MODULE, Options.forSource(input, verbatim, false, pool), pool);
    }

    private static OxcProgram parse(Source input, int goal, Options options, @Nullable OxcWorkspace pool) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        try {
            int jsx = options.jsxImportSource() == null ? 0 : jsxFlag(fileName(input), input.getMimeType());
            int flags = goal | (options.verbatim() ? VERBATIM : 0) | jsx;
            var result = OxcParse.program(input, text, flags, (goal & COMMON_JS) != 0, options, pool);
            if ((goal & ~COMMON_JS) == SCRIPT) {
                require(!result.root().isModule() || result.root().isAsync());
            } else if (goal == MODULE) {
                require(result.root().isModule());
            }
            return result;
        } catch (IllegalArgumentException ex) {
            throw new TypeScriptSyntaxError(Objects.requireNonNullElse(ex.getMessage(), "Invalid TypeScript source"));
        }
    }
}
