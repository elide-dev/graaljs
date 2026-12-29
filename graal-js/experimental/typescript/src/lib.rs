//! Experimental TypeScript frontend. No JS emission or type checking.
#![deny(
    unsafe_code,
    unsafe_op_in_unsafe_fn,
    clippy::undocumented_unsafe_blocks
)]

mod config;
mod native;
#[allow(unsafe_code)] // All raw pointers and exported ABI functions live here.
mod seam;
use crate::seam::bindings::{OxcEdit, OxcFact};
use oxc_allocator::{Allocator, ArenaVec};
use oxc_ast::{
    AstKind, AstType,
    ast::{Comment, ExportSpecifier, Expression, ImportDeclarationSpecifier, Program},
};
use oxc_ast_visit::Visit;
use oxc_parser::{ParseOptions, Parser};
use oxc_semantic::{ScopeFlags, ScopeId, Semantic, SemanticBuilder, Stats};
use oxc_span::{GetSpan, SourceType, Span};
use std::cell::Cell;

// Both frontends need parenthesized source ranges and identifier hashes
// for semantic checks. Keep the defaults for intrinsics and optional regex
// parsing even if another embedder dependency enables that Cargo feature.
pub(crate) fn parse_program<'a>(
    arena: &'a Allocator,
    text: &'a str,
    grammar: SourceType,
    commonjs: bool,
) -> Result<Program<'a>, String> {
    let options = ParseOptions {
        allow_return_outside_function: commonjs,
        preserve_parens: true,
        enable_ident_hashes: true,
        build_module_record: false,
        ..ParseOptions::default()
    };
    let result = Parser::new(arena, text, grammar)
        .with_options(options)
        .parse();
    if let Some(error) = result.diagnostics.first() {
        let offset = error.labels.first().map_or(0, |label| label.offset());
        return Err(format!("{error} at byte {offset}"));
    }
    Ok(result.program)
}

pub(crate) fn check_program<'a>(
    program: &'a Program<'a>,
    stats: Stats,
) -> Result<Semantic<'a>, String> {
    // Reuse the bounded visitor's sizing counts instead of having Oxc
    // traverse the whole AST again before checking semantics.
    #[cfg(debug_assertions)]
    stats.assert_accurate(Stats::count(program));
    let checked = SemanticBuilder::new_compiler()
        .with_stats(stats)
        .build(program);
    #[cfg(debug_assertions)]
    stats.assert_accurate(checked.semantic.stats());
    if let Some(error) = checked.diagnostics.first() {
        let offset = error.labels.first().map_or(0, |label| label.offset());
        return Err(format!("{error} at byte {offset}"));
    }
    Ok(checked.semantic)
}

