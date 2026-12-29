//! Oxc owns the grammar and semantic scopes. Expose the checked Program in
//! its original arena, with source offsets for bindings erased at runtime.
use crate::{
    Output, check_program, parse_program, scan,
    seam::bindings::{OxcFact, OxcLink},
};
use oxc_allocator::{Allocator, ArenaHashMap, ArenaHashSet, ArenaVec};
use oxc_ast::ast::{
    Declaration, Program, Statement, TSModuleReference, TSNamespaceDeclaration,
    TSNamespaceDeclarationBody,
};
use oxc_ast_visit::Visit;
use oxc_semantic::{ReferenceId, ScopeId, Scoping, SymbolId};
use oxc_span::SourceType;
use oxc_str::Ident;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Goal {
    Auto,
    Module,
    Tsx,
    Jsx,
    Script,
    AutoCommonJs,
    CommonJs,
}

pub(super) struct Parsed<'a> {
    pub program: &'a Program<'a>,
    pub facts: &'a mut [OxcFact],
    pub unused: &'a mut [u32],
    pub links: &'a mut [OxcLink],
}

type Error = (u32, String);
const INVALID: u32 = 1;
const UNSUPPORTED: u32 = 2;

pub(super) fn parse<'a>(
    arena: &'a Allocator,
    text: &'a str,
    goal: Goal,
    verbatim: bool,
) -> Result<Parsed<'a>, Error> {
    // Unambiguous grammar parses await(42) as a call without an import or
    // export. Prefer module grammar for that ambiguity. A script-only binding
    // named await or a CommonJS return may require the ordinary grammar.
    if !matches!(goal, Goal::Module | Goal::Tsx | Goal::Jsx)
        && text.contains("await")
        && let Ok(parsed) = parse_once(arena, text, goal, true, verbatim)
    {
        return Ok(parsed);
    }
    parse_once(arena, text, goal, false, verbatim)
}

fn parse_once<'a>(
    arena: &'a Allocator,
    text: &'a str,
    goal: Goal,
    probe_await: bool,
    verbatim: bool,
) -> Result<Parsed<'a>, Error> {
    let grammar = match goal {
        _ if probe_await => SourceType::ts().with_module(true),
        Goal::Auto | Goal::AutoCommonJs => SourceType::ts(),
        Goal::Module => SourceType::ts().with_module(true),
        Goal::Tsx => SourceType::tsx().with_module(true),
        Goal::Jsx => SourceType::jsx(),
        Goal::Script => SourceType::ts().with_script(true),
        // An explicit CommonJS wrapper binds new.target, including through nested arrows.
        Goal::CommonJs => SourceType::ts().with_commonjs(true),
    };
    let commonjs = !probe_await && matches!(goal, Goal::AutoCommonJs | Goal::CommonJs);
    let mut program = parse_program(arena, text, grammar, commonjs).map_err(|e| (INVALID, e))?;
    let scan = scan(arena, &program, Output::Facts).map_err(|e| (UNSUPPORTED, e))?;
    let module = if scan.export_assignment {
        if !matches!(goal, Goal::AutoCommonJs | Goal::CommonJs)
            || scan.runtime_module
            || scan.top_level_await
        {
            return Err((INVALID, "export assignment requires CommonJS".into()));
        }
        false
    } else if scan.has_aliases
        && !scan.top_level_await
        && matches!(goal, Goal::Auto | Goal::AutoCommonJs)
    {
        // Oxc calls an external import alias module syntax. Bun keeps a
        // standalone require alias in the CommonJS wrapper, with its cache.
        scan.module_syntax
    } else if probe_await && !scan.top_level_await {
        // The spelling occurred only in trivia, a property name or a nested
        // function. Reuse the tree, but check strictness under the real goal.
        scan.module_syntax && !matches!(goal, Goal::Script | Goal::CommonJs)
    } else {
        program.source_type.is_module()
    };
    if !module && scan.runtime_module {
        return Err((INVALID, "module syntax in a script".into()));
    }
    if scan.top_level_return && (!commonjs || module) {
        return Err((INVALID, "return outside a CommonJS wrapper".into()));
    }
    let stats = scan.stats;
    let has_await_reference = scan.has_await_reference;
    let has_module_bindings = scan.has_module_bindings;
    let has_aliases = scan.has_aliases && !verbatim;
    let has_namespace = scan.has_namespace;
    let facts = scan.facts.into_arena_slice_mut();
    if !module {
        program.source_type = program.source_type.with_script(true);
    }

    // The Oxc semantic pass populates symbol IDs in place. Allocate the root
    // in the arena too so no stack address can escape through the lease.
    let program = arena.alloc(program);
    let checked = check_program(program, stats).map_err(|e| (INVALID, e))?;
    let scope = checked.scoping();
    if !module && has_await_reference && unresolved_await(scope) {
        return Err((INVALID, "unbound top-level await in a script".into()));
    }
    // JSX is JavaScript. Its imports participate in linking and evaluation even if unused.
    let unused = if goal != Goal::Jsx && (has_module_bindings || has_aliases) {
        erased_bindings(arena, program, scope, verbatim, has_aliases)?
    } else {
        &mut []
    };
    let links = if has_namespace {
        let mut visitor = NamespaceLinks {
            scope,
            blocks: ArenaHashMap::new_in(arena),
            members: ArenaHashMap::new_in(arena),
            variables: ArenaHashSet::new_in(arena),
            links: ArenaVec::new_in(&arena),
        };
        visitor.index(&program.body, None);
        visitor.visit_program(program);
        let links = visitor.links.into_arena_slice_mut();
        links.sort_unstable_by_key(|link| link.useStart);
        links
    } else {
        &mut []
    };
    Ok(Parsed {
        program,
        facts,
        unused,
        links,
    })
}

