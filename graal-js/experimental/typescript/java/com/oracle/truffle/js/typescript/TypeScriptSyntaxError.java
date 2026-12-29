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
    private static final String BYTE_OFFSET = " at byte ";
    private final SourceSection section;

    TypeScriptSyntaxError(String message) {
        this(message, null);
    }

    private TypeScriptSyntaxError(String message, SourceSection section) {
        super(message);
        this.section = section;
    }

    static TypeScriptSyntaxError fromDiagnostic(Source input, String detail) {
        // The Oxc seam appends the first label's UTF-8 byte offset to located diagnostics.
        int marker = detail.lastIndexOf(BYTE_OFFSET);
        if (marker >= 0) {
            SourceSection section = diagnosticSection(input, detail, marker + BYTE_OFFSET.length());
            if (section != null) {
                String message = input.getName() + ":" + section.getStartLine() + ":" + section.getStartColumn() + ": " + detail.substring(0, marker);
                return new TypeScriptSyntaxError(message, section);
            }
        }
        return new TypeScriptSyntaxError(input.getName() + " " + detail);
    }

    private static SourceSection diagnosticSection(Source input, String detail, int start) {
        int offset;
        try {
            offset = Integer.parseInt(detail, start, detail.length(), 10);
        } catch (NumberFormatException e) {
            return null;
        }
        // Translate only the prefix. A rejected source needs no full offset table.
        CharSequence text = input.getCharacters();
        int index = 0;
        while (offset > 0 && index < text.length()) {
            int cp = Character.codePointAt(text, index);
            offset -= cp <= 127 ? 1 : cp <= 2047 ? 2 : cp <= 65535 ? 3 : 4;
            index += Character.charCount(cp);
        }
        if (offset != 0) {
            return null;
        }
        int length = index == text.length() ? 0 : Character.charCount(Character.codePointAt(text, index));
        return input.createSection(index, length);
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
