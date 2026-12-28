use super::*;
use oxc_ast::ast::ForStatementInit;

impl Lower<'_> {
    // Single-statement branches have synthetic blocks. Duplicate the full span
    // on CLOSE, since no closing delimiter exists in the original source.
    fn branch(&mut self, stmt: &Statement<'_>, context: Context) -> Option<()> {
        if matches!(stmt, Statement::BlockStatement(_)) {
            return self.statement(stmt, context);
        }
        if matches!(
            stmt,
            Statement::VariableDeclaration(_) | Statement::FunctionDeclaration(_)
        ) {
            return None;
        }
        self.emit(BLOCK, stmt.span(), 1, 0);
        self.statement(
            stmt,
            Context {
                in_block: true,
                depth: context.depth + 1,
                ..context
            },
        )?;
        self.emit(CLOSE, stmt.span(), 1, 0);
        Some(())
    }

    pub(super) fn control(&mut self, stmt: &Statement<'_>, context: Context) -> Option<()> {
        let depth = context.depth + 1;
        match stmt {
            Statement::IfStatement(s) => {
                self.expression(&s.test, depth)?;
                self.emit(IF, s.span, u32::from(s.alternate.is_some()), 0);
                self.branch(&s.consequent, context)?;
                if let Some(other) = &s.alternate {
                    self.branch(other, context)?;
                }
            }
            Statement::WhileStatement(s) => {
                self.expression(&s.test, depth)?;
                self.emit(WHILE, s.span, 0, 0);
                self.branch(&s.body, context)?;
            }
            Statement::DoWhileStatement(s) => {
                self.emit(DO, s.span, 0, 0);
                self.branch(&s.body, context)?;
                self.expression(&s.test, depth)?;
                self.emit(EXPR_END, s.test.span(), 0, 0);
            }
            Statement::ForStatement(s) => {
                let init = match &s.init {
                    None => 0,
                    Some(ForStatementInit::VariableDeclaration(_)) => 1,
                    Some(_) => 2,
                };
                let flags =
                    init | u32::from(s.test.is_some()) << 2 | u32::from(s.update.is_some()) << 3;
                self.emit(FOR, s.span, flags, 0);
                if let Some(initializer) = &s.init {
                    if let ForStatementInit::VariableDeclaration(d) = initializer {
                        self.binding(d, depth)?;
                    } else {
                        self.expression(initializer.as_expression()?, depth)?;
                    }
                }
                for expr in [&s.test, &s.update].into_iter().flatten() {
                    self.expression(expr, depth)?;
                }
                self.branch(&s.body, context)?;
            }
            Statement::BreakStatement(s) if s.label.is_none() => self.emit(BREAK, s.span, 0, 0),
            Statement::ContinueStatement(s) if s.label.is_none() => {
                self.emit(CONTINUE, s.span, 0, 0)
            }
            Statement::ThrowStatement(s) => {
                self.expression(&s.argument, depth)?;
                self.emit(THROW, s.span, 0, 0);
            }
            Statement::EmptyStatement(s) => self.emit(EMPTY, s.span, 0, 0),
            _ => return None,
        }
        Some(())
    }
}
