//! Oxc owns the grammar and semantic scopes. Expose the checked Program in
//! its original arena, with source offsets for bindings erased at runtime.
use crate::{Output, check_program, parse_program, scan, seam::bindings::OxcFact};
use oxc_allocator::{Allocator, ArenaVec};
use oxc_ast::ast::{Program, Statement};
use oxc_semantic::{Reference, Scoping};
use oxc_span::SourceType;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Goal {
    Auto,
    Module,
    Script,
    AutoCommonJs,
    CommonJs,
}

pub(super) struct Parsed<'a> {
    pub program: &'a Program<'a>,
    pub facts: &'a mut [OxcFact],
    pub unused: &'a mut [u32],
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
    if goal != Goal::Module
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
        Goal::Script | Goal::CommonJs => SourceType::ts().with_script(true),
    };
    let commonjs = !probe_await && matches!(goal, Goal::AutoCommonJs | Goal::CommonJs);
    let mut program = parse_program(arena, text, grammar, commonjs).map_err(|e| (INVALID, e))?;
    let scan = scan(arena, &program, Output::Facts).map_err(|e| (UNSUPPORTED, e))?;
    let module = if probe_await && !scan.top_level_await {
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
    let has_value_imports = scan.has_value_imports;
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
    let unused = if has_value_imports {
        unused_imports(arena, program, scope, verbatim)?
    } else {
        &mut []
    };
    Ok(Parsed {
        program,
        facts,
        unused,
    })
}

// Report only local value bindings to drop. Keep the AST intact so GraalJS
// can still check import attributes, skip type-only specifiers, and preserve
// the order of side-effect requests, including explicit empty import lists.
fn unused_imports<'a>(
    arena: &'a Allocator,
    program: &Program<'_>,
    scope: &Scoping,
    verbatim: bool,
) -> Result<&'a mut [u32], Error> {
    let mut unused = ArenaVec::new_in(&arena);
    for stmt in &program.body {
        let Statement::ImportDeclaration(decl) = stmt else {
            continue;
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
            if !verbatim
                && !scope
                    .get_resolved_references(symbol)
                    .any(Reference::is_value)
            {
                unused.push(local.span.start);
            }
        }
    }
    Ok(unused.into_arena_slice_mut())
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