#[derive(Clone, Copy)]
struct Frame {
    span: Span,
    kind: AstType,
    type_depth: u32,
    in_function: bool,
    parent: u32,
    assertion: Option<Span>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Output {
    Edits,
    EditsAndFacts,
    Facts,
}

struct Scan<'s, 'a> {
    source: &'s str,
    comments: &'s [Comment],
    output: Output,
    stats: Stats,
    declarations: bool,
    runtime_module: bool,
    module_syntax: bool,
    top_level_await: bool,
    top_level_return: bool,
    has_await_reference: bool,
    has_module_bindings: bool,
    has_aliases: bool,
    has_namespace: bool,
    export_assignment: bool,
    edits: ArenaVec<'a, OxcEdit>,
    facts: ArenaVec<'a, OxcFact>,
    // Each entry carries the nearest type node and its executable owner.
    stack: ArenaVec<'a, Frame>,
    error: Option<String>,
}

// An explicit empty list still requests evaluation. A default or namespace
// import is always a value specifier in a mixed declaration.
fn only_type_imports(specs: &[ImportDeclarationSpecifier<'_>]) -> bool {
    !specs.is_empty() && specs.iter().all(type_import)
}

fn type_import(spec: &ImportDeclarationSpecifier<'_>) -> bool {
    matches!(spec, ImportDeclarationSpecifier::ImportSpecifier(i) if i.import_kind.is_type())
}

fn only_type_exports(specs: &[ExportSpecifier<'_>]) -> bool {
    !specs.is_empty() && specs.iter().all(|s| s.export_kind.is_type())
}

fn erased_declaration(decl: &oxc_ast::ast::Declaration<'_>) -> bool {
    use oxc_ast::ast::Declaration::*;
    match decl {
        VariableDeclaration(d) => d.declare,
        FunctionDeclaration(d) => d.is_typescript_syntax(),
        ClassDeclaration(d) => d.declare,
        TSNamespaceDeclaration(d) => d.declare,
        TSEnumDeclaration(d) => d.declare,
        TSImportEqualsDeclaration(d) => d.import_kind.is_type(),
        TSInterfaceDeclaration(_)
        | TSTypeAliasDeclaration(_)
        | TSExternalModuleDeclaration(_)
        | TSGlobalDeclaration(_) => true,
    }
}

impl<'s> Scan<'s, '_> {
    fn erase(&mut self, span: Span, statement: bool) {
        self.edits.push(OxcEdit {
            start: span.start,
            finish: span.end,
            statement: u32::from(statement),
        });
    }

    fn comments_from(&self, offset: u32) -> &'s [Comment] {
        &self.comments[self.comments.partition_point(|c| c.span.start < offset)..]
    }

    // Oxc already identified all comment spans. Looking for a comma in raw
    // text could erase punctuation inside a comment and leave a double comma.
    fn next_token(&self, offset: u32, limit: u32) -> u32 {
        let mut cursor = offset;
        let mut comments = self.comments_from(offset).iter();
        loop {
            let tail = Span::new(cursor, limit)
                .source_text(self.source)
                .trim_start_matches(|c: char| c.is_whitespace() || c == '\u{feff}');
            let next = limit - tail.len() as u32;
            if let Some(c) = comments.next()
                && c.span.start == next
                && c.span.end <= limit
            {
                cursor = c.span.end;
            } else {
                return next;
            }
        }
    }

    // Remove the following comma, if present. When an erased item was last,
    // the previous value's separator is a legal JavaScript trailing comma.
    fn erase_separator(&mut self, offset: u32, limit: u32, close: u8) {
        let next = self.next_token(offset, limit);
        match self.source.as_bytes().get(next as usize) {
            Some(b',') if next < limit => self.erase(Span::new(next, next + 1), false),
            Some(&b) if b == close && next < limit => {}
            _ => {
                self.error
                    .get_or_insert_with(|| format!("missing list separator at byte {next}"));
            }
        }
    }

    fn erase_specifier(&mut self, span: Span, limit: u32) {
        // Keep comments even between "type", the imported name and its alias.
        // The metadata still describes the original, unsplit Oxc node.
        let mut start = span.start;
        for c in self.comments_from(start) {
            if c.span.start >= span.end {
                break;
            }
            if start < c.span.start {
                self.erase(Span::new(start, c.span.start), false);
            }
            start = c.span.end;
        }
        if start < span.end {
            self.erase(Span::new(start, span.end), false);
        }
        self.erase_separator(span.end, limit, b'}');
    }
}

// Bound recursive edges before Oxc's semantic traversal. A sequence such as
// a+b+c+... is shallow input to the parser but a deep left spine in the AST.
// Include room for a type subtree inside a nested executable expression.
const MAX_TYPE_DEPTH: usize = 128;
const MAX_SCAN_DEPTH: usize = 2 * MAX_TYPE_DEPTH + 8;

macro_rules! bounded_walk {
    ($visit:ident, $walk:ident, $ty:ident) => {
        fn $visit(&mut self, node: &oxc_ast::ast::$ty<'a>) {
            if self.stack.len() > MAX_SCAN_DEPTH {
                self.error
                    .get_or_insert_with(|| "TypeScript syntax nesting limit exceeded".into());
            } else if self.error.is_none() {
                oxc_ast_visit::walk::$walk(self, node);
            }
        }
    };
}

impl<'a> Visit<'a> for Scan<'_, '_> {
    bounded_walk!(visit_expression, walk_expression, Expression);
    bounded_walk!(visit_statement, walk_statement, Statement);
    bounded_walk!(visit_jsx_element, walk_jsx_element, JSXElement);
    bounded_walk!(visit_jsx_fragment, walk_jsx_fragment, JSXFragment);
    bounded_walk!(
        visit_jsx_member_expression,
        walk_jsx_member_expression,
        JSXMemberExpression
    );
    bounded_walk!(
        visit_ts_namespace_declaration,
        walk_ts_namespace_declaration,
        TSNamespaceDeclaration
    );
    bounded_walk!(visit_binding_pattern, walk_binding_pattern, BindingPattern);
    bounded_walk!(
        visit_assignment_target,
        walk_assignment_target,
        AssignmentTarget
    );
    bounded_walk!(visit_ts_type, walk_ts_type, TSType);
    bounded_walk!(visit_ts_type_name, walk_ts_type_name, TSTypeName);
    bounded_walk!(
        visit_ts_tuple_element,
        walk_ts_tuple_element,
        TSTupleElement
    );

