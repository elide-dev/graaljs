//! Module requests and bindings precede executable statements. This lets the
//! decoder register all imports before decoding any references or closures.
use super::*;
use crate::{only_type_exports, only_type_imports};
use oxc_ast::ast::{
    Declaration, ExportDefaultDeclarationKind, ExportSpecifier, ImportDeclaration,
    ImportDeclarationSpecifier, ModuleDeclaration, ModuleExportName, StringLiteral, WithClause,
    WithClauseKeyword,
};
use oxc_semantic::{Reference, Scoping};

const MODULE: u32 = 38;
const REQUEST: u32 = 39;
const IMPORT: u32 = 40;
const EXPORT: u32 = 41;
const DEFAULT: u32 = 42;
pub(super) const IMPORT_META: u32 = 43;
const ATTRIBUTE: u32 = 49;

fn type_only(decl: &ModuleDeclaration<'_>) -> bool {
    match decl {
        ModuleDeclaration::ImportDeclaration(d) => {
            d.import_kind.is_type() || d.specifiers.as_ref().is_some_and(|s| only_type_imports(s))
        }
        ModuleDeclaration::ExportAllDeclaration(d) => d.export_kind.is_type(),
        ModuleDeclaration::ExportFromDeclaration(d) => {
            d.export_kind.is_type() || only_type_exports(&d.specifiers)
        }
        ModuleDeclaration::ExportNamedDeclaration(d) => {
            d.export_kind.is_type() || only_type_exports(&d.specifiers)
        }
        ModuleDeclaration::ExportDeclaration(d) => matches!(
            d.declaration,
            Declaration::TSTypeAliasDeclaration(_) | Declaration::TSInterfaceDeclaration(_)
        ),
        _ => false,
    }
}

/// Compact the header toward the body, preserving source order. Returning a
/// subslice avoids moving the executable records or allocating another buffer.
/// A request with bindings precedes them, so visit it last to decide whether
/// the group has any value references. Bare and empty imports always survive.
pub(super) fn prune_imports<'a>(
    ops: &'a mut [IrOp],
    header_len: usize,
    text: &str,
    scope: &Scoping,
    verbatim: bool,
) -> Result<&'a mut [IrOp], i32> {
    let mut write = header_len;
    let mut group_used = None;
    for read in (0..header_len).rev() {
        let mut op = ops[read];
        if op.tag == IMPORT {
            let name = Span::new(op.start, op.finish).source_text(text);
            let symbol = scope.get_root_binding(name.into()).ok_or(1)?;
            // Oxc merges declarations across TS namespaces. Reject duplicate
            // runtime names before erasing bindings that the JVM cannot see.
            if scope
                .symbol_redeclarations(symbol)
                .iter()
                .filter(|d| d.flags.is_value())
                .nth(1)
                .is_some()
            {
                return Err(1);
            }
            let used = verbatim
                || scope
                    .get_resolved_references(symbol)
                    .any(Reference::is_value);
            *group_used.get_or_insert(false) |= used;
            if !used {
                continue;
            }
        } else if op.tag == ATTRIBUTE && group_used == Some(false) {
            continue;
        } else if op.tag == REQUEST && group_used.take() == Some(false) {
            if op.bits == 0 {
                continue;
            }
            // Keep the syntax guard even when no binding survives. The JVM
            // must honor js.import-attributes without loading this module.
            op.aux = u32::MAX;
        }
        write -= 1;
        if write != read {
            ops[write] = op;
        }
    }
    Ok(&mut ops[write..])
}

