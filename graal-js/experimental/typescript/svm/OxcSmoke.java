package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;

import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.type.CCharPointerPointer;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordFactory;

/** Link only the Myna C bindings and Oxc reader into a Native Image, without the FFM or JS runtimes. */
final class OxcSmoke {
    private static final int AUTO = 0;
    private static final int MODULE = 1;
    private static final int STRIP = 16;
    private static final int TYPED = 32;
    private static final int TSX = 65;
    private static final int DECLARATIONS = 128;

    @CFunction("ts_allocator_contains")
    private static native int inMimalloc(PointerBase address);

    public static void main(String[] args) throws Exception {
        require(ManagementFactory.getGarbageCollectorMXBeans().stream().anyMatch(gc -> gc.getName().startsWith("Shenandoah")));
        byte[] fingerprint = TsNatives.ABI_FINGERPRINT.getBytes(StandardCharsets.US_ASCII);
        try (var pin = PinnedObject.create(fingerprint)) {
            require(TsNatives.compatible(pin.addressOfArrayElement(0), fingerprint.length) == 1);
        }
        exercise();
        var task = new FutureTask<Void>(() -> {
            // A BoundVirtualThread also reports isVirtual(). Check for the continuation-backed
            // implementation used by Elide, and let it park only between completed parse leases.
            Thread thread = Thread.currentThread();
            require(thread.isVirtual() && thread.getClass().getName().equals("java.lang.VirtualThread"));
            exercise();
            Thread.sleep(1);
            exercise();
            return null;
        });
        Thread.startVirtualThread(task);
        task.get();
        System.out.println("Native Image Oxc script, ES module, edits, type facts and config snapshots passed on platform and virtual threads with Shenandoah and shared mimalloc");
    }

    private static void exercise() {
        // StackValue is unavailable on a suspendable virtual thread. Reuse one aligned
        // native buffer for the Myna descriptor and owner slot across independent leases.
        TsNatives.OxcView view = UnmanagedMemory.malloc(TsNatives.OxcView.SIZE + Long.BYTES);
        try {
            require(inMimalloc(view) != 0);
            WordPointer slot = WordFactory.pointer(view.rawValue() + TsNatives.OxcView.SIZE);
            config(WordFactory.pointer(view.rawValue()), slot);
            reusable(view, slot);
            for (int flags : new int[]{AUTO, STRIP, TYPED}) {
                parse("const π: number = 42; π", flags, view, slot);
            }
            parse("export const answer: number;", DECLARATIONS, view, slot);
            parse("const node = <Box<number> answer={42}/>;", TSX, view, slot);
            parse("import { unused } from './absent'; export default async () => await 42", MODULE, view, slot);
        } finally {
            UnmanagedMemory.free(view);
        }
    }

    private static void config(CCharPointerPointer data, WordPointer size) {
        byte[] input = """
                        {"compilerOptions":{"baseUrl":"π","paths":{"alias/*":["first/*","second/*"]}}}
                        """.getBytes(StandardCharsets.UTF_8);
        try (var pin = PinnedObject.create(input)) {
            require(TsNatives.config(pin.addressOfArrayElement(0), input.length, data, size) == 0);
        }
        var address = data.read();
        long length = size.read().rawValue();
        try {
            require(inMimalloc(address) != 0);
            var snapshot = TsConfigNativeSnapshot.fromPointer(WordFactory.pointer(address.rawValue()), length);
            var options = snapshot.optionsCursor(snapshot.rootRow());
            require("π".equals(options.baseUrl()) && options.pathsCount() == 1);
            var mapping = snapshot.mappingCursor(options.pathsAt(0));
            require("alias/*".equals(mapping.pattern()) && mapping.targetsCount() == 2);
            require("second/*".equals(snapshot.text_value(mapping.targetsAt(1))));
        } finally {
            TsNatives.free(address, length);
        }
    }

    private static void reusable(TsNatives.OxcView view, WordPointer slot) {
        TsNatives.Workspace idle = WordFactory.nullPointer();
        long previousRoot = 0;
        for (int flags : new int[]{AUTO, STRIP, TYPED, AUTO}) {
            byte[] input = "const π: number = 42; π".getBytes(StandardCharsets.UTF_8);
            try (var pin = PinnedObject.create(input)) {
                require(TsNatives.open(pin.addressOfArrayElement(0), input.length, flags, idle, slot, view) == 0);
                TsNatives.ParseArena active = slot.read();
                try {
                    require(view.status() == 0 && view.reusable() == 1);
                    if (flags == AUTO) {
                        long root = view.root().rawValue();
                        require(previousRoot == 0 || previousRoot == root);
                        previousRoot = root;
                        try (var memory = SvmOxcMemory.borrow(view)) {
                            checkProgram(memory, root);
                        }
                    }
                } catch (Throwable error) {
                    TsNatives.release(active);
                    throw error;
                }
                idle = TsNatives.park(active);
            }
        }
        TsNatives.dispose(idle);
    }