    fn enter_scope(&mut self, _: ScopeFlags, _: &Cell<Option<ScopeId>>) {
        self.stats.scopes += 1;
    }

    fn enter_node(&mut self, node: AstKind<'a>) {
        use AstKind::*;
        // Match oxc_semantic::Stats::count, including identifiers inside types.
        self.stats.nodes += 1;
        match node {
            BindingIdentifier(_) | TSEnumMember(_) => self.stats.symbols += 1,
            IdentifierReference(_) => self.stats.references += 1,
            _ => {}
        }
        let span = node.span();
        let enclosing = self.stack.last().copied().unwrap_or(Frame {
            span,
            kind: node.ty(),
            parent: u32::MAX,
            in_function: false,
            type_depth: 0,
            assertion: None,
        });
        let mut edit = None;
        let mut assertion = None;
        if self.declarations && self.stack.len() == 1 {
            // In declaration grammar the whole statement, including its name
            // and signature, is type information owned by the Program.
            edit = Some(span);
        } else if enclosing.type_depth == 0 {
            // Use the same bounded Oxc traversal for source goals and facts.
            // A top-level block does not introduce a function boundary.
            match node {
                AwaitExpression(_) if !enclosing.in_function => self.top_level_await = true,
                ForOfStatement(s) if s.r#await && !enclosing.in_function => {
                    self.top_level_await = true
                }
                VariableDeclaration(d)
                    if d.kind == oxc_ast::ast::VariableDeclarationKind::AwaitUsing
                        && !enclosing.in_function =>
                {
                    self.top_level_await = true;
                }
                ReturnStatement(_) if !enclosing.in_function => self.top_level_return = true,
                IdentifierReference(id) if !enclosing.in_function && id.name == "await" => {
                    self.has_await_reference = true;
                }
                // A bare string after erasure could start a directive prologue.
                ExpressionStatement(s)
                    if self.output != Output::Facts
                        && matches!(
                            s.expression.get_inner_expression(),
                            Expression::StringLiteral(_)
                        )
                        && !matches!(
                            s.expression,
                            Expression::StringLiteral(_) | Expression::ParenthesizedExpression(_)
                        ) =>
                {
                    self.error.get_or_insert_with(|| {
                        format!("erasure could create a directive at byte {}", span.start)
                    });
                }
                ImportSpecifier(d) if d.import_kind.is_type() => edit = Some(span),
                ExportSpecifier(d) if d.export_kind.is_type() => edit = Some(span),
                VariableDeclaration(d) if d.declare => edit = Some(span),
                Function(d) if d.is_typescript_syntax() => edit = Some(span),
                Class(d) if d.declare => edit = Some(span),
                TSEnumDeclaration(d) if d.declare => edit = Some(span),
                TSNamespaceDeclaration(d) if d.declare => edit = Some(span),
                TSExternalModuleDeclaration(_)
                | TSGlobalDeclaration(_)
                | TSNamespaceExportDeclaration(_) => edit = Some(span),
                TSEnumDeclaration(_) | TSNamespaceDeclaration(_) | Decorator(_)
                    if self.output != Output::Facts =>
                {
                    self.error.get_or_insert_with(|| {
                        format!("{:?} is not erasable at byte {}", node.ty(), span.start)
                    });
                }
                TSNamespaceDeclaration(_) => self.has_namespace = true,
                TSImportEqualsDeclaration(d) if d.import_kind.is_type() => {
                    self.module_syntax |= enclosing.kind == AstType::Program;
                    edit = Some(span);
                }
                TSExportAssignment(_) if self.output == Output::Facts => {
                    self.export_assignment = true
                }
                TSImportEqualsDeclaration(_) if self.output == Output::Facts => {
                    self.has_aliases |= enclosing.kind == AstType::Program;
                }
                TSImportEqualsDeclaration(_) | TSExportAssignment(_) => {
                    self.error.get_or_insert_with(|| {
                        format!("{:?} is not erasable at byte {}", node.ty(), span.start)
                    });
                }
                FormalParameter(p)
                    if self.output != Output::Facts
                        && (p.accessibility.is_some() || p.readonly || p.r#override) =>
                {
                    self.error.get_or_insert_with(|| {
                        format!("parameter property at byte {}", span.start)
                    });
                }
                TSThisParameter(p) if self.output != Output::Facts => {
                    // Erase the keyword and separator separately so the
                    // annotation still belongs to the TSThisParameter.
                    self.erase(p.this_span, false);
                    self.erase_separator(p.span.end, enclosing.span.end, b')');
                }
                FormalParameter(p) if p.optional && self.output != Output::Facts => {
                    let start = self.next_token(p.pattern.span().end, span.end);
                    if self.source.as_bytes().get(start as usize) == Some(&b'?') {
                        self.erase(Span::new(start, start + 1), false);
                    } else {
                        self.error
                            .get_or_insert_with(|| "unsupported optional parameter trivia".into());
                    }
                }
                TSTypeAnnotation(_)
                | TSTypeParameterDeclaration(_)
                | TSTypeParameterInstantiation(_)
                | TSTypeAliasDeclaration(_)
                | TSInterfaceDeclaration(_) => edit = Some(span),
                ImportDeclaration(d) => {
                    if d.import_kind.is_type()
                        || d.specifiers.as_ref().is_some_and(|s| only_type_imports(s))
                    {
                        edit = Some(span);
                    } else if d.specifiers.as_ref().is_some_and(|s| !s.is_empty()) {
                        self.has_module_bindings = true;
                    }
                }
                ExportNamedDeclaration(d)
                    if d.export_kind.is_type() || only_type_exports(&d.specifiers) =>
                {
                    edit = Some(span)
                }
                ExportNamedDeclaration(d) if !d.specifiers.is_empty() => {
                    self.has_module_bindings = true;
                }
                ExportDefaultDeclaration(d)
                    if matches!(
                        &d.declaration,
                        oxc_ast::ast::ExportDefaultDeclarationKind::Identifier(_)
                    ) =>
                {
                    self.has_module_bindings = true;
                }
                ExportFromDeclaration(d)
                    if d.export_kind.is_type() || only_type_exports(&d.specifiers) =>
                {
                    edit = Some(span)
                }
                ExportAllDeclaration(d) if d.export_kind.is_type() => edit = Some(span),
                ExportDeclaration(d) if erased_declaration(&d.declaration) => edit = Some(span),
                ExportDefaultDeclaration(d)
                    if matches!(
                        &d.declaration,
                        oxc_ast::ast::ExportDefaultDeclarationKind::TSInterfaceDeclaration(_)
                    ) || matches!(&d.declaration,
                        oxc_ast::ast::ExportDefaultDeclarationKind::FunctionDeclaration(f) if f.is_typescript_syntax()
                    ) =>
                {
                    edit = Some(span)
                }
                TSAsExpression(e) => {
                    assertion = Some(e.type_annotation.span());
                    edit = Some(Span::new(e.expression.span().end, span.end));
                }
                TSSatisfiesExpression(e) => {
                    assertion = Some(e.type_annotation.span());
                    edit = Some(Span::new(e.expression.span().end, span.end));
                }
                TSNonNullExpression(e) => edit = Some(Span::new(e.expression.span().end, span.end)),
                // Prefix removal can turn an object result into a block or a
                // function expression into a declaration. Require grouping.
                TSTypeAssertion(e)
                    if self.output != Output::Facts
                        && !matches!(
                            e.expression,
                            Expression::NumericLiteral(_)
                                | Expression::Identifier(_)
                                | Expression::ParenthesizedExpression(_)
                        ) =>
                {
                    self.error.get_or_insert_with(|| {
                        format!("group the asserted expression at byte {}", span.start)
                    });
                }
                TSTypeAssertion(e) => {
                    assertion = Some(e.type_annotation.span());
                    let prefix = Span::new(span.start, e.expression.span().start);
                    // "return <T>\nx" would become a bare return.
                    if self.output != Output::Facts
                        && prefix
                            .source_text(self.source)
                            .contains(['\n', '\r', '\u{2028}', '\u{2029}'])
                    {
                        self.error
                            .get_or_insert_with(|| "multiline angle assertion".into());
                    }
                    edit = Some(prefix);
                }
                _ => {}
            }
        }
        if enclosing.type_depth == 0
            && !matches!(node, TSExportAssignment(_))
            && ((node.is_module_declaration() && enclosing.kind == AstType::Program)
                || matches!(node, ImportMeta(_)))
        {
            self.module_syntax = true;
            self.runtime_module |= edit.is_none();
        }
        if let Some(range) = edit
            && self.output != Output::Facts
        {
            // Keep a statement boundary so an adjacent call cannot attach to a previous expression.
            let statement = node.is_module_declaration()
                || matches!(
                    node,
                    TSTypeAliasDeclaration(_)
                        | TSInterfaceDeclaration(_)
                        | Function(_)
                        | Class(_)
                        | VariableDeclaration(_)
                        | TSEnumDeclaration(_)
                        | TSNamespaceDeclaration(_)
                        | TSImportEqualsDeclaration(_)
                        | TSExternalModuleDeclaration(_)
                        | TSGlobalDeclaration(_)
                );
            if matches!(node, ImportSpecifier(_) | ExportSpecifier(_)) {
                self.erase_specifier(range, enclosing.span.end);
            } else {
                self.erase(range, statement);
            }
        }
        // Assertions wrap runtime expressions. Keep traversing the executable child.
        let in_type =
            enclosing.type_depth > 0 || edit == Some(span) || enclosing.assertion == Some(span);
        if in_type {
            if self.output == Output::Facts && enclosing.type_depth > MAX_TYPE_DEPTH as u32 {
                self.error
                    .get_or_insert_with(|| "type annotation exceeds parser depth".into());
            }
            let mut frame = Frame {
                type_depth: enclosing.type_depth + 1,
                assertion: None,
                ..enclosing
            };
            if self.output != Output::Edits {
                frame.parent = self.facts.len() as u32;
                self.facts.push(OxcFact {
                    start: span.start,
                    finish: span.end,
                    ownerStart: enclosing.span.start,
                    ownerFinish: enclosing.span.end,
                    parent: enclosing.parent,
                    kind: node.ty() as u32,
                    ownerKind: enclosing.kind as u32,
                });
            }
            self.stack.push(frame);
        } else {
            self.stack.push(Frame {
                span,
                kind: node.ty(),
                type_depth: 0,
                parent: u32::MAX,
                in_function: enclosing.in_function || node.is_function_like(),
                assertion,
            });
        }
    }

