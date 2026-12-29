package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.OxcLayout.*;
import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

import com.oracle.truffle.js.typescript.TypeScript.ModuleReference;
import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.ReferenceKind;

/** Read only the two top-level vectors needed by tools. Nested type facts come from Oxc's existing scan. */
record OxcAnalysis(OxcMemory memory, String text, MemorySegment code, TypeScript.Offsets offsets) {
    TypeScript.Analysis detach(long root, boolean module, List<TypeScript.TypeNode> types) {
        memory.check(root, Program.SIZE, Program.ALIGN);
        return new TypeScript.Analysis(module, types, references(root + Program.body), comments(root + Program.comments));
    }

    private Range span(long field) {
        int start = offsets.index(memory.i32(field + Span.start));
        int end = offsets.index(memory.i32(field + Span.end));
        require(start <= end);
        return new Range(start, end);
    }

    private List<Range> comments(long vector) {
        int count = memory.length(vector);
        long entry = memory.elements(vector, count, Comment.SIZE, Comment.ALIGN);
        require(count <= text.length() / 2);
        var comments = new ArrayList<Range>(count);
        for (int i = 0; i < count; i++, entry += Comment.SIZE) {
            comments.add(span(entry + Comment.span));
        }
        return comments;
    }

    private List<ModuleReference> references(long body) {
        int count = memory.length(body);
        long entry = memory.elements(body, count, Statement.SIZE, Statement.ALIGN);
        var references = new ArrayList<ModuleReference>();
        for (int i = 0; i < count; i++, entry += Statement.SIZE) {
            int tag = memory.u8(entry);
            if (tag < Statement.TSImportEqualsDeclaration) {
                continue;
            }
            long node = memory.i64(entry + Statement.PAYLOAD);
            switch (tag) {
                case Statement.ImportDeclaration -> references.add(reference(ReferenceKind.IMPORT, node + ImportDeclaration.span,
                                node + ImportDeclaration.source, OxcModules.typeOnly(memory, tag, node)));
                case Statement.ExportFromDeclaration -> references.add(reference(ReferenceKind.RE_EXPORT, node + ExportFromDeclaration.span,
                                node + ExportFromDeclaration.source, OxcModules.typeOnly(memory, tag, node)));
                case Statement.ExportAllDeclaration -> references.add(reference(ReferenceKind.RE_EXPORT, node + ExportAllDeclaration.span,
                                node + ExportAllDeclaration.source, OxcModules.typeOnly(memory, tag, node)));
                case Statement.TSImportEqualsDeclaration -> alias(references, node + TSImportEqualsDeclaration.span, node);
                case Statement.ExportDeclaration -> {
                    long declaration = node + ExportDeclaration.declaration;
                    if (memory.u8(declaration) == Declaration.TSImportEqualsDeclaration) {
                        alias(references, node + ExportDeclaration.span, memory.i64(declaration + Declaration.PAYLOAD));
                    }
                }
            }
        }
        return references;
    }

    private void alias(List<ModuleReference> references, long statement, long node) {
        long ref = node + TSImportEqualsDeclaration.module_reference;
        if (memory.u8(ref) == TSModuleReference.ExternalModuleReference) {
            long external = memory.i64(ref + TSModuleReference.PAYLOAD);
            boolean typeOnly = memory.u8(node + TSImportEqualsDeclaration.import_kind) == ImportOrExportKind.Type;
            references.add(reference(ReferenceKind.IMPORT_EQUALS, statement, external + TSExternalModuleReference.expression, typeOnly));
        }
    }

    private ModuleReference reference(ReferenceKind kind, long declaration, long source, boolean typeOnly) {
        Range statement = span(declaration);
        Range literal = span(source + StringLiteral.span);
        int start = literal.start() + 1;
        int end = literal.end() - 1;
        require(statement.start() <= literal.start() && start <= end && literal.end() <= statement.end());
        String specifier = text.indexOf('\\', start, end) < 0 ? text.substring(start, end)
                        : cooked(source + StringLiteral.value, end - start);
        return new ModuleReference(kind, specifier, literal, statement, typeOnly);
    }

    private String cooked(long value, int maxUnits) {
        long ptr = memory.i64(value + JSStr.ptr);
        int size = memory.i32(value + JSStr.len);
        int flags = memory.i32(value + JSStr.flags);
        require(ptr != 0 && size >= 0 && size <= 3L * maxUnits && (flags == 0 || flags == 1));
        if (size == 0) {
            return "";
        }
        long offset = ptr - code.address();
        if (offset >= 0 && offset <= code.byteSize() - 1 - size) {
            int start = offsets.index((int) offset);
            int end = offsets.index((int) offset + size);
            require(end - start <= maxUnits && flags == 0);
            return text.substring(start, end);
        }
        var decoded = new StringBuilder(Math.min(size, maxUnits));
        OxcLiterals.appendWtf8(memory, ptr, size, flags, decoded, StringBuilder::appendCodePoint);
        require(decoded.length() <= maxUnits);
        return decoded.toString();
    }
}