    private static void parse(String text, int flags, TsNatives.OxcView view, WordPointer slot) {
        byte[] source = text.getBytes(StandardCharsets.UTF_8);
        // Oxc may borrow source slices until the arena is destroyed. Keep the
        // byte array pinned across all reads and release the native lease first.
        try (var pin = PinnedObject.create(source)) {
            require(TsNatives.open(pin.addressOfArrayElement(0), source.length, flags, WordFactory.nullPointer(), slot, view) == 0);
            TsNatives.ParseArena arena = slot.read();
            require(arena.isNonNull());
            try {
                require(view.layoutId() == LAYOUT_ID && view.status() == 0);
                require(inMimalloc(arena) != 0);
                if (flags == DECLARATIONS) {
                    require(view.root().isNull() && view.editCount() == 0 && view.factCount() > 0);
                    var declaration = TsNatives.OxcView_factsAt(view, 0);
                    require(declaration.parent() == -1 && kind(declaration.kind()).equals("ExportDeclaration"));
                    return;
                }
                if (flags == TSX) {
                    require(view.root().isNonNull() && view.isModule() == 1 && view.factCount() > 0);
                    try (var memory = SvmOxcMemory.borrow(view)) {
                        long body = view.root().rawValue() + Program.body;
                        require(memory.length(body) == 1);
                        long entry = memory.elements(body, 1, Statement.SIZE, Statement.ALIGN);
                        require(memory.u8(entry) == Statement.VariableDeclaration);
                    }
                    return;
                }
                if (flags == AUTO || flags == MODULE) {
                    require(inMimalloc(view.root()) != 0);
                }
                if (flags == MODULE) {
                    require(view.isModule() == 1 && view.unusedCount() == 1 && view.unused().isNonNull());
                    require(TsNatives.OxcView_unusedAt(view, 0) == text.indexOf("unused"));
                    try (var memory = SvmOxcMemory.borrow(view)) {
                        long body = view.root().rawValue() + Program.body;
                        require(memory.length(body) == 2);
                        long first = memory.elements(body, 2, Statement.SIZE, Statement.ALIGN);
                        require(memory.u8(first) == Statement.ImportDeclaration);
                        long second = first + Statement.SIZE;
                        require(memory.u8(second) == Statement.ExportDefaultDeclaration);
                        long value = memory.i64(second + Statement.PAYLOAD) + ExportDefaultDeclaration.declaration;
                        require(memory.u8(value) == ExportDefaultDeclarationKind.ArrowFunctionExpression);
                        long arrow = memory.i64(value + ExportDefaultDeclarationKind.PAYLOAD);
                        require(memory.u8(arrow + ArrowFunctionExpression.body) == ArrowFunctionBody.AwaitExpression);
                    }
                    return;
                }
                require(view.isModule() == 0);
                if (flags == AUTO) {
                    require(view.unusedCount() == 0);
                    var memory = SvmOxcMemory.borrow(view);
                    long root = view.root().rawValue();
                    try (memory) {
                        checkProgram(memory, root);
                    }
                    try {
                        memory.u8(root);
                        throw new AssertionError("Stale arena read");
                    } catch (IllegalStateException expected) {
                        // Only the Java reader has expired. The underlying storage is still live.
                    }
                } else {
                    require(view.editCount() == 1 && view.edits().isNonNull());
                    var edit = TsNatives.OxcView_editsAt(view, 0);
                    require(edit.start() == 8 && edit.finish() == 16 && edit.statement() == 0);
                }
                if (flags == STRIP) {
                    require(view.factCount() == 0);
                } else {
                    require(view.factCount() == 2 && view.facts().isNonNull());
                    var annotation = TsNatives.OxcView_factsAt(view, 0);
                    var keyword = TsNatives.OxcView_factsAt(view, 1);
                    require(annotation.parent() == -1 && kind(annotation.kind()).equals("TSTypeAnnotation"));
                    require(keyword.parent() == 0 && kind(keyword.kind()).equals("TSNumberKeyword"));
                }
            } finally {
                TsNatives.release(arena);
            }
        }
    }

    private static void checkProgram(OxcMemory memory, long root) {
        long body = root + Program.body;
        require(memory.length(body) == 2);
        long first = memory.elements(body, 2, Statement.SIZE, Statement.ALIGN);
        require(memory.u8(first) == Statement.VariableDeclaration);
        long declaration = memory.check(memory.i64(first + Statement.PAYLOAD), VariableDeclaration.SIZE, VariableDeclaration.ALIGN);
        require(memory.u8(declaration + VariableDeclaration.kind) == VariableDeclarationKind.Const);
        long list = declaration + VariableDeclaration.declarations;
        require(memory.length(list) == 1);
        long binding = memory.elements(list, 1, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
        long annotation = memory.check(memory.i64(binding + VariableDeclarator.type_annotation), TSTypeAnnotation.SIZE, TSTypeAnnotation.ALIGN);
        require(memory.u8(annotation + TSTypeAnnotation.type_annotation) == TSType.TSNumberKeyword);
        long init = binding + VariableDeclarator.init;
        require(memory.u8(init) == Expression.NumericLiteral);
        long literal = memory.check(memory.i64(init + Expression.PAYLOAD), NumericLiteral.SIZE, NumericLiteral.ALIGN);
        require(memory.i32(literal + NumericLiteral.span) == 19 && memory.f64(literal + NumericLiteral.value) == 42.0);
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw new AssertionError("Unexpected native TypeScript result");
        }
    }
}