    fn leave_node(&mut self, _: AstKind<'a>) {
        self.stack.pop();
    }
}

fn declarations<'a>(arena: &'a Allocator, text: &'a str) -> Result<&'a mut [OxcFact], String> {
    let program = parse_program(arena, text, SourceType::d_ts(), false)?;
    let scan = scan(arena, &program, Output::Facts)?;
    check_program(&program, scan.stats)?;
    Ok(scan.facts.into_arena_slice_mut())
}

type StripOutput<'a> = (&'a mut [OxcEdit], &'a mut [OxcFact], bool);

fn parse_strip<'a>(
    arena: &'a Allocator,
    text: &str,
    typed: bool,
    module: bool,
) -> Result<StripOutput<'a>, String> {
    let grammar = if module {
        SourceType::ts().with_module(true)
    } else {
        SourceType::ts()
    };
    let program = parse_program(arena, text, grammar, false)?;
    let output = if typed {
        Output::EditsAndFacts
    } else {
        Output::Edits
    };
    let scan = scan(arena, &program, output)?;
    check_program(&program, scan.stats)?;
    Ok((
        scan.edits.into_arena_slice_mut(),
        scan.facts.into_arena_slice_mut(),
        module || scan.runtime_module,
    ))
}

// Allocate metadata alongside the AST. Semantic validation must finish before
// publishing anything to the caller, including edits and type facts.
fn scan<'s, 'a>(
    arena: &'a Allocator,
    program: &'s Program<'_>,
    output: Output,
) -> Result<Scan<'s, 'a>, String> {
    let mut scan = Scan {
        source: program.source_text,
        comments: &program.comments,
        output,
        stats: Stats::default(),
        declarations: program.source_type.is_typescript_definition(),
        runtime_module: false,
        module_syntax: false,
        top_level_await: false,
        top_level_return: false,
        has_await_reference: false,
        has_module_bindings: false,
        has_aliases: false,
        has_namespace: false,
        export_assignment: false,
        edits: ArenaVec::new_in(&arena),
        facts: ArenaVec::new_in(&arena),
        // The stack grows before the first type fact. Reserve a shallow
        // traversal so those interleaved allocations rarely force a copy.
        stack: ArenaVec::with_capacity_in(16, &arena),
        error: None,
    };
    scan.visit_program(program);
    if let Some(message) = scan.error.take() {
        return Err(message);
    }
    Ok(scan)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn declaration_grammar_retains_complete_signatures_only() {
        let arena = Allocator::default();
        let text = "export const version: string; export class Box<T> { get value(): T; }";
        let facts = declarations(&arena, text).unwrap();
        assert_eq!(facts.iter().filter(|f| f.parent == u32::MAX).count(), 2);
        assert!(facts.iter().all(|f| f.ownerKind == AstType::Program as u32));
        assert!(declarations(&arena, "interface Broken { x: }").is_err());
    }

    #[test]
    fn scan_sizing_matches_oxc_for_every_projection() {
        for text in [
            "",
            // Consumers vendor src/ independently of the Java integration fixtures.
            "const ok = (n: number) => n > 0; for (let i = 0; i < 3; i++) { if (!ok(i)) continue; }",
            "async function f(): Promise<number> { const m = await import('./m'); return m.x; } await f();",
            "import {type T, x} from 'lib'; type Alias = T; export {x};",
            "var a; var a; function f<T>(v: T) { return () => v as T; }",
            "function f({x}: {x: number}) { try { return x; } catch (e) { throw e; } }",
        ] {
            let arena = Allocator::default();
            let program = parse_program(&arena, text, SourceType::ts(), false).unwrap();
            let expected = Stats::count(&program);
            for output in [Output::Facts, Output::Edits, Output::EditsAndFacts] {
                let actual = scan(&arena, &program, output).unwrap().stats;
                actual.assert_accurate(expected);
                assert_eq!(actual.symbols, expected.symbols, "{text}");
            }
        }
    }

    #[test]
    fn empty_script_has_no_edits_or_facts() {
        let arena = Allocator::default();
        let (edits, facts, module) = parse_strip(&arena, "", true, false).unwrap();
        assert!(edits.is_empty() && facts.is_empty() && !module);
    }

    #[test]
    fn module_detection_ignores_type_only_exports() {
        for (source, module) in [
            ("export type X = number;", false),
            ("import { type T, type U as V } from 'm';", false),
            ("type X = number; export { type X };", false),
            ("export { type X, type Y } from 'm';", false),
            ("import {} from 'm';", true),
            ("export {} from 'm';", true),
            ("import x, { type X } from 'm';", true),
            ("import { type as value, type X } from 'm';", true),
            ("export { type X, x as y } from 'm';", true),
            ("export const x: number = 42;", true),
            ("export {};", true),
        ] {
            let arena = Allocator::default();
            assert_eq!(parse_strip(&arena, source, false, false).unwrap().2, module);
            assert!(parse_strip(&arena, source, false, true).unwrap().2);
        }
    }

    #[test]
    fn mixed_specifiers_preserve_comments_and_statement_boundaries() {
        let source = "import { type /*,*/ T /*,*/, value, type X //,\r\n, } from 'm';";
        let arena = Allocator::default();
        let (edits, facts, module) = parse_strip(&arena, source, true, false).unwrap();
        assert!(module);
        let edits = edits
            .iter()
            .map(|edit| {
                (
                    Span::new(edit.start, edit.finish).source_text(source),
                    edit.statement,
                )
            })
            .collect::<Vec<_>>();
        assert_eq!(
            edits,
            [("type ", 0), (" T", 0), (",", 0), ("type X", 0), (",", 0)]
        );
        let first = facts[0];
        assert_eq!(
            Span::new(first.start, first.finish).source_text(source),
            "type /*,*/ T"
        );
        assert_eq!(first.ownerKind, AstType::ImportDeclaration as u32);
    }

    #[test]
    fn type_facts_borrow_only_the_parse_arena() {
        let arena = Allocator::default();
        let text = String::from("const π: number = 42;");
        let (edits, facts, _) = parse_strip(&arena, &text, true, false).unwrap();
        let (plain, empty, _) = parse_strip(&arena, &text, false, false).unwrap();
        drop(text);
        assert!(empty.is_empty());
        assert_eq!((plain.len(), edits.len(), facts.len()), (1, 1, 2));
        for edit in [plain[0], edits[0]] {
            assert_eq!((edit.start, edit.finish, edit.statement), (8, 16, 0));
        }
        assert_eq!(facts[0].kind, AstType::TSTypeAnnotation as u32);
        assert_eq!(facts[0].parent, u32::MAX);
        assert_eq!(facts[1].kind, AstType::TSNumberKeyword as u32);
        assert_eq!(facts[1].parent, 0);
        let ranges = arena.used_ranges();
        assert!(ranges.iter().any(|r| r.contains(&edits.as_ptr().cast())));
        assert!(ranges.iter().any(|r| r.contains(&facts.as_ptr().cast())));
    }

    #[test]
    fn native_and_typed_share_type_facts() {
        fn fields(fact: &OxcFact) -> [u32; 7] {
            [
                fact.start,
                fact.finish,
                fact.ownerStart,
                fact.ownerFinish,
                fact.parent,
                fact.kind,
                fact.ownerKind,
            ]
        }
        for text in [
            "const π: number = 42;",
            "type Pair<T> = [T, T]; const x: Pair<string> = ['a','b'];",
            "import { type T, value } from 'm'; function f(this: T, x?: T) { return value(x!); }",
        ] {
            let arena = Allocator::default();
            let (edits, typed, _) = parse_strip(&arena, text, true, false).unwrap();
            let parsed = native::parse(&arena, text, native::Goal::Auto, false).unwrap();
            assert!(!edits.is_empty() && !typed.is_empty());
            assert!(parsed.facts.iter().map(fields).eq(typed.iter().map(fields)));
        }
    }

    #[test]
    fn long_flat_expressions_stop_before_recursive_semantic_analysis() {
        let text = "1+".repeat(4096) + "1";
        for typed in [false, true] {
            let arena = Allocator::default();
            assert!(
                parse_strip(&arena, &text, typed, false)
                    .err()
                    .unwrap()
                    .contains("nesting limit")
            );
        }
        let arena = Allocator::default();
        assert_eq!(
            native::parse(&arena, &text, native::Goal::Auto, false)
                .err()
                .unwrap()
                .0,
            2
        );
    }

    #[test]
    fn native_runtime_declarations_are_distinct_from_erasure() {
        for source in [
            "enum E { A, B = A + 1, Str = 'str' }",
            "namespace N { export function f<T>(x:T){ return x; } }",
            "class C { constructor(public value: number){} }",
            "@sealed class C {}",
        ] {
            let arena = Allocator::default();
            native::parse(&arena, source, native::Goal::Auto, false).unwrap();
            assert!(parse_strip(&arena, source, true, false).is_err());
        }
    }

    #[test]
    fn reject_unsafe_erasure() {
        for source in [
            "function f() { return <number>\n42; }",
            "class Foo { constructor(private x: number) {} }",
            "enum Mode { First }",
        ] {
            assert!(
                parse_strip(&Allocator::default(), source, true, false).is_err(),
                "{source}"
            );
        }
    }
}
