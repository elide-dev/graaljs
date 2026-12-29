//! Expose checked script ASTs directly. Keep scoped records for module
//! linking, CommonJS and syntax the Java AST reader does not yet handle.
mod annotations;
mod async_goal;
mod flow;
mod module;
mod templates;
use super::seam::bindings::IrOp;
use oxc_allocator::{Allocator, ArenaVec};
use oxc_ast::ast::Program;
use oxc_ast::ast::{
    Argument, ArrowFunctionBody, ArrowFunctionExpression, AssignmentTarget, BindingPattern,
    Expression, FormalParameters, Function, ObjectPropertyKind, PropertyKey,
    SimpleAssignmentTarget, Statement, TSType, TSTypeAnnotation, TSTypeParameterInstantiation,
    VariableDeclaration, VariableDeclarationKind,
};
use oxc_span::{GetSpan, SourceType, Span};

// Wire tags shared with IRDecoder.java. See typescript.seam.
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
const LITERAL: u32 = 19;
const UNARY: u32 = 20;
const PROPERTY: u32 = 21;
const INDEX: u32 = 22;
const CHOICE: u32 = 23;
const ARROW: u32 = 24;
const CONCISE: u32 = 25;
const EXPR_END: u32 = 26;
const IF: u32 = 27;
const WHILE: u32 = 28;
const FOR: u32 = 29;
const BREAK: u32 = 30;
const CONTINUE: u32 = 31;
const DO: u32 = 32;
const EMPTY: u32 = 33;
const THROW: u32 = 34;
const ARRAY: u32 = 35;
const KEY: u32 = 36;
const OBJECT: u32 = 37;
const AWAIT: u32 = 44;
const DYNAMIC_IMPORT: u32 = 45;
const ASYNC_FUNCTION: u32 = 46;
const ASYNC_ARROW: u32 = 47;
const PROMISE_ARGUMENT: u32 = 48;
const NEW: u32 = 61;
const NEW_TYPE_ARGUMENTS: u32 = 62;
const THIS_PARAMETER: u32 = 63;
const CONST_OBJECT: u32 = 64;
const LET_OBJECT: u32 = 65;
const OBJECT_BINDING: u32 = 66;
const FUNCTION_EXPRESSION: u32 = 69;
const ASYNC_FUNCTION_EXPRESSION: u32 = 70;
pub(super) const MAX_DEPTH: usize = 128;

