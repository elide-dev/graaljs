package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import org.jspecify.annotations.Nullable;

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
    private final @Nullable String[] names = new String[SLOTS + 1];
    private final @Nullable TruffleString[] values = new TruffleString[SLOTS + 1];

    int intern(OxcScript script, int start, int end, long ident) {
        String source = script.text;
        require(start >= 0 && start < end && end <= source.length());
        int hash = script.memory.i32(ident + OxcLayout.Ident.hash);
        if (source.indexOf('\\', start, end) < 0) {
            return intern(source, start, end, hash, null);
        }
        // Keep the raw token span on the IR node but intern the spelling already
        // decoded by Oxc. Escapes must bind to the same name as unescaped text.
        var value = OxcLiterals.identifier(script, ident, end - start);
        String spelling = value.toJavaStringUncached();
        return intern(spelling, 0, spelling.length(), hash, value);
    }

    int intern(String source, int start, int end, int hash) {
        return intern(source, start, end, hash, null);
    }

    // Oxc's hash selects two adjacent slots. Only an exact UTF-16 match can
    // reuse a name, including when Oxc supplies a zero hash or hashes collide.
    private int intern(String source, int start, int end, int hash, @Nullable TruffleString decoded) {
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
        // Only the short spelling survives across files. Never pin an entire source here.
        String name = source.substring(start, end);
        var value = decoded == null ? Strings.fromJavaString(name) : decoded;
        hashes[slot] = hash;
        names[slot] = name;
        values[slot] = value;
        return slot;
    }

    @Nullable String spelling(int slot) {
        return names[slot];
    }

    @Nullable TruffleString value(int slot) {
        return values[slot];
    }

    void finish() {
        hashes[TEMP] = 0;
        names[TEMP] = null;
        values[TEMP] = null;
    }
}
