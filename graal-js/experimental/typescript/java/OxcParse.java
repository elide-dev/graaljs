package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.oracle.truffle.api.source.Source;

/** The only JVM entry to a borrowed Oxc parse. All results detach before release. */
final class OxcParse {
    private static final int STRIP = 16;
    private static final int TYPED = 32;
    private static final int DECLARATIONS = 128;
    private static final long HEADER_BYTES = ADDRESS.byteSize() + OxcView_LAYOUT.byteSize();

    private OxcParse() {}

    @FunctionalInterface
    interface Reader<T> {
        T read(Arena scope, int bytes, MemorySegment code, MemorySegment view) throws Throwable;
    }

    static <T> T read(String source, int flags, Reader<T> reader) {
        return read(source, flags, null, reader);
    }

    static <T> T read(String source, int flags, OxcWorkspace pool, Reader<T> reader) {
        int bytes = TypeScript.validate(source);
        var bindings = TypeScript.Native.BINDINGS;
        try (var scope = Arena.ofConfined()) {
            // A single native allocation holds the handle, descriptor and UTF-8 bytes.
            // Keep the source slice disjoint and read-only for the entire parse lease.
            var storage = scope.allocate(HEADER_BYTES + bytes + 1L, ADDRESS.byteAlignment());
            var code = TypeScript.input(storage, HEADER_BYTES, source);
            var outputs = storage.asSlice(0, ADDRESS);
            var view = storage.asSlice(ADDRESS.byteSize(), OxcView_LAYOUT);
            var workspace = pool == null ? MemorySegment.NULL : pool.take();
            int status = bindings.open(code, bytes, flags, workspace, outputs, view);
            var handle = outputs.get(ADDRESS, 0);
            if (status != 0 || handle.address() == 0) {
                throw new IllegalStateException("Oxc open failed " + status);
            }
            boolean reuse = false;
            try {
                checkLayout(view);
                reuse = pool != null && view.get(JAVA_INT, OxcView_reusable_OFFSET) == 1;
                return reader.read(scope, bytes, code, view);
            } finally {
                if (reuse) {
                    pool.put(bindings.park(handle));
                } else {
                    bindings.release(handle);
                }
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

    static List<TypeScript.TypeNode> declarations(String source) {
        return read(source, DECLARATIONS, (scope, bytes, code, view) -> {
            checkProjection(view, scope);
            require(view.get(JAVA_LONG, OxcView_root_OFFSET) == 0 && OxcView_edits_count(view) == 0);
            return OxcTypes.detach(new TypeScript.Offsets(source, bytes), facts(view, bytes, scope));
        });
    }

    private static void checkProjection(MemorySegment view, Arena scope) {
        int status = view.get(JAVA_INT, OxcView_status_OFFSET);
        if (status != 0) {
            require(status == 1 && OxcView_diagnostic_count(view) > 0 && OxcView_diagnostic_count(view) <= Integer.MAX_VALUE);
            throw new IllegalArgumentException(StandardCharsets.UTF_8.decode(OxcView_diagnostic(view, scope).asByteBuffer()).toString());
        }
    }

    static TypeScript.Program strip(String source, boolean typed, boolean module, OxcWorkspace pool) {
        return read(source, (typed ? TYPED : STRIP) | (module ? 1 : 0), pool, (scope, bytes, code, view) -> {
            checkProjection(view, scope);
            int goal = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            require(goal == 0 || goal == 1);
            require(typed || OxcView_facts_count(view) == 0);
            require(OxcView_edits_count(view) <= bytes);
            return OxcStrip.decode(source, bytes, goal == 1, OxcView_edits(view, scope), facts(view, bytes, scope));
        });
    }

    static OxcProgram program(Source input, String text, int flags, boolean commonJS, boolean verbatim, OxcWorkspace pool) {
        return program(input, text, flags, commonJS, verbatim, com.oracle.truffle.js.runtime.JSConfig.AnnexB, pool, null);
    }

    static OxcProgram program(Source input, String text, int flags, boolean commonJS, boolean verbatim, boolean annexB, OxcWorkspace pool, String jsxImportSource) {
        return read(text, flags, pool, (scope, bytes, code, view) -> {
            int status = view.get(JAVA_INT, OxcView_status_OFFSET);
            if (status != 0) {
                require(status == 1 || status == 2);
                long size = OxcView_diagnostic_count(view);
                require(size >= 0 && size <= Integer.MAX_VALUE);
                String detail = size == 0 ? "Unsupported TypeScript syntax" : StandardCharsets.UTF_8.decode(OxcView_diagnostic(view, scope).asByteBuffer()).toString();
                throw new TypeScriptSyntaxError(input.getName() + " " + detail);
            }
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            int module = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            long count = OxcView_unused_count(view);
            require(root != 0 && (module == 0 || module == 1) && count >= 0 && count <= bytes && (count == 0 || module == 1 || !verbatim));
            var unused = count == 0 ? MemorySegment.NULL : OxcView_unused(view, scope);
            var offsets = new TypeScript.Offsets(text, bytes);
            try (var memory = TypeScript.Native.BINDINGS.borrow(view, scope)) {
                var names = pool == null ? new OxcNames() : pool.borrowNames();
                try {
                    var script = new OxcScript(input, text, offsets, memory, code, names, annexB);
                    script.jsxImportSource = jsxImportSource;
                    long links = OxcView_links_count(view);
                    require(links >= 0 && links <= bytes);
                    if (links != 0) {
                        script.links = OxcView_links(view, scope);
                    }
                    return script.program(root, facts(view, bytes, scope), unused, module == 1, commonJS, verbatim);
                } finally {
                    if (pool != null) {
                        pool.returnNames(names);
                    }
                }
            }
        });
    }
}
