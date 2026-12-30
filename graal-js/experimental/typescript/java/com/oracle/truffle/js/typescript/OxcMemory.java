package com.oracle.truffle.js.typescript;

import org.jspecify.annotations.Nullable;

/**
 * One confined, read-only view over the used portions of an Oxc bump allocator.
 * Addresses are opaque outside this reader. A load must fit in one region, even
 * when the allocator has added multiple chunks. Cooked strings can borrow the input source region.
 */
abstract class OxcMemory implements AutoCloseable {
    // Most parses use one bump chunk. Keep the active bounds inline and
    // allocate a directory only when Oxc has actually grown the arena.
    private long base;
    private long bytes;
    private int current;
    private final long @Nullable [] ranges;

    OxcMemory(long base, long bytes) {
        validate(base, bytes);
        this.base = base;
        this.bytes = bytes;
        this.ranges = null;
    }

    OxcMemory(long[] ranges) {
        if (ranges.length == 0 || (ranges.length & 1) != 0 || ranges.length > 128) {
            throw malformed();
        }
        for (int i = 0; i < ranges.length; i += 2) {
            validate(ranges[i], ranges[i + 1]);
        }
        this.base = ranges[0];
        this.bytes = ranges[1];
        this.ranges = ranges;
    }

    private static void validate(long start, long size) {
        if (start <= 0 || size <= 0 || size > Long.MAX_VALUE - start) {
            throw malformed();
        }
    }

    static IllegalStateException malformed() {
        return new IllegalStateException("Invalid Oxc AST memory access");
    }

    final long check(long address, long size, int alignment) {
        region(address, size, alignment);
        return address;
    }

    final int region(long address, long size, int alignment) {
        if (address <= 0 || size <= 0 || alignment <= 0 || (alignment & (alignment - 1)) != 0 || (address & (alignment - 1)) != 0) {
            throw malformed();
        }
        if (address >= base && address - base <= bytes - size) {
            return current;
        }
        return findRegion(address, size);
    }

    private int findRegion(long address, long size) {
        if (ranges != null) {
            for (int i = 0; i < ranges.length; i += 2) {
                if (address >= ranges[i] && address - ranges[i] <= ranges[i + 1] - size) {
                    base = ranges[i];
                    bytes = ranges[i + 1];
                    current = i / 2;
                    return current;
                }
            }
        }
        throw malformed();
    }

    @Override
    public void close() {
        // FFM segments expire with the owning arena. Raw Native Image reads override this.
    }

    abstract int u8(long address);
    abstract int i32(long address);
    abstract long i64(long address);
    abstract double f64(long address);

    final int length(long vec) {
        int n = i32(vec + OxcLayout.Vec.len);
        if (n < 0) {
            throw malformed();
        }
        return n;
    }

    /** Pass the checked length of this immutable vector so iteration only needs one length load. */
    final long elements(long vec, int count, int stride, int alignment) {
        assert count == length(vec);
        // An empty Oxc Vec may carry a dangling sentinel.
        return count == 0 ? 0 : check(i64(vec + OxcLayout.Vec.ptr), (long) count * stride, alignment);
    }
}
