package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Isolated TS frontend. The result contains no pointers into the Oxc arena. */
public final class TypeScript {
    private TypeScript() {}

    public enum Mode { STRIP, TYPED }

    /** Half-open UTF-16 indices into the original source. */
    public record Range(int start, int end) {
        public String text(String source) {
            return source.substring(start, end);
        }
    }

    /** Parent is a preorder index or -1. Owner is the enclosing executable syntax. */
    public record TypeNode(String kind, Range span, String ownerKind, Range owner, int parent) {}

    /** Candidates require runtime guards. A number annotation cannot prove int32. */
    public enum Candidate { NUMBER, STRING, BOOLEAN }

    public record Hint(Candidate candidate, String ownerKind, Range owner) {}

    public record Program(String javascript, List<TypeNode> types, boolean module) {
        public List<Hint> hints() {
            var hints = new ArrayList<Hint>();
            for (TypeNode node : types) {
                // Only direct annotations. Never project a union member or an assertion onto its owner.
                if (node.parent < 0 || !types.get(node.parent).kind.equals("TSTypeAnnotation")
                                || types.get(node.parent).parent != -1) {
                    continue;
                }
                Candidate candidate = switch (node.kind) {
                    case "TSNumberKeyword" -> Candidate.NUMBER;
                    case "TSStringKeyword" -> Candidate.STRING;
                    case "TSBooleanKeyword" -> Candidate.BOOLEAN;
                    default -> null;
                };
                if (candidate != null) {
                    hints.add(new Hint(candidate, node.ownerKind, node.owner));
                }
            }
            return List.copyOf(hints);
        }
    }

    public static Program parse(String source, Mode mode, boolean module) {
        int flags = (mode == Mode.TYPED ? 1 : 0) | (module ? 2 : 0);
        byte[] input = source.getBytes(StandardCharsets.UTF_8);
        validate(source);
        Native.load();
        try (var arena = Arena.ofConfined()) {
            var data = arena.allocate(ValueLayout.ADDRESS);
            var size = arena.allocate(ValueLayout.JAVA_LONG);
            var code = arena.allocate(Math.max(1, input.length));
            code.asSlice(0, input.length).copyFrom(MemorySegment.ofArray(input));
            int status = Native.parse(code, input.length, flags, data, size);
            var output = data.get(ValueLayout.ADDRESS, 0);
            long length = size.get(ValueLayout.JAVA_LONG, 0);
            if (output.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("Invalid TypeScript frontend input");
            }
            try {
                ByteBuffer buffer = output.reinterpret(length).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
                if (status != 0) {
                    throw new IllegalArgumentException(StandardCharsets.UTF_8.decode(buffer).toString());
                }
                return decode(source, input.length, buffer);
            } finally {
                Native.free(output, length);
            }
        }
    }

    private static Program decode(String source, int bytes, ByteBuffer buffer) {
        boolean module = buffer.getInt() != 0;
        int edits = buffer.getInt();
        if (edits == 0 && buffer.remaining() == 4 && buffer.getInt(buffer.position()) == 0) {
            return new Program(source, List.of(), module);
        }
        var offsets = new Offsets(source, bytes);
        char[] js = source.toCharArray();
        for (int i = 0; i < edits; ++i) {
            var range = offsets.range(buffer);
            for (int j = range.start; j < range.end; j++) {
                char c = js[j];
                if (c != '\n' && c != '\r' && c != 0x2028 && c != 0x2029) {
                    js[j] = ' ';
                }
            }
            if (buffer.getInt() != 0) {
                js[range.start] = ';';
            }
        }
        int count = buffer.getInt();
        var types = new ArrayList<TypeNode>(count);
        for (int i = 0; i < count; ++i) {
            var span = offsets.range(buffer);
            var owner = offsets.range(buffer);
            int parent = buffer.getInt();
            types.add(new TypeNode(name(buffer), span, name(buffer), owner, parent));
        }
        if (buffer.hasRemaining()) {
            throw new IllegalStateException("Unexpected TypeScript metadata");
        }
        return new Program(new String(js), List.copyOf(types), module);
    }

    private static String name(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.getInt()];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    static void validate(String source) {
        // getBytes replaces an unpaired surrogate with '?'. Reject lossy input.
        for (int i = 0; i < source.length(); i++) {
            if (Character.isSurrogate(source.charAt(i))) {
                if (Character.charCount(source.codePointAt(i)) != 2) {
                    throw new IllegalArgumentException("Unpaired surrogate in TS source");
                }
                i++;
            }
        }
    }

    static final class Offsets {
        private final int[] utf16;

        Offsets(String s, int bytes) {
            if (s.length() == bytes) {
                utf16 = null;
                return;
            }
            utf16 = new int[bytes + 1];
            Arrays.fill(utf16, -1);
            int offset = 0;
            for (int i = 0; i < s.length();) {
                int cp = s.codePointAt(i);
                utf16[offset] = i;
                offset += cp <= 127 ? 1 : cp <= 2047 ? 2 : cp <= 65535 ? 3 : 4;
                i += Character.charCount(cp);
            }
            utf16[bytes] = s.length();
        }

        int index(int offset) {
            return utf16 == null ? offset : utf16[offset];
        }

        Range range(ByteBuffer b) {
            int start = b.getInt();
            int end = b.getInt();
            return new Range(index(start), index(end));
        }
    }

    static final class Native {
        static void load() { /* Trigger class initialization before FFM lookup. */ }
        static {
            System.loadLibrary("graaljs_typescript");
        }

        static int parse(MemorySegment code, long len, int flags, MemorySegment out, MemorySegment size) {
            try {
                return TsNativesFFM.parse(code, len, flags, out, size);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
        }

        static void free(MemorySegment data, long length) {
            try {
                TsNativesFFM.free(data, length);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
        }
    }
}