fn packed(span: Span) -> u64 {
    u64::from(span.start) << 32 | u64::from(span.end)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum Goal {
    Auto,
    Module,
    Script,
    AutoCommonJs,
    CommonJs,
}

#[derive(Clone, Copy)]
struct Context {
    depth: usize,
    allow_return: bool,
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
            Expression::TSAsExpression(_)
            | Expression::TSSatisfiesExpression(_)
            | Expression::TSNonNullExpression(_)
            | Expression::TSTypeAssertion(_) => self.assertion(expr, depth)?,
            Expression::ArrayExpression(a) => {
                for item in &a.elements {
                    self.expression(item.as_expression()?, depth + 1)?;
                }
                self.emit(ARRAY, a.span, a.elements.len() as u32, 0);
            }
            Expression::ObjectExpression(o) => {
                for member in &o.properties {
                    let ObjectPropertyKind::ObjectProperty(prop) = member else {
                        return None;
                    };
                    let PropertyKey::StaticIdentifier(key) = &prop.key else {
                        return None;
                    };
                    if key.name.as_str() == "__proto__"
                        || key.span.source_text(self.text) != key.name.as_str()
                    {
                        return None;
                    }
                    self.emit(KEY, key.span, 0, 0);
                    self.expression(&prop.value, depth + 1)?;
                }
                self.emit(OBJECT, o.span, o.properties.len() as u32, 0);
            }
            Expression::BooleanLiteral(b) => self.emit(LITERAL, b.span, 1 + u32::from(b.value), 0),
            Expression::NullLiteral(n) => self.emit(LITERAL, n.span, 0, 0),
            Expression::StringLiteral(s) if !s.span.source_text(self.text).contains('\\') => {
                self.emit(LITERAL, s.span, 3, 0)
            }
            Expression::StringLiteral(s) => self.escaped_string(s),
            Expression::AwaitExpression(a) => {
                self.expression(&a.argument, depth + 1)?;
                self.emit(AWAIT, a.span, 0, 0);
            }
            Expression::ImportExpression(i) if i.phase.is_none() => {
                // Dynamic imports are runtime operands. They must never add
                // a static module request or force module mode on a script.
                self.expression(&i.source, depth + 1)?;
                if let Some(options) = &i.options {
                    self.expression(options, depth + 1)?;
                }
                self.emit(
                    DYNAMIC_IMPORT,
                    i.span,
                    1 + u32::from(i.options.is_some()),
                    0,
                );
            }
            Expression::ImportMeta(m) => self.emit(module::IMPORT_META, m.span, 0, 0),
            Expression::ThisExpression(t) => self.emit(LITERAL, t.span, 4, 0),
            Expression::TemplateLiteral(t) => self.template(t, depth)?,
            Expression::FunctionExpression(f) => self.function(f, depth)?,
            Expression::ArrowFunctionExpression(f) => self.arrow(f, depth)?,
            Expression::StaticMemberExpression(m) if !m.optional => {
                self.property(&m.object, m.span, m.property.span, depth)?
            }
            Expression::ComputedMemberExpression(m) if !m.optional => {
                self.index(&m.object, m.span, &m.expression, depth)?
            }
            Expression::ConditionalExpression(c) => {
                self.expression(&c.test, depth + 1)?;
                self.expression(&c.consequent, depth + 1)?;
                self.expression(&c.alternate, depth + 1)?;
                let span = self.operator_span(c.test.span(), c.consequent.span(), "?")?;
                self.emit(CHOICE, span, 0, 0);
            }
            Expression::UnaryExpression(u)
                if matches!(u.operator.as_str(), "!" | "-" | "+" | "~") =>
            {
                self.expression(&u.argument, depth + 1)?;
                self.emit(
                    UNARY,
                    u.span,
                    u32::from(u.operator.as_str().as_bytes()[0]),
                    0,
                );
            }
            Expression::UpdateExpression(u) => {
                let SimpleAssignmentTarget::AssignmentTargetIdentifier(id) = &u.argument else {
                    return None;
                };
                if !plain_name(self.text, id.span, id.name.as_str()) {
                    return None;
                }
                self.emit(REFERENCE, id.span, 0, 0);
                self.emit(
                    UNARY,
                    u.span,
                    u32::from(u.operator.as_str().as_bytes()[0]),
                    if u.prefix { 1 } else { 2 },
                );
            }
            Expression::LogicalExpression(b) => {
                self.expression(&b.left, depth + 1)?;
                self.expression(&b.right, depth + 1)?;
                self.operator(b.left.span(), b.right.span(), b.operator.as_str())?;
            }
            Expression::NumericLiteral(n) => self.emit(NUMBER, n.span, 0, n.value.to_bits()),
            Expression::Identifier(id) if plain_name(self.text, id.span, id.name.as_str()) => {
                self.emit(REFERENCE, id.span, 0, 0)
            }
            Expression::CallExpression(call) if !call.optional => self.invocation(
                CALL,
                call.span,
                &call.callee,
                call.type_arguments.as_deref(),
                &call.arguments,
                depth,
            )?,
            Expression::NewExpression(ctor) => self.invocation(
                NEW,
                ctor.span,
                &ctor.callee,
                ctor.type_arguments.as_deref(),
                &ctor.arguments,
                depth,
            )?,
            Expression::ParenthesizedExpression(p) => {
                self.expression(&p.expression, depth + 1)?;
                self.emit(PARENS, p.span, 0, 0);
            }
            Expression::BinaryExpression(b) => {
                let op = b.operator.as_str();
                if !matches!(
                    op,
                    "+" | "-"
                        | "*"
                        | "/"
                        | "%"
                        | "<"
                        | ">"
                        | "<="
                        | ">="
                        | "=="
                        | "!="
                        | "==="
                        | "!=="
                ) {
                    return None;
                }
                self.expression(&b.left, depth + 1)?;
                self.expression(&b.right, depth + 1)?;
                self.operator(b.left.span(), b.right.span(), op)?;
            }
            Expression::AssignmentExpression(a) if a.operator.is_assign() => {
                match &a.left {
                    AssignmentTarget::AssignmentTargetIdentifier(id)
                        if plain_name(self.text, id.span, id.name.as_str()) =>
                    {
                        self.emit(REFERENCE, id.span, 0, 0)
                    }
                    AssignmentTarget::StaticMemberExpression(m) if !m.optional => {
                        self.property(&m.object, m.span, m.property.span, depth)?
                    }
                    AssignmentTarget::ComputedMemberExpression(m) if !m.optional => {
                        self.index(&m.object, m.span, &m.expression, depth)?
                    }
                    _ => return None,
                }
                self.expression(&a.right, depth + 1)?;
                self.operator(a.left.span(), a.right.span(), "=")?;
            }
            _ => return None,
        }
        Some(())
    }

    fn invocation(
        &mut self,
        tag: u32,
        span: Span,
        callee: &Expression<'_>,
        types: Option<&TSTypeParameterInstantiation<'_>>,
        arguments: &[Argument<'_>],
        depth: usize,
    ) -> Option<()> {
        self.expression(callee, depth + 1)?;
        if let Some(types) = types {
            self.call_types(types, span, tag == NEW)?;
        }
        for arg in arguments {
            // Spread has no expression view.
            self.expression(arg.as_expression()?, depth + 1)?;
        }
        self.emit(tag, span, arguments.len() as u32, 0);
        Some(())
    }

    fn property(
        &mut self,
        object: &Expression<'_>,
        span: Span,
        key: Span,
        depth: usize,
    ) -> Option<()> {
        if key.source_text(self.text).contains('\\') {
            return None;
        }
        self.expression(object, depth + 1)?;
        self.emit(PROPERTY, span, key.start, 0);
        Some(())
    }

    fn index(
        &mut self,
        object: &Expression<'_>,
        span: Span,
        key: &Expression<'_>,
        depth: usize,
    ) -> Option<()> {
        self.expression(object, depth + 1)?;
        self.expression(key, depth + 1)?;
        self.emit(INDEX, span, 0, 0);
        Some(())
    }

    fn operator_span(&self, left: Span, right: Span, op: &str) -> Option<Span> {
        let gap = Span::new(left.end, right.start).source_text(self.text);
        if gap.trim() != op {
            return None;
        }
        let pos = right.start - gap.trim_start().len() as u32;
        Some(Span::new(pos, pos + op.len() as u32))
    }

    fn operator(&mut self, left: Span, right: Span, op: &str) -> Option<()> {
        self.emit(
            BINARY,
            self.operator_span(left, right, op)?,
            u32::from(op.as_bytes()[0]),
            0,
        );
        Some(())
    }

    fn function(&mut self, f: &Function<'_>, depth: usize) -> Option<()> {
        let body = f.body.as_ref()?;
        if f.declare || f.generator {
            return None;
        }
        let tag = match (f.is_expression(), f.r#async) {
            (false, false) => FUNCTION,
            (false, true) => ASYNC_FUNCTION,
            (true, false) => FUNCTION_EXPRESSION,
            (true, true) => ASYNC_FUNCTION_EXPRESSION,
        };
        let name = match &f.id {
            Some(id) if plain_name(self.text, id.span, id.name.as_str()) => id.span,
            None if f.is_expression() => Span::new(0, 0),
            _ => return None,
        };
        self.emit(tag, f.span, name.start, u64::from(name.end));
        if let Some(types) = &f.type_parameters {
            self.type_parameters(types, f.span)?;
        }
        // Oxc visits the receiver before the value parameters. It owns its
        // annotation but never contributes a runtime binding or argument.
        if let Some(receiver) = &f.this_param {
            if receiver.this_span.source_text(self.text) != "this" {
                return None;
            }
            self.emit(THIS_PARAMETER, receiver.span, 0, 0);
            if let Some(annotation) = &receiver.type_annotation {
                self.annotation(PARAMETER_TYPE, annotation, receiver.span)?;
            }
        }
        self.parameters(&f.params, f.return_type.as_deref(), f.span)?;
        self.function_body(body, f.params.items.len(), depth)
    }

    fn arrow(&mut self, f: &ArrowFunctionExpression<'_>, depth: usize) -> Option<()> {
        let tag = if f.r#async { ASYNC_ARROW } else { ARROW };
        self.emit(tag, f.span, 0, 0);
        if let Some(types) = &f.type_parameters {
            self.type_parameters(types, f.span)?;
        }
        self.parameters(&f.params, f.return_type.as_deref(), f.span)?;
        let arity = f.params.items.len();
        if let ArrowFunctionBody::FunctionBody(body) = &f.body {
            self.function_body(body, arity, depth)
        } else {
            let expr = f.get_expression()?;
            self.emit(CONCISE, expr.span(), arity as u32, 0);
            self.expression(expr, depth + 1)?;
            self.emit(EXPR_END, expr.span(), 0, 0);
            Some(())
        }
    }

    fn parameters(
        &mut self,
        params: &FormalParameters<'_>,
        ret: Option<&TSTypeAnnotation<'_>>,
        owner: Span,
    ) -> Option<()> {
        if params.rest.is_some() {
            return None;
        }
        for p in &params.items {
            let BindingPattern::BindingIdentifier(name) = &p.pattern else {
                return None;
            };
            if !plain_name(self.text, name.span, name.name.as_str())
                || p.initializer.is_some()
                || !p.decorators.is_empty()
                || p.accessibility.is_some()
                || p.readonly
                || p.r#override
            {
                return None;
            }
            self.emit(PARAMETER, p.span, name.span.end, u64::from(p.optional));
            if let Some(annotation) = &p.type_annotation {
                self.annotation(PARAMETER_TYPE, annotation, p.span)?;
            }
        }
        if let Some(annotation) = ret {
            self.annotation(RETURN_TYPE, annotation, owner)?;
        }
        Some(())
    }

    fn function_body(
        &mut self,
        body: &oxc_ast::ast::FunctionBody<'_>,
        arity: usize,
        depth: usize,
    ) -> Option<()> {
        if !body.directives.is_empty() {
            return None;
        }
        self.emit(BODY, body.span, arity as u32, 0);
        self.statements(
            &body.statements,
            Context {
                depth: depth + 1,
                allow_return: true,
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
        if context.depth > MAX_DEPTH {
            return None;
        }
        match stmt {
            Statement::TSTypeAliasDeclaration(_) | Statement::TSInterfaceDeclaration(_)
                if context.depth == 0 =>
            {
                self.type_declaration(stmt)?
            }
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
            Statement::ReturnStatement(s) if context.allow_return => {
                if let Some(value) = &s.argument {
                    self.expression(value, context.depth)?;
                }
                self.emit(RETURN, s.span, u32::from(s.argument.is_some()), 0);
            }
            Statement::ExpressionStatement(s) => {
                self.expression(&s.expression, context.depth)?;
                self.emit(EXPRESSION, s.span, 0, 0);
            }
            Statement::VariableDeclaration(d) => self.declaration(d, context.depth)?,
            _ => self.control(stmt, context)?,
        }
        Some(())
    }

    // A classic for initializer currently maps to one lexical declaration.
    fn binding(&mut self, d: &VariableDeclaration<'_>, depth: usize) -> Option<()> {
        if !matches!(
            d.declarations.first()?.id,
            BindingPattern::BindingIdentifier(_)
        ) {
            return None;
        }
        self.declaration(d, depth)
    }

    fn declaration(&mut self, d: &VariableDeclaration<'_>, depth: usize) -> Option<()> {
        if d.declare
            || !matches!(
                d.kind,
                VariableDeclarationKind::Const | VariableDeclarationKind::Let
            )
        {
            return None;
        }
        let [v] = d.declarations.as_slice() else {
            return None;
        };
        if v.definite {
            return None;
        }
        // Type nodes must stay in source preorder even for arrow initializers.
        if let Some(annotation) = &v.type_annotation {
            self.annotation(ANNOTATION, annotation, v.span)?;
        }
        if let Some(init) = &v.init {
            self.expression(init, depth)?;
        } else if d.kind != VariableDeclarationKind::Let {
            return None;
        }
        let constant = d.kind == VariableDeclarationKind::Const;
        match &v.id {
            BindingPattern::BindingIdentifier(id)
                if plain_name(self.text, id.span, id.name.as_str()) =>
            {
                let tag = if constant {
                    CONST
                } else if v.init.is_none() {
                    EMPTY_LET
                } else {
                    LET
                };
                self.emit(tag, d.span, id.span.start, u64::from(id.span.end));
            }
            BindingPattern::ObjectPattern(pattern)
                if v.init.is_some() && pattern.rest.is_none() && !pattern.properties.is_empty() =>
            {
                // The initializer is one operand, irrespective of the number
                // of properties. Preserve property order, including aliases.
                self.emit(
                    if constant { CONST_OBJECT } else { LET_OBJECT },
                    d.span,
                    pattern.properties.len() as u32,
                    packed(pattern.span),
                );
                for prop in &pattern.properties {
                    let PropertyKey::StaticIdentifier(key) = &prop.key else {
                        return None;
                    };
                    let BindingPattern::BindingIdentifier(local) = &prop.value else {
                        return None;
                    };
                    if key.span.source_text(self.text) != key.name.as_str()
                        || !plain_name(self.text, local.span, local.name.as_str())
                    {
                        return None;
                    }
                    self.emit(
                        OBJECT_BINDING,
                        key.span,
                        u32::from(prop.shorthand),
                        packed(local.span),
                    );
                }
            }
            _ => return None,
        }
        Some(())
    }
}

#[cfg(test)]
fn lower<'a>(arena: &'a Allocator, text: &'a str, goal: Goal) -> Result<&'a mut [IrOp], i32> {
    lower_configured(arena, text, goal, false)
}

#[cfg(test)]
fn lower_configured<'a>(
    arena: &'a Allocator,
    text: &'a str,
    goal: Goal,
    verbatim: bool,
) -> Result<&'a mut [IrOp], i32> {
    match parse(arena, text, goal, verbatim)? {
        Output::Ast(program, _) => project(arena, program),
        Output::Records(records) => Ok(records),
    }
}

