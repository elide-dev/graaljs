package com.oracle.truffle.js.typescript;

/**
 * One confined, read-only view over the used portions of an Oxc bump allocator.
 * Addresses are opaque outside this reader. A load must fit in one region, even
 * when the allocator has added multiple chunks. Cooked strings can borrow the input source region.
 */
abstract class OxcMemory implements AutoCloseable {
    private final long[] starts;
    private final long[] sizes;
    private int current;

    OxcMemory(long[] starts, long[] sizes) {
        if (starts.length == 0 || starts.length != sizes.length || starts.length > 64) {
            throw malformed();
        }
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] <= 0 || sizes[i] <= 0 || sizes[i] > Long.MAX_VALUE - starts[i]) {
                throw malformed();
            }
        }
        this.starts = starts;
        this.sizes = sizes;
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
        int index = current;
        if (address >= starts[index] && address - starts[index] <= sizes[index] - size) {
            return index;
        }
        for (int i = 0; i < starts.length; i++) {
            if (address >= starts[i] && address - starts[i] <= sizes[i] - size) {
                current = i;
                return i;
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

    final long elements(long vec, int stride, int alignment) {
        int count = length(vec);
        // An empty Oxc Vec may carry a dangling sentinel.
        return count == 0 ? 0 : check(i64(vec + OxcLayout.Vec.ptr), (long) count * stride, alignment);
    }
}
