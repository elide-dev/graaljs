package com.oracle.truffle.js.typescript;

import static com.oracle.truffle.js.typescript.TypeScript.require;

import java.util.ArrayList;

import com.oracle.truffle.js.typescript.TypeScript.Range;
import com.oracle.truffle.js.typescript.TypeScript.TypeNode;

/** Validate a preorder type subtree as it is appended to the program's metadata. */
final class IRTypeTree {
    // Stable type codes shared with type_codes! in direct/annotations.rs.
    enum Kind {
        TSTypeReference,
        IdentifierReference,
        TSTypeParameterInstantiation,
        TSTypeParameter,
        BindingIdentifier,
        TSTypeParameterDeclaration,
        TSTypeAnnotation,
        TSQualifiedName,
        IdentifierName,
        TSArrayType,
        TSIndexedAccessType,
        TSUnionType,
        TSIntersectionType,
        TSParenthesizedType,
        TSTypeOperator,
        TSTupleType,
        TSNamedTupleMember,
        TSOptionalType,
        TSRestType,
        TSAnyKeyword,
        TSStringKeyword,
        TSBooleanKeyword,
        TSNumberKeyword,
        TSNeverKeyword,
        TSUnknownKeyword,
        TSNullKeyword,
        TSUndefinedKeyword,
        TSVoidKeyword,
        TSSymbolKeyword,
        TSThisType,
        TSObjectKeyword,
        TSBigIntKeyword,
        TSLiteralType,
        BooleanLiteral,
        StringLiteral,
        NumericLiteral,
        BigIntLiteral,
        UnaryExpression,
        TSTypeLiteral,
        TSPropertySignature,
        TSFunctionType,
        FormalParameters,
        FormalParameter,
        FormalParameterRest,
        BindingRestElement,
        TSInterfaceDeclaration,
        TSTypeAliasDeclaration,
        TSInterfaceBody,
        TSInterfaceHeritage,
        TSMethodSignature,
        TSCallSignatureDeclaration,
        TSConstructSignatureDeclaration,
        TSIndexSignature,
        TSIndexSignatureName,
        TSConstructorType,
        TSTypeQuery,
        TSConditionalType,
        TSInferType,
        TSMappedType,
        TSTypePredicate,
        TSThisParameter,
        ThisExpression,
        // A root tag only. It has no type code.
        ExportDeclaration;

        private static final Kind[] CODES = values();

        static Kind decode(int code) {
            require(code >= 0 && code < ExportDeclaration.ordinal());
            return CODES[code];
        }

        static Kind assertedType(int code) {
            Kind kind = decode(code);
            require(kind.type());
            return kind;
        }

        private boolean typeName() {
            return this == IdentifierReference || this == TSQualifiedName || this == ThisExpression;
        }

        private boolean type() {
            return switch (this) {
                case TSTypeReference, TSArrayType, TSIndexedAccessType, TSUnionType, TSIntersectionType, TSParenthesizedType, TSTypeOperator,
                                TSTupleType, TSAnyKeyword, TSStringKeyword, TSBooleanKeyword, TSNumberKeyword, TSNeverKeyword, TSUnknownKeyword,
                                TSNullKeyword, TSUndefinedKeyword, TSVoidKeyword, TSSymbolKeyword, TSThisType, TSObjectKeyword, TSBigIntKeyword,
                                TSLiteralType, TSTypeLiteral, TSFunctionType, TSConstructorType, TSTypeQuery, TSConditionalType, TSInferType,
                                TSMappedType, TSTypePredicate -> true;
                default -> false;
            };
        }