// Oxc resolves lexical symbols within each namespace body. Merged declarations
// share exported values, including those captured by functions in earlier blocks.
// Index only declaration headers, keeping Oxc's borrowed names in the parse arena.
struct NamespaceLinks<'s, 'a> {
    scope: &'s Scoping,
    // A block has its own lexical scope and receiver, but shares its group.
    blocks: ArenaHashMap<'a, ScopeId, (u32, u32)>,
    members: ArenaHashMap<'a, (u32, Ident<'a>), u32>,
    variables: ArenaHashSet<'a, SymbolId>,
    links: ArenaVec<'a, OxcLink>,
}

impl<'a> NamespaceLinks<'_, 'a> {
    fn index(&mut self, statements: &[Statement<'a>], group: Option<u32>) {
        for stmt in statements {
            match stmt {
                Statement::TSNamespaceDeclaration(ns) => self.namespace(ns, None),
                Statement::ExportDeclaration(export) if export.export_kind().is_value() => {
                    if let Declaration::TSNamespaceDeclaration(ns) = &export.declaration {
                        self.namespace(ns, group);
                    } else if let Some(group) = group {
                        self.export(group, &export.declaration);
                    }
                }
                _ => {}
            }
        }
    }

    fn export(&mut self, group: u32, decl: &Declaration<'a>) {
        match decl {
            Declaration::TSImportEqualsDeclaration(alias) if alias.import_kind.is_type() => {}
            Declaration::FunctionDeclaration(function) if function.body.is_none() => {}
            Declaration::VariableDeclaration(vars) => {
                // Only these bindings are properties even in their own lexical block.
                for var in &vars.declarations {
                    var.id.all_binding_identifiers(&mut |id| {
                        if let Some(symbol) = id.symbol_id.get() {
                            self.variables.insert(symbol);
                            self.members
                                .entry((group, id.name))
                                .or_insert(id.span.start);
                        }
                        true
                    });
                }
            }
            _ => {
                if let Some(id) = decl.id() {
                    self.members
                        .entry((group, id.name))
                        .or_insert(id.span.start);
                }
            }
        }
    }

    fn namespace(&mut self, ns: &TSNamespaceDeclaration<'a>, parent: Option<u32>) {
        let (Some(scope), Some(symbol)) = (ns.scope_id.get(), ns.id.symbol_id.get()) else {
            return;
        };
        if ns.declare || !self.scope.symbol_flags(symbol).is_value() {
            return;
        }
        // Private nested declarations merge only inside their own lexical scope.
        // Exported children also merge across dotted and nested declaration forms.
        let group = match parent {
            Some(container) => *self
                .members
                .entry((container, ns.id.name))
                .or_insert(ns.id.span.start),
            None => self.scope.symbol_span(symbol).start,
        };
        self.blocks.insert(scope, (group, ns.id.span.start));
        match &ns.body {
            TSNamespaceDeclarationBody::TSNamespaceDeclaration(child) => {
                self.namespace(child, Some(group))
            }
            TSNamespaceDeclarationBody::TSModuleBlock(block) => {
                self.index(&block.body, Some(group))
            }
        }
    }
}

