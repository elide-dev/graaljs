//! Experimental TypeScript frontend. No JS emission or type checking.
#![deny(
    unsafe_code,
    unsafe_op_in_unsafe_fn,
    clippy::undocumented_unsafe_blocks
)]

mod config;
mod direct;
#[allow(unsafe_code)] // All raw pointers and exported ABI functions live here.
mod seam;
use oxc_allocator::Allocator;
use oxc_ast::{
    AstKind, AstType,
    ast::{Comment, ExportSpecifier, Expression, ImportDeclarationSpecifier},
};
use oxc_ast_visit::Visit;
use oxc_parser::{ParseOptions, Parser};
use oxc_span::{GetSpan, SourceType, Span};

// Keep the runtime parser options aligned with Elide. Spell out each field
// so an Oxc option change requires an explicit decision here. Both frontends
// run semantic checks, which require precomputed identifier hashes.
fn parser_options(commonjs: bool, module_record: bool) -> ParseOptions {
    ParseOptions {
        parse_regular_expression: false,
        allow_return_outside_function: commonjs,
        preserve_parens: true,
        allow_v8_intrinsics: false,
        enable_ident_hashes: true,
        build_module_record: module_record,
    }
}

struct Fact {
    kind: AstType,
    owner_kind: AstType,
    span: Span,
    owner: Span,
    parent: Option<u32>,
}

#[derive(Clone, Copy)]
struct Frame {
    span: Span,
    kind: AstType,
    in_type: bool,
    parent: Option<u32>,
    assertion: Option<Span>,
}

#[derive(Default)]
struct Scan<'s> {
    source: &'s str,
    comments: &'s [Comment],
    typed: bool,
    runtime_module: bool,
    edits: Vec<(Span, bool)>,
    facts: Vec<Fact>,
    // Each entry carries the nearest type node and its executable owner.
    stack: Vec<Frame>,
    error: Option<String>,
}

// An explicit empty list still requests evaluation. A default or namespace
// import is always a value specifier in a mixed declaration.
fn only_type_imports(specs: &[ImportDeclarationSpecifier<'_>]) -> bool {
    !specs.is_empty()
        && specs.iter().all(|s| {
            matches!(s, ImportDeclarationSpecifier::ImportSpecifier(i) if i.import_kind.is_type())
        })
}

fn only_type_exports(specs: &[ExportSpecifier<'_>]) -> bool {
    !specs.is_empty() && specs.iter().all(|s| s.export_kind.is_type())
}

impl<'s> Scan<'s> {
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
            Some(b',') if next < limit => self.edits.push((Span::new(next, next + 1), false)),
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
                self.edits.push((Span::new(start, c.span.start), false));
            }
            start = c.span.end;
        }
        if start < span.end {
            self.edits.push((Span::new(start, span.end), false));
        }
        self.erase_separator(span.end, limit, b'}');
    }
}

