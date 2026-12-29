package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.BoundaryTest.rejects;
import static com.oracle.truffle.js.typescript.TsNativesFFM.*;
import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.Executors;

import com.oracle.js.parser.ir.VarNode;
import com.oracle.truffle.api.source.Source;

/** Exercise the Oxc lease directly so a successful compatibility projection cannot hide a reader failure. */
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
            view.set(JAVA_LONG, OxcView_editCount_OFFSET, -1);
            view.set(JAVA_LONG, OxcView_factCount_OFFSET, Long.MAX_VALUE);
            rejects(IndexOutOfBoundsException.class, () -> OxcView_edits(view, scope));
            rejects(IndexOutOfBoundsException.class, () -> OxcView_facts(view, scope));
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
            check(memory.elements(base, 8, 8) == 0, "empty Vec");
            data.set(JAVA_INT, OxcLayout.Vec.len, -1);
            rejects(IllegalStateException.class, () -> memory.length(base));
            data.set(JAVA_LONG, OxcLayout.Vec.ptr, base + 24);
            data.set(JAVA_INT, OxcLayout.Vec.len, Integer.MAX_VALUE);
            rejects(IllegalStateException.class, () -> memory.elements(base, 8, 8));
        }
    }

    private static void lifetime(boolean fail) {
        var reads = new Runnable[2];
        Runnable parse = () -> OxcParse.read("const x: number = 42", 0, (scope, bytes, handle, view) -> {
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

    private static void diagnosticLifetime() {
        // Guest errors also own a lease. The decoder must detach their text before returning.
        MemorySegment diagnostic = OxcParse.read("const x: = 0", 16, (scope, bytes, handle, view) -> {
            check(view.get(JAVA_INT, OxcView_status_OFFSET) == 1, "missing parse error");
            var message = OxcView_diagnostic(view, scope);
            check(message.byteSize() > 0 && message.isReadOnly(), "empty diagnostic");
            return message;
        });
        rejects(IllegalStateException.class, () -> diagnostic.get(JAVA_BYTE, 0));
    }

    private static void multipleChunks() {
        String text = "42;".repeat(1024);
        OxcParse.read(text, 0, (scope, bytes, handle, view) -> {
            check(OxcView_regions_count(view) > 1, "expected arena growth");
            var memory = SegmentOxcMemory.borrow(view, scope);
            long body = view.get(JAVA_LONG, OxcView_root_OFFSET) + OxcLayout.Program.body;
            check(memory.length(body) == 1024, "statement count");
            long first = memory.elements(body, OxcLayout.Statement.SIZE, OxcLayout.Statement.ALIGN);
            for (int i = 0; i < 1024; i++) {
                long statement = first + i * OxcLayout.Statement.SIZE;
                check(memory.u8(statement) == OxcLayout.Statement.ExpressionStatement, i);
                long node = memory.i64(statement + OxcLayout.Statement.PAYLOAD);
                check(memory.i32(node + OxcLayout.ExpressionStatement.span + OxcLayout.Span.start) == 3 * i, i);
            }
            return null;
        });
    }

    private static DirectIR directAndProjected(String text) {
        var input = Source.newBuilder("ts", text, "arena.ts").build();
        var ir = OxcParse.read(text, 0, (scope, bytes, handle, view) -> {
            long root = view.get(JAVA_LONG, OxcView_root_OFFSET);
            check(root != 0 && OxcView_records_count(view) == 0, "unexpected eager records");
            var memory = SegmentOxcMemory.borrow(view, scope);
            var offsets = new TypeScript.Offsets(text, bytes);
            var direct = OxcScript.translate(input, text, offsets, memory, root, OxcView_facts(view, scope), false);
            check(direct != null, "expected direct arena translation");

            // Project the very same checked Program, with no new parse.
            var fallback = scope.allocate(OxcView_LAYOUT);
            check(project(handle, fallback) == 0 && fallback.get(JAVA_INT, OxcView_status_OFFSET) == 0, "compatibility projection");
            OxcParse.checkLayout(fallback);
            var projected = DirectIR.decode(input, text, offsets, OxcView_records(fallback, scope));
            check(direct.types().equals(projected.types()), direct.types());
            check(direct.root().getFlags() == projected.root().getFlags(), "script flags");
            check(direct.root().getBody().toString().equals(projected.root().getBody().toString()), "script body");
            return direct;
        });
        var typed = TypeScript.parse(text, TypeScript.Mode.TYPED, false);
        check(ir.types().equals(typed.types()), ir.types());
        return ir;
    }

    private static void parity() {
        directAndProjected("function inc(n: number): number { let next = n + 1; return next; } inc(41);");
        directAndProjected("const box = { values: [20, 22] }; box.values[0] + box.values[1]");
        directAndProjected("let n: number; n = 41; n + 1");
        directAndProjected("function empty(): void { return; } empty()");
        String text = "/* 🚀 */ const Δ: number = (20 + 1) * 2; Δ";
        var ir = directAndProjected(text);
        check(ir.types().getLast().span().text(text).equals("number"), ir.types());
        var declaration = (VarNode) ir.root().getBody().getStatements().getFirst();
        check(declaration.getName().getStart() == text.indexOf('Δ'), declaration);
        check(ir.root().getBody().getStatements().getLast().getStart() == text.lastIndexOf('Δ'), "UTF-16 use offset");
    }

    private static void unsupportedAndDeep() {
        // The compatibility reader can still translate syntax outside OxcScript's subset.
        String text = "const twice = (value: number) => value * 2; twice(21)";
        var source = Source.newBuilder("ts", text, "arrow.ts").build();
        OxcParse.read(text, 0, (scope, bytes, handle, view) -> {
            var memory = SegmentOxcMemory.borrow(view, scope);
            var result = OxcScript.translate(source, text, new TypeScript.Offsets(text, bytes), memory,
                            view.get(JAVA_LONG, OxcView_root_OFFSET), OxcView_facts(view, scope), false);
            check(result == null, "expected compatibility projection for an arrow");
            check(project(handle, view) == 0 && view.get(JAVA_INT, OxcView_status_OFFSET) == 0, "arrow projection");
            check(OxcView_records_count(view) > 0, "missing arrow records");
            return null;
        });
        check(DirectIR.parse(source).types().equals(TypeScript.parse(text, TypeScript.Mode.TYPED, false).types()), text);

        // Iterative parsing produces a left spine. Reject it before recursive semantic analysis.
        String deep = "1+".repeat(4096) + "1";
        for (var mode : TypeScript.Mode.values()) {
            rejects(IllegalArgumentException.class, () -> TypeScript.parse(deep, mode, false));
        }
        var input = Source.newBuilder("ts", deep, "depth.ts").build();
        rejects(TypeScriptSyntaxError.class, () -> DirectIR.parse(input));
    }

    static void run() {
        descriptors();
        unsupportedAndDeep();
        lifetime(false);
        lifetime(true);
        diagnosticLifetime();
        multipleChunks();
        parity();
    }
}