impl Lower<'_> {
    pub(super) fn module(
        &mut self,
        body: &[Statement<'_>],
        module: bool,
        top: Context,
    ) -> Result<usize, i32> {
        // Type-only ESM declarations mark auto sources as modules even though
        // there is no request to load or binding to add at runtime.
        if module {
            self.emit(MODULE, Span::new(0, self.text.len() as u32), 0, 0);
        }
        // A shallow header scan keeps the body in source order without
        // retaining any temporary table of statements or reparsing the input.
        for stmt in body {
            let Some(decl) = stmt.as_module_declaration() else {
                continue;
            };
            if type_only(decl) {
                continue;
            }
            if !module {
                return Err(1);
            }
            self.module_entry(decl).ok_or(2)?;
        }
        let header_len = self.ops.len();
        // Oxc's TS grammar permits declarations in separate type/value
        // namespaces. The JVM validates duplicate exports and unresolved local
        // bindings against the actual runtime scope, after type-only erasure.
        for stmt in body {
            match stmt {
                Statement::ExportDeclaration(d) => match &d.declaration {
                    Declaration::VariableDeclaration(v) => self.declaration(v, 0).ok_or(2)?,
                    Declaration::FunctionDeclaration(f) => self.function(f, 0).ok_or(2)?,
                    Declaration::TSTypeAliasDeclaration(_)
                    | Declaration::TSInterfaceDeclaration(_) => self.type_export(d).ok_or(2)?,
                    _ => return Err(2),
                },
                Statement::ExportDefaultDeclaration(d) => {
                    if let ExportDefaultDeclarationKind::FunctionDeclaration(f) = &d.declaration {
                        self.function(f, 0).ok_or(2)?;
                    } else {
                        self.expression(d.declaration.as_expression().ok_or(2)?, 0)
                            .ok_or(2)?;
                        self.emit(DEFAULT, d.span, 0, 0);
                    }
                }
                Statement::ImportDeclaration(_)
                | Statement::ExportAllDeclaration(_)
                | Statement::ExportFromDeclaration(_)
                | Statement::ExportNamedDeclaration(_) => {}
                _ => self.statement(stmt, top).ok_or(2)?,
            }
        }
        Ok(header_len)
    }

    fn module_entry(&mut self, decl: &ModuleDeclaration<'_>) -> Option<()> {
        match decl {
            ModuleDeclaration::ImportDeclaration(d) => self.imports(d)?,
            ModuleDeclaration::ExportDeclaration(d) => {
                let name = match &d.declaration {
                    Declaration::VariableDeclaration(v) => {
                        let [declarator] = v.declarations.as_slice() else {
                            return None;
                        };
                        if let BindingPattern::ObjectPattern(pattern) = &declarator.id {
                            // The executable pass validates the pattern. Only
                            // local names, never aliased keys, are exported.
                            for prop in &pattern.properties {
                                let BindingPattern::BindingIdentifier(id) = &prop.value else {
                                    return None;
                                };
                                self.emit(EXPORT, id.span, 0, packed(id.span));
                            }
                            return Some(());
                        }
                        let BindingPattern::BindingIdentifier(id) = &declarator.id else {
                            return None;
                        };
                        id.span
                    }
                    Declaration::FunctionDeclaration(f) => f.id.as_ref()?.span,
                    _ => return None,
                };
                self.emit(EXPORT, name, 0, packed(name));
            }
            ModuleDeclaration::ExportDefaultDeclaration(d) => {
                if let ExportDefaultDeclarationKind::FunctionDeclaration(f) = &d.declaration {
                    self.emit(EXPORT, f.id.as_ref()?.span, 3, 0);
                }
            }
            ModuleDeclaration::ExportNamedDeclaration(d) => self.exports(&d.specifiers, false)?,
            ModuleDeclaration::ExportFromDeclaration(d) => {
                self.request(&d.source, d.with_clause.as_deref())?;
                self.exports(&d.specifiers, true)?;
            }
            ModuleDeclaration::ExportAllDeclaration(d) => {
                self.request(&d.source, d.with_clause.as_deref())?;
                if let Some(name) = &d.exported {
                    self.emit(EXPORT, self.module_name(name)?, 4, 0);
                } else {
                    self.emit(EXPORT, d.span, 2, 0);
                }
            }
            _ => return None,
        }
        Some(())
    }

    fn request(
        &mut self,
        source: &StringLiteral<'_>,
        clause: Option<&WithClause<'_>>,
    ) -> Option<()> {
        // No cooked strings cross the seam. Reject escapes rather than
        // resolving a path that differs from the parsed module specifier.
        if source.span.source_text(self.text).contains('\\') {
            return None;
        }
        let Some(clause) = clause else {
            self.emit(REQUEST, source.span, 0, 0);
            return Some(());
        };
        if clause.keyword != WithClauseKeyword::With {
            return None;
        }
        // Oxc checks duplicate keys (including quoted and identifier forms)
        // and string-only values. Preserve its order and original token spans.
        self.emit(
            REQUEST,
            source.span,
            clause.with_entries.len() as u32,
            packed(clause.span),
        );
        for entry in &clause.with_entries {
            let key = entry.key.span();
            let value = entry.value.span;
            if key.source_text(self.text).contains('\\')
                || value.source_text(self.text).contains('\\')
            {
                return None;
            }
            self.emit(ATTRIBUTE, key, 0, packed(value));
        }
        Some(())
    }

    // External names may be string literals. Keep the quotes in the span,
    // including for an empty export name, so Java can validate the token.
    fn module_name(&self, name: &ModuleExportName<'_>) -> Option<Span> {
        let span = name.span();
        let raw = span.source_text(self.text);
        if raw.contains('\\') {
            return None;
        }
        if let ModuleExportName::StringLiteral(literal) = name
            && raw.get(1..raw.len().checked_sub(1)?)? != literal.value.as_str()?
        {
            return None;
        }
        Some(span)
    }

    fn imports(&mut self, decl: &ImportDeclaration<'_>) -> Option<()> {
        if decl.phase.is_some() {
            return None;
        }
        self.request(&decl.source, decl.with_clause.as_deref())?;
        let Some(specifiers) = &decl.specifiers else {
            return Some(());
        };
        for spec in specifiers {
            let (kind, name) = match spec {
                ImportDeclarationSpecifier::ImportSpecifier(s) if s.import_kind.is_type() => {
                    continue;
                }
                ImportDeclarationSpecifier::ImportSpecifier(s) => {
                    (0, packed(self.module_name(&s.imported)?))
                }
                ImportDeclarationSpecifier::ImportDefaultSpecifier(_) => (1, 0),
                ImportDeclarationSpecifier::ImportNamespaceSpecifier(_) => (2, 0),
            };
            let local = spec.local();
            if !plain_name(self.text, local.span, local.name.as_str()) {
                return None;
            }
            self.emit(IMPORT, local.span, kind, name);
        }
        Some(())
    }

    fn exports(&mut self, specs: &[ExportSpecifier<'_>], indirect: bool) -> Option<()> {
        for spec in specs {
            if spec.export_kind.is_type() {
                continue;
            }
            // Only re-exports can refer to a quoted name on the left.
            if !indirect && matches!(spec.local, ModuleExportName::StringLiteral(_)) {
                return None;
            }
            let name = self.module_name(&spec.local)?;
            let alias = self.module_name(&spec.exported)?;
            self.emit(EXPORT, name, u32::from(indirect), packed(alias));
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn object_exports_use_local_names_in_property_order() {
        let arena = Allocator::default();
        let text = "export const {logger: mockedModule, value} = await import('./mod.ts');";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [38, 41, 41, 19, 45, 44, 64, 66, 66]
        );
        for (index, name) in ["mockedModule", "value"].iter().enumerate() {
            let export = ops[index + 1];
            let span = Span::new(export.start, export.finish);
            assert_eq!(span.source_text(text), *name);
            assert_eq!((export.aux, export.bits), (0, packed(span)));
            assert_eq!(ops[index + 7].bits, export.bits);
        }
        assert_eq!(
            Span::new(ops[6].start, ops[6].finish).source_text(text),
            &text["export ".len()..]
        );
        // Even an unused import cannot collide with an alias.
        let clash = "import {value} from 'm'; export let {key: value} = obj;";
        assert_eq!(lower(&arena, clash, Goal::Auto).err(), Some(1));
    }

    #[test]
    fn request_order_and_packed_names() {
        let arena = Allocator::default();
        let text = r#"export const answer: number = π;
            import './effect.ts';
            import main, {value as π} from "./dep.ts";
            import * as api from './dep.ts';
            export {main as run};
            export {value as copy} from './dep.ts';
            export * from './more.ts';
            export * as namespace from './other.ts';
            export default api;"#;
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let header = ops
            .iter()
            .take_while(|op| (38..=41).contains(&op.tag))
            .map(|op| {
                let first = &text[op.start as usize..op.finish as usize];
                let second = &text[(op.bits >> 32) as usize..op.bits as u32 as usize];
                (op.tag, op.aux, first, second)
            })
            .collect::<Vec<_>>();
        assert_eq!(
            header,
            [
                (38, 0, text, ""),
                (41, 0, "answer", "answer"),
                (39, 0, "'./effect.ts'", ""),
                (39, 0, r#""./dep.ts""#, ""),
                (40, 1, "main", ""),
                (40, 0, "π", "value"),
                (39, 0, "'./dep.ts'", ""),
                (40, 2, "api", ""),
                (41, 0, "main", "run"),
                (39, 0, "'./dep.ts'", ""),
                (41, 1, "value", "copy"),
                (39, 0, "'./more.ts'", ""),
                (41, 2, "export * from './more.ts';", ""),
                (39, 0, "'./other.ts'", ""),
                (41, 4, "namespace", ""),
            ]
        );
        let body = &ops[header.len()..];
        assert_eq!(
            body.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [6, 2, 7, 2, 42]
        );
        assert_eq!(
            &text[body[4].start as usize..body[4].finish as usize],
            "export default api;"
        );
    }

    #[test]
    fn default_function_is_a_live_local_export() {
        let arena = Allocator::default();
        let text = "export default function f() { return g(); } export function g() { return 42; }";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [38, 41, 41, 8, 12, 2, 15, 16, 13, 8, 12, 1, 16, 13]
        );
        assert_eq!((ops[1].aux, ops[1].bits), (3, 0));
        assert_eq!(ops[2].aux, 0);
        for (export, function) in [(1, 3), (2, 9)] {
            assert_eq!(ops[export].start, ops[function].aux);
            assert_eq!(ops[export].finish, ops[function].bits as u32);
        }
    }

    #[test]
    fn goals_and_erased_dependencies() {
        let arena = Allocator::default();
        let empty = lower(&arena, "", Goal::Module).unwrap();
        assert_eq!(empty.len(), 1);
        assert_eq!((empty[0].tag, empty[0].start, empty[0].finish), (38, 0, 0));
        assert!(lower(&arena, "", Goal::Auto).unwrap().is_empty());
        assert!(lower(&arena, "", Goal::Script).unwrap().is_empty());
        for text in [
            "import type { Ghost } from './absent.ts'; export type { Ghost };",
            "export type { Item } from 'missing'; export type * from 'missing';",
        ] {
            for goal in [Goal::Script, Goal::CommonJs] {
                assert!(lower(&arena, text, goal).unwrap().is_empty(), "{text}");
            }
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Module] {
                let module = lower(&arena, text, goal).unwrap();
                assert!(matches!(module, [op] if op.tag == 38), "{text}");
            }
        }
        let aliases = "export type T = number; export interface Box { value: number; }";
        for goal in [
            Goal::Auto,
            Goal::AutoCommonJs,
            Goal::Module,
            Goal::Script,
            Goal::CommonJs,
        ] {
            let ops = lower(&arena, aliases, goal).unwrap();
            let types = if matches!(goal, Goal::Script | Goal::CommonJs) {
                &ops[..]
            } else {
                assert_eq!(ops[0].tag, 38);
                &ops[1..]
            };
            assert_eq!(types.iter().filter(|op| op.tag == 55).count(), 2);
            assert!(types.iter().all(|op| matches!(op.tag & 0xff, 52 | 55)));
        }
        let ops = lower(
            &arena,
            "import type { Ghost } from './absent.ts'; export type { Ghost }; export default 42;",
            Goal::Module,
        )
        .unwrap();
        assert_eq!(ops.iter().map(|op| op.tag).collect::<Vec<_>>(), [38, 1, 42]);
        for text in [
            "export {}",
            "import {} from 'a'",
            "export {} from 'a'",
            "import 'a'",
            "export default 1",
        ] {
            assert_eq!(lower(&arena, text, Goal::Script).err(), Some(1), "{text}");
            assert_eq!(lower(&arena, text, Goal::Auto).unwrap()[0].tag, 38);
        }
    }

    #[test]
    fn verbatim_preserves_runtime_bindings_including_await_probes() {
        let arena = Allocator::default();
        for suffix in ["", "await(42)"] {
            let text = format!(
                "import type {{ X }} from 'a'; import {{ type Y, unused }} from 'b'; {suffix}"
            );
            for verbatim in [true, false] {
                let ops = lower_configured(&arena, &text, Goal::AutoCommonJs, verbatim).unwrap();
                assert_eq!(
                    ops.iter().filter(|op| op.tag == REQUEST).count(),
                    usize::from(verbatim)
                );
                assert_eq!(
                    ops.iter().filter(|op| op.tag == IMPORT).count(),
                    usize::from(verbatim)
                );
            }
        }
    }

    #[test]
    fn type_only_syntax_is_strict_only_for_module_goals() {
        let arena = Allocator::default();
        for text in [
            "import type { T } from './missing'; const static = 42;",
            "export type T = number; const static = 42;",
            "import {type T} from './missing'; const static = 42;",
            "const static = 42; export { type T } from './missing';",
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Module] {
                assert_eq!(lower(&arena, text, goal).err(), Some(1), "{text}");
            }
            for goal in [Goal::Script, Goal::CommonJs] {
                let ops = lower(&arena, text, goal).unwrap();
                let runtime = ops.iter().filter(|op| !matches!(op.tag & 0xff, 52 | 55));
                assert_eq!(runtime.map(|op| op.tag).collect::<Vec<_>>(), [1, 7]);
            }
        }
    }

    #[test]
    fn commonjs_returns_require_wrapper_and_non_module_goal() {
        let arena = Allocator::default();
        for text in ["return 42;", "if (true) return;", "{ return 1; }"] {
            for goal in [Goal::Auto, Goal::Script, Goal::Module] {
                assert!(lower(&arena, text, goal).is_err(), "{text}");
            }
            for goal in [Goal::AutoCommonJs, Goal::CommonJs] {
                let ops = lower(&arena, text, goal).unwrap();
                assert!(ops.iter().any(|op| op.tag == 16), "{text}");
            }
        }
        let text = "import type { T } from './absent'; return 42";
        let ops = lower(&arena, text, Goal::CommonJs).unwrap();
        assert_eq!(ops.iter().map(|op| op.tag).collect::<Vec<_>>(), [1, 16]);
        assert!(lower(&arena, text, Goal::AutoCommonJs).is_err());
        for text in [
            "return 42; export {}",
            "import {x} from 'a'; return 1;",
            "return import.meta",
        ] {
            for goal in [Goal::AutoCommonJs, Goal::CommonJs] {
                assert!(lower(&arena, text, goal).is_err(), "{text}");
            }
        }
    }

    #[test]
    fn leading_hashbang_keeps_original_byte_offsets() {
        let arena = Allocator::default();
        let line = "#!/usr/bin/env bun // π\r\n";
        let script = format!("{line}return 42;");
        let ops = lower(&arena, &script, Goal::AutoCommonJs).unwrap();
        assert_eq!(ops.iter().map(|op| op.tag).collect::<Vec<_>>(), [1, 16]);
        assert_eq!(ops[1].start as usize, line.len());
        assert_eq!(ops[1].finish as usize, script.len());
        let module = format!("{line}export default 42;");
        let ops = lower(&arena, &module, Goal::Auto).unwrap();
        assert_eq!(ops.iter().map(|op| op.tag).collect::<Vec<_>>(), [38, 1, 42]);
        assert_eq!(ops[0].start, 0);
        assert_eq!(ops[0].finish as usize, module.len());
        assert_eq!(ops[2].start as usize, line.len());
        assert!(lower(&arena, "1;\n#!/bin/sh", Goal::Auto).is_err());
    }

    #[test]
    fn import_meta_promotes_the_whole_program() {
        let arena = Allocator::default();
        for text in ["import.meta", "import /* trivia */ . meta"] {
            for goal in [Goal::Auto, Goal::Module] {
                let ops = lower(&arena, text, goal).unwrap();
                assert_eq!(ops.iter().map(|op| op.tag).collect::<Vec<_>>(), [38, 43, 5]);
                assert_eq!((ops[1].start, ops[1].finish), (0, text.len() as u32));
                assert_eq!((ops[1].aux, ops[1].bits), (0, 0));
            }
            assert_eq!(lower(&arena, text, Goal::Script).err(), Some(1));
        }
        let source = "const getUrl = () => import.meta.url";
        let ops = lower(&arena, source, Goal::Auto).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [38, 24, 25, 43, 21, 26, 7]
        );
        assert_eq!(lower(&arena, source, Goal::Script).err(), Some(1));
        assert_eq!(
            lower(&arena, "const x = 'import.meta';", Goal::Auto).unwrap()[0].tag,
            19
        );
    }

    #[test]
    fn inline_type_specifiers_and_unused_imports_disappear() {
        let arena = Allocator::default();
        let source = "import type { Gone } from 'missing';
            import { type T } from 'missing1';
            export { type S } from 'missing2';
            import {} from 'effect1';
            export {} from 'effect2';
            import unused, { type U } from 'unused';
            import { type Q, alsoUnused } from 'another';
            import { value as x, type Y } from 'a';
            export { type T, x };
            export { type Z, y as z } from 'b';";
        let ops = lower(&arena, source, Goal::Auto).unwrap();
        let names = ops[1..]
            .iter()
            .map(|op| (op.tag, &source[op.start as usize..op.finish as usize]))
            .collect::<Vec<_>>();
        assert_eq!(
            names,
            [
                (39, "'effect1'"),
                (39, "'effect2'"),
                (39, "'a'"),
                (40, "x"),
                (41, "x"),
                (39, "'b'"),
                (41, "y"),
            ]
        );
        for text in [
            "export { type T }",
            "import { type T } from 'a'",
            "export { type T } from 'a'",
            "import { type T, type U as V } from 'a'",
            "export { type T, type U as V } from 'a'",
        ] {
            for goal in [Goal::Script, Goal::CommonJs] {
                assert!(lower(&arena, text, goal).unwrap().is_empty(), "{text}");
            }
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Module] {
                let module = lower(&arena, text, goal).unwrap();
                assert!(matches!(module, [op] if op.tag == 38), "{text}");
            }
        }
    }

    #[test]
    fn retains_value_uses_and_elides_type_only_or_shadowed_bindings() {
        let arena = Allocator::default();
        let text = "import a, {unused, name as x} from 'a';
            import * as ns from 'ns';
            import B, * as ignored from 'missing';
            import { t, shadowed } from 'types';
            import { alias } from 'alias';
            export type T = typeof t;
            export type { B };
            export { type ignored, alias as out };
            export function f(shadowed: number) { return () => x + ns.n + shadowed; }
            export default a;";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let names = ops
            .iter()
            .filter(|op| matches!(op.tag, REQUEST | IMPORT))
            .map(|op| (op.tag, &text[op.start as usize..op.finish as usize]))
            .collect::<Vec<_>>();
        assert_eq!(
            names,
            [
                (39, "'a'"),
                (40, "a"),
                (40, "x"),
                (39, "'ns'"),
                (40, "ns"),
                (39, "'alias'"),
                (40, "alias"),
            ]
        );
        assert_eq!(ops[0].tag, 38);
        assert_eq!(ops.last().unwrap().tag, 42);
    }

    #[test]
    fn forward_reexports_keep_each_import_binding() {
        let arena = Allocator::default();
        let text = "export { main as default, renamed, ns as api };
            import main, { key as renamed } from 'a';
            import * as ns from 'b';";
        let ops = lower(&arena, text, Goal::AutoCommonJs).unwrap();
        let names = ops
            .iter()
            .filter(|op| op.tag == IMPORT)
            .map(|op| &text[op.start as usize..op.finish as usize])
            .collect::<Vec<_>>();
        assert_eq!(names, ["main", "renamed", "ns"]);
    }

    #[test]
    fn pruning_preserves_side_effect_requests_and_assignment_targets() {
        let arena = Allocator::default();
        let text = "import {x} from 'discarded';
            import 'first';
            import {y} from 'writes';
            import {} from 'second';
            export {} from 'third';
            export {x} from 'another';
            y = 1;";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let requests = ops
            .iter()
            .filter(|op| op.tag == REQUEST)
            .map(|op| &text[op.start as usize..op.finish as usize])
            .collect::<Vec<_>>();
        assert_eq!(
            requests,
            ["'first'", "'writes'", "'second'", "'third'", "'another'"]
        );
        assert_eq!(ops.iter().filter(|op| op.tag == IMPORT).count(), 1);
    }

    #[test]
    fn unused_value_import_preserves_module_goal_and_import_errors() {
        let arena = Allocator::default();
        for text in [
            "import { x } from 'unused'",
            "import x from 'unused'",
            "import * as x from 'unused'",
        ] {
            let module = lower(&arena, text, Goal::Auto).unwrap();
            assert!(matches!(module, [op] if op.tag == 38), "{text}");
            assert_eq!(lower(&arena, text, Goal::Script).err(), Some(1));
        }
        for text in [
            "import { x } from 'a'; import { x } from 'b'",
            "import x, { x } from 'a'",
            "import x from 'a'; const x = 1",
            "let x; import * as x from 'a'",
            "export function x() {} import { y as x } from 'b'",
            "import x from 'a'; export default function x() {}",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(1), "{text}");
        }
    }

    #[test]
    fn top_level_await_selects_module_goal() {
        let arena = Allocator::default();
        for text in [
            "await 42",
            "const value: number = await Promise.resolve(42);",
            "await import('./dep.ts');",
            "if (true) { await f(); }",
            "export default await f()",
            "await (42); export {}",
        ] {
            for goal in [
                Goal::Auto,
                Goal::AutoCommonJs,
                Goal::Module,
                Goal::Script,
                Goal::CommonJs,
            ] {
                let ops = lower(&arena, text, goal).unwrap();
                assert_eq!(ops[0].tag, 38, "{text}");
                assert!(ops.iter().any(|op| op.tag == 44), "{text}");
                assert!(!ops.iter().any(|op| op.tag == REQUEST), "{text}");
            }
        }
        for text in [
            "import('./dep.ts');",
            "async function f() { await 42; }",
            "const f = async () => await 42;",
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Script, Goal::CommonJs] {
                let ops = lower(&arena, text, goal).unwrap();
                assert_ne!(ops[0].tag, 38, "{text}");
            }
        }
    }

    #[test]
    fn async_default_export_and_live_imports() {
        let arena = Allocator::default();
        let text =
            "import {read} from 'a'; export default async function load() { return await read(); }";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [38, 39, 40, 41, 46, 12, 2, 15, 44, 16, 13]
        );
        assert_eq!(ops[3].aux, 3);
        let text =
            "import {Promise} from 'missing'; export const f = async (): Promise<void> => {}";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        assert!(!ops.iter().any(|op| op.tag == REQUEST));
    }

    #[test]
    fn quoted_external_names_retain_complete_spans() {
        let arena = Allocator::default();
        let text = r#"const x = 42;
            export {x as 'module.exports'};
            import { "x-y" as local } from 'a';
            export { local as '' };
            export { 'π 🚀' as "alias" } from 'b';
            export { 'same' } from 'b';
            export * as 'star alias' from 'c';"#;
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let names = ops
            .iter()
            .filter(|op| matches!(op.tag, IMPORT | EXPORT))
            .map(|op| {
                let span = Span::new(op.start, op.finish).source_text(text);
                let other = Span::new((op.bits >> 32) as u32, op.bits as u32).source_text(text);
                (op.tag, op.aux, span, other)
            })
            .collect::<Vec<_>>();
        assert_eq!(
            names,
            [
                (41, 0, "x", "'module.exports'"),
                (40, 0, "local", r#""x-y""#),
                (41, 0, "local", "''"),
                (41, 1, "'π 🚀'", r#""alias""#),
                (41, 1, "'same'", "'same'"),
                (41, 4, "'star alias'", ""),
            ]
        );
        for source in [
            "const x = 1; export { 'x' as name }",
            "import { x as 'local' } from 'a'",
            "import { 'x' } from 'a'",
        ] {
            assert!(lower(&arena, source, Goal::Auto).is_err(), "{source}");
        }
    }

    #[test]
    fn static_attributes_have_ordered_key_and_value_spans() {
        let arena = Allocator::default();
        let text = r#"import data from 'a' with /* gap */ {type: 'json', "π": "🚀",};
            export {data};
            export {default as alias} from 'b' with { 'type': 'json' };
            export * as ns from 'c' with {type: 'json'};
            import 'd' with {};
            export * from 'e' with {type:'json'};"#;
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let records = ops
            .iter()
            .filter(|op| matches!(op.tag, REQUEST | ATTRIBUTE))
            .map(|op| {
                let token = Span::new(op.start, op.finish).source_text(text);
                let payload = Span::new((op.bits >> 32) as u32, op.bits as u32).source_text(text);
                (op.tag, op.aux, token, payload)
            })
            .collect::<Vec<_>>();
        assert_eq!(
            records,
            [
                (39, 2, "'a'", r#"{type: 'json', "π": "🚀",}"#),
                (49, 0, "type", "'json'"),
                (49, 0, r#""π""#, r#""🚀""#),
                (39, 1, "'b'", "{ 'type': 'json' }"),
                (49, 0, "'type'", "'json'"),
                (39, 1, "'c'", "{type: 'json'}"),
                (49, 0, "type", "'json'"),
                (39, 0, "'d'", "{}"),
                (39, 1, "'e'", "{type:'json'}"),
                (49, 0, "type", "'json'"),
            ]
        );
    }

    #[test]
    fn erased_imports_never_retarget_attributes() {
        let arena = Allocator::default();
        let text = "import type { T } from 'a' with { type: 'json' };
            import { type T2 } from 'b' with { type: 'json' };
            export type { T3 } from 'c' with { type: 'json' };
            import unused from 'd' with { type: 'json' };
            import {} from 'e' with { type: 'json' };
            import { x, y } from 'f' with { type: 'json' };
            import ignored from 'g' with {};
            export {x};";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [38, 39, 39, 49, 39, 49, 40, 39, 41]
        );
        for (i, count, name) in [
            (1, u32::MAX, "'d'"),
            (2, 1, "'e'"),
            (4, 1, "'f'"),
            (7, u32::MAX, "'g'"),
        ] {
            assert_eq!(ops[i].aux, count);
            assert_ne!(ops[i].bits, 0);
            assert_eq!(
                Span::new(ops[i].start, ops[i].finish).source_text(text),
                name
            );
        }
    }

    #[test]
    fn invalid_import_attributes_fail_before_pruning() {
        let arena = Allocator::default();
        for text in [
            "import unused from 'a' with { type: 'json', 'type': 'json' }",
            "export {default} from 'a' with { type: 1 }",
            "import 'a' with { ...options }",
            "export * from 'a' with { type: 'json', type: 'json' }",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(1), "{text}");
        }
        for text in [
            r"import 'a' with { t\u0079pe: 'json' }",
            r"import 'a' with { 't\u0079pe': 'json' }",
            r"export * from 'a' with { type: 'j\u0073on' }",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(2), "{text}");
        }
    }

    #[test]
    fn reject_unsupported_module_forms() {
        let arena = Allocator::default();
        for text in [
            "import data from 'a' assert { type: 'json' }",
            "export * from 'a' assert { type: 'json' }",
            r"import { 'v\u0061lue' as x } from 'a'",
            r"const x = 1; export {x as 'module\u002eexports'}",
            r"export { 'x\n' as x } from 'a'",
            r"export * as 'x\n' from 'a'",
            r"import { v\u0061lue as x } from 'a'",
            r"import './\u0061.ts'",
            "export class X {}",
            "export default function() {}",
            "export default await new Foo(...args)",
            "export const {x = 1} = obj",
            "export const x = 1, y = 2",
            "export = 42",
            "import.source('other')",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(2), "{text}");
        }
        for text in [
            r"import.m\u0065ta",
            "export const x = 010;",
            "export {}; const static = 1;",
            "if (true) { import 'x'; }",
        ] {
            assert!(lower(&arena, text, Goal::Auto).is_err(), "{text}");
        }
    }
}
