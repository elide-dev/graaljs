//! Compact primitive annotations stay on the fast path. For other types, visit
//! only the erased subtree with the same Oxc visitor used by typed mode.
use super::*;
use oxc_ast::{
    AstKind, AstType,
    ast::{
        ExportDeclaration, TSImportType, TSTupleElement, TSTypeName, TSTypeParameterDeclaration,
        TSTypeParameterInstantiation,
    },
};
use oxc_ast_visit::{Visit, walk};

const PARAMETERS: u32 = 50;
const ARGUMENTS: u32 = 51;
const NODE: u32 = 52;
const ALIAS: u32 = 53;
const INTERFACE: u32 = 54;
const TYPE_EXPORT: u32 = 55;
const AS: u32 = 56;
const SATISFIES: u32 = 57;
const ANGLE: u32 = 58;
const NON_NULL: u32 = 59;
const END_ANGLE: u32 = 60;
const STRUCTURED: u32 = 5;

// Stable wire order shared with IRTypeTree.Kind. Never expose Oxc's version-specific
// discriminants or copy kind names through the seam.
macro_rules! type_codes {
    ($($name:ident),+ $(,)?) => {
        #[repr(u8)]
        enum Kind { $($name),+ }
        #[cfg(test)]
        const CODES: &[(&str, u8)] = &[$((stringify!($name), Kind::$name as u8)),+];
        fn code(ty: AstType) -> Option<u32> {
            match ty {
                $(AstType::$name => Some(Kind::$name as u32),)+
                _ => None,
            }
        }
    }
}
type_codes! {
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
}

struct Tree<'s, 'a> {
    lower: &'s mut Lower<'a>,
    root: usize,
    tag: u32,
    owner: Span,
    parent: u32,
    depth: usize,
    valid: bool,
}

impl<'s, 'a> Tree<'s, 'a> {
    fn new(lower: &'s mut Lower<'a>, tag: u32, owner: Span) -> Self {
        Self {
            root: lower.ops.len(),
            lower,
            tag,
            owner,
            parent: 0,
            depth: 0,
            valid: true,
        }
    }

    fn finish(self) -> Option<()> {
        if !self.valid || self.depth != 0 || self.parent != 0 {
            return None;
        }
        let count = self.lower.ops.len() - self.root - 1;
        if count == 0 && !matches!(self.tag, AS | SATISFIES | ANGLE) {
            return None;
        }
        self.lower.ops[self.root].aux = u32::try_from(count).ok()?;
        Some(())
    }
}

impl<'a> Visit<'a> for Tree<'_, '_> {
    fn enter_node(&mut self, node: AstKind<'a>) {
        if !self.valid || self.depth > MAX_DEPTH {
            self.valid = false;
            return;
        }
        if self.depth == 0 {
            // Assertions own their type directly, with no TSTypeAnnotation
            // wrapper. A primitive is a complete tree with no descendants.
            let tag = if matches!(self.tag, AS | SATISFIES | ANGLE) {
                let Some(kind) = code(node.ty()) else {
                    self.valid = false;
                    return;
                };
                self.tag | (kind << 8)
            } else {
                self.tag
            };
            self.lower.emit(tag, node.span(), 0, packed(self.owner));
        } else if let Some(kind) = code(node.ty()) {
            let parent = self.parent;
            self.parent = (self.lower.ops.len() - self.root) as u32;
            self.lower.emit(NODE | (kind << 8), node.span(), parent, 0);
        } else {
            self.valid = false;
            return;
        }
        self.depth += 1;
    }

    fn leave_node(&mut self, _: AstKind<'a>) {
        if self.valid {
            self.depth -= 1;
            if self.depth != 0 {
                // The record's parent ordinal doubles as a traversal stack.
                self.parent = self.lower.ops[self.root + self.parent as usize].aux;
            }
        }
    }

    // Stop descending recursive edges once a node is unsupported or too deep.
    fn visit_ts_type(&mut self, ty: &TSType<'a>) {
        if self.valid {
            walk::walk_ts_type(self, ty);
        }
    }

    fn visit_ts_type_name(&mut self, name: &TSTypeName<'a>) {
        if self.valid {
            walk::walk_ts_type_name(self, name);
        }
    }

    fn visit_ts_tuple_element(&mut self, element: &TSTupleElement<'a>) {
        if self.valid {
            walk::walk_ts_tuple_element(self, element);
        }
    }

    fn visit_ts_import_type(&mut self, _: &TSImportType<'a>) {
        self.valid = false;
    }

    fn visit_binding_pattern(&mut self, pattern: &BindingPattern<'a>) {
        if let BindingPattern::BindingIdentifier(id) = pattern {
            self.visit_binding_identifier(id);
        } else {
            self.valid = false;
        }
    }

    fn visit_expression(&mut self, expression: &Expression<'a>) {
        match expression {
            Expression::StringLiteral(_)
            | Expression::NumericLiteral(_)
            | Expression::BigIntLiteral(_) => walk::walk_expression(self, expression),
            _ => self.valid = false,
        }
    }
}

