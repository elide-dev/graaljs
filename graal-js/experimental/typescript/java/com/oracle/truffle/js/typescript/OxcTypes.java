package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

import com.oracle.js.parser.ir.TypeHint;
import com.oracle.truffle.js.typescript.OxcLayout.TSType;
import com.oracle.truffle.js.typescript.OxcLayout.TSTypeAnnotation;
import com.oracle.truffle.js.typescript.TypeScript.Offsets;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/**
 * Detached Oxc metadata. Validate eagerly while the arena is live. Retain a single primitive
 * array per source and only construct Java records when a consumer inspects a type.
 */
final class OxcTypes extends AbstractList<TypeNode> implements RandomAccess {
    private static final int STRIDE = Math.toIntExact(OxcFact_LAYOUT.byteSize() / Integer.BYTES);
    private static final int START = (int) OxcFact_start_OFFSET / Integer.BYTES;
    private static final int END = (int) OxcFact_finish_OFFSET / Integer.BYTES;
    private static final int OWNER_START = (int) OxcFact_ownerStart_OFFSET / Integer.BYTES;
    private static final int OWNER_END = (int) OxcFact_ownerFinish_OFFSET / Integer.BYTES;
    private static final int PARENT = (int) OxcFact_parent_OFFSET / Integer.BYTES;
    private static final int KIND = (int) OxcFact_kind_OFFSET / Integer.BYTES;
    private static final int OWNER_KIND = (int) OxcFact_ownerKind_OFFSET / Integer.BYTES;

    private final int[] data;

    private OxcTypes(int[] data) {
        this.data = data;
    }

    // Read just the direct annotation's discriminant while the arena is live. No type tree,
    // identifiers or native pointers need to escape into the compiled function.
    static TypeHint hint(OxcMemory memory, long field) {
        long annotation = memory.i64(field);
        if (annotation == 0) {
            return TypeHint.NONE;
        }
        memory.check(annotation, TSTypeAnnotation.SIZE, TSTypeAnnotation.ALIGN);
        return switch (memory.u8(annotation + TSTypeAnnotation.type_annotation)) {
            case TSType.TSNumberKeyword -> TypeHint.NUMBER;
            case TSType.TSStringKeyword -> TypeHint.STRING;
            case TSType.TSBooleanKeyword -> TypeHint.BOOLEAN;
            case TSType.TSBigIntKeyword -> TypeHint.BIGINT;
            default -> TypeHint.NONE;
        };
    }

    static List<TypeNode> detach(Offsets offsets, MemorySegment facts) {
        long bytes = facts.byteSize();
        if (bytes == 0) {
            return List.of();
        }
        require(bytes % OxcFact_LAYOUT.byteSize() == 0 && bytes / Integer.BYTES <= Integer.MAX_VALUE);
        var data = new int[(int) (bytes / Integer.BYTES)];
        MemorySegment.copy(facts, JAVA_INT, 0, data, 0, data.length);
        for (int i = 0; i < data.length; i += STRIDE) {
            int start = offsets.index(data[i + START]);
            int end = offsets.index(data[i + END]);
            int ownerStart = offsets.index(data[i + OWNER_START]);
            int ownerEnd = offsets.index(data[i + OWNER_END]);
            require(ownerStart <= start && start <= end && end <= ownerEnd);
            data[i + START] = start;
            data[i + END] = end;
            data[i + OWNER_START] = ownerStart;
            data[i + OWNER_END] = ownerEnd;
            OxcLayout.kind(data[i + KIND]);
            OxcLayout.kind(data[i + OWNER_KIND]);
            int parent = data[i + PARENT];
            if (parent != -1) {
                require(parent >= 0 && parent < i / STRIDE);
                int base = parent * STRIDE;
                require(data[base + OWNER_START] == ownerStart && data[base + OWNER_END] == ownerEnd && data[base + OWNER_KIND] == data[i + OWNER_KIND]);
            }
        }
        return new OxcTypes(data);
    }

    @Override
    public int size() {
        return data.length / STRIDE;
    }

    @Override
    public TypeNode get(int index) {
        int i = Objects.checkIndex(index, size()) * STRIDE;
        return new TypeNode(OxcLayout.kind(data[i + KIND]), new Range(data[i + START], data[i + END]),
                        OxcLayout.kind(data[i + OWNER_KIND]), new Range(data[i + OWNER_START], data[i + OWNER_END]), data[i + PARENT]);
    }
}
