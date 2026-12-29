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
    public enum Candidate { NUMBER, STRING, BOOLEAN, BIGINT }

    public record Hint(Candidate candidate, String ownerKind, Range owner) {}

    public record Program(String javascript, List<TypeNode> types, boolean module) {
        public List<Hint> hints() {
            return TypeScript.hints(types);
        }
    }

    static List<Hint> hints(List<TypeNode> types) {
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
                case "TSBigIntKeyword" -> Candidate.BIGINT;
                default -> null;
            };
            if (candidate != null) {
                hints.add(new Hint(candidate, node.ownerKind, node.owner));
            }
        }
        return List.copyOf(hints);
    }

    /** Parse .d.ts, .d.mts or .d.cts syntax without loading dependencies or creating executable code. */
    public static List<TypeNode> declarations(String source) {
        return OxcParse.declarations(source);
    }

    public enum ReferenceKind { IMPORT, RE_EXPORT, IMPORT_EQUALS }

    /**
     * A top-level static module reference before unused bindings are removed. The specifier
     * is decoded. The literal range includes quotes and the statement range includes attributes.
     * Type-only means every binding is explicitly type-only, including inline type specifiers.
     */
    public record ModuleReference(ReferenceKind kind, String specifier, Range literal, Range statement, boolean typeOnly) {}

    /**
     * Detached Oxc facts in source order. Ranges index the original source in UTF-16 code units.
     * Comments include their delimiters. References exclude dynamic imports and ordinary calls.
     */
    public record Analysis(boolean module, List<TypeNode> types, List<ModuleReference> references, List<Range> comments) {
        public Analysis {
            // OxcTypes is already immutable. Keep its compact representation and lazy records.
            types = types instanceof OxcTypes ? types : List.copyOf(types);
            references = List.copyOf(references);
            comments = List.copyOf(comments);
        }
    }

    /** Parser diagnostic with a UTF-16 source position, or -1 for an unlocated error. */
    public static final class AnalysisException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final int offset;

        AnalysisException(String fileName, OxcDiagnostic diagnostic) {
            super(fileName + " " + diagnostic.message());
            offset = diagnostic.offset();
        }

        public int offset() {
            return offset;
        }
    }

    /**
     * Parse and check a source file with Oxc, without a polyglot context, module resolution,
     * translation to executable code, or evaluation. Only the file name selects the grammar.
     * Supports .ts, .mts, .cts, .tsx and .jsx. Use {@link #declarations} for declaration files.
     * Requires the native parser. Checks are limited to syntax and scope.
     *
     * @throws AnalysisException if Oxc rejects the source
     */
    public static Analysis analyze(String source, String fileName) {
        return OxcParse.analyze(source, fileName);
    }

    public static Program parse(String source, Mode mode, boolean module) {
        return OxcParse.strip(source, mode == Mode.TYPED, module, null);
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
        int bytes = validate(source);
        try (var arena = Arena.ofConfined()) {
            var storage = arena.allocate(OUTPUTS.byteSize() + bytes + 1L, OUTPUTS.byteAlignment());
            var data = storage.asSlice(0, OUTPUTS);
            var size = data.asSlice(ValueLayout.ADDRESS.byteSize(), ValueLayout.JAVA_LONG);
            var code = input(storage, OUTPUTS.byteSize(), source);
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
                try {
                    OxcBindings.current().free(output, length);
                } catch (Throwable ex) {
                    throw new IllegalStateException(ex);
                }
            }
        }
    }

    static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Malformed native TypeScript result");
        }
    }

    // Count UTF-8 bytes during validation, reserving one extra byte for setString's
    // terminator in the caller. Oxc consumes an explicit length, including embedded NULs.
    static int validate(String source) {
        long bytes = source.length();
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c >= 0x80) {
                if (Character.isSurrogate(c)) {
                    // UTF-8 encoding would silently replace an unpaired surrogate with '?'.
                    if (Character.charCount(source.codePointAt(i)) != 2) {
                        throw new IllegalArgumentException("Unpaired surrogate in TS source");
                    }
                    i++;
                }
                bytes += c < 0x800 ? 1 : 2;
            }
        }
        return Math.toIntExact(bytes);
    }

    static MemorySegment input(MemorySegment storage, long offset, String source) {
        var code = storage.asSlice(offset);
        code.setString(0, source);
        return code.asReadOnly();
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
    }

    static final class Native {
        static final OxcBindings BINDINGS = OxcBindings.load();

        static void load() { /* Trigger class initialization before FFM lookup. */ }
        static {
            verifyAbi(TsNativesFFM.ABI_FINGERPRINT);
        }

        static void verifyAbi(String fingerprint) {
            BINDINGS.verifyAbi(fingerprint);
        }
    }
}
