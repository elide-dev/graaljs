package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.BoundaryTest.rejects;
import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.Executors;

import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.source.Source;

/** Exercise the native AST, descriptors and lifetime independently of GraalJS execution. */
final class OxcArenaTest {
    private static void check(boolean ok, Object detail) {
        if (!ok) {
            throw new AssertionError(detail);
        }
    }

    private static void descriptors() {
        try (var scope = Arena.ofConfined()) {
            var view = scope.allocate(OxcView_LAYOUT);
            view.set(JAVA_LONG, OxcView_layoutId_OFFSET, OxcLayout.LAYOUT_ID ^ 1);
            rejects(LinkageError.class, () -> OxcParse.checkLayout(view));
            view.set(JAVA_LONG, OxcView_unusedCount_OFFSET, -1);
            rejects(IndexOutOfBoundsException.class, () -> OxcView_unused(view, scope));
            view.set(JAVA_LONG, OxcView_editCount_OFFSET, -1);
            view.set(JAVA_LONG, OxcView_factCount_OFFSET, Long.MAX_VALUE);
            rejects(IndexOutOfBoundsException.class, () -> OxcView_edits(view, scope));
            rejects(IndexOutOfBoundsException.class, () -> OxcView_facts(view, scope));
            check(OxcView_links(view, scope).byteSize() == 0, "empty namespace links");
            view.set(JAVA_LONG, OxcView_linkCount_OFFSET, 1);
            rejects(IndexOutOfBoundsException.class, () -> OxcView_links(view, scope)); // Null table.
            var link = scope.allocate(OxcLink_LAYOUT);
            view.set(ADDRESS, OxcView_links_OFFSET, link.asSlice(1));
            rejects(IndexOutOfBoundsException.class, () -> OxcView_links(view, scope));
            view.set(ADDRESS, OxcView_links_OFFSET, link);
            var links = OxcView_links(view, scope);
            check(links.isReadOnly() && links.byteSize() == link.byteSize(), "borrowed namespace links");
            rejects(IndexOutOfBoundsException.class, () -> OxcView_links_at(links, 1));
            for (long count : new long[]{-1, Long.MAX_VALUE}) {
                view.set(JAVA_LONG, OxcView_linkCount_OFFSET, count);
                rejects(IndexOutOfBoundsException.class, () -> OxcView_links(view, scope));
            }
            for (long count : new long[]{0, -1, 65}) {
                view.set(JAVA_LONG, OxcView_regionCount_OFFSET, count);
                rejects(IllegalStateException.class, () -> SegmentOxcMemory.borrow(view, scope));
            }
            var table = scope.allocate(OxcRegion_LAYOUT, 2);
            view.set(JAVA_LONG, OxcView_regionCount_OFFSET, 2);
            rejects(IndexOutOfBoundsException.class, () -> SegmentOxcMemory.borrow(view, scope)); // Null table.
            view.set(ADDRESS, OxcView_regions_OFFSET, table.asSlice(1));
            rejects(IndexOutOfBoundsException.class, () -> SegmentOxcMemory.borrow(view, scope));
            view.set(ADDRESS, OxcView_regions_OFFSET, table);

            // Two adjacent chunks. A single load cannot span the boundary.
            var data = scope.allocate(48, 8);
            var second = table.asSlice(OxcRegion_LAYOUT.byteSize());
            second.set(ADDRESS, OxcRegion_base_OFFSET, data.asSlice(24));
            second.set(JAVA_LONG, OxcRegion_bytes_OFFSET, 24);
            table.set(JAVA_LONG, OxcRegion_bytes_OFFSET, 24);
            rejects(IllegalStateException.class, () -> SegmentOxcMemory.borrow(view, scope)); // Missing base.
            table.set(ADDRESS, OxcRegion_base_OFFSET, data);
            for (long size : new long[]{0, -1, Long.MAX_VALUE}) {
                table.set(JAVA_LONG, OxcRegion_bytes_OFFSET, size);
                rejects(IllegalStateException.class, () -> SegmentOxcMemory.borrow(view, scope));
            }
            table.set(JAVA_LONG, OxcRegion_bytes_OFFSET, 24);
            var memory = SegmentOxcMemory.borrow(view, scope);
            long base = data.address();
            data.set(JAVA_DOUBLE, 24, 42.5);
            check(memory.f64(base + 24) == 42.5, "second chunk");
            rejects(IllegalStateException.class, () -> memory.i32(base + 1));
            rejects(IllegalStateException.class, () -> memory.u8(base - 1));
            rejects(IllegalStateException.class, () -> memory.u8(base + data.byteSize()));
            rejects(IllegalStateException.class, () -> memory.check(base + 16, 16, 8));
            rejects(IllegalStateException.class, () -> memory.check(base, Long.MAX_VALUE, 8));
            rejects(IllegalStateException.class, () -> memory.check(base, 8, 3));
            data.set(JAVA_LONG, OxcLayout.Vec.ptr, 1); // Empty Vec with a dangling sentinel.
            check(memory.elements(base, memory.length(base), 8, 8) == 0, "empty Vec");
            data.set(JAVA_INT, OxcLayout.Vec.len, -1);
            rejects(IllegalStateException.class, () -> memory.length(base));
            data.set(JAVA_LONG, OxcLayout.Vec.ptr, base + 24);
            data.set(JAVA_INT, OxcLayout.Vec.len, 3);
            check(memory.elements(base, memory.length(base), 8, 8) == base + 24, "Vec ending at the region boundary");
            data.set(JAVA_INT, OxcLayout.Vec.len, 4);
            rejects(IllegalStateException.class, () -> memory.elements(base, memory.length(base), 8, 8));
            data.set(JAVA_INT, OxcLayout.Vec.len, Integer.MAX_VALUE);
            rejects(IllegalStateException.class, () -> memory.elements(base, memory.length(base), 8, 8));
        }
    }

