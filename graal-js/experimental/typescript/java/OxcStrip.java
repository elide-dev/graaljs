package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.List;

import com.oracle.truffle.js.typescript.TypeScript.Offsets;
import com.oracle.truffle.js.typescript.TypeScript.Program;

/** Apply the Oxc visitor's edits and detach any requested type facts before releasing the parse arena. */
final class OxcStrip {
    private OxcStrip() {}

    static Program decode(String text, int bytes, boolean module, MemorySegment edits, MemorySegment facts) {
        if (edits.byteSize() == 0 && facts.byteSize() == 0) {
            return new Program(text, List.of(), module);
        }
        var offsets = new Offsets(text, bytes);
        return new Program(erase(text, offsets, edits), OxcTypes.detach(offsets, facts), module);
    }

    private static String erase(String text, Offsets offsets, MemorySegment edits) {
        long stride = OxcEdit_LAYOUT.byteSize();
        require(edits.byteSize() % stride == 0);
        char[] js = text.toCharArray();
        for (long i = 0; i < edits.byteSize(); i += stride) {
            int start = offsets.index(edits.get(JAVA_INT, i + OxcEdit_start_OFFSET));
            int end = offsets.index(edits.get(JAVA_INT, i + OxcEdit_finish_OFFSET));
            int statement = edits.get(JAVA_INT, i + OxcEdit_statement_OFFSET);
            require(start < end && (statement == 0 || statement == 1));
            for (int j = start; j < end; j++) {
                char c = js[j];
                if (c != '\n' && c != '\r' && c != 0x2028 && c != 0x2029) {
                    js[j] = ' ';
                }
            }
            if (statement == 1) {
                js[start] = ';';
            }
        }
        return new String(js);
    }
}
