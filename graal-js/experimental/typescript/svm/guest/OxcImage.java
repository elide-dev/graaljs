package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.word.WordFactory;

/** Resolve Myna's C imports at image link time. No runtime symbol lookup or downcall handles. */
public final class OxcImage extends OxcBindings {
    public static final class Register implements Feature {
        @Override
        public void afterRegistration(AfterRegistrationAccess access) {
            ImageSingletons.add(OxcBindings.class, new OxcImage());
        }
    }

    // OxcParse owns the confined native segments and releases the lease before closing them.
    // Their addresses stay stable even when the guest's virtual thread is suspended.
    @Override
    int compatible(MemorySegment bytes, long length) {
        return TsNatives.compatible(WordFactory.pointer(bytes.address()), length);
    }

    @Override
    int open(MemorySegment code, long length, int flags, MemorySegment workspace, MemorySegment handle, MemorySegment view) {
        return TsNatives.open(WordFactory.pointer(code.address()), length, flags, WordFactory.pointer(workspace.address()),
                        WordFactory.pointer(handle.address()), WordFactory.pointer(view.address()));
    }

    @Override
    OxcMemory borrow(MemorySegment view, Arena scope) {
        return SvmOxcMemory.borrow(WordFactory.pointer(view.address()));
    }

    @Override
    MemorySegment park(MemorySegment handle) {
        return MemorySegment.ofAddress(TsNatives.park(WordFactory.pointer(handle.address())).rawValue());
    }

    @Override
    void dispose(MemorySegment workspace) {
        TsNatives.dispose(WordFactory.pointer(workspace.address()));
    }

    @Override
    void release(MemorySegment handle) {
        TsNatives.release(WordFactory.pointer(handle.address()));
    }

    @Override
    int config(MemorySegment code, long length, MemorySegment data, MemorySegment size) {
        return TsNatives.config(WordFactory.pointer(code.address()), length, WordFactory.pointer(data.address()), WordFactory.pointer(size.address()));
    }

    @Override
    TsConfigSnapshot borrowConfig(MemorySegment data, long length, Arena scope) {
        return TsConfigNativeSnapshot.fromPointer(WordFactory.pointer(data.address()), length);
    }

    @Override
    void free(MemorySegment data, long length) {
        TsNatives.free(WordFactory.pointer(data.address()), length);
    }
}
