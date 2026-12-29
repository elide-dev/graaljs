package com.oracle.truffle.js.typescript;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;

/** Select Myna bindings once per host. Both use the same descriptor layout and parse lifetime. */
class OxcBindings {
    static OxcBindings current() {
        // C entry points from the linked archive exist only in the resulting executable.
        // Isolate builder-side FFM lookups from the runtime-initialized ABI check and bindings.
        return ImageInfo.inImageBuildtimeCode() ? Hosted.BINDINGS : TypeScript.Native.BINDINGS;
    }

    private static final class Hosted {
        static final OxcBindings BINDINGS = loadLibrary();

        static {
            BINDINGS.verifyAbi(TsNativesFFM.ABI_FINGERPRINT);
        }
    }

    static OxcBindings load() {
        return ImageSingletons.contains(OxcBindings.class) ? ImageSingletons.lookup(OxcBindings.class) : loadLibrary();
    }

    private static OxcBindings loadLibrary() {
        // A host can link the crate into an already loaded JNI library. Use the same lookup
        // as Myna and verify the ABI before issuing any data-bearing call in either case.
        if (SymbolLookup.loaderLookup().find("graaljs_ts_compatible").isEmpty()) {
            System.loadLibrary("graaljs_typescript");
        }
        return new OxcBindings();
    }

    final void verifyAbi(String fingerprint) {
        try (var arena = Arena.ofConfined()) {
            var bytes = arena.allocateFrom(fingerprint);
            if (compatible(bytes, bytes.byteSize() - 1) != 1) {
                throw new LinkageError("Myna ABI mismatch for graaljs_typescript");
            }
        } catch (RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new ExceptionInInitializerError(ex);
        }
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

    TsConfigSnapshot borrowConfig(MemorySegment data, long length, Arena scope) {
        return TsConfigSnapshot.fromSegment(data, length, scope);
    }

    void free(MemorySegment data, long length) throws Throwable {
        TsNativesFFM.free(data, length);
    }
}
