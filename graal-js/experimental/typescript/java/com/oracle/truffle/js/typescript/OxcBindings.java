package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;

import org.graalvm.nativeimage.ImageSingletons;

/** Select Myna bindings once per host. Both use the same descriptor layout and parse lifetime. */
class OxcBindings {
    static OxcBindings load() {
        if (ImageSingletons.contains(OxcBindings.class)) {
            return ImageSingletons.lookup(OxcBindings.class);
        }
        // A host can link the crate into an already loaded JNI library. Use the same lookup
        // as Myna and verify the ABI before issuing any data-bearing call in either case.
        if (SymbolLookup.loaderLookup().find("graaljs_ts_compatible").isEmpty()) {
            System.loadLibrary("graaljs_typescript");
        }
        return new OxcBindings();
    }

    int compatible(MemorySegment bytes, long length) throws Throwable {
        return TsNativesFFM.compatible(bytes, length);
    }

    int open(MemorySegment code, long length, int flags, MemorySegment workspace, MemorySegment handle, MemorySegment view) throws Throwable {
        return TsNativesFFM.open(code, length, flags, workspace, handle, view);
    }

    OxcMemory borrow(MemorySegment view, Arena scope) {
        return SegmentOxcMemory.borrow(view, scope);
    }

    MemorySegment park(MemorySegment handle) throws Throwable {
        return TsNativesFFM.park(handle);
    }

    void dispose(MemorySegment workspace) throws Throwable {
        TsNativesFFM.dispose(workspace);
    }

    void release(MemorySegment handle) throws Throwable {
        TsNativesFFM.release(handle);
    }

    int config(MemorySegment code, long length, MemorySegment data, MemorySegment size) throws Throwable {
        return TsNativesFFM.config(code, length, data, size);
    }

    void free(MemorySegment data, long length) throws Throwable {
        TsNativesFFM.free(data, length);
    }
}
