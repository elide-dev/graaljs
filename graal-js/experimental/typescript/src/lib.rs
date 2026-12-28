//! Experimental TypeScript frontend. No JS emission or type checking.
#![deny(
    unsafe_code,
    unsafe_op_in_unsafe_fn,
    clippy::undocumented_unsafe_blocks
)]

mod direct;
#[allow(unsafe_code)] // All raw pointers and exported ABI functions live here.
mod seam;
use oxc_allocator::Allocator;
use oxc_ast::{AstKind, AstType, ast::Expression};
use oxc_ast_visit::Visit;
use oxc_parser::Parser;
use oxc_span::{GetSpan, SourceType, Span};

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
    typed: bool,
    runtime_module: bool,
    edits: Vec<(Span, bool)>,
    facts: Vec<Fact>,
    // Each entry carries the nearest type node and its executable owner.
    stack: Vec<Frame>,
    error: Option<String>,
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
                ImportSpecifier(d) if d.import_kind.is_type() => {
                    self.error
                        .get_or_insert_with(|| "use a separate import type declaration".into());
                }
                ExportSpecifier(d) if d.export_kind.is_type() => {
                    self.error
                        .get_or_insert_with(|| "use a separate export type declaration".into());
                }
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
                FormalParameter(p) if p.optional => {
                    let tail = &self.source[p.pattern.span().end as usize..span.end as usize];
                    let marker = tail.trim_start();
                    if marker.starts_with('?') {
                        let start = span.end - marker.len() as u32;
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
                ImportDeclaration(d) if d.import_kind.is_type() => edit = Some(span),
                ExportNamedDeclaration(d) if d.export_kind.is_type() => edit = Some(span),
                ExportFromDeclaration(d) if d.export_kind.is_type() => edit = Some(span),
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
            self.edits.push((range, statement));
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
    let result = Parser::new(&arena, text, grammar).parse();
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
            ("export const x: number = 42;", 1),
            ("export {};", 1),
        ] {
            assert_eq!(parse(source, false, false).unwrap()[0], module);
            assert_eq!(parse(source, false, true).unwrap()[0], 1);
        }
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