impl<'a> Visit<'a> for Scan<'_> {
    fn enter_node(&mut self, node: AstKind<'a>) {
        use AstKind::*;
        let span = node.span();
        let enclosing = self.stack.last().copied().unwrap_or(Frame {
            span,
            kind: node.ty(),
            parent: None,
            in_type: false,
            assertion: None,
        });
        let mut edit = None;
        let mut assertion = None;
        if !enclosing.in_type {
            match node {
                // A bare string after erasure could start a directive prologue.
                ExpressionStatement(s)
                    if matches!(
                        s.expression.get_inner_expression(),
                        Expression::StringLiteral(_)
                    ) && !matches!(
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
                TSEnumDeclaration(_)
                | TSNamespaceDeclaration(_)
                | TSImportEqualsDeclaration(_)
                | TSExportAssignment(_)
                | Decorator(_) => {
                    self.error.get_or_insert_with(|| {
                        format!("{:?} is not erasable at byte {}", node.ty(), span.start)
                    });
                }
                FormalParameter(p) if p.accessibility.is_some() || p.readonly || p.r#override => {
                    self.error.get_or_insert_with(|| {
                        format!("parameter property at byte {}", span.start)
                    });
                }
                TSThisParameter(p) => {
                    // Erase the keyword and separator separately so the
                    // annotation still belongs to the TSThisParameter.
                    self.edits.push((p.this_span, false));
                    self.erase_separator(p.span.end, enclosing.span.end, b')');
                }
                FormalParameter(p) if p.optional => {
                    let start = self.next_token(p.pattern.span().end, span.end);
                    if self.source.as_bytes().get(start as usize) == Some(&b'?') {
                        self.edits.push((Span::new(start, start + 1), false));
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
                ImportDeclaration(d)
                    if d.import_kind.is_type()
                        || d.specifiers.as_ref().is_some_and(|s| only_type_imports(s)) =>
                {
                    edit = Some(span)
                }
                ExportNamedDeclaration(d)
                    if d.export_kind.is_type() || only_type_exports(&d.specifiers) =>
                {
                    edit = Some(span)
                }
                ExportFromDeclaration(d)
                    if d.export_kind.is_type() || only_type_exports(&d.specifiers) =>
                {
                    edit = Some(span)
                }
                ExportAllDeclaration(d) if d.export_kind.is_type() => edit = Some(span),
                ExportDeclaration(d)
                    if matches!(
                        d.declaration,
                        oxc_ast::ast::Declaration::TSInterfaceDeclaration(_)
                            | oxc_ast::ast::Declaration::TSTypeAliasDeclaration(_)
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
                    if !matches!(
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
                    if prefix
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
        if let Some(range) = edit {
            // Keep a statement boundary so an adjacent call cannot attach to a previous expression.
            let statement = node.as_module_declaration_kind().is_some()
                || matches!(node, TSTypeAliasDeclaration(_) | TSInterfaceDeclaration(_));
            if matches!(node, ImportSpecifier(_) | ExportSpecifier(_)) {
                self.erase_specifier(range, enclosing.span.end);
            } else {
                self.edits.push((range, statement));
            }
        } else if !enclosing.in_type && node.as_module_declaration_kind().is_some() {
            self.runtime_module = true;
        }
        // Assertions wrap runtime expressions. Keep traversing the executable child.
        let in_type = enclosing.in_type || edit == Some(span) || enclosing.assertion == Some(span);
        if in_type {
            let mut frame = Frame {
                in_type: true,
                assertion: None,
                ..enclosing
            };
            if self.typed {
                frame.parent = Some(self.facts.len() as u32);
                self.facts.push(Fact {
                    kind: node.ty(),
                    span,
                    owner: enclosing.span,
                    owner_kind: enclosing.kind,
                    parent: enclosing.parent,
                });
            }
            self.stack.push(frame);
        } else {
            self.stack.push(Frame {
                span,
                kind: node.ty(),
                in_type: false,
                parent: None,
                assertion,
            });
        }
    }

    fn leave_node(&mut self, _: AstKind<'a>) {
        self.stack.pop();
    }
}

fn word(out: &mut Vec<u8>, value: u32) {
    out.extend(value.to_le_bytes());
}
fn bounds(out: &mut Vec<u8>, span: Span) {
    word(out, span.start);
    word(out, span.end);
}

fn parse(text: &str, typed: bool, module: bool) -> Result<Vec<u8>, String> {
    let arena = Allocator::default();
    let grammar = if module {
        SourceType::ts().with_module(true)
    } else {
        SourceType::ts()
    };
    let result = Parser::new(&arena, text, grammar)
        .with_options(parser_options(false, false))
        .parse();
    if let Some(error) = result.diagnostics.first() {
        let offset = error.labels.first().map_or(0, |label| label.offset());
        return Err(format!("{error} at byte {offset}"));
    }
    if let Some(error) = oxc_semantic::SemanticBuilder::new_compiler()
        .build(&result.program)
        .diagnostics
        .first()
    {
        let offset = error.labels.first().map_or(0, |label| label.offset());
        return Err(format!("{error} at byte {offset}"));
    }
    let mut scan = Scan {
        source: text,
        comments: &result.program.comments,
        typed,
        ..Default::default()
    };
    scan.visit_program(&result.program);
    if let Some(message) = scan.error {
        return Err(message);
    }
    let mut out = Vec::new();
    word(&mut out, u32::from(module || scan.runtime_module));
    word(&mut out, scan.edits.len() as u32);
    for (span, statement) in scan.edits {
        bounds(&mut out, span);
        word(&mut out, u32::from(statement));
    }
    word(&mut out, scan.facts.len() as u32);
    for fact in scan.facts {
        bounds(&mut out, fact.span);
        bounds(&mut out, fact.owner);
        word(&mut out, fact.parent.unwrap_or(u32::MAX));
        for kind in [fact.kind, fact.owner_kind] {
            let name = format!("{kind:?}");
            word(&mut out, name.len() as u32);
            out.extend(name.as_bytes());
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_script_has_no_edits_or_facts() {
        assert_eq!(parse("", true, false).unwrap(), [0; 12]);
    }

    #[test]
    fn module_detection_ignores_type_only_exports() {
        for (source, module) in [
            ("export type X = number;", 0),
            ("import { type T, type U as V } from 'm';", 0),
            ("type X = number; export { type X };", 0),
            ("export { type X, type Y } from 'm';", 0),
            ("import {} from 'm';", 1),
            ("export {} from 'm';", 1),
            ("import x, { type X } from 'm';", 1),
            ("import { type as value, type X } from 'm';", 1),
            ("export { type X, x as y } from 'm';", 1),
            ("export const x: number = 42;", 1),
            ("export {};", 1),
        ] {
            assert_eq!(parse(source, false, false).unwrap()[0], module);
            assert_eq!(parse(source, false, true).unwrap()[0], 1);
        }
    }

    #[test]
    fn mixed_specifiers_preserve_comments_and_statement_boundaries() {
        let source = "import { type /*,*/ T /*,*/, value, type X //,\r\n, } from 'm';";
        let arena = Allocator::default();
        let parsed = Parser::new(&arena, source, SourceType::ts()).parse();
        assert!(parsed.diagnostics.is_empty());
        let mut scan = Scan {
            source,
            comments: &parsed.program.comments,
            typed: true,
            ..Default::default()
        };
        scan.visit_program(&parsed.program);
        assert!(scan.error.is_none());
        let edits = scan
            .edits
            .iter()
            .map(|(span, statement)| (span.source_text(source), *statement))
            .collect::<Vec<_>>();
        assert_eq!(
            edits,
            [
                ("type ", false),
                (" T", false),
                (",", false),
                ("type X", false),
                (",", false)
            ]
        );
        assert_eq!(scan.facts[0].span.source_text(source), "type /*,*/ T");
        assert_eq!(scan.facts[0].owner_kind, AstType::ImportDeclaration);
    }

    #[test]
    fn reject_unsafe_erasure() {
        for source in [
            "function f() { return <number>\n42; }",
            "class Foo { constructor(private x: number) {} }",
            "enum Mode { First }",
        ] {
            assert!(parse(source, true, false).is_err(), "{source}");
        }
    }
}