    private static void cookedValues() {
        // A JSStr can point into the pinned input or a used chunk. It must never straddle either.
        try (var scope = Arena.ofConfined()) {
            String text = "πzero";
            var input = Source.newBuilder("ts", text, "string.ts").build();
            var code = scope.allocateFrom(text);
            var view = scope.allocate(OxcView_LAYOUT);
            var data = scope.allocate(24, 8);
            var region = scope.allocate(OxcRegion_LAYOUT);
            region.set(ADDRESS, OxcRegion_base_OFFSET, data);
            region.set(JAVA_LONG, OxcRegion_bytes_OFFSET, data.byteSize());
            view.set(JAVA_LONG, OxcView_regionCount_OFFSET, 1);
            view.set(ADDRESS, OxcView_regions_OFFSET, region);
            var memory = SegmentOxcMemory.borrow(view, scope);
            var script = new OxcScript(input, text, new TypeScript.Offsets(text, 6), memory, code);
            long base = data.address();
            data.set(ADDRESS, OxcLayout.JSStr.ptr, code);
            data.set(JAVA_INT, OxcLayout.JSStr.len, 2);
            check(OxcLiterals.cooked(script, base, 1).toJavaStringUncached().equals("π"), "borrowed UTF-8");
            data.set(JAVA_INT, OxcLayout.JSStr.len, 1);
            rejects(IllegalStateException.class, () -> OxcLiterals.cooked(script, base, 1));
            data.set(JAVA_INT, OxcLayout.JSStr.len, 7); // Excludes the NUL terminator.
            rejects(IllegalStateException.class, () -> OxcLiterals.cooked(script, base, 7));
            data.set(ADDRESS, OxcLayout.JSStr.ptr, data.asSlice(16));
            for (int[] bytes : new int[][]{{0xc1, 0xbf}, {0xed, 0xa0, 0x80}, {0xe1}, {0xf4, 0x90, 0x80, 0x80}, {0xc2, 0}}) {
                data.set(JAVA_INT, OxcLayout.JSStr.len, bytes.length);
                for (int i = 0; i < bytes.length; i++) {
                    data.set(JAVA_BYTE, 16 + i, (byte) bytes[i]);
                }
                rejects(IllegalStateException.class, () -> OxcLiterals.cooked(script, base, 4));
            }
            data.set(JAVA_INT, OxcLayout.JSStr.len, 9);
            rejects(IllegalStateException.class, () -> OxcLiterals.cooked(script, base, 9));
        }
    }

    private static void detachedTypes() {
        String text = "const π: number = 42;";
        var detached = OxcParse.read(text, 0, (scope, bytes, code, view) -> {
            var memory = SegmentOxcMemory.borrow(view, scope);
            var offsets = new TypeScript.Offsets(text, bytes);
            var source = Source.newBuilder("ts", text, "detached.ts").build();
            var script = new OxcScript(source, text, offsets, memory, code);
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            var facts = OxcView_facts(view, scope);
            rejects(IllegalStateException.class, () -> script.program(root + 1, facts, MemorySegment.NULL, false, false, false));
            rejects(IllegalStateException.class, () -> script.program(code.address(), facts, MemorySegment.NULL, false, false, false));
            var copy = scope.allocate(facts.byteSize(), 4);
            copy.copyFrom(facts);
            var types = OxcTypes.detach(offsets, copy);
            copy.fill((byte) 0xff);
            return types;
        });
        check(detached.get(1).span().text(text).equals("number") && detached.get(1).parent() == 0, detached);
        rejects(IndexOutOfBoundsException.class, () -> detached.get(-1));
        rejects(IndexOutOfBoundsException.class, () -> detached.get(detached.size()));
        rejects(UnsupportedOperationException.class, () -> detached.set(0, detached.get(1)));
    }

