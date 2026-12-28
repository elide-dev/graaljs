package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;

import com.oracle.js.parser.Token;
import com.oracle.js.parser.ir.FunctionNode;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.nodes.NodeFactory;
import com.oracle.truffle.js.parser.JavaScriptTranslator;
import com.oracle.truffle.js.runtime.JSConfig;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Direct Oxc to GraalJS parser IR. No native references escape parse(). */
record DirectIR(FunctionNode script, List<TypeNode> types) {
    CallTarget translate(Source input) {
        var language = JavaScriptLanguage.getCurrentLanguage();
        var context = language.getJSContext();
        if (context.getParserOptions().strict()) {
            throw new TypeScriptSyntaxError("Direct IR does not support forced strict mode");
        }
        if (context.getEcmaScriptVersion() < JSConfig.ECMAScript2021 || context.getParserOptions().constAsVar()) {
            throw new TypeScriptSyntaxError("Direct IR requires ES2021 or later with lexical const");
        }
        var program = JavaScriptTranslator.translateParsedScript(NodeFactory.getInstance(context), context, input, script, () -> parse(input).script());
        return language.createParsedProgram(context, program);
    }

    static DirectIR parse(Source input) {
        String text = input.getCharacters().toString();
        if (text.length() > Token.LENGTH_MASK) {
            throw new TypeScriptSyntaxError("Source exceeds parser token range");
        }
        TypeScript.Native.load();
        try (var scope = Arena.ofConfined()) {
            TypeScript.validate(text);
            var code = scope.allocateFrom(text);
            int bytes = Math.toIntExact(code.byteSize() - 1);
            var owner = scope.allocate(ADDRESS);
            var data = scope.allocate(ADDRESS);
            var length = scope.allocate(JAVA_LONG);
            int status = lower(code, bytes, owner, data, length);
            if (status != 0 && status != 1 && status != 2) {
                throw new IllegalStateException("Native TypeScript failure " + status);
            }
            if (status != 0) {
                throw new TypeScriptSyntaxError(input.getName() + (status == 1 ? " invalid TypeScript" : " unsupported direct IR syntax"));
            }
            var handle = owner.get(ADDRESS, 0);
            require(!handle.equals(MemorySegment.NULL));
            try {
                long count = length.get(JAVA_LONG, 0);
                // This grammar emits at most one operand and one terminator per byte.
                require(count >= 0 && count <= 2L * bytes && !data.get(ADDRESS, 0).equals(MemorySegment.NULL));
                long size = Math.multiplyExact(count, IrOp_LAYOUT.byteSize());
                var ops = data.get(ADDRESS, 0).reinterpret(size, scope, null);
                return decode(input, text, new TypeScript.Offsets(text, bytes), ops);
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
        return new IRDecoder(input, text, offsets, ops).script();
    }
}