        boolean allows(int position, Kind child) {
            return switch (this) {
                case TSTypeReference, TSTypeQuery, TSInterfaceHeritage -> position == 0 ? child.typeName() : child == TSTypeParameterInstantiation;
                case TSQualifiedName -> position == 0 ? child.typeName() : child == IdentifierName;
                case TSTypeParameterDeclaration, TSInferType -> child == TSTypeParameter;
                case TSTypeParameter, TSMappedType -> position == 0 ? child == BindingIdentifier : child.type();
                case TSTypeParameterInstantiation, TSTypeAnnotation, TSArrayType, TSIndexedAccessType, TSUnionType, TSIntersectionType,
                                TSParenthesizedType, TSTypeOperator, TSConditionalType -> child.type();
                case TSTupleType, TSOptionalType, TSRestType -> child.type() || child == TSNamedTupleMember || child == TSOptionalType || child == TSRestType;
                case TSNamedTupleMember -> position == 0 ? child == IdentifierName : child.type() || child == TSOptionalType || child == TSRestType;
                case TSLiteralType -> child == StringLiteral || child == BooleanLiteral || child == UnaryExpression || child == NumericLiteral || child == BigIntLiteral;
                case UnaryExpression -> child == NumericLiteral || child == BigIntLiteral;
                case ExportDeclaration -> child == TSTypeAliasDeclaration || child == TSInterfaceDeclaration;
                case TSTypeAliasDeclaration -> position == 0 ? child == BindingIdentifier : position == 1 && child == TSTypeParameterDeclaration || child.type();
                case TSInterfaceDeclaration -> position == 0 ? child == BindingIdentifier : position == 1 && child == TSTypeParameterDeclaration ||
                                child == TSInterfaceHeritage || child == TSInterfaceBody;
                case TSTypeLiteral, TSInterfaceBody -> child == TSPropertySignature || child == TSMethodSignature || child == TSCallSignatureDeclaration ||
                                child == TSConstructSignatureDeclaration || child == TSIndexSignature;
                case TSIndexSignature -> child == TSIndexSignatureName || child == TSTypeAnnotation;
                case TSIndexSignatureName, TSThisParameter -> child == TSTypeAnnotation;
                case TSTypePredicate -> position == 0 ? child == IdentifierName || child == TSThisType : child == TSTypeAnnotation;
                case TSPropertySignature, TSMethodSignature, TSCallSignatureDeclaration, TSConstructSignatureDeclaration, TSFunctionType, TSConstructorType ->
                    child == IdentifierName || child == StringLiteral || child == NumericLiteral || child == BigIntLiteral || child == TSTypeParameterDeclaration ||
                                    child == TSThisParameter || child == FormalParameters || child == TSTypeAnnotation;
                case FormalParameters -> child == FormalParameter || child == FormalParameterRest;
                case FormalParameter -> position == 0 ? child == BindingIdentifier : child == TSTypeAnnotation;
                case FormalParameterRest -> position == 0 ? child == BindingRestElement : child == TSTypeAnnotation;
                case BindingRestElement -> child == BindingIdentifier;
                default -> false;
            };
        }

        boolean complete(int count, Kind last) {
            return switch (this) {
                case TSTypeParameterInstantiation, TSTypeParameterDeclaration, TSUnionType, TSIntersectionType -> count >= 1;
                case TSTypeReference, TSTypeQuery, TSInterfaceHeritage, FormalParameter, FormalParameterRest, TSPropertySignature, TSTypePredicate -> count == 1 || count == 2;
                case TSTypeParameter -> count >= 1 && count <= 3;
                case TSTypeAliasDeclaration -> (count == 2 || count == 3) && last.type();
                case TSInterfaceDeclaration -> count >= 2 && last == TSInterfaceBody;
                case TSIndexedAccessType, TSQualifiedName, TSNamedTupleMember -> count == 2;
                case TSConditionalType -> count == 4;
                case TSMappedType -> count >= 2 && count <= 4;
                case TSIndexSignature, TSFunctionType, TSConstructorType -> count >= 2 && last == TSTypeAnnotation;
                case TSMethodSignature, TSCallSignatureDeclaration, TSConstructSignatureDeclaration -> last == FormalParameters || last == TSTypeAnnotation;
                case TSTupleType, TSInterfaceBody, TSTypeLiteral, FormalParameters -> true;
                case TSThisParameter -> count <= 1;
                case ExportDeclaration, TSTypeAnnotation, TSArrayType, TSParenthesizedType, TSTypeOperator, TSInferType, TSIndexSignatureName,
                                TSOptionalType, TSRestType, TSLiteralType, UnaryExpression, BindingRestElement -> count == 1;
                default -> count == 0;
            };
        }
    }