    private static void lifetime(boolean fail) {
        var reads = new Runnable[2];
        Runnable parse = () -> OxcParse.read("const x: number = 42", 0, (scope, bytes, code, view) -> {
            var memory = SegmentOxcMemory.borrow(view, scope);
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            var facts = OxcView_facts(view, scope);
            check(facts.isReadOnly() && facts.byteSize() > 0, "read-only facts");
            reads[0] = () -> memory.u8(root);
            reads[1] = () -> facts.get(JAVA_INT, OxcFact_kind_OFFSET);
            try (var worker = Executors.newSingleThreadExecutor()) {
                for (var read : reads) {
                    read.run();
                    worker.submit(() -> rejects(WrongThreadException.class, read)).get();
                }
            }
            if (fail) {
                throw new IllegalArgumentException("reader failed");
            }
            return null;
        });
        if (fail) {
            rejects(IllegalArgumentException.class, parse);
        } else {
            parse.run();
        }
        for (var read : reads) {
            rejects(IllegalStateException.class, read);
        }
    }

    private static void checkIdle(OxcWorkspace pool, boolean expected) {
        var idle = pool.take();
        boolean present = !idle.equals(MemorySegment.NULL);
        if (present) {
            // Return ownership before asserting so that close() also works on a failing test.
            try {
                pool.put(idle);
            } catch (Throwable ex) {
                throw new AssertionError(ex);
            }
        }
        check(present == expected, "expected idle workspace " + expected);
    }

    private static MemorySegment smallParse(OxcWorkspace pool) {
        return OxcParse.read("const π: number = 42", 0, pool, (scope, bytes, code, view) -> {
            checkIdle(pool, false);
            check(view.get(JAVA_INT, OxcView_status_OFFSET) == 0 && view.get(JAVA_INT, OxcView_reusable_OFFSET) == 1, "small parse");
            check(OxcView_facts_count(view) == 2, "type facts");
            return OxcView_facts(view, scope);
        });
    }

    private static void workspace() throws Exception {
        var pool = new OxcWorkspace();
        try (pool; var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = smallParse(pool);
            checkIdle(pool, true);
            var second = tasks.submit(() -> smallParse(pool)).get();
            checkIdle(pool, true);
            OxcParse.read("42; 43;", 0, pool, (scope, bytes, code, view) -> {
                // Reusing the native owner must never revive an earlier borrow.
                rejects(IllegalStateException.class, () -> first.get(JAVA_INT, OxcFact_kind_OFFSET));
                check(!second.scope().isAlive(), "virtual thread borrow remained live");
                var memory = SegmentOxcMemory.borrow(view, scope);
                long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
                OxcParse.read("1;", 0, pool, (innerScope, innerBytes, innerCode, innerView) -> {
                    long other = innerView.get(JAVA_LONG, OxcView_root_OFFSET);
                    check(other != root, "nested parse reused the active root");
                    check(SegmentOxcMemory.borrow(innerView, innerScope).length(other + OxcLayout.Program.body) == 1, "nested statements");
                    return null;
                });
                checkIdle(pool, true);
                check(memory.length(root + OxcLayout.Program.body) == 2, "outer statements changed");
                return null;
            });
            checkIdle(pool, true);
            rejects(IllegalArgumentException.class, () -> OxcParse.read("42;", 0, pool, (scope, bytes, code, view) -> {
                throw new IllegalArgumentException("failed reader");
            }));
            checkIdle(pool, true);
            smallParse(pool);
            // A large first allocation can leave the previous warm chunk completely empty.
            String large = "'" + "a".repeat(20_000) + "\\n';";
            OxcParse.read(large, 0, pool, (scope, bytes, code, view) -> {
                check(view.get(JAVA_INT, OxcView_status_OFFSET) == 0, "long cooked literal");
                var memory = SegmentOxcMemory.borrow(view, scope);
                memory.check(view.get(JAVA_LONG, OxcView_root_OFFSET), OxcLayout.Program.SIZE, OxcLayout.Program.ALIGN);
                return null;
            });
            OxcParse.read("x;".repeat(4096), 0, pool, (scope, bytes, code, view) -> {
                check(view.get(JAVA_INT, OxcView_status_OFFSET) == 0 && view.get(JAVA_INT, OxcView_reusable_OFFSET) == 0, "oversized arena");
                return null;
            });
            checkIdle(pool, false);
            smallParse(pool);
            checkIdle(pool, true);
        }
        rejects(IllegalStateException.class, () -> OxcParse.read("42;", 0, pool, (scope, bytes, code, view) -> {
            throw new AssertionError("read from a closed workspace");
        }));
    }

