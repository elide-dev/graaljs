//! Narrow, fail-closed script lowering. The only native data that Java sees is
//! a contiguous postorder slice allocated alongside the Oxc AST.
use super::seam::bindings::IrOp;
use oxc_allocator::{Allocator, ArenaVec};
use oxc_ast::ast::{BindingPattern, Expression, Statement, TSType, VariableDeclarationKind};
use oxc_parser::Parser;
use oxc_span::{GetSpan, SourceType, Span};

// Wire tags shared with DirectIR.java. See typescript.seam.
const NUMBER: u32 = 1;
const REFERENCE: u32 = 2;
const PARENS: u32 = 3;
const BINARY: u32 = 4;
const EXPRESSION: u32 = 5;
const ANNOTATION: u32 = 6;
const BINDING: u32 = 7;

struct Lower<'a> {
    text: &'a str,
    ops: ArenaVec<'a, IrOp>,
}

impl Lower<'_> {
    fn emit(&mut self, tag: u32, span: Span, aux: u32, bits: u64) {
        self.ops.push(IrOp {
            tag,
            start: span.start,
            finish: span.end,
            aux,
            bits,
        });
    }

    fn expression(&mut self, expr: &Expression<'_>, depth: usize) -> Option<()> {
        if depth > 128 {
            return None;
        }
        match expr {
            Expression::NumericLiteral(n) => self.emit(NUMBER, n.span, 0, n.value.to_bits()),
            Expression::Identifier(id) if id.span.source_text(self.text) == id.name.as_str() => {
                self.emit(REFERENCE, id.span, 0, 0)
            }
            Expression::ParenthesizedExpression(p) => {
                self.expression(&p.expression, depth + 1)?;
                self.emit(PARENS, p.span, 0, 0);
            }
            Expression::BinaryExpression(b) => {
                let op = b.operator.as_str();
                if !matches!(op, "+" | "-" | "*" | "/" | "%") {
                    return None;
                }
                let gap = Span::new(b.left.span().end, b.right.span().start).source_text(self.text);
                if gap.trim() != op {
                    return None;
                }
                let pos = b.right.span().start - gap.trim_start().len() as u32;
                self.expression(&b.left, depth + 1)?;
                self.expression(&b.right, depth + 1)?;
                self.emit(
                    BINARY,
                    Span::new(pos, pos + 1),
                    u32::from(op.as_bytes()[0]),
                    0,
                );
            }
            _ => return None,
        }
        Some(())
    }

    fn statement(&mut self, stmt: &Statement<'_>) -> Option<()> {
        match stmt {
            Statement::ExpressionStatement(s) => {
                self.expression(&s.expression, 0)?;
                self.emit(EXPRESSION, s.span, 0, 0);
            }
            Statement::VariableDeclaration(d)
                if !d.declare && d.kind == VariableDeclarationKind::Const =>
            {
                let [v] = d.declarations.as_slice() else {
                    return None;
                };
                let BindingPattern::BindingIdentifier(id) = &v.id else {
                    return None;
                };
                if v.definite || id.span.source_text(self.text) != id.name.as_str() {
                    return None;
                }
                self.expression(v.init.as_ref()?, 0)?;
                if let Some(annotation) = &v.type_annotation {
                    let TSType::TSNumberKeyword(n) = &annotation.type_annotation else {
                        return None;
                    };
                    self.emit(
                        ANNOTATION,
                        annotation.span,
                        n.span.start,
                        u64::from(v.span.start) << 32 | u64::from(v.span.end),
                    );
                }
                self.emit(BINDING, d.span, id.span.start, u64::from(id.span.end));
            }
            _ => return None,
        }
        Some(())
    }
}

pub fn lower<'a>(arena: &'a Allocator, text: &'a str) -> Result<&'a mut [IrOp], i32> {
    let parsed = Parser::new(arena, text, SourceType::ts().with_module(false)).parse();
    if !parsed.diagnostics.is_empty() {
        return Err(1);
    }
    let program = parsed.program;
    if !program.directives.is_empty() || program.hashbang.is_some() {
        return Err(2);
    }
    let mut lower = Lower {
        text,
        ops: ArenaVec::with_capacity_in(program.body.len() * 8, &arena),
    };
    for stmt in &program.body {
        lower.statement(stmt).ok_or(2)?;
    }
    // Oxc defers early errors to its semantic pass. Never translate unchecked IR.
    if !oxc_semantic::SemanticBuilder::new_compiler()
        .build(&program)
        .diagnostics
        .is_empty()
    {
        return Err(1);
    }
    Ok(lower.ops.into_arena_slice_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_const_postorder() {
        let arena = Allocator::default();
        let text = "const π: number = 40 + 2; π";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                NUMBER, NUMBER, BINARY, ANNOTATION, BINDING, REFERENCE, EXPRESSION
            ]
        );
        assert_eq!(f64::from_bits(ops[0].bits), 40.);
        assert_eq!(&text[ops[4].aux as usize..ops[4].bits as usize], "π");
        assert_eq!(ops[2].aux, u32::from(b'+'));
    }

    #[test]
    fn lowering_depth_is_bounded() {
        let arena = Allocator::default();
        let expression = |depth| format!("{}1{}", "(".repeat(depth), ")".repeat(depth));
        assert!(lower(&arena, &expression(128)).is_ok());
        assert_eq!(lower(&arena, &expression(129)).err(), Some(2));
    }

    #[test]
    fn no_partial_programs() {
        let arena = Allocator::default();
        for text in [
            "const x = 1; x()",
            "const a: string = 42",
            "1; function f() {}",
            "42 as number",
        ] {
            assert_eq!(lower(&arena, text).err(), Some(2));
        }
        for invalid in [
            "const x: = 1",
            "const let = 1; let",
            "const a = 1; const a = 2;",
        ] {
            assert_eq!(lower(&arena, invalid).err(), Some(1), "{invalid}");
        }
    }
}
