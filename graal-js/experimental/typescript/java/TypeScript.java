package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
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
    private static final MemoryLayout OUTPUTS = MemoryLayout.structLayout(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);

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

        return read(source, (code, len, data, size) -> TsNativesFFM.parse(code, len, flags, data, size),
                        (bytes, buffer) -> decode(source, bytes, buffer));
    }

    @FunctionalInterface
    interface NativeRead {
        int call(MemorySegment code, long length, MemorySegment data, MemorySegment size) throws Throwable;
    }

    @FunctionalInterface
    interface Decoder<T> {
        T decode(int inputBytes, ByteBuffer buffer);
    }

    static <T> T read(String source, NativeRead read, Decoder<T> decoder) {
        validate(source);
        Native.load();
        try (var arena = Arena.ofConfined()) {
            var data = arena.allocate(OUTPUTS);
            var size = data.asSlice(ValueLayout.ADDRESS.byteSize(), ValueLayout.JAVA_LONG);
            var code = arena.allocateFrom(source);
            int bytes = Math.toIntExact(code.byteSize() - 1);
            int status;
            try {
                status = read.call(code, bytes, data, size);
            } catch (Throwable ex) {
                throw new IllegalStateException(ex);
            }
            var output = data.get(ValueLayout.ADDRESS, 0);
            long length = size.get(ValueLayout.JAVA_LONG, 0);
            if (status < 0 || output.equals(MemorySegment.NULL)) {
                throw new IllegalStateException("Native TypeScript failure " + status);
            }
            try {
                require(length >= 0 && length <= Integer.MAX_VALUE);
                ByteBuffer buffer = output.reinterpret(length, arena, null).asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
                if (status != 0) {
                    throw new IllegalArgumentException(StandardCharsets.UTF_8.decode(buffer).toString());
                }
                return decoder.decode(bytes, buffer);
            } finally {
                Native.free(output, length);
            }
        }
    }

    static Program decode(String source, int bytes, ByteBuffer buffer) {
        require(buffer.remaining() >= 12);
        boolean module = flag(buffer);
        int edits = buffer.getInt();
        require(edits >= 0 && edits <= (buffer.remaining() - 4) / 12);
        if (edits == 0 && buffer.remaining() == 4 && buffer.getInt(buffer.position()) == 0) {
            return new Program(source, List.of(), module);
        }
        var offsets = new Offsets(source, bytes);
        char[] js = source.toCharArray();
        for (int i = 0; i < edits; ++i) {
            var range = offsets.range(buffer);
            require(range.start < range.end);
            for (int j = range.start; j < range.end; j++) {
                char c = js[j];
                if (c != '\n' && c != '\r' && c != 0x2028 && c != 0x2029) {
                    js[j] = ' ';
                }
            }
            if (flag(buffer)) {
                js[range.start] = ';';
            }
        }
        int count = buffer.getInt();
        // Minimum node size is five words and two length prefixes.
        require(count >= 0 && count <= buffer.remaining() / 28);
        var types = new ArrayList<TypeNode>(count);
        for (int i = 0; i < count; ++i) {
            require(buffer.remaining() >= 28);
            var span = offsets.range(buffer);
            var owner = offsets.range(buffer);
            int parent = buffer.getInt();
            require(parent >= -1 && parent < i);
            types.add(new TypeNode(name(buffer), span, name(buffer), owner, parent));
        }
        if (buffer.hasRemaining()) {
            throw new IllegalStateException("Unexpected TypeScript metadata");
        }
        return new Program(new String(js), List.copyOf(types), module);
    }

    private static String name(ByteBuffer buffer) {
        require(buffer.remaining() >= Integer.BYTES);
        int length = buffer.getInt();
        require(length > 0 && length <= buffer.remaining());
        byte[] bytes = new byte[length];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Malformed native TypeScript result");
        }
    }

    private static boolean flag(ByteBuffer buffer) {
        int value = buffer.getInt();
        require(value == 0 || value == 1);
        return value == 1;
    }

    static void validate(String source) {
        // UTF-8 encoding replaces an unpaired surrogate with '?'. Reject lossy input.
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
        private final int byteLength;

        Offsets(String s, int bytes) {
            byteLength = bytes;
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
            require(offset >= 0 && offset <= byteLength);
            int index = utf16 == null ? offset : utf16[offset];
            require(index >= 0);
            return index;
        }

        Range range(ByteBuffer b) {
            int start = b.getInt();
            int end = b.getInt();
            require(start <= end);
            return new Range(index(start), index(end));
        }
    }

    static final class Native {
        static void load() { /* Trigger class initialization before FFM lookup. */ }
        static {
            System.loadLibrary("graaljs_typescript");
            verifyAbi(TsNativesFFM.ABI_FINGERPRINT);
        }

        static void verifyAbi(String fingerprint) {
            try (var arena = Arena.ofConfined()) {
                var bytes = arena.allocateFrom(fingerprint);
                if (TsNativesFFM.compatible(bytes, bytes.byteSize() - 1) != 1) {
                    throw new LinkageError("Myna ABI mismatch for graaljs_typescript");
                }
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new ExceptionInInitializerError(ex);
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
