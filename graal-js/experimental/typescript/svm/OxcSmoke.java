package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;

import java.nio.charset.StandardCharsets;

import org.graalvm.nativeimage.PinnedObject;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.type.WordPointer;

/** Link only the Myna C bindings and Oxc reader into a Native Image, without the FFM or JS runtimes. */
final class OxcSmoke {
    private static final int DIRECT = 0;
    private static final int STRIP = 16;
    private static final int TYPED = 32;

    public static void main(String[] args) {
        byte[] fingerprint = TsNatives.ABI_FINGERPRINT.getBytes(StandardCharsets.US_ASCII);
        try (var pin = PinnedObject.create(fingerprint)) {
            require(TsNatives.compatible(pin.addressOfArrayElement(0), fingerprint.length) == 1);
        }
        for (int flags : new int[]{DIRECT, STRIP, TYPED}) {
            parse("const π: number = 42; π", flags);
        }
        System.out.println("Native Image Oxc arena, edits and type facts passed");
    }

    private static void parse(String text, int flags) {
        byte[] source = text.getBytes(StandardCharsets.UTF_8);
        var view = StackValue.get(TsNatives.OxcView.class);
        var slot = StackValue.get(WordPointer.class);
        // Oxc may borrow source slices until the arena is destroyed. Keep the
        // byte array pinned across all reads and release the native lease first.
        try (var pin = PinnedObject.create(source)) {
            require(TsNatives.open(pin.addressOfArrayElement(0), source.length, flags, slot, view) == 0);
            TsNatives.ParseArena arena = slot.read();
            require(arena.isNonNull());
            try {
                require(view.layoutId() == LAYOUT_ID && view.status() == 0 && view.isModule() == 0);
                if (flags == DIRECT) {
                    require(view.recordCount() == 0);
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
        long first = memory.elements(body, Statement.SIZE, Statement.ALIGN);
        require(memory.u8(first) == Statement.VariableDeclaration);
        long declaration = memory.check(memory.i64(first + Statement.PAYLOAD), VariableDeclaration.SIZE, VariableDeclaration.ALIGN);
        require(memory.u8(declaration + VariableDeclaration.kind) == VariableDeclarationKind.Const);
        long list = declaration + VariableDeclaration.declarations;
        require(memory.length(list) == 1);
        long binding = memory.elements(list, VariableDeclarator.SIZE, VariableDeclarator.ALIGN);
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
