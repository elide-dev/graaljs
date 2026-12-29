//! Bun interprets an unbound top-level await as module syntax, including
//! ambiguous calls such as await(42). Only Oxc can tell whether an
//! identifier named await is bound in a script-only fallback.
use super::*;
use oxc_semantic::Scoping;

pub(super) fn unresolved_await(scope: &Scoping) -> bool {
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

/// Function records precede their bodies. An await outside the latest
/// enclosing function span belongs to the module. A surrounding await
/// ends after an arrow inside its operand, even though it is emitted later.
pub(super) fn contains_top_level_await(ops: &[IrOp]) -> bool {
    let mut function_end = 0;
    for op in ops {
        match op.tag {
            FUNCTION
            | ASYNC_FUNCTION
            | FUNCTION_EXPRESSION
            | ASYNC_FUNCTION_EXPRESSION
            | ARROW
            | ASYNC_ARROW => {
                function_end = function_end.max(op.finish);
            }
            AWAIT if op.finish > function_end => return true,
            _ => {}
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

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
        ] {
            for goal in [Goal::Auto, Goal::AutoCommonJs, Goal::Script, Goal::CommonJs] {
                // The preferred grammar must succeed without a second Oxc parse.
                let Output::Records(ops) = lower_once(&arena, source, goal, true, false).unwrap()
                else {
                    panic!("expected module records")
                };
                assert_eq!(ops[0].tag, 38, "{source}");
                assert!(contains_top_level_await(ops), "{source}");
            }
        }
    }

    #[test]
    fn no_promotion_for_shadowed_or_nested_awaits() {
        let arena = Allocator::default();
        for source in [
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
                let ops = lower(&arena, source, goal).unwrap();
                assert_ne!(ops[0].tag, 38, "{source}");
                assert!(!contains_top_level_await(ops), "{source}");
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
        ] {
            for goal in [Goal::Script, Goal::CommonJs] {
                assert!(lower(&arena, source, goal).is_err(), "{source}");
            }
        }
    }
}