fn primitive(ty: &TSType<'_>) -> Option<u32> {
    match ty {
        TSType::TSNumberKeyword(_) => Some(0),
        TSType::TSStringKeyword(_) => Some(1),
        TSType::TSBooleanKeyword(_) => Some(2),
        TSType::TSVoidKeyword(_) => Some(3),
        _ => None,
    }
}

impl Lower<'_> {
    // Keep the visitor's source order even when an operand has types of its
    // own. An angle assertion visits its type before the executable operand.
    pub(super) fn assertion(&mut self, expr: &Expression<'_>, depth: usize) -> Option<()> {
        match expr {
            Expression::TSAsExpression(e) => {
                self.expression(&e.expression, depth + 1)?;
                self.asserted_type(AS, &e.type_annotation, e.span)?;
            }
            Expression::TSSatisfiesExpression(e) => {
                self.expression(&e.expression, depth + 1)?;
                self.asserted_type(SATISFIES, &e.type_annotation, e.span)?;
            }
            Expression::TSNonNullExpression(e) => {
                self.expression(&e.expression, depth + 1)?;
                self.emit(NON_NULL, e.span, 0, 0);
            }
            Expression::TSTypeAssertion(e) => {
                self.asserted_type(ANGLE, &e.type_annotation, e.span)?;
                self.expression(&e.expression, depth + 1)?;
                self.emit(END_ANGLE, e.span, 0, 0);
            }
            _ => return None,
        }
        Some(())
    }

    fn asserted_type(&mut self, tag: u32, ty: &TSType<'_>, owner: Span) -> Option<()> {
        let mut tree = Tree::new(self, tag, owner);
        tree.visit_ts_type(ty);
        tree.finish()
    }

    pub(super) fn annotation(
        &mut self,
        tag: u32,
        annotation: &TSTypeAnnotation<'_>,
        owner: Span,
    ) -> Option<()> {
        let ty = &annotation.type_annotation;
        if let Some(kind) = primitive(ty) {
            self.emit(
                tag | (kind << 8),
                annotation.span,
                ty.span().start,
                packed(owner),
            );
        } else if tag == RETURN_TYPE
            && let TSType::TSTypeReference(reference) = ty
            && let TSTypeName::IdentifierReference(name) = &reference.type_name
            && name.span.source_text(self.text) == "Promise"
            && let Some(args) = &reference.type_arguments
            && let [argument] = args.params.as_slice()
            && let Some(kind) = primitive(argument)
        {
            self.emit(
                RETURN_TYPE | (4 << 8),
                annotation.span,
                name.span.start,
                packed(owner),
            );
            self.emit(
                PROMISE_ARGUMENT | (kind << 8),
                args.span,
                name.span.end,
                packed(argument.span()),
            );
        } else {
            let mut tree = Tree::new(self, tag | (STRUCTURED << 8), owner);
            tree.visit_ts_type_annotation(annotation);
            return tree.finish();
        }
        Some(())
    }

    pub(super) fn type_parameters(
        &mut self,
        types: &TSTypeParameterDeclaration<'_>,
        owner: Span,
    ) -> Option<()> {
        let mut tree = Tree::new(self, PARAMETERS, owner);
        tree.visit_ts_type_parameter_declaration(types);
        tree.finish()
    }

    pub(super) fn call_types(
        &mut self,
        types: &TSTypeParameterInstantiation<'_>,
        owner: Span,
        constructor: bool,
    ) -> Option<()> {
        let tag = if constructor {
            super::NEW_TYPE_ARGUMENTS
        } else {
            ARGUMENTS
        };
        let mut tree = Tree::new(self, tag, owner);
        tree.visit_ts_type_parameter_instantiation(types);
        tree.finish()
    }

    pub(super) fn type_declaration(&mut self, stmt: &Statement<'_>) -> Option<()> {
        let owner = Span::new(0, self.text.len() as u32);
        let tag = match stmt {
            Statement::TSTypeAliasDeclaration(_) => ALIAS,
            Statement::TSInterfaceDeclaration(_) => INTERFACE,
            _ => return None,
        };
        let mut tree = Tree::new(self, tag, owner);
        tree.visit_statement(stmt);
        tree.finish()
    }

    pub(super) fn type_export(&mut self, decl: &ExportDeclaration<'_>) -> Option<()> {
        let mut tree = Tree::new(self, TYPE_EXPORT, Span::new(0, self.text.len() as u32));
        tree.visit_export_declaration(decl);
        tree.finish()
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn type_codes_match_java_ordinals() {
        let java = include_str!("../../java/IRTypeTree.java");
        let (_, kinds) = java.split_once("enum Kind {").unwrap();
        let (codes, _) = kinds.split_once("ExportDeclaration;").unwrap();
        let names = codes
            .lines()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.starts_with("//"))
            .map(|s| s.strip_suffix(',').unwrap())
            .collect::<Vec<_>>();
        assert_eq!(names.len(), CODES.len());
        for (ordinal, java_name) in names.iter().enumerate() {
            assert_eq!(CODES[ordinal], (*java_name, ordinal as u8));
        }
    }

    #[test]
    fn neighboring_non_type_syntax_stays_unsupported() {
        let arena = Allocator::default();
        for text in [
            "namespace N { export const value = 1; }",
            "type Bad<T> = import('./types').Bad<T>;",
            "function f<T>(x: T) { return x as import('./types').T; }",
            "const f = <T,>(x: T) => x satisfies import('./types').T;",
            "const unresolved = identity<number>;",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(2), "{text}");
        }
    }

    #[test]
    fn assertions_keep_source_order_and_full_owner_spans() {
        let arena = Allocator::default();
        let text = "<Box<T>>(π! as unknown) satisfies number";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let tags: Vec<_> = ops.iter().map(|op| op.tag).collect();
        assert_eq!(
            tags,
            [
                ANGLE,
                NODE | 1 << 8,
                NODE | 2 << 8,
                NODE,
                NODE | 1 << 8,
                REFERENCE,
                NON_NULL,
                AS | 24 << 8,
                PARENS,
                END_ANGLE,
                SATISFIES | 22 << 8,
                EXPRESSION,
            ]
        );
        let owner = |bits: u64| Span::new((bits >> 32) as u32, bits as u32).source_text(text);
        assert_eq!(
            (ops[0].aux, owner(ops[0].bits)),
            (4, "<Box<T>>(π! as unknown)")
        );
        assert_eq!(ops[0].bits, packed(Span::new(ops[9].start, ops[9].finish)));
        assert_eq!((ops[7].aux, owner(ops[7].bits)), (0, "π! as unknown"));
        assert_eq!((ops[10].aux, owner(ops[10].bits)), (0, text));
    }

    #[test]
    fn promise_return_spans_preserve_unicode_and_trivia() {
        let arena = Allocator::default();
        for (kind, keyword) in ["number", "string", "boolean", "void"]
            .into_iter()
            .enumerate()
        {
            let args = format!("< /* π */ {keyword} >");
            let ret = format!(": Promise /* 🚀 */ {args}");
            for function in [
                format!("async function f(){ret} {{ return; }}"),
                format!("async (){ret} => 42"),
                format!("function f(){ret} {{ return; }}"),
                format!("(){ret} => 42"),
            ] {
                let text = format!("/* π */ {function}");
                let ops = lower(&arena, &text, Goal::Auto).unwrap();
                let (annotation, argument) = (ops[1], ops[2]);
                assert_eq!(annotation.tag, 11 | (4 << 8));
                assert_eq!(argument.tag, 48 | ((kind as u32) << 8));
                let slice = |start, end| Span::new(start, end).source_text(&text);
                let unpack = |bits: u64| slice((bits >> 32) as u32, bits as u32);
                assert_eq!(unpack(annotation.bits), function);
                assert_eq!(slice(annotation.start, annotation.finish), ret);
                assert_eq!(slice(annotation.aux, argument.aux), "Promise");
                assert_eq!(slice(argument.start, argument.finish), args);
                assert_eq!(argument.finish, annotation.finish);
                assert_eq!(unpack(argument.bits), keyword);
            }
        }
    }

    #[test]
    fn generic_metadata_is_preorder_and_scoped() {
        let arena = Allocator::default();
        let source = "function id<T>(x: T): T {return x;} id<number>(42)";
        let ops = lower(&arena, source, Goal::Auto).unwrap();
        let tags: Vec<_> = ops.iter().map(|op| op.tag).collect();
        assert_eq!(
            tags,
            [
                8,
                50,
                52 | 3 << 8,
                52 | 4 << 8,
                9,
                10 | 5 << 8,
                52,
                52 | 1 << 8,
                11 | 5 << 8,
                52,
                52 | 1 << 8,
                12,
                2,
                16,
                13,
                2,
                51,
                52 | 22 << 8,
                1,
                15,
                5,
            ]
        );
        for start in [1, 5, 8] {
            assert_eq!(
                (ops[start].aux, ops[start + 1].aux, ops[start + 2].aux),
                (2, 0, 1)
            );
        }
        assert_eq!(
            ops[16].bits,
            packed(Span::new(ops[19].start, ops[19].finish))
        );
    }

    #[test]
    fn nested_types_and_type_limits() {
        let arena = Allocator::default();
        for text in [
            "async function f(): Promise<Promise<number>> {}",
            "async function f(): ns.Promise<number> {}",
            "function f<T extends {id: string}, U = T>(x: T, y: U): U {return y;}",
            "const call = <T,>(f: (x: T) => T, x: T): T => f(x);",
            "type Pair<T> = [T,T]; interface Box<T> { value: T }",
            "export interface Bag<T> extends Box<T> { get(): T }",
            "let x: readonly (string | number)[];",
        ] {
            assert!(lower(&arena, text, Goal::Auto).is_ok(), "{text}");
        }
        let nested = |n| format!("let x: {}string{};", "A<".repeat(n), ">".repeat(n));
        assert!(lower(&arena, &nested(63), Goal::Auto).is_ok());
        assert_eq!(lower(&arena, &nested(64), Goal::Auto).err(), Some(2));
    }
}