impl<'a> Visit<'a> for NamespaceLinks<'_, 'a> {
    fn visit_identifier_reference(&mut self, ident: &oxc_ast::ast::IdentifierReference<'a>) {
        let Some(id) = ident.reference_id.get() else {
            return;
        };
        let reference = self.scope.get_reference(id);
        if !reference.is_value() {
            return;
        }
        let symbol = reference.symbol_id();
        let lexical = symbol.map(|id| self.scope.symbol_scope_id(id));
        for scope in self.scope.scope_ancestors(reference.scope_id()) {
            // A parameter, private local, class or function shadows merged exports.
            if Some(scope) == lexical && !symbol.is_some_and(|id| self.variables.contains(&id)) {
                break;
            }
            if let Some(&(group, receiver)) = self.blocks.get(&scope)
                && self.members.contains_key(&(group, ident.name))
            {
                self.links.push(OxcLink {
                    useStart: ident.span.start,
                    bindingStart: receiver,
                });
                break;
            }
        }
    }
}

// Keep the borrowed AST intact. Report UTF-8 offsets of unused imports and
// local exports whose type-only status requires semantic resolution.
fn erased_bindings<'a>(
    arena: &'a Allocator,
    program: &Program<'_>,
    scope: &Scoping,
    verbatim: bool,
    has_aliases: bool,
) -> Result<&'a mut [u32], Error> {
    use oxc_ast::ast::{ExportDefaultDeclarationKind, ModuleExportName};

    let mut unused = ArenaVec::new_in(&arena);
    // Unknown exports must still fail during linking. A declaration merged
    // with a runtime value (e.g. an interface and class) retains that value.
    let type_only = |name| {
        scope
            .get_root_binding(name)
            .is_some_and(|id| !scope.has_runtime_declaration(id))
    };
    let erased = if has_aliases {
        unused_aliases(arena, program, scope, &mut unused)?
    } else {
        &[]
    };
    for stmt in &program.body {
        let decl = match stmt {
            Statement::ExportNamedDeclaration(decl) if !decl.export_kind.is_type() => {
                for spec in &decl.specifiers {
                    if !spec.export_kind.is_type()
                        && let ModuleExportName::IdentifierReference(id) = &spec.local
                        && type_only(id.name)
                    {
                        unused.push(spec.span.start);
                    }
                }
                continue;
            }
            Statement::ExportDefaultDeclaration(decl) => {
                if let ExportDefaultDeclarationKind::Identifier(id) = &decl.declaration
                    && type_only(id.name)
                {
                    unused.push(decl.span.start);
                }
                continue;
            }
            Statement::ImportDeclaration(decl) => decl,
            _ => continue,
        };
        let Some(specs) = &decl.specifiers else {
            continue;
        };
        if decl.import_kind.is_type() {
            continue;
        }
        for spec in specs {
            if crate::type_import(spec) {
                continue;
            }
            let local = spec.local();
            let symbol = local
                .symbol_id
                .get()
                .ok_or_else(|| (INVALID, "unresolved import binding".into()))?;
            // Oxc merges TS declarations across namespaces. Check runtime
            // collisions before dropping an unused value from the JVM scope.
            if scope
                .symbol_redeclarations(symbol)
                .iter()
                .filter(|d| d.flags.is_value())
                .nth(1)
                .is_some()
            {
                return Err((
                    INVALID,
                    format!("duplicate import binding at byte {}", local.span.start),
                ));
            }
            if !verbatim && !has_value_use(scope, symbol, erased) {
                unused.push(local.span.start);
            }
        }
    }
    if !erased.is_empty() {
        unused.sort_unstable();
    }
    Ok(unused.into_arena_slice_mut())
}

fn has_value_use(scope: &Scoping, symbol: SymbolId, ignored: &[ReferenceId]) -> bool {
    scope
        .get_resolved_reference_ids(symbol)
        .iter()
        .any(|id| scope.get_reference(*id).is_value() && ignored.binary_search(id).is_err())
}