    private static void diagnosticLifetime() {
        // Guest errors also own a lease. The decoder must detach their text before returning.
        MemorySegment diagnostic = OxcParse.read("const x: = 0", 16, (scope, bytes, code, view) -> {
            check(view.get(JAVA_INT, OxcView_status_OFFSET) == 1, "missing parse error");
            var message = OxcView_diagnostic(view, scope);
            check(message.byteSize() > 0 && message.isReadOnly(), "empty diagnostic");
            return message;
        });
        rejects(IllegalStateException.class, () -> diagnostic.get(JAVA_BYTE, 0));
    }

    private static void multipleChunks() {
        String text = "42;".repeat(1024);
        OxcParse.read(text, 0, (scope, bytes, code, view) -> {
            check(OxcView_regions_count(view) > 1, "expected arena growth");
            var memory = SegmentOxcMemory.borrow(view, scope);
            long body = view.get(JAVA_LONG, OxcView_root_OFFSET) + OxcLayout.Program.body;
            check(memory.length(body) == 1024, "statement count");
            long first = memory.elements(body, 1024, OxcLayout.Statement.SIZE, OxcLayout.Statement.ALIGN);
            for (int i = 0; i < 1024; i++) {
                long statement = first + i * OxcLayout.Statement.SIZE;
                check(memory.u8(statement) == OxcLayout.Statement.ExpressionStatement, i);
                long node = memory.i64(statement + OxcLayout.Statement.PAYLOAD);
                check(memory.i32(node + OxcLayout.ExpressionStatement.span + OxcLayout.Span.start) == 3 * i, i);
            }
            return null;
        });
    }

    private static OxcProgram compareFacts(String text) {
        var input = Source.newBuilder("ts", text, "arena.ts").build();
        var program = OxcProgram.parse(input);
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(program.types().equals(typed.types()), program.types());
        return program;
    }

    private static void parity() {
        compareFacts("function inc(n: number): number { let next = n + 1; return next; } inc(41);");
        compareFacts("const box = { values: [20, 22] }; box.values[0] + box.values[1]");
        compareFacts("let n: number; n = 41; n + 1");
        compareFacts("function empty(): void { return; } empty()");
        String text = "/* 🚀 */ const Δ: number = (20 + 1) * 2; Δ";
        var ir = compareFacts(text);
        check(ir.types().getLast().span().text(text).equals("number"), ir.types());
        var declaration = (VarNode) ir.root().getBody().getStatements().getFirst();
        check(declaration.getName().getStart() == text.indexOf('Δ'), declaration);
        check(ir.root().getBody().getStatements().getLast().getStart() == text.lastIndexOf('Δ'), "UTF-16 use offset");
    }

    private static void unsupportedAndDeep() {
        compareFacts("const twice = (value: number) => value * 2; twice(21)");
        compareFacts("const f = function(n: number) { if (n) return n; return 0; }; f(42)");
        compareFacts("export async function inc(n: number): Promise<number> { return await (n + 1); }");
        var unsupported = Source.newBuilder("ts", "import.source('./unsupported.wasm')", "unsupported.ts").build();
        rejects(TypeScriptSyntaxError.class, () -> OxcProgram.parse(unsupported));

        // Iterative parsing produces a left spine. Reject it before recursive semantic analysis.
        String deep = "1+".repeat(4096) + "1";
        for (var mode : TypeScript.Mode.values()) {
            rejects(IllegalArgumentException.class, () -> TypeScript.parse(deep, mode, false));
        }
        var input = Source.newBuilder("ts", deep, "depth.ts").build();
        rejects(TypeScriptSyntaxError.class, () -> OxcProgram.parse(input));
    }

    static void run() throws Exception {
        descriptors();
        cookedValues();
        detachedTypes();
        unsupportedAndDeep();
        lifetime(false);
        lifetime(true);
        workspace();
        diagnosticLifetime();
        multipleChunks();
        parity();
    }
}