    private final ArrayList<TypeNode> types;
    private final String text;
    // Reused across all trees in a program. The native visitor has the same depth limit.
    private static final int MAX_DEPTH = 128;
    private Kind[] kinds;
    private int[] children;
    private int base;
    private int top;
    private int depth;

    IRTypeTree(ArrayList<TypeNode> types, String text) {
        this.types = types;
        this.text = text;
    }

    private void checkSpan(Kind kind, Range span) {
        switch (kind) {
            case TSTypeParameterDeclaration, TSTypeParameterInstantiation ->
                require(text.charAt(span.start()) == '<' && text.charAt(span.end() - 1) == '>');
            case TSTypeAliasDeclaration -> require(text.startsWith("type", span.start()) || text.startsWith("declare", span.start()));
            case TSInterfaceDeclaration -> require(text.startsWith("interface", span.start()) || text.startsWith("declare", span.start()));
            case ExportDeclaration -> require(text.startsWith("export", span.start()));
            default -> {
            }
        }
    }

    void begin(Kind kind, Range span, String ownerKind, Range owner, int descendants) {
        checkSpan(kind, span);
        int capacity = Math.min(descendants, MAX_DEPTH) + 1;
        if (kinds == null || kinds.length < capacity) {
            // No active frames survive between roots. Small types need little scratch space.
            capacity = Math.min(MAX_DEPTH + 1, Math.max(capacity, kinds == null ? 16 : kinds.length * 2));
            kinds = new Kind[capacity];
            children = new int[capacity];
        }
        base = top = types.size();
        depth = 0;
        kinds[0] = kind;
        children[0] = 0;
        types.add(new TypeNode(kind.name(), span, ownerKind, owner, -1));
    }

    void add(int code, int ordinal, Range span) {
        Kind kind = Kind.decode(code);
        checkSpan(kind, span);
        require(ordinal >= 0 && ordinal < types.size() - base);
        int parent = base + ordinal;
        // Pop each descendant at most once. An ordinal targeting an already
        // closed sibling will be skipped and fail the equality check below.
        Range sibling = null;
        Kind siblingKind = null;
        while (top > parent) {
            sibling = types.get(top).span();
            siblingKind = kinds[depth];
            pop();
        }
        require(top == parent && depth + 1 < kinds.length);
        var node = types.get(parent);
        require(node.span().start() <= span.start() && span.end() <= node.span().end());
        if (kinds[depth] == Kind.TSTypeParameterDeclaration || kinds[depth] == Kind.TSTypeParameterInstantiation) {
            require(node.span().start() < span.start() && span.end() < node.span().end());
        }
        if (sibling != null) {
            // Oxc visits the "this" parameter separately before FormalParameters,
            // whose span still includes the original "this" parameter.
            require(sibling.end() <= span.start() || siblingKind == Kind.TSThisParameter && kind == Kind.FormalParameters &&
                            span.start() < sibling.start() && sibling.end() < span.end());
        }
        require(kinds[depth].allows(children[depth], kind));
        children[depth]++;
        kinds[++depth] = kind;
        children[depth] = 0;
        top = types.size();
        types.add(new TypeNode(kind.name(), span, node.ownerKind(), node.owner(), parent));
    }

    private void pop() {
        Kind last = children[depth] == 0 ? null : kinds[depth + 1];
        require(kinds[depth].complete(children[depth], last));
        top = types.get(top).parent();
        depth--;
    }

    void finish() {
        while (depth >= 0) {
            pop();
        }
        require(top == -1);
    }
}