// A qualified alias has exactly one root reference. Walk from every live
// use back to the root to avoid loading dependencies solely for erased
// aliases. Keep explicit require() calls and exported aliases in source order.
fn unused_aliases<'a>(
    arena: &'a Allocator,
    program: &Program<'_>,
    scope: &Scoping,
    unused: &mut ArenaVec<'a, u32>,
) -> Result<&'a [ReferenceId], Error> {
    struct Alias {
        symbol: SymbolId,
        reference: ReferenceId,
        live: bool,
    }
    let mut aliases = ArenaVec::new_in(&arena);
    let mut references = ArenaVec::new_in(&arena);
    for stmt in &program.body {
        let Statement::TSImportEqualsDeclaration(decl) = stmt else {
            continue;
        };
        let root = match &decl.module_reference {
            TSModuleReference::ExternalModuleReference(_) => continue,
            TSModuleReference::IdentifierReference(id) => Some(id.as_ref()),
            TSModuleReference::QualifiedName(name) => name.left.get_identifier_reference(),
        };
        let Some((symbol, reference)) = decl
            .id
            .symbol_id
            .get()
            .zip(root.and_then(|id| id.reference_id.get()))
        else {
            return Err((INVALID, "unresolved import alias".into()));
        };
        aliases.push(Alias {
            symbol,
            reference,
            live: false,
        });
        references.push(reference);
    }
    references.sort_unstable();
    aliases.sort_unstable_by_key(|entry| entry.symbol);
    for mut index in 0..aliases.len() {
        if !has_value_use(scope, aliases[index].symbol, &references) {
            continue;
        }
        // Each alias can be marked once. Forward references and cycles are bounded.
        while !aliases[index].live {
            aliases[index].live = true;
            let Some(target) = scope.get_reference(aliases[index].reference).symbol_id() else {
                break;
            };
            let Ok(next) = aliases.binary_search_by_key(&target, |entry| entry.symbol) else {
                break;
            };
            index = next;
        }
    }
    references.clear();
    for alias in aliases {
        if !alias.live {
            unused.push(scope.symbol_span(alias.symbol).start);
            references.push(alias.reference);
        }
    }
    references.sort_unstable();
    Ok(references.into_arena_slice_mut())
}

fn unresolved_await(scope: &Scoping) -> bool {
    scope
        .root_unresolved_references()
        .get("await")
        .is_some_and(|ids| {
            ids.iter().any(|id| {
                let reference = scope.get_reference(*id);
                reference.is_value()
                    && !scope
                        .scope_ancestors(reference.scope_id())
                        .any(|id| scope.scope_flags(id).is_function())
            })
        })
}

#[cfg(test)]
mod tests {
    use super::*;
    use oxc_ast::{AstType, ast::Expression};
    use oxc_span::{GetSpan, Span};

    const AUTO: [Goal; 2] = [Goal::Auto, Goal::AutoCommonJs];
    const SCRIPT: [Goal; 2] = [Goal::Script, Goal::CommonJs];

    fn assert_goal(text: &str, goal: Goal, module: bool) {
        let arena = Allocator::default();
        let parsed =
            parse(&arena, text, goal, false).unwrap_or_else(|e| panic!("{text} {goal:?}: {e:?}"));
        assert_eq!(
            parsed.program.source_type.is_module(),
            module,
            "{text} {goal:?}"
        );
    }

    fn invalid(text: &str, goal: Goal) {
        let arena = Allocator::default();
        assert!(
            matches!(parse(&arena, text, goal, false), Err((INVALID, _))),
            "{text} {goal:?}"
        );
    }

    #[test]
    fn javascript_jsx_has_no_types_or_import_elision() {
        let arena = Allocator::default();
        let source = "import {unused} from './setup'; export default <a>{await 42}</a>;";
        let jsx = parse(&arena, source, Goal::Jsx, false).unwrap();
        assert!(jsx.program.source_type.is_javascript());
        assert!(jsx.program.source_type.is_jsx());
        assert!(jsx.unused.is_empty());
        let tsx = parse(&arena, source, Goal::Tsx, false).unwrap();
        assert_eq!(tsx.unused.len(), 1);
        for text in [
            "const n: number = 1; export default <i>{n}</i>;",
            "export default <Card<number> />;",
            "const n: number = await 1;",
        ] {
            invalid(text, Goal::Jsx);
            assert_goal(text, Goal::Tsx, true);
        }
    }

