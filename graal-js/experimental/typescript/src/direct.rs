//! Narrow, fail-closed script lowering. The only native data that Java sees is
//! a contiguous record stream allocated alongside the Oxc AST.
use super::seam::bindings::IrOp;
use oxc_allocator::{Allocator, ArenaVec};
use oxc_ast::ast::{
    AssignmentTarget, BindingPattern, Expression, Function, Statement, TSType, TSTypeAnnotation,
    VariableDeclarationKind,
};
use oxc_parser::Parser;
use oxc_span::{GetSpan, SourceType, Span};

// Wire tags shared with DirectIR.java. See typescript.seam.
const NUMBER: u32 = 1;
const REFERENCE: u32 = 2;
const PARENS: u32 = 3;
const BINARY: u32 = 4;
const EXPRESSION: u32 = 5;
const ANNOTATION: u32 = 6;
const CONST: u32 = 7;
const FUNCTION: u32 = 8;
const PARAMETER: u32 = 9;
const PARAMETER_TYPE: u32 = 10;
const RETURN_TYPE: u32 = 11;
const BODY: u32 = 12;
const CLOSE: u32 = 13;
const BLOCK: u32 = 14;
const CALL: u32 = 15;
const RETURN: u32 = 16;
const LET: u32 = 17;
const EMPTY_LET: u32 = 18;
const MAX_DEPTH: usize = 128;

#[derive(Clone, Copy)]
struct Context {
    depth: usize,
    in_function: bool,
    in_block: bool,
}

