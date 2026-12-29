package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/** One read-only FFM segment per used arena chunk, never one per AST node. */
final class SegmentOxcMemory extends OxcMemory {
    private final MemorySegment first;
    private final MemorySegment[] chunks;

    private SegmentOxcMemory(long[] starts, long[] sizes, Arena scope) {
        super(starts, sizes);
        first = chunk(starts[0], sizes[0], scope);
        if (starts.length == 1) {
            chunks = null;
        } else {
            chunks = new MemorySegment[starts.length];
            chunks[0] = first;
            for (int i = 1; i < starts.length; i++) {
                chunks[i] = chunk(starts[i], sizes[i], scope);
            }
        }
    }

    private static MemorySegment chunk(long base, long size, Arena scope) {
        return MemorySegment.ofAddress(base).reinterpret(size, scope, null).asReadOnly();
    }

    static SegmentOxcMemory borrow(MemorySegment view, Arena scope) {
        long count = OxcView_regions_count(view);
        if (count < 1 || count > 64) {
            throw malformed();
        }
        var regions = OxcView_regions(view, scope);
        var starts = new long[(int) count];
        var sizes = new long[(int) count];
        for (int i = 0; i < count; i++) {
            long offset = i * OxcRegion_LAYOUT.byteSize();
            starts[i] = regions.get(JAVA_LONG, offset + OxcRegion_base_OFFSET);
            sizes[i] = regions.get(JAVA_LONG, offset + OxcRegion_bytes_OFFSET);
        }
        return new SegmentOxcMemory(starts, sizes, scope);
    }

    // FFM checks extent, alignment and lifetime on each load. In the
    // single-chunk case it can do all three without a directory lookup.
    private MemorySegment chunk(long address, int width) {
        return chunks == null ? first : chunks[region(address, width, width)];
    }

    @Override
    int u8(long address) {
        var chunk = chunk(address, 1);
        return Byte.toUnsignedInt(chunk.get(JAVA_BYTE, address - chunk.address()));
    }

    @Override
    int i32(long address) {
        var chunk = chunk(address, 4);
        return chunk.get(JAVA_INT, address - chunk.address());
    }

    @Override
    long i64(long address) {
        var chunk = chunk(address, 8);
        return chunk.get(JAVA_LONG, address - chunk.address());
    }

    @Override
    double f64(long address) {
        var chunk = chunk(address, 8);
        return chunk.get(JAVA_DOUBLE, address - chunk.address());
    }
}