pub(super) enum Output<'a> {
    Ast(&'a Program<'a>, &'a mut [super::seam::bindings::OxcFact]),
    Records(&'a mut [IrOp]),
}

pub(super) fn project<'a>(
    arena: &'a Allocator,
    program: &Program<'a>,
) -> Result<&'a mut [IrOp], i32> {
    let mut lower = Lower {
        text: program.source_text,
        ops: ArenaVec::with_capacity_in(program.body.len() * 8, &arena),
    };
    lower
        .statements(
            &program.body,
            Context {
                depth: 0,
                allow_return: false,
                in_block: false,
            },
        )
        .ok_or(2)?;
    Ok(lower.ops.into_arena_slice_mut())
}

pub(super) fn parse<'a>(
    arena: &'a Allocator,
    text: &'a str,
    goal: Goal,
    verbatim: bool,
) -> Result<Output<'a>, i32> {
    // Oxc's auto goal parses await(42) as a call unless a later static import
    // commits to a module. Start with module grammar where it could matter.
    // A script-only binding named await or a top-level CommonJS return can
    // invalidate that grammar, in which case Oxc decides the ordinary goal.
    if goal != Goal::Module
        && text.contains("await")
        && let Ok(ops) = lower_once(arena, text, goal, true, verbatim)
    {
        return Ok(ops);
    }
    lower_once(arena, text, goal, false, verbatim)
}