    #[test]
    fn type_only_local_exports_use_resolved_symbols() {
        let text = "export { T as Alias, V, π, type Hidden }; import type { T, Hidden } from 'x'; interface π {} interface V {} const V = 42; export default T;";
        let arena = Allocator::default();
        for verbatim in [false, true] {
            let parsed = parse(&arena, text, Goal::Auto, verbatim).unwrap();
            assert_eq!(
                parsed.unused,
                [
                    text.find('T').unwrap() as u32,
                    text.find('π').unwrap() as u32,
                    text.find("export default").unwrap() as u32,
                ]
            );
        }
    }

    #[test]
    fn namespace_references_keep_binding_identity() {
        let text = "namespace N { export let x = 1; export function inc(){x++;} function shadow(x:number){return x;} export const a = x; }";
        let arena = Allocator::default();
        let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
        let offsets: Vec<_> = parsed
            .links
            .iter()
            .map(|link| (link.useStart as usize, link.bindingStart as usize))
            .collect();
        let binding = text.find("N {").unwrap();
        assert_eq!(
            offsets,
            [
                (text.find("x++").unwrap(), binding),
                (text.rfind("x;").unwrap(), binding)
            ]
        );
    }

    #[test]
    fn namespace_links_follow_merged_receivers_and_respect_locals() {
        let text = "const x = 0; namespace A.B { export function f(){ return x + y; } }
            namespace A { export let x = 2; export namespace B { export let y = 40; } }
            namespace A { let x = 42; export function shadow() { return x; } }";
        let arena = Allocator::default();
        let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
        let offsets: Vec<_> = parsed
            .links
            .iter()
            .map(|link| (link.useStart as usize, link.bindingStart as usize))
            .collect();
        assert_eq!(
            offsets,
            [
                (text.find("x +").unwrap(), text.find("A.B").unwrap()),
                (text.find("y;").unwrap(), text.find("B {").unwrap())
            ]
        );
    }

