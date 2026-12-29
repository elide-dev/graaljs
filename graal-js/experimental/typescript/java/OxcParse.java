package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

import com.oracle.truffle.api.source.Source;

/** The only JVM entry to a borrowed Oxc parse. All results detach before release. */
final class OxcParse {
    private static final int STRIP = 16;
    private static final int TYPED = 32;

    private OxcParse() {}

    @FunctionalInterface
    interface Reader<T> {
        T read(Arena scope, int bytes, MemorySegment handle, MemorySegment view) throws Throwable;
    }

    static <T> T read(String source, int flags, Reader<T> reader) {
        TypeScript.validate(source);
        TypeScript.Native.load();
        try (var scope = Arena.ofConfined()) {
            // The generated owning factory copies its held buffer. This caller
            // already owns the UTF-8 storage until after the native destructor.
            var code = scope.allocateFrom(source).asReadOnly();
            int bytes = Math.toIntExact(code.byteSize() - 1);
            var outputs = scope.allocate(ADDRESS.byteSize() + OxcView_LAYOUT.byteSize(), ADDRESS.byteAlignment());
            var view = outputs.asSlice(ADDRESS.byteSize(), OxcView_LAYOUT);
            int status = TsNativesFFM.open(code, bytes, flags, outputs, view);
            var handle = outputs.get(ADDRESS, 0);
            if (status != 0 || handle.address() == 0) {
                throw new IllegalStateException("Oxc open failed " + status);
            }
            try {
                checkLayout(view);
                return reader.read(scope, bytes, handle, view);
            } finally {
                release(handle);
            }
        } catch (RuntimeException | Error ex) {
            throw ex;
        } catch (Throwable ex) {
            throw new IllegalStateException(ex);
        }
    }

    static void checkLayout(MemorySegment view) {
        if (view.get(JAVA_LONG, OxcView_layoutId_OFFSET) != OxcLayout.LAYOUT_ID) {
            throw new LinkageError("Oxc AST layout mismatch");
        }
    }

    private static MemorySegment facts(MemorySegment view, int bytes, Arena scope) {
        require(OxcView_facts_count(view) <= 4L * bytes);
        return OxcView_facts_count(view) == 0 ? MemorySegment.NULL : OxcView_facts(view, scope);
    }

    static TypeScript.Program strip(String source, boolean typed, boolean module) {
        return read(source, (typed ? TYPED : STRIP) | (module ? 1 : 0), (scope, bytes, handle, view) -> {
            int status = view.get(JAVA_INT, OxcView_status_OFFSET);
            if (status != 0) {
                require(status == 1 && OxcView_diagnostic_count(view) > 0 && OxcView_diagnostic_count(view) <= Integer.MAX_VALUE);
                throw new IllegalArgumentException(StandardCharsets.UTF_8.decode(OxcView_diagnostic(view, scope).asByteBuffer()).toString());
            }
            int goal = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            require(goal == 0 || goal == 1);
            require(typed || OxcView_facts_count(view) == 0);
            require(OxcView_edits_count(view) <= bytes);
            return OxcStrip.decode(source, bytes, goal == 1, OxcView_edits(view, scope), facts(view, bytes, scope));
        });
    }

    static DirectIR direct(Source input, String text, int flags, boolean commonJS, boolean verbatim) {
        return read(text, flags, (scope, bytes, handle, view) -> {
            checkStatus(input, view);
            var offsets = new TypeScript.Offsets(text, bytes);
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            if (root != 0) {
                require(!commonJS && OxcView_records_count(view) == 0);
                var memory = SegmentOxcMemory.borrow(view, scope);
                var script = OxcScript.translate(input, text, offsets, memory, root, facts(view, bytes, scope), verbatim);
                if (script != null) {
                    return script;
                }
                // Compatibility is only for unsupported syntax. Malformed
                // storage, guest errors and ABI mismatches always propagate.
                require(project(handle, view) == 0);
                checkLayout(view);
                checkStatus(input, view);
            }
            require(OxcView_records_count(view) <= 1 + 2L * bytes);
            return new IRDecoder(input, text, offsets, OxcView_records(view, scope)).program(commonJS, verbatim);
        });
    }

    private static void checkStatus(Source input, MemorySegment view) {
        int status = view.get(JAVA_INT, OxcView_status_OFFSET);
        if (status != 0) {
            require(status == 1 || status == 2);
            throw new TypeScriptSyntaxError(input.getName() + (status == 1 ? " invalid TypeScript" : " unsupported direct IR syntax"));
        }
    }
}
