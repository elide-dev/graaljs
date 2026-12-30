package com.oracle.truffle.js.typescript;

import java.nio.charset.Charset;
import java.util.List;
import java.util.Objects;

import org.graalvm.options.OptionCategory;
import org.graalvm.options.OptionDescriptors;
import org.graalvm.options.OptionKey;
import org.graalvm.options.OptionStability;
import org.graalvm.options.OptionType;
import org.graalvm.options.OptionValues;
import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.Option;
import com.oracle.truffle.api.TruffleFile;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.lang.JavaScriptLanguage;

/** Optional adapter. Only explicit "ts" inputs cross the native seam. */
@TruffleLanguage.Registration(id = "ts", name = "TypeScript", dependentLanguages = "js",
                contextPolicy = TruffleLanguage.ContextPolicy.SHARED,
                fileTypeDetectors = TypeScriptLanguage.FileTypeDetector.class,
                characterMimeTypes = {"application/typescript", "text/typescript", "application/typescript+typed", "application/typescript+strip",
                                "application/typescript+module", "application/typescript+tsx", "application/javascript+jsx"},
                defaultMimeType = "application/typescript")
public final class TypeScriptLanguage extends TruffleLanguage<TypeScriptLanguage.State> {
    public static final class FileTypeDetector implements TruffleFile.FileTypeDetector {
        @Override
        public @Nullable String findMimeType(TruffleFile file) {
            String name = file.getName();
            int dot = name == null ? -1 : name.lastIndexOf('.');
            if (dot < 0) {
                return null;
            }
            return switch (name.substring(dot)) {
                case ".ts", ".cts" -> "application/typescript";
                case ".mts" -> "application/typescript+module";
                case ".tsx" -> "application/typescript+tsx";
                case ".jsx" -> "application/javascript+jsx";
                default -> null;
            };
        }

        @Override
        public @Nullable Charset findEncoding(TruffleFile file) {
            return null;
        }
    }

    static final class State {
        private Env env;
        private TypeScriptPaths paths;
        private OxcWorkspace workspace;

        State(Env env) {
            install(env);
        }

        private void install(Env newEnv) {
            env = newEnv;
            var options = env.getOptions();
            paths = new TypeScriptPaths(options.get(CONFIG).compilerOptions(), options.get(DIRECTORY));
            workspace = new OxcWorkspace(env.isPreInitialization());
        }
    }

    private static final ContextReference<State> STATE = ContextReference.create(TypeScriptLanguage.class);

    @Option(name = "config", category = OptionCategory.USER, stability = OptionStability.STABLE,
                    help = "Effective tsconfig.json contents for TypeScript sources. No configuration files are read.")
    static final OptionKey<TypeScriptConfig> CONFIG = new OptionKey<>(TypeScriptConfig.DEFAULT, new OptionType<>("TSConfig", TypeScriptConfig::parse));

    @Option(name = "config-directory", category = OptionCategory.USER, stability = OptionStability.STABLE,
                    help = "Base directory for tsconfig paths in the context filesystem.")
    static final OptionKey<String> DIRECTORY = new OptionKey<>(".");

    @Option(name = "type-hints", category = OptionCategory.EXPERT, stability = OptionStability.EXPERIMENTAL,
                    help = "Guard primitive annotations on parameters, initializers and return expressions in compiled TypeScript.")
    static final OptionKey<Boolean> TYPE_HINTS = new OptionKey<>(false);

    @Option(name = "mode", category = OptionCategory.USER, stability = OptionStability.STABLE,
                    help = "Parser for TypeScript sources without an explicit MIME type. One of auto (default), strip or typed.")
    static final OptionKey<String> MODE = new OptionKey<>("auto", new OptionType<>("TypeScript mode", value -> switch (value) {
        case "auto", "strip", "typed" -> value;
        default -> throw new IllegalArgumentException("Expected auto, strip or typed");
    }));

    @Override
    protected OptionDescriptors getOptionDescriptors() {
        return new TypeScriptLanguageOptionDescriptors();
    }

    static @Nullable Env environment() {
        State state = STATE.get(null);
        return state == null ? null : state.env;
    }

    static TypeScriptPaths paths() {
        // Low-level embedders can translate an OxcProgram inside a JS-only context.
        State state = STATE.get(null);
        return state == null ? TypeScriptPaths.DEFAULT : state.paths;
    }

    static @Nullable OxcWorkspace workspace() {
        State state = STATE.get(null);
        return state == null ? null : state.workspace;
    }

    @Override
    protected void disposeContext(State state) {
        state.workspace.close();
    }