// Escaped identifiers and special bindings need additional parser flags.
fn plain_name(text: &str, span: Span, name: &str) -> bool {
    !matches!(name, "arguments" | "eval") && span.source_text(text) == name
}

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
        if depth > MAX_DEPTH {
            return None;
        }
        match expr {
            Expression::NumericLiteral(n) => self.emit(NUMBER, n.span, 0, n.value.to_bits()),
            Expression::Identifier(id) if plain_name(self.text, id.span, id.name.as_str()) => {
                self.emit(REFERENCE, id.span, 0, 0)
            }
            Expression::CallExpression(call) if !call.optional && call.type_arguments.is_none() => {
                self.expression(&call.callee, depth + 1)?;
                for arg in &call.arguments {
                    // Spread has no expression view.
                    self.expression(arg.as_expression()?, depth + 1)?;
                }
                self.emit(CALL, call.span, call.arguments.len() as u32, 0);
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
                self.expression(&b.left, depth + 1)?;
                self.expression(&b.right, depth + 1)?;
                self.operator(b.left.span(), b.right.span(), op)?;
            }
            Expression::AssignmentExpression(a) if a.operator.is_assign() => {
                let AssignmentTarget::AssignmentTargetIdentifier(id) = &a.left else {
                    return None;
                };
                if !plain_name(self.text, id.span, id.name.as_str()) {
                    return None;
                }
                self.emit(REFERENCE, id.span, 0, 0);
                self.expression(&a.right, depth + 1)?;
                self.operator(id.span, a.right.span(), "=")?;
            }
            _ => return None,
        }
        Some(())
    }

    fn operator(&mut self, left: Span, right: Span, op: &str) -> Option<()> {
        let gap = Span::new(left.end, right.start).source_text(self.text);
        if gap.trim() != op {
            return None;
        }
        let pos = right.start - gap.trim_start().len() as u32;
        self.emit(
            BINARY,
            Span::new(pos, pos + 1),
            u32::from(op.as_bytes()[0]),
            0,
        );
        Some(())
    }

    fn annotation(
        &mut self,
        tag: u32,
        annotation: &TSTypeAnnotation<'_>,
        owner: Span,
    ) -> Option<()> {
        // Keep the owner and keyword offsets in the same 24-byte record.
        let kind = match &annotation.type_annotation {
            TSType::TSNumberKeyword(_) => 0,
            TSType::TSStringKeyword(_) => 1,
            TSType::TSBooleanKeyword(_) => 2,
            TSType::TSVoidKeyword(_) => 3,
            _ => return None,
        };
        self.emit(
            tag | (kind << 8),
            annotation.span,
            annotation.type_annotation.span().start,
            u64::from(owner.start) << 32 | u64::from(owner.end),
        );
        Some(())
    }

    fn function(&mut self, f: &Function<'_>, depth: usize) -> Option<()> {
        let id = f.id.as_ref()?;
        let body = f.body.as_ref()?;
        if !plain_name(self.text, id.span, id.name.as_str())
            || f.declare
            || f.r#async
            || f.generator
            || f.type_parameters.is_some()
            || f.this_param.is_some()
            || f.params.rest.is_some()
            || !body.directives.is_empty()
        {
            return None;
        }
        self.emit(FUNCTION, f.span, id.span.start, u64::from(id.span.end));
        for p in &f.params.items {
            let BindingPattern::BindingIdentifier(name) = &p.pattern else {
                return None;
            };
            if !plain_name(self.text, name.span, name.name.as_str())
                || p.optional
                || p.initializer.is_some()
                || !p.decorators.is_empty()
                || p.accessibility.is_some()
                || p.readonly
                || p.r#override
            {
                return None;
            }
            self.emit(PARAMETER, p.span, name.span.end, 0);
            if let Some(annotation) = &p.type_annotation {
                self.annotation(PARAMETER_TYPE, annotation, p.span)?;
            }
        }
        if let Some(annotation) = &f.return_type {
            self.annotation(RETURN_TYPE, annotation, f.span)?;
        }
        self.emit(BODY, body.span, f.params.items.len() as u32, 0);
        self.statements(
            &body.statements,
            Context {
                depth: depth + 1,
                in_function: true,
                in_block: false,
            },
        )?;
        self.emit(CLOSE, Span::new(body.span.end - 1, body.span.end), 0, 0);
        Some(())
    }

    fn statements(&mut self, statements: &[Statement<'_>], context: Context) -> Option<()> {
        if context.depth > MAX_DEPTH {
            return None;
        }
        for stmt in statements {
            self.statement(stmt, context)?;
        }
        Some(())
    }

    fn statement(&mut self, stmt: &Statement<'_>, context: Context) -> Option<()> {
        match stmt {
            Statement::FunctionDeclaration(f) if !context.in_block => {
                self.function(f, context.depth)?
            }
            Statement::BlockStatement(b) => {
                self.emit(BLOCK, b.span, 0, 0);
                self.statements(
                    &b.body,
                    Context {
                        depth: context.depth + 1,
                        in_block: true,
                        ..context
                    },
                )?;
                self.emit(CLOSE, Span::new(b.span.end - 1, b.span.end), 0, 0);
            }
            Statement::ReturnStatement(s) if context.in_function => {
                if let Some(value) = &s.argument {
                    self.expression(value, context.depth)?;
                }
                self.emit(RETURN, s.span, u32::from(s.argument.is_some()), 0);
            }
            Statement::ExpressionStatement(s) => {
                self.expression(&s.expression, context.depth)?;
                self.emit(EXPRESSION, s.span, 0, 0);
            }
            Statement::VariableDeclaration(d)
                if !d.declare
                    && matches!(
                        d.kind,
                        VariableDeclarationKind::Const | VariableDeclarationKind::Let
                    ) =>
            {
                let [v] = d.declarations.as_slice() else {
                    return None;
                };
                let BindingPattern::BindingIdentifier(id) = &v.id else {
                    return None;
                };
                if v.definite || !plain_name(self.text, id.span, id.name.as_str()) {
                    return None;
                }
                if let Some(init) = &v.init {
                    self.expression(init, context.depth)?;
                } else if d.kind != VariableDeclarationKind::Let {
                    return None;
                }
                if let Some(annotation) = &v.type_annotation {
                    self.annotation(ANNOTATION, annotation, v.span)?;
                }
                let tag = if d.kind == VariableDeclarationKind::Const {
                    CONST
                } else if v.init.is_none() {
                    EMPTY_LET
                } else {
                    LET
                };
                self.emit(tag, d.span, id.span.start, u64::from(id.span.end));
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
    lower
        .statements(
            &program.body,
            Context {
                depth: 0,
                in_function: false,
                in_block: false,
            },
        )
        .ok_or(2)?;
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
                NUMBER, NUMBER, BINARY, ANNOTATION, CONST, REFERENCE, EXPRESSION
            ]
        );
        assert_eq!(f64::from_bits(ops[0].bits), 40.);
        assert_eq!(&text[ops[4].aux as usize..ops[4].bits as usize], "π");
        assert_eq!(ops[2].aux, u32::from(b'+'));
    }

    #[test]
    fn scope_and_call_wire_order() {
        let arena = Allocator::default();
        let ops = lower(
            &arena,
            "function f(x: string): boolean { let y; { let v = x; y = v; } return y; } f(42)",
        )
        .unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                8,
                9,
                10 | (1 << 8),
                11 | (2 << 8),
                12,
                18,
                14,
                2,
                17,
                2,
                2,
                4,
                5,
                13,
                2,
                16,
                13,
                2,
                1,
                15,
                5
            ]
        );
        assert_eq!(ops[4].aux, 1);
        assert_eq!(ops[11].aux, u32::from(b'='));
        assert_eq!(ops[19].aux, 1);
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
            "const x = 1; x(...xs)",
            "const a: never = 42",
            "1; function f(x = 1) {}",
            "function f(a?: number) { return a; }",
            "function f({x}) {}",
            "function f(...xs) {}",
            "function f(this: number) {}",
            "function f<T>(x: T) {}",
            "function f() { 'use strict'; }",
            "function f() { return arguments; }",
            "function* gen() {}",
            "async function f() {}",
            "function f() { eval(1); }",
            "{ function f() {} }",
            "f<number>(1)",
            "f?.(1)",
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