    #[test]
    fn unbound_await_uses_module_grammar() {
        let arena = Allocator::default();
        for source in [
            "await(42)",
            "await (42)",
            "await +42",
            "await -42",
            "await [42]",
            "await []",
            "await [1, 2]",
            "await !false",
            "const f = () => 1; { await(f()); }",
            "await (async () => await 1)",
            "const x: number = await(42);",
            "await /* trivia */ [1, 2]",
            "const result = await (async () => await 42)();",
            "import './effect'; await 42",
            "await import('./dep.ts')",
            "if (true) { await f(); }",
            "export default await f()",
            "await (42); export {}",
            "for await (const x of xs) { f(x); }",
            "await using handle = open();",
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Script, Goal::CommonJs] {
                // The preferred grammar must succeed without a second Oxc parse.
                let parsed = parse_once(&arena, source, goal, true, false).unwrap();
                assert!(parsed.program.source_type.is_module(), "{source} {goal:?}");
            }
        }
    }

    #[test]
    fn no_promotion_for_shadowed_or_nested_awaits() {
        for source in [
            "import('./dep.ts');",
            "const await = x => x; await(42)",
            "{ const await = x => x; await(42); }",
            "function nested() { return await(42); }",
            "const f = async () => await 42;",
            "const f = async function () { return await 42; };",
            "const f = async function inner() { return await 42; };",
            "const obj = { await: 1 }; obj.await",
            "const text = 'await';",
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Script, Goal::CommonJs] {
                assert_goal(source, goal, false);
            }
        }
        for source in [
            "export const f = async () => await 1",
            "export async function f() { return await 1; }",
            "export const text = 'await';",
            "import './await.ts'",
            "export const x = 1; /* await */",
            "return 42; await 1",
            "return 42; await(42)",
            "import.meta.url; /* await */",
            "const static = 3; await(42)",
            r"\u0061wait(42)",
        ] {
            for goal in [Goal::Script, Goal::CommonJs] {
                invalid(source, goal);
            }
        }
    }
    #[test]
    fn rejects_await_in_non_async_functions_and_parameters() {
        for text in [
            "function plain() { return await 1; }",
            "async function outer() { function plain() { return await 1; } }",
            "export function plain() { return await 1; }",
            "const f = () => await 42;",
            "async function bad(await) {}",
            "async (await) => 1",
        ] {
            invalid(text, Goal::Auto);
        }
    }

    #[test]
    fn goals_survive_type_and_import_erasure() {
        for text in [
            "import type { Ghost } from './absent.ts'; export type { Ghost };",
            "export type { Item } from 'missing'; export type * from 'missing';",
            "export type T = number; export interface Box { value: number; }",
            "export { type T };",
            "import { type T } from 'a'",
            "export { type T } from 'a'",
            "import { type T, type U as V } from 'a'; /* await */",
            "export { type T, type U as V } from 'a'",
        ] {
            for goal in SCRIPT {
                assert_goal(text, goal, false);
            }
            for goal in AUTO {
                assert_goal(text, goal, true);
            }
        }
        for text in [
            "export {}",
            "import {} from 'a'",
            "export {} from 'a'",
            "import 'a'",
            "export default 1",
            "import.meta",
            "const getUrl = () => import /* trivia */ . meta.url",
            "import { x } from 'unused'",
            "import x from 'unused'",
            "import * as x from 'unused'",
        ] {
            for goal in SCRIPT {
                invalid(text, goal);
            }
            for goal in AUTO {
                assert_goal(text, goal, true);
            }
        }
        for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Script, Goal::CommonJs] {
            assert_goal("", goal, false);
        }
        assert_goal("", Goal::Module, true);
    }

    #[test]
    fn type_only_syntax_is_strict_only_for_module_goals() {
        for text in [
            "import type { T } from './missing'; const static = 42;",
            "export type T = number; const static = 42;",
            "import {type T} from './missing'; const static = 42;",
            "const static = 42; export { type T } from './missing'; /* await */",
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Module] {
                invalid(text, goal);
            }
            for goal in SCRIPT {
                assert_goal(text, goal, false);
            }
        }
    }

    #[test]
    fn commonjs_new_target_requires_an_explicit_wrapper() {
        for text in [
            "new.target",
            "(() => new.target)()",
            "/* await */ new.target",
        ] {
            assert_goal(text, Goal::CommonJs, false);
            for goal in [Goal::Script, Goal::Auto, Goal::Module] {
                invalid(text, goal);
            }
        }
        invalid("new.target; export const name = 1;", Goal::CommonJs);
        invalid("new.target; await 1;", Goal::CommonJs);
    }

    #[test]
    fn commonjs_returns_require_wrapper_and_non_module_goal() {
        for text in ["return 42;", "if (true) return;", "{ return 1; }"] {
            for goal in [Goal::Auto, Goal::Script, Goal::Module] {
                invalid(text, goal);
            }
            for goal in [Goal::AutoCommonJs, Goal::CommonJs] {
                assert_goal(text, goal, false);
            }
        }
        let text = "import type { T } from './absent'; return 42";
        assert_goal(text, Goal::CommonJs, false);
        invalid(text, Goal::AutoCommonJs);
        for text in [
            "return 42; export {}",
            "import {x} from 'a'; return 1;",
            "return import.meta",
            "return 42; await 1",
            "return 42; await(42)",
        ] {
            for goal in [Goal::AutoCommonJs, Goal::CommonJs] {
                invalid(text, goal);
            }
        }
    }

    #[test]
    fn hashbang_preserves_original_utf8_offsets() {
        let line = "#!/usr/bin/env bun // π\r\n";
        for entry in ["return 42;", "export default 42;"] {
            let text = format!("{line}{entry}");
            let arena = Allocator::default();
            let root = parse(&arena, &text, Goal::AutoCommonJs, false)
                .unwrap()
                .program;
            assert!(root.hashbang.is_some());
            assert_eq!(root.span.source_text(&text), text);
            assert_eq!(root.body[0].span().start as usize, line.len());
            assert_eq!(root.body[0].span().source_text(&text), entry);
        }
        invalid("1;\n#!/bin/sh", Goal::Auto);
    }

    #[test]
    fn import_aliases_respect_commonjs_goals_and_value_references() {
        for goal in [Goal::AutoCommonJs, Goal::CommonJs] {
            assert_goal("import x = require('./x'); export = x;", goal, false);
            assert_goal("import x = require('./x'); return x;", goal, false);
            invalid("export = 1; export const f = 2", goal);
            invalid("export = await Promise.resolve(42)", goal);
        }
        for goal in [Goal::Auto, Goal::Script, Goal::Module] {
            invalid("export = 42", goal);
        }
        assert_goal(
            "import x = require('./x'); export default x",
            Goal::Auto,
            true,
        );
        assert_goal("import type x = require('./x');", Goal::Auto, true);
        let text = "import * as ns from 'unloaded';
            import Dead = ns.sub;
            import Final = Dead.x;
            type T = Final;
            import Effect = require('effect');
            import Root = Actual.name;
            import Live = Root;
            export import Published = Live.answer;";
        let arena = Allocator::default();
        let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
        assert_eq!(
            parsed.unused,
            ["ns from", "Dead =", "Final ="].map(|s| text.find(s).unwrap() as u32)
        );
        assert!(
            parse(&arena, text, Goal::Auto, true)
                .unwrap()
                .unused
                .is_empty()
        );
        let script =
            "import A = B; import B = A; import C = Missing; function shadow(C: number){return C;}";
        let parsed = parse(&arena, script, Goal::AutoCommonJs, false).unwrap();
        assert_eq!(parsed.unused.len(), 3);
    }

    #[test]
    fn sparse_unused_offsets_identify_only_erased_local_value_bindings() {
        let text = "/* 🚀 */ import type { Gone } from 'types';
            import { type Q, t, shadowed } from 'types';
            import a, {unused, name as x} from 'a';
            import * as ns from 'ns';
            import B, * as ignored from 'missing';
            import { alias } from 'alias';
            import { old as renamed } from 'm' with { type: 'json' };
            import { y } from 'writes'; y = 1;
            import 'effect'; import {} from 'empty';
            export type T = typeof t;
            export type { B };
            export { type ignored, alias as out };
            export function f(shadowed: number) { return () => x + ns.n + shadowed; }
            export default a;";
        let expected = [
            "t, shadowed",
            "shadowed }",
            "unused",
            "B,",
            "ignored from",
            "renamed",
        ]
        .map(|needle| text.find(needle).unwrap() as u32);
        for suffix in ["", "await(42)"] {
            let source = format!("{text}{suffix}");
            let arena = Allocator::default();
            for verbatim in [true, false] {
                let parsed = parse(&arena, &source, Goal::AutoCommonJs, verbatim).unwrap();
                assert_eq!(
                    parsed.unused,
                    if verbatim { &[][..] } else { &expected[..] }
                );
            }
        }
    }

    #[test]
    fn forward_exports_keep_all_local_imports_but_reexports_do_not() {
        let text = "export { main as default, renamed, ns as api };
            export { x } from 'another';
            import main, { key as renamed } from 'a';
            import * as ns from 'b';
            import { x } from 'discarded';";
        let arena = Allocator::default();
        let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
        assert_eq!(parsed.unused, [text.rfind("x }").unwrap() as u32]);
    }

    #[test]
    fn invalid_parameters_dynamic_imports_and_binding_patterns() {
        for text in [
            "(this: void) => 0",
            "function f(x: number, this: object) {}",
            "function f(x?, y) {}",
            "function f(x? = 1) {}",
            "import()",
            "import(...a)",
            "import(a,b,c)",
            "new obj?.Foo()",
            "let {x};",
        ] {
            invalid(text, Goal::Auto);
        }
    }

    #[test]
    fn early_errors_precede_binding_elision() {
        for text in [
            "import { x } from 'a'; import { x } from 'b'",
            "import x, { x } from 'a'",
            "import x from 'a'; const x = 1",
            "let x; import * as x from 'a'",
            "export function x() {} import { y as x } from 'b'",
            "import x from 'a'; export default function x() {}",
            "import unused from 'a' with { type: 'json', 'type': 'json' }",
            "export {default} from 'a' with { type: 1 }",
            "import 'a' with { ...options }",
            "export * from 'a' with { type: 'json', type: 'json' }",
            r"import.m\u0065ta",
            "export const x = 010;",
            "export {}; const static = 1;",
            "if (true) { import 'x'; }",
            "const x: = 1",
            "const let = 1; let",
            "const a = 1; const a = 2;",
        ] {
            invalid(text, Goal::Auto);
        }
    }

    #[test]
    fn cooked_strings_and_template_parts_stay_in_the_oxc_tree() {
        let arena = Allocator::default();
        let text = r"`a${'\x41bcd'}\u{1f680}\ud800`";
        let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
        let Statement::ExpressionStatement(stmt) = &parsed.program.body[0] else {
            panic!()
        };
        let Expression::TemplateLiteral(t) = &stmt.expression else {
            panic!()
        };
        let Expression::StringLiteral(s) = &t.expressions[0] else {
            panic!()
        };
        assert_eq!(s.value.as_str(), Some("Abcd"));
        assert_eq!(t.quasis[0].value.cooked.unwrap().as_str(), Some("a"));
        assert_eq!(
            t.quasis[1]
                .value
                .cooked
                .unwrap()
                .encode_utf16()
                .collect::<Vec<_>>(),
            [0xd83d, 0xde80, 0xd800]
        );
    }

    #[test]
    fn executable_shapes_are_retained_for_graaljs() {
        for text in [
            "const x = 1; run(...xs)",
            "function f({x}, y = 1, ...xs) { return x + y; }",
            "const f = async function g() { return await g(); };",
            "function* gen() { yield 1; }",
            "const {x: {y}, ...rest} = obj;",
            "for (let k in obj) { if (obj[k]) break; }",
            "switch(x) { default: break; }",
            "import(path(), { with: { type: 'json' } })",
            "export default class X { method() { return this; } }",
            "export default await new Foo(...args)",
            "export const x = 1, y = 2;",
            "const x = value?.property?.(1);",
        ] {
            let arena = Allocator::default();
            let parsed = parse(&arena, text, Goal::Auto, false).unwrap();
            let body = &parsed.program.body;
            assert_eq!(body.first().unwrap().span().start, 0);
            assert_eq!(body.last().unwrap().span().end as usize, text.len());
            assert_eq!(parsed.program.source_text.as_ptr(), text.as_ptr());
        }
    }

    #[test]
    fn generic_facts_preserve_owners_and_oxc_parent_order() {
        for text in [
            "function id<T>(x: T): T {return x;} id<number>(42)",
            "async function f(): Promise<Promise<number>> {}",
            "async function f(): ns.Promise<number> {}",
            "function f<T extends {id: string}, U = T>(x: T, y: U): U {return y;}",
            "const call = <T,>(f: (x: T) => T, x: T): T => f(x);",
            "type Pair<T> = [T,T]; interface Box<T> { value: T }",
            "export interface Bag<T> extends Box<T> { get(): T }",
            "let x: readonly (string | number)[];",
            "function f(this: string, π: number, y?: boolean, z?) {}",
            "new ns.π<number>(g(), new C)",
            "<Box<T>>(π! as unknown) satisfies number",
        ] {
            let arena = Allocator::default();
            let facts = parse(&arena, text, Goal::Auto, false).unwrap().facts;
            assert!(!facts.is_empty());
            for (i, fact) in facts.iter().enumerate() {
                let span = Span::new(fact.start, fact.finish);
                let owner = Span::new(fact.ownerStart, fact.ownerFinish);
                assert!(owner.contains_inclusive(span), "{text}");
                if fact.parent != u32::MAX {
                    let parent = &facts[..i][fact.parent as usize];
                    assert_eq!(
                        (parent.ownerStart, parent.ownerFinish),
                        (owner.start, owner.end)
                    );
                }
            }
        }
        let arena = Allocator::default();
        let text = "/* π */ async function f(): Promise /* 🚀 */ <number> { return; }";
        let facts = parse(&arena, text, Goal::Auto, false).unwrap().facts;
        assert_eq!(facts[0].kind, AstType::TSTypeAnnotation as u32);
        assert_eq!(facts[0].ownerKind, AstType::Function as u32);
        assert_eq!(
            Span::new(facts[0].start, facts[0].finish).source_text(text),
            ": Promise /* 🚀 */ <number>"
        );
    }

    #[test]
    fn deeply_nested_types_are_bounded() {
        let arena = Allocator::default();
        let nested = |n| format!("let x: {}string{};", "A<".repeat(n), ">".repeat(n));
        assert!(parse(&arena, &nested(63), Goal::Auto, false).is_ok());
        assert!(matches!(
            parse(&arena, &nested(64), Goal::Auto, false),
            Err((UNSUPPORTED, _))
        ));
    }
}