    @Override
    protected State createContext(Env env) {
        return new State(env);
    }

    @Override
    protected void initializeContext(State state) {
        // Truffle may pre-initialize just ts. Initialize its JS dependency even without a source.
        state.env.initializeLanguage(state.env.getInternalLanguages().get(JavaScriptLanguage.ID));
    }

    @Override
    protected boolean areOptionsCompatible(OptionValues firstOptions, OptionValues newOptions) {
        // Cached call targets can embody JSX, import elision and type hint choices.
        for (var descriptor : newOptions.getDescriptors()) {
            var key = descriptor.getKey();
            if (!firstOptions.get(key).equals(newOptions.get(key))) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected boolean patchContext(State state, Env newEnv) {
        // Without a pre-parsed target the runtime can supply its own tsconfig and base directory.
        if (state.workspace.parsedDuringPreinit() && !areOptionsCompatible(state.env.getOptions(), newEnv.getOptions())) {
            return false;
        }
        state.workspace.close();
        state.install(newEnv);
        return true;
    }

    @Override
    protected CallTarget parse(ParsingRequest request) throws Exception {
        try {
            return parseSource(request);
        } catch (TypeScriptSyntaxError error) {
            throw error.asJSException(request.getSource());
        }
    }

    private CallTarget parseSource(ParsingRequest request) throws Exception {
        Source input = request.getSource();
        Env env = Objects.requireNonNull(environment());
        String mime = input.getMimeType();
        String selected = mime == null ? env.getOptions().get(MODE) : null;
        // Context.eval and Polyglot.eval supply no MIME type. Keep the JS parser's named
        // argument support for parsePublic callers, while ordinary snippets use the full grammar.
        boolean useAst = mime == null ? OxcProgram.isJSX(input) || ("auto".equals(selected) && request.getArgumentNames().isEmpty())
                        : !mime.equals("application/typescript+strip") && !mime.equals("application/typescript+typed");
        if (useAst) {
            if (!request.getArgumentNames().isEmpty()) {
                throw new TypeScriptSyntaxError("The TypeScript frontend does not support named arguments");
            }
            // Hosts may supply content and only a file URI. Keep that file as the base for
            // relative imports and the canonical entry key, without reading it a second time.
            var uri = input.getURI();
            if (input.getPath() == null && "file".equalsIgnoreCase(uri.getScheme()) && !uri.isOpaque() && env.isFileIOAllowed()) {
                input = Source.newBuilder("ts", env.getPublicTruffleFile(uri)).content(input.getCharacters())
                                .name(input.getName()).uri(uri).mimeType(input.getMimeType()).cached(input.isCached()).internal(input.isInternal()).build();
            }
            boolean commonJS = JavaScriptLanguage.getCurrentLanguage().getJSContext().getLanguageOptions().commonJSRequire();
            var result = OxcProgram.parse(input, commonJS, paths().options().verbatimModuleSyntax());
            return new ScriptRoot(this, result.translate(input), input, result.types()).getCallTarget();
        }
        boolean module = input.getName().endsWith(".mts");
        var mode = "typed".equals(selected) || "application/typescript+typed".equals(input.getMimeType()) ? TypeScript.Mode.TYPED : TypeScript.Mode.STRIP;
        TypeScript.Program program;
        try {
            program = OxcParse.strip(input.getCharacters().toString(), mode == TypeScript.Mode.TYPED, module, workspace());
        } catch (IllegalArgumentException error) {
            throw TypeScriptSyntaxError.fromDiagnostic(input, Objects.requireNonNullElse(error.getMessage(), "Invalid TypeScript source"));
        }
        if (program.module() && input.getName().endsWith(".cts")) {
            throw new TypeScriptSyntaxError("ES module syntax in " + input.getName());
        }
        Source js = Source.newBuilder("js", program.javascript(), input.getName()).uri(input.getURI())
                        .mimeType(program.module() ? "application/javascript+module" : "application/javascript")
                        .cached(input.isCached()).internal(input.isInternal()).build();
        var target = env.parseInternal(js, request.getArgumentNames().toArray(String[]::new));
        return new ScriptRoot(this, target, input, program.types()).getCallTarget();
    }

    static final class ScriptRoot extends RootNode {
        @Child private DirectCallNode script;
        final List<TypeScript.TypeNode> types;
        final Source original;

        ScriptRoot(TypeScriptLanguage language, CallTarget target, Source original, List<TypeScript.TypeNode> types) {
            super(language);
            this.script = DirectCallNode.create(target);
            this.original = original;
            this.types = types;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return script.call(frame.getArguments());
        }
    }
}
