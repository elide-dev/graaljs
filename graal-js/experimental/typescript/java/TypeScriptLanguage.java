package com.oracle.truffle.js.typescript;

import java.util.List;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;

/** Optional adapter. Only explicit "ts" inputs cross the native seam. */
@TruffleLanguage.Registration(id = "ts", name = "TypeScript", dependentLanguages = "js",
                characterMimeTypes = {"application/typescript", "application/typescript+typed", "application/typescript+ir"},
                defaultMimeType = "application/typescript")
public final class TypeScriptLanguage extends TruffleLanguage<TruffleLanguage.Env> {
    private static final ContextReference<Env> ENV = ContextReference.create(TypeScriptLanguage.class);

    @Override
    protected Env createContext(Env env) {
        return env;
    }

    @Override
    protected CallTarget parse(ParsingRequest request) throws Exception {
        Source input = request.getSource();
        if ("application/typescript+ir".equals(input.getMimeType())) {
            if (!request.getArgumentNames().isEmpty() || input.getName().endsWith(".mts")) {
                throw new TypeScriptSyntaxError("Direct IR supports scripts without arguments");
            }
            Env env = ENV.get(null);
            env.initializeLanguage(env.getInternalLanguages().get("js"));
            var result = DirectIR.parse(input);
            return new ScriptRoot(this, result.translate(input), input, result.types()).getCallTarget();
        }
        boolean module = input.getName().endsWith(".mts");
        var mode = "application/typescript+typed".equals(input.getMimeType()) ? TypeScript.Mode.TYPED : TypeScript.Mode.STRIP;
        TypeScript.Program program;
        try {
            program = TypeScript.parse(input.getCharacters().toString(), mode, module);
        } catch (IllegalArgumentException error) {
            throw new TypeScriptSyntaxError(input.getName() + " " + error.getMessage());
        }
        if (program.module() && input.getName().endsWith(".cts")) {
            throw new TypeScriptSyntaxError("ES module syntax in " + input.getName());
        }
        Source js = Source.newBuilder("js", program.javascript(), input.getName()).uri(input.getURI())
                        .mimeType(program.module() ? "application/javascript+module" : "application/javascript")
                        .cached(input.isCached()).internal(input.isInternal()).build();
        var target = ENV.get(null).parseInternal(js, request.getArgumentNames().toArray(String[]::new));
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
