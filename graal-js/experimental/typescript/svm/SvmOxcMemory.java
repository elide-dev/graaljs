package com.oracle.truffle.js.typescript;

import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import org.jspecify.annotations.Nullable;

/** Native Image reader. A borrow must end before the parse lease or source pin is released. */
final class SvmOxcMemory extends OxcMemory implements AutoCloseable {
    private @Nullable Thread owner = Thread.currentThread();

    private SvmOxcMemory(long base, long bytes) {
        super(base, bytes);
    }

    private SvmOxcMemory(long[] ranges) {
        super(ranges);
    }

    static SvmOxcMemory borrow(TsNatives.OxcView view) {
        long count = view.regionCount();
        long address = view.regions().rawValue();
        if (view.layoutId() != OxcLayout.LAYOUT_ID || view.status() != 0 || count < 1 || count > 64 ||
                        address <= 0 || address % TsNatives.OxcRegion.ALIGNMENT != 0 || address > Long.MAX_VALUE - count * TsNatives.OxcRegion.SIZE) {
            throw new IllegalStateException("Invalid Oxc arena descriptor");
        }
        SvmOxcMemory memory;
        if (count == 1) {
            var region = TsNatives.OxcView_regionsAt(view, 0);
            memory = new SvmOxcMemory(region.base().rawValue(), region.bytes());
        } else {
            var ranges = new long[2 * (int) count];
            for (int i = 0; i < count; i++) {
                var region = TsNatives.OxcView_regionsAt(view, i);
                ranges[2 * i] = region.base().rawValue();
                ranges[2 * i + 1] = region.bytes();
            }
            memory = new SvmOxcMemory(ranges);
        }
        memory.check(view.root().rawValue(), OxcLayout.Program.SIZE, OxcLayout.Program.ALIGN);
        return memory;
    }

    private Pointer pointer(long address, int width) {
        if (owner != Thread.currentThread()) {
            throw new IllegalStateException("Expired or foreign Oxc borrow");
        }
        return WordFactory.pointer(check(address, width, width));
    }

    @Override
    int u8(long address) {
        return Byte.toUnsignedInt(pointer(address, 1).readByte(0));
    }

    @Override
    int i32(long address) {
        return pointer(address, Integer.BYTES).readInt(0);
    }

    @Override
    long i64(long address) {
        return pointer(address, Long.BYTES).readLong(0);
    }

    @Override
    double f64(long address) {
        return pointer(address, Double.BYTES).readDouble(0);
    }

    @Override
    public void close() {
        owner = null;
    }
}
