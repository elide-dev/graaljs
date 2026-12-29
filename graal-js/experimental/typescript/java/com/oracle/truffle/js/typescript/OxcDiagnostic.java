package com.oracle.truffle.js.typescript;

/** Convert Oxc's first label from a UTF-8 byte offset into a UTF-16 source index. */
record OxcDiagnostic(String message, int offset) {
    private static final String BYTE_OFFSET = " at byte ";

    static OxcDiagnostic decode(CharSequence text, String detail) {
        int marker = detail.lastIndexOf(BYTE_OFFSET);
        if (marker < 0) {
            return new OxcDiagnostic(detail, -1);
        }
        int offset;
        try {
            offset = Integer.parseInt(detail, marker + BYTE_OFFSET.length(), detail.length(), 10);
        } catch (NumberFormatException e) {
            return new OxcDiagnostic(detail, -1);
        }
        // Translate only the prefix. A rejected source needs no full offset table.
        int index = 0;
        while (offset > 0 && index < text.length()) {
            int cp = Character.codePointAt(text, index);
            offset -= cp <= 127 ? 1 : cp <= 2047 ? 2 : cp <= 65535 ? 3 : 4;
            index += Character.charCount(cp);
        }
        return offset == 0 ? new OxcDiagnostic(detail.substring(0, marker), index) : new OxcDiagnostic(detail, -1);
    }
}
