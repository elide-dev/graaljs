package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

/**
 * A bounded identifier table borrowed by one parse at a time. The parser needs both
 * Java and Truffle names. Compare spans before allocating either representation.
 */
final class OxcNames {
    private static final int SLOTS = 64;
    private static final int MAX_LENGTH = 64;
    private static final int TEMP = SLOTS;
    // Reject equal-length misses cheaply even when the source and cached names share prefixes.
    private final int[] hashes = new int[SLOTS + 1];
    private final String[] names = new String[SLOTS + 1];
    private final TruffleString[] values = new TruffleString[SLOTS + 1];

    // Oxc's hash selects two adjacent slots. Only an exact UTF-16 match can
    // reuse a name, including when Oxc supplies a zero hash or hashes collide.
    int intern(String source, int start, int end, int hash) {
        require(start >= 0 && start < end && end <= source.length());
        int length = end - start;
        int slot = TEMP;
        if (length <= MAX_LENGTH) {
            slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
            String first = names[slot];
            if (first != null) {
                if (hashes[slot] == hash && first.length() == length && source.regionMatches(start, first, 0, length)) {
                    return slot;
                }
                int next = (slot + 1) & (SLOTS - 1);
                String second = names[next];
                if (second == null) {
                    slot = next;
                } else if (hashes[next] == hash && second.length() == length && source.regionMatches(start, second, 0, length)) {
                    return next;
                }
            }
        }
        if (source.indexOf('\\', start, end) >= 0) {
            throw OxcScript.unsupported();
        }
        // Only the short spelling survives across files. Never pin an entire source here.
        String name = source.substring(start, end);
        var value = Strings.fromJavaString(name);
        hashes[slot] = hash;
        names[slot] = name;
        values[slot] = value;
        return slot;
    }

    String spelling(int slot) {
        return names[slot];
    }

    TruffleString value(int slot) {
        return values[slot];
    }

    void finish() {
        hashes[TEMP] = 0;
        names[TEMP] = null;
        values[TEMP] = null;
    }
}
