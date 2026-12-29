package com.oracle.truffle.js.typescript;

import com.oracle.js.parser.ErrorManager;
import com.oracle.js.parser.Token;
import com.oracle.js.parser.TokenType;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.Errors;
import com.oracle.truffle.js.runtime.JSException;

/** A parser failure can occur without a JS realm. Only guest entry points create the JS error. */
final class TypeScriptSyntaxError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final int offset;

    TypeScriptSyntaxError(String message) {
        this(message, -1);
    }

    TypeScriptSyntaxError(String message, int offset) {
        super(message, null, false, false);
        this.offset = offset;
    }

    static TypeScriptSyntaxError fromDiagnostic(Source input, String detail) {
        var diagnostic = OxcDiagnostic.decode(input.getCharacters(), detail);
        if (diagnostic.offset() < 0) {
            return new TypeScriptSyntaxError(input.getName() + " " + detail);
        }
        return new TypeScriptSyntaxError(diagnostic.message(), diagnostic.offset());
    }

    JSException asJSException(Source input) {
        if (offset < 0) {
            return Errors.createSyntaxError(getMessage());
        }
        CharSequence text = input.getCharacters();
        int length = offset == text.length() ? 0 : Character.charCount(Character.codePointAt(text, offset));
        var section = input.createSection(offset, length);
        String message = getMessage();
        // Truffle reports one-based columns. GraalJS formats zero-based columns and preserves tabs.
        if (!JavaScriptLanguage.getCurrentLanguage().getJSContext().isOptionV8CompatibilityMode() && offset <= Token.LENGTH_MASK) {
            var source = com.oracle.js.parser.Source.sourceFor(input.getName(), text, false);
            long token = Token.toDesc(TokenType.ERROR, offset, length);
            message = ErrorManager.format(message, source, section.getStartLine(), section.getStartColumn() - 1, token);
        }
        return Errors.createSyntaxError(message, this, section, false);
    }
}
