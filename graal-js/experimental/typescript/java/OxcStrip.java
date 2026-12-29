package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED;

import java.lang.foreign.MemorySegment;
import java.util.List;

import com.oracle.truffle.js.typescript.TypeScript.Offsets;
import com.oracle.truffle.js.typescript.TypeScript.Program;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Apply the Oxc visitor's edits and detach any requested type facts before releasing the parse arena. */
final class OxcStrip {
    private OxcStrip() {}

    static Program decode(String text, int bytes, boolean module, MemorySegment edits, MemorySegment facts) {
        if (edits.byteSize() == 0 && facts.byteSize() == 0) {
            return new Program(text, List.of(), module);
        }
        var offsets = new Offsets(text, bytes);
        return new Program(erase(text, offsets, edits), types(offsets, facts), module);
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

    static List<TypeNode> types(Offsets offsets, MemorySegment facts) {
        if (facts.byteSize() == 0) {
            return List.of();
        }
        long stride = OxcFact_LAYOUT.byteSize();
        long count = facts.byteSize() / stride;
        require(facts.byteSize() % stride == 0 && count <= Integer.MAX_VALUE);
        var types = new TypeNode[(int) count];
        for (int n = 0; n < types.length; ++n) {
            long i = n * stride;
            // ABI 9 stores three adjacent little-endian u32 pairs in each 28-byte fact.
            long span = facts.get(JAVA_LONG_UNALIGNED, i + OxcFact_start_OFFSET);
            long enclosing = facts.get(JAVA_LONG_UNALIGNED, i + OxcFact_ownerStart_OFFSET);
            int start = offsets.index((int) span);
            int end = offsets.index((int) (span >>> 32));
            int ownerStart = offsets.index((int) enclosing);
            int ownerEnd = offsets.index((int) (enclosing >>> 32));
            int parent = facts.get(JAVA_INT, i + OxcFact_parent_OFFSET);
            require(ownerStart <= start && start <= end && end <= ownerEnd);
            require(parent >= -1 && parent < n);
            long kinds = facts.get(JAVA_LONG_UNALIGNED, i + OxcFact_kind_OFFSET);
            String kind = OxcLayout.kind((int) kinds);
            String ownerKind = OxcLayout.kind((int) (kinds >>> 32));
            // A subtree has a single executable owner, even for deeply nested types.
            Range owner;
            if (parent == -1) {
                owner = new Range(ownerStart, ownerEnd);
            } else {
                owner = types[parent].owner();
                require(owner.start() == ownerStart && owner.end() == ownerEnd && types[parent].ownerKind().equals(ownerKind));
            }
            types[n] = new TypeNode(kind, new Range(start, end), ownerKind, owner, parent);
        }
        return List.of(types);
    }
}