fn lower_once<'a>(
    arena: &'a Allocator,
    text: &'a str,
    goal: Goal,
    probe_await: bool,
    verbatim: bool,
) -> Result<Output<'a>, i32> {
    let grammar = match goal {
        _ if probe_await => SourceType::ts().with_module(true),
        Goal::Auto | Goal::AutoCommonJs => SourceType::ts(),
        Goal::Module => SourceType::ts().with_module(true),
        Goal::Script | Goal::CommonJs => SourceType::ts().with_script(true),
    };
    let commonjs = !probe_await && matches!(goal, Goal::AutoCommonJs | Goal::CommonJs);
    // The unambiguous grammar already classifies ordinary entries. Only a
    // forced script or a provisional await probe needs the independent syntax
    // bit (including import.meta and erased module declarations).
    let track_syntax = probe_await || matches!(goal, Goal::Script | Goal::CommonJs);
    let parsed = crate::parse_program(arena, text, grammar, commonjs, track_syntax);
    if !parsed.diagnostics.is_empty() {
        return Err(1);
    }
    let mut program = parsed.program;
    // Oxc records a leading hashbang separately. Leave the source and spans intact.
    if !program.directives.is_empty() {
        return Err(2);
    }
    let has_module_syntax = parsed.module_record.is_some_and(|r| r.has_module_syntax);
    // Route top-level control flow straight to its existing translator, before
    // collecting metadata or partially constructing a Java script.
    if !program.source_type.is_module()
        && !has_module_syntax
        && !commonjs
        && !probe_await
        && program.body.iter().all(|stmt| {
            stmt.as_declaration().is_some() || matches!(stmt, Statement::ExpressionStatement(_))
        })
    {
        // Pin the root itself with the nodes, before exposing any pointers.
        let root = arena.alloc(program);
        let facts = crate::direct_facts(arena, root).map_err(|_| 2)?;
        let semantic = crate::check_program(root).map_err(|_| 1)?;
        if async_goal::unresolved_await(semantic.scoping()) {
            return Err(1);
        }
        return Ok(Output::Ast(root, facts));
    }
    let mut lower = Lower {
        text,
        ops: ArenaVec::with_capacity_in(program.body.len() * 8, &arena),
    };
    let module = program.source_type.is_module();
    let top = Context {
        depth: 0,
        allow_return: commonjs && !module,
        in_block: false,
    };
    let header_len = if module || has_module_syntax {
        lower.module(&program.body, module, top)?
    } else {
        lower.statements(&program.body, top).ok_or(2)?;
        0
    };
    let mut ops = lower.ops.into_arena_slice_mut();
    if probe_await && !async_goal::contains_top_level_await(ops) {
        if !has_module_syntax {
            // Only nested awaits, a property name, or trivia. There are no
            // requests. Drop the provisional header and perform early-error
            // checks under script semantics, without re-parsing the source.
            debug_assert_eq!(header_len, 1);
            program.source_type = program.source_type.with_script(true);
            ops = &mut ops[1..];
        } else if matches!(goal, Goal::Script | Goal::CommonJs) {
            // Type-only declarations in .cts still need script grammar.
            return Err(1);
        }
    }
    // Oxc defers early errors to its semantic pass. Never translate unchecked IR.
    let checked = crate::check_program(&program).map_err(|_| 1)?;
    let scope = checked.scoping();
    if !program.source_type.is_module() && async_goal::unresolved_await(scope) {
        return Err(1);
    }
    // The existing wire header already identifies binding imports. A script
    // or a module with only its leading marker has no bindings to prune.
    if header_len <= 1 {
        return Ok(Output::Records(ops));
    }
    module::prune_imports(ops, header_len, text, scope, verbatim).map(Output::Records)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lower<'a>(arena: &'a Allocator, text: &'a str) -> Result<&'a mut [IrOp], i32> {
        super::lower(arena, text, Goal::Auto)
    }

    #[test]
    fn typed_const_postorder() {
        let arena = Allocator::default();
        let text = "const π: number = 40 + 2; π";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                ANNOTATION, NUMBER, NUMBER, BINARY, CONST, REFERENCE, EXPRESSION
            ]
        );
        assert_eq!(f64::from_bits(ops[1].bits), 40.);
        assert_eq!(&text[ops[4].aux as usize..ops[4].bits as usize], "π");
        assert_eq!(ops[3].aux, u32::from(b'+'));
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
    fn object_pattern_binding_spans_and_order() {
        let arena = Allocator::default();
        let text = "let {foo, default: π}: Pair = require('dep');";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag & 0xff).collect::<Vec<_>>(),
            [6, 52, 52, 2, 19, 15, 65, 66, 66]
        );
        let span = |op: IrOp| Span::new(op.start, op.finish).source_text(text);
        let packed = |op: IrOp| Span::new((op.bits >> 32) as u32, op.bits as u32).source_text(text);
        assert_eq!(span(ops[0]), ": Pair");
        assert_eq!(packed(ops[0]), "{foo, default: π}: Pair = require('dep')");
        assert_eq!(span(ops[6]), text);
        assert_eq!((ops[6].aux, packed(ops[6])), (2, "{foo, default: π}"));
        assert_eq!(
            (ops[7].aux, span(ops[7]), packed(ops[7])),
            (1, "foo", "foo")
        );
        assert_eq!(
            (ops[8].aux, span(ops[8]), packed(ops[8])),
            (0, "default", "π")
        );
    }

    #[test]
    fn object_patterns_are_limited_to_flat_lexical_declarations() {
        let arena = Allocator::default();
        for text in [
            "const {foo, bar: baz} = require('dep');",
            "const read = async () => { const {logger: mockedModule} = await import('m'); return mockedModule; }",
            "function f(source) { let {x} = source; { const {x} = other; } return () => x; }",
            "const {value: a, value: b,} = source;",
            "const {f}: API = {f: (x: number) => x};",
        ] {
            let ops = lower(&arena, text).unwrap();
            assert_ne!(ops[0].tag, 38, "{text}");
            assert!(ops.iter().any(|op| op.tag == OBJECT_BINDING), "{text}");
        }
        for text in [
            "const {} = value;",
            "const {[key]: x} = obj;",
            "const {'key': x} = obj;",
            "let {x = 1} = obj;",
            "let {x: {y}} = obj;",
            "const {x, ...rest} = obj;",
            "const {x: eval} = obj;",
            r"const {v\u0061lue: x} = obj;",
            r"const {x: v\u0061lue} = obj;",
            "let [x] = obj;",
            "var {x} = obj;",
            "for (let {x} = obj; x; x--) {}",
            "({x} = obj);",
            "let {x};",
        ] {
            assert!(lower(&arena, text).is_err(), "{text}");
        }
    }

    #[test]
    fn erased_receivers_and_optional_parameters() {
        let arena = Allocator::default();
        let text = "function f(this: string, π: number, y?: boolean, z?) {}";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [8, 63, 10 | 1 << 8, 9, 10, 9, 10 | 2 << 8, 9, 12, 13]
        );
        let span = |op: IrOp| Span::new(op.start, op.finish);
        assert_eq!(span(ops[1]).source_text(text), "this: string");
        assert_eq!((ops[1].aux, ops[1].bits), (0, 0));
        assert_eq!(ops[2].bits, packed(span(ops[1])));
        assert_eq!(ops[3].bits, 0);
        assert_eq!((ops[5].bits, ops[7].bits), (1, 1));
        assert_eq!(ops[6].bits, packed(span(ops[5])));
        assert_eq!(span(ops[7]).source_text(text), "z?");
        assert_eq!(ops[8].aux, 3);

        let arrow = lower(&arena, "async (x?) => x").unwrap();
        assert_eq!((arrow[1].tag, arrow[1].bits), (PARAMETER, 1));
        assert_eq!((arrow[2].tag, arrow[2].aux), (CONCISE, 1));
        for invalid in [
            "(this: void) => 0",
            "function f(x: number, this: object) {}",
            "function f(x?, y) {}",
            "function f(x? = 1) {}",
        ] {
            assert!(lower(&arena, invalid).is_err(), "{invalid}");
        }
    }

    #[test]
    fn constructor_wire_order_and_ownership() {
        let arena = Allocator::default();
        let text = "new ns.π<number>(g(), new C)";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag & 0xff).collect::<Vec<_>>(),
            [2, 21, 62, 52, 2, 15, 2, 61, 61, 5]
        );
        let span = |op: IrOp| Span::new(op.start, op.finish);
        assert_eq!(span(ops[2]).source_text(text), "<number>");
        assert_eq!((ops[2].aux, ops[2].bits), (1, packed(span(ops[8]))));
        assert_eq!(span(ops[7]).source_text(text), "new C");
        assert_eq!((ops[7].aux, ops[7].bits), (0, 0));
        assert_eq!(span(ops[8]).source_text(text), text);
        assert_eq!((ops[8].aux, ops[8].bits), (2, 0));

        let ops = lower(&arena, "new Set<number>").unwrap();
        assert_eq!(ops[1].tag, NEW_TYPE_ARGUMENTS);
        assert_eq!(ops[1].finish, ops[3].finish);
        assert_eq!((ops[3].tag, ops[3].aux), (NEW, 0));
        for text in ["new Foo(...xs)", "new Foo<T>(...xs)", "new obj?.Foo()"] {
            assert!(lower(&arena, text).is_err(), "{text}");
        }
    }

    #[test]
    fn arrow_and_property_wire_order() {
        let arena = Allocator::default();
        let text = "const f = (x: number) => x >= 0 ? {v: [x]}.v[0] : null";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                24, 9, 10, 25, 2, 1, 4, 36, 2, 35, 37, 21, 1, 22, 19, 23, 26, 7
            ]
        );
        assert_eq!(&text[ops[6].start as usize..ops[6].finish as usize], ">=");
        assert_eq!(&text[ops[11].aux as usize..ops[11].finish as usize], "v");
    }

    #[test]
    fn branch_and_loop_wire_order() {
        let arena = Allocator::default();
        let text = "for (let i=0; i<3; i++) { if (i) break; else continue; }";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                29, 1, 17, 2, 1, 4, 2, 20, 14, 2, 27, 14, 30, 13, 14, 31, 13, 13
            ]
        );
        assert_eq!(ops[0].aux, 13);
        assert_eq!(ops[7].bits, 2);
        assert_eq!(ops[11].aux, 1);
        assert_eq!(ops[17].aux, 0);
    }

    #[test]
    fn function_expressions_keep_their_own_names() {
        let arena = Allocator::default();
        let text = "const f = function g() { return g; }; const h = async function() {};";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [69, 12, 2, 16, 13, 7, 70, 12, 13, 7]
        );
        assert_eq!(&text[ops[0].aux as usize..ops[0].bits as usize], "g");
        assert_eq!((ops[6].aux, ops[6].bits), (0, 0));
        assert!(lower(&arena, "const g = function*() {};").is_err());
    }

    #[test]
    fn async_function_and_arrow_wire_order() {
        let arena = Allocator::default();
        let text = "async function f(x: number): Promise<number> { return await x; }
            const load = async file => await import(file);";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [
                46,
                9,
                10,
                11 | (4 << 8),
                48,
                12,
                2,
                44,
                16,
                13,
                47,
                9,
                25,
                2,
                45,
                44,
                26,
                7,
            ]
        );
        let span = |op: IrOp| Span::new(op.start, op.finish).source_text(text);
        assert_eq!(span(ops[0]), text.lines().next().unwrap());
        assert_eq!(span(ops[7]), "await x");
        assert_eq!(span(ops[10]), "async file => await import(file)");
        assert_eq!(span(ops[14]), "import(file)");
        assert_eq!(span(ops[15]), "await import(file)");
        assert_eq!((ops[14].aux, ops[14].bits), (1, 0));
        assert_eq!((ops[15].aux, ops[15].bits), (0, 0));
    }

    #[test]
    fn dynamic_import_arguments_are_runtime_operands() {
        let arena = Allocator::default();
        let text = "import(path(), { with: { type: 'json' } })";
        let ops = lower(&arena, text).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [2, 15, 36, 36, 19, 37, 37, 45, 5]
        );
        assert_eq!((ops[7].aux, ops[7].bits), (2, 0));
        assert_eq!(
            Span::new(ops[7].start, ops[7].finish).source_text(text),
            text
        );
        for unsupported in [
            "import()",
            "import(...a)",
            "import(a,b,c)",
            "import.source('a')",
            "import.defer('a')",
        ] {
            assert!(lower(&arena, unsupported).is_err(), "{unsupported}");
        }
    }

    #[test]
    fn await_requires_a_module_or_enclosing_async_function() {
        let arena = Allocator::default();
        for text in [
            "function plain() { return await 1; }",
            "async function outer() { function plain() { return await 1; } }",
            "export function plain() { return await 1; }",
            "const f = () => await 42;",
            "async function bad(await) {}",
            "async (await) => 1",
        ] {
            assert!(lower(&arena, text).is_err(), "{text}");
        }
        assert!(lower(&arena, "async function f() { return () => 42; }").is_ok());
        assert!(
            lower(
                &arena,
                "function f() { return async () => { return await 42; }; }"
            )
            .is_ok()
        );
        assert!(lower(&arena, &format!("{}1", "await ".repeat(129))).is_err());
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
            "const a: import('./other').A = 42",
            "1; function f(x = 1) {}",
            "function f({x}) {}",
            "function f(...xs) {}",
            "function f(this: import('./types').Box) {}",
            "function f<T>(x: T = 1) {}",
            "function f() { 'use strict'; }",
            "function f() { return arguments; }",
            "function* gen() {}",
            "async function* f() {}",
            "function f() { eval(1); }",
            "{ function f() {} }",
            "f<number>(...xs)",
            "f?.(1)",
            "42 as import('./types').Value",
            "x?.v",
            "x?.[0]",
            "async <T>(x?: import('./types').Box<T>) => x",
            "(...xs) => xs[0]",
            "({ get x() { return 1; } })",
            "for (let k in o) {}",
            "switch(x) { default: break; }",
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
