package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.source.Source;

/** The only JVM entry to a borrowed Oxc parse. All results detach before release. */
final class OxcParse {
    private static final int STRIP = 16;
    private static final int TYPED = 32;
    private static final int DECLARATIONS = 128;
    private static final long HEADER_BYTES = ADDRESS.byteSize() + OxcView_LAYOUT.byteSize();

    private OxcParse() {}

    @FunctionalInterface
    interface Reader<T extends @Nullable Object> {
        T read(Arena scope, int bytes, MemorySegment code, MemorySegment view) throws Throwable;
    }

    static <T extends @Nullable Object> T read(String source, int flags, Reader<T> reader) {
        return read(source, flags, null, reader);
    }

    static <T extends @Nullable Object> T read(String source, int flags, @Nullable OxcWorkspace pool, Reader<T> reader) {
        int bytes = TypeScript.validate(source);
        var bindings = OxcBindings.current();
        try (var scope = Arena.ofConfined()) {
            // A single native allocation holds the handle, descriptor and UTF-8 bytes.
            // Keep the source slice disjoint and read-only for the entire parse lease.
            var storage = scope.allocate(HEADER_BYTES + bytes + 1L, ADDRESS.byteAlignment());
            var code = TypeScript.input(storage, HEADER_BYTES, source);
            var outputs = storage.asSlice(0, ADDRESS);
            var view = storage.asSlice(ADDRESS.byteSize(), OxcView_LAYOUT);
            var workspace = pool == null ? MemorySegment.NULL : pool.take();
            int status = bindings.open(code, bytes, flags, workspace, outputs, view);
            if (status == -1 && (flags & OxcProgram.JSX) != 0) {
                throw new LinkageError("Oxc rejected the JavaScript JSX grammar. Link the matching graaljs-typescript crate.");
            }
            var handle = outputs.get(ADDRESS, 0);
            if (status != 0 || handle.address() == 0) {
                throw new IllegalStateException("Oxc open failed " + status);
            }
            OxcWorkspace reusablePool = null;
            try {
                checkLayout(view);
                if (pool != null && !pool.parsedDuringPreinit() && view.get(JAVA_INT, OxcView_reusable_OFFSET) == 1) {
                    reusablePool = pool;
                }
                return reader.read(scope, bytes, code, view);
            } finally {
                if (reusablePool != null) {
                    reusablePool.put(bindings.park(handle));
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

    static TypeScript.Program strip(String source, boolean typed, boolean module, @Nullable OxcWorkspace pool) {
        return read(source, (typed ? TYPED : STRIP) | (module ? 1 : 0), pool, (scope, bytes, code, view) -> {
            checkProjection(view, scope);
            int goal = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            require(goal == 0 || goal == 1);
            require(typed || OxcView_facts_count(view) == 0);
            require(OxcView_edits_count(view) <= bytes);
            return OxcStrip.decode(source, bytes, goal == 1, OxcView_edits(view, scope), facts(view, bytes, scope));
        });
    }

    private static @Nullable String diagnostic(MemorySegment view, Arena scope) {
        int status = view.get(JAVA_INT, OxcView_status_OFFSET);
        if (status == 0) {
            return null;
        }
        require(status == 1 || status == 2);
        long size = OxcView_diagnostic_count(view);
        require(size >= 0 && size <= Integer.MAX_VALUE);
        return size == 0 ? "Unsupported TypeScript syntax" : StandardCharsets.UTF_8.decode(OxcView_diagnostic(view, scope).asByteBuffer()).toString();
    }

    static TypeScript.Analysis analyze(String text, String fileName) {
        return read(text, OxcProgram.analysisFlags(fileName), (scope, bytes, code, view) -> {
            String detail = diagnostic(view, scope);
            if (detail != null) {
                throw new TypeScript.AnalysisException(fileName, OxcDiagnostic.decode(text, detail));
            }
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            int module = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            require(root != 0 && (module == 0 || module == 1));
            var offsets = new TypeScript.Offsets(text, bytes);
            try (var memory = OxcBindings.current().borrow(view, scope)) {
                var reader = new OxcAnalysis(memory, text, code, offsets);
                return reader.detach(root, module == 1, OxcTypes.detach(offsets, facts(view, bytes, scope)));
            }
        });
    }

    static OxcProgram program(Source input, String text, int flags, boolean commonJS, boolean verbatim, @Nullable OxcWorkspace pool) {
        return program(input, text, flags, commonJS, new OxcProgram.Options(verbatim, com.oracle.truffle.js.runtime.JSConfig.AnnexB, null, false), pool);
    }

    static OxcProgram program(Source input, String text, int flags, boolean commonJS, OxcProgram.Options options, @Nullable OxcWorkspace pool) {
        return read(text, flags, pool, (scope, bytes, code, view) -> {
            String detail = diagnostic(view, scope);
            if (detail != null) {
                throw TypeScriptSyntaxError.fromDiagnostic(input, detail);
            }
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            int module = view.get(JAVA_INT, OxcView_isModule_OFFSET);
            long count = OxcView_unused_count(view);
            require(root != 0 && (module == 0 || module == 1) && count >= 0 && count <= bytes && (count == 0 || module == 1 || !options.verbatim()));
            var unused = count == 0 ? MemorySegment.NULL : OxcView_unused(view, scope);
            var offsets = new TypeScript.Offsets(text, bytes);
            try (var memory = OxcBindings.current().borrow(view, scope)) {
                var names = pool == null ? new OxcNames() : pool.borrowNames();
                try {
                    var script = new OxcScript(input, text, offsets, memory, code, names, options);
                    long links = OxcView_links_count(view);
                    require(links >= 0 && links <= bytes);
                    if (links != 0) {
                        script.links = OxcView_links(view, scope);
                    }
                    return script.program(root, facts(view, bytes, scope), unused, module == 1, commonJS);
                } finally {
                    if (pool != null) {
                        pool.returnNames(names);
                    }
                }
            }
        });
    }
}
