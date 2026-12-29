package com.oracle.truffle.js.typescript;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ExceptionType;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.source.Source;
import com.oracle.truffle.api.source.SourceSection;

@ExportLibrary(InteropLibrary.class)
final class TypeScriptSyntaxError extends AbstractTruffleException {
    private static final long serialVersionUID = 1L;
    private final SourceSection section;

    TypeScriptSyntaxError(String message) {
        this(message, null);
    }

    private TypeScriptSyntaxError(String message, SourceSection section) {
        super(message);
        this.section = section;
    }

    static TypeScriptSyntaxError fromDiagnostic(Source input, String detail) {
        CharSequence text = input.getCharacters();
        var diagnostic = OxcDiagnostic.decode(text, detail);
        int index = diagnostic.offset();
        if (index < 0) {
            return new TypeScriptSyntaxError(input.getName() + " " + detail);
        }
        int length = index == text.length() ? 0 : Character.charCount(Character.codePointAt(text, index));
        var section = input.createSection(index, length);
        String message = input.getName() + ":" + section.getStartLine() + ":" + section.getStartColumn() + ": " + diagnostic.message();
        return new TypeScriptSyntaxError(message, section);
    }

    SourceSection section() {
        return section;
    }

    @ExportMessage
    boolean hasSourceLocation() {
        return section != null;
    }

    @ExportMessage
    SourceSection getSourceLocation() throws UnsupportedMessageException {
        if (section == null) {
            throw UnsupportedMessageException.create();
        }
        return section;
    }

    @ExportMessage
    ExceptionType getExceptionType() {
        return ExceptionType.PARSE_ERROR;
    }
}
