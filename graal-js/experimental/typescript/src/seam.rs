use std::{ptr, slice, str};

// Myna emits raw calls in its generated resource owner without inline
// safety comments. Keep the lint enabled for the entire handwritten seam.
#[allow(dead_code, non_snake_case, clippy::undocumented_unsafe_blocks)]
pub(super) mod bindings {
    include!("generated/seam.rs");
}
// Keep generated snapshot internals out of handwritten code and rustfmt.
#[rustfmt::skip]
#[allow(clippy::undocumented_unsafe_blocks)]
#[path = "generated/snapshots.rs"]
pub(super) mod snapshots;

bindings::assert_implementations!(bindings);
include!("generated/layout.rs");

use crate::native::Goal;
use bindings::{OxcRegion, OxcView, ParseArena, Workspace};
use oxc_allocator::Allocator;

// Negative statuses are bridge failures. Positive statuses are guest errors.
// Never unwind a parser panic through the C ABI into the JVM.
const INVALID: i32 = -1;
const PANIC: i32 = -2;
// One idle arena per live TypeScript context. Never retain a large input's
// high-water mark or a guest diagnostic between parses.
const MAX_WARM_BYTES: usize = 64 * 1024;

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_compatible(fingerprint: *const u8, len: usize) -> i32 {
    let expected = bindings::ABI_FINGERPRINT.as_bytes();
    if fingerprint.is_null() || len != expected.len() {
        return 0;
    }
    // SAFETY: the caller lends len readable bytes for this call.
    i32::from(unsafe { slice::from_raw_parts(fingerprint, len) } == expected)
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_config(
    code: *const u8,
    len: usize,
    out: *mut *mut u8,
    size: *mut usize,
) -> i32 {
    // SAFETY: config borrows UTF-8 and publishes an owned byte slice.
    unsafe { owned_bytes(code, len, out, size) }
}

unsafe fn owned_bytes(code: *const u8, len: usize, out: *mut *mut u8, size: *mut usize) -> i32 {
    if out.is_null() || size.is_null() {
        return INVALID;
    }
    // SAFETY: out cells are writable, aligned and non-aliasing per the seam.
    unsafe {
        *out = ptr::null_mut();
        *size = 0;
    }
    if code.is_null() || len > i32::MAX as usize {
        return INVALID;
    }
    // SAFETY: the caller lends a readable buffer of len bytes for this call.
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return INVALID;
    };
    let Ok(result) = std::panic::catch_unwind(|| super::config::parse(text)) else {
        return PANIC;
    };
    let (status, bytes) = match result {
        Ok(data) => (0, data),
        Err(message) => (1, message.into_bytes()),
    };
    // SAFETY: publish an owned slice and its exact length to the same out cells.
    unsafe {
        *size = bytes.len();
        *out = Box::into_raw(bytes.into_boxed_slice()).cast();
    }
    status
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_parse_free(data: *mut u8, len: usize) {
    if !data.is_null() {
        // SAFETY: caller returns the original data and length exactly once.
        unsafe { drop(Box::from_raw(ptr::slice_from_raw_parts_mut(data, len))) };
    }
}

// Only this opaque owner crosses the seam. The root is allocated in the
// arena, and may reference the caller's UTF-8 bytes until release returns.
// Never store a Rust reference with an artificially extended lifetime.
#[derive(Default)]
struct Lease {
    arena: Allocator,
    regions: Vec<OxcRegion>,
    diagnostic: String,
}

fn empty_view() -> OxcView {
    // SAFETY: the generated C descriptor contains only raw pointers and integers.
    let mut view: OxcView = unsafe { std::mem::zeroed() };
    view.layoutId = LAYOUT_ID;
    view
}

fn diagnostic(lease: &mut Lease, status: u32, message: String) -> OxcView {
    let mut view = empty_view();
    lease.diagnostic = message;
    view.status = status;
    view.diagnostic = lease.diagnostic.as_mut_ptr();
    view.diagnosticBytes = lease.diagnostic.len();
    view
}

fn prepare(lease: &mut Lease, text: &str, flags: u32) -> Result<OxcView, i32> {
    let mut view = empty_view();
    const STRIP: u32 = 16;
    const TYPED: u32 = 32;
    const DECLARATIONS: u32 = 128;
    if flags == DECLARATIONS {
        match crate::declarations(&lease.arena, text) {
            Ok(facts) => {
                if !facts.is_empty() {
                    view.facts = facts.as_mut_ptr();
                    view.factCount = facts.len();
                }
            }
            Err(message) => return Ok(diagnostic(lease, 1, message)),
        }
        return Ok(view);
    }
    let mode = flags & !1;
    if matches!(mode, STRIP | TYPED) {
        match crate::parse_strip(&lease.arena, text, mode == TYPED, flags & 1 != 0) {
            Ok((edits, facts, module)) => {
                view.isModule = u32::from(module);
                if !edits.is_empty() {
                    view.edits = edits.as_mut_ptr();
                    view.editCount = edits.len();
                }
                if !facts.is_empty() {
                    view.facts = facts.as_mut_ptr();
                    view.factCount = facts.len();
                }
            }
            Err(message) => return Ok(diagnostic(lease, 1, message)),
        }
        return Ok(view);
    }
    const VERBATIM: u32 = 8;
    const TSX_MODULE: u32 = 1 | 64;
    const JSX_MODULE: u32 = 1 | 256;
    let goal = match flags & !VERBATIM {
        0 => Goal::Auto,
        1 => Goal::Module,
        TSX_MODULE => Goal::Tsx,
        JSX_MODULE => Goal::Jsx,
        2 => Goal::Script,
        4 => Goal::AutoCommonJs,
        6 => Goal::CommonJs,
        _ => return Err(INVALID),
    };
    let parsed = match crate::native::parse(&lease.arena, text, goal, flags & VERBATIM != 0) {
        Err((status, message)) => return Ok(diagnostic(lease, status, message)),
        Ok(parsed) => parsed,
    };
    if !parsed.facts.is_empty() {
        view.facts = parsed.facts.as_mut_ptr();
        view.factCount = parsed.facts.len();
    }
    if !parsed.links.is_empty() {
        view.links = parsed.links.as_mut_ptr();
        view.linkCount = parsed.links.len();
    }
    if !parsed.unused.is_empty() {
        view.unused = parsed.unused.as_mut_ptr();
        view.unusedCount = parsed.unused.len();
    }
    view.isModule = u32::from(parsed.program.source_type.is_module());
    view.root = ptr::from_ref(parsed.program).cast_mut().cast();
    // Take this snapshot after the last allocation. These are bounds,
    // not byte strings: padding and inactive enum payloads are unreadable.
    // The caller already owns the source. Keep that separate from the
    // chunk directory so a single-chunk AST needs no region lookups.
    lease.regions = lease
        .arena
        .used_ranges()
        .into_iter()
        // A first allocation larger than the warm chunk can leave that
        // entire chunk unused. Never advertise an empty readable range.
        .filter(|range| !range.is_empty())
        .map(|range| OxcRegion {
            base: range.start.cast_mut(),
            bytes: range.end.addr() - range.start.addr(),
        })
        .collect();
    view.regions = lease.regions.as_mut_ptr();
    view.regionCount = lease.regions.len();
    Ok(view)
}

// The caller holds the immutable source for the full lifetime of a successful
// open. Guest errors (view.status) own a lease too, including their diagnostic.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_open(
    code: *const u8,
    len: usize,
    flags: u32,
    workspace: *mut Workspace,
    arena: *mut *mut ParseArena,
    view: *mut OxcView,
) -> i32 {
    // SAFETY: park transfers unique ownership of an idle Lease to the caller.
    // Take it before validating the request so every error path consumes it.
    let idle = (!workspace.is_null()).then(|| unsafe { Box::from_raw(workspace.cast::<Lease>()) });
    if arena.is_null() || view.is_null() {
        return INVALID;
    }
    // SAFETY: both cells are aligned, writable and disjoint from the input.
    unsafe {
        *arena = ptr::null_mut();
        *view = empty_view();
    }
    if code.is_null() || len > i32::MAX as usize {
        return INVALID;
    }
    // SAFETY: the Myna held borrow lasts until the lease is released.
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return INVALID;
    };
    // The closure owns the workspace. A panic drops it before any view is published.
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
        // Keep ordinary scripts in one chunk. Long comments/string literals
        // should not cause a reservation proportional to an entire large file.
        let mut lease = if let Some(mut lease) = idle {
            // Reset belongs on the transitioning call. Oxc rewinds the bump
            // cursor and may return earlier chunks to the process allocator.
            lease.arena.reset();
            lease
        } else {
            Box::new(Lease {
                arena: Allocator::with_capacity((4096 + len * 16).min(256 * 1024)),
                ..Lease::default()
            })
        };
        let mut result = prepare(&mut lease, text, flags)?;
        result.reusable = u32::from(result.status == 0 && lease.arena.capacity() <= MAX_WARM_BYTES);
        Ok((lease, result))
    })) {
        Ok(Ok((lease, result))) => {
            // SAFETY: the two caller-owned output cells are still exclusively borrowed.
            unsafe {
                *view = result;
                *arena = Box::into_raw(lease).cast();
            }
            0
        }
        Ok(Err(status)) => status,
        Err(_) => PANIC,
    }
}

// A leaf only hands off ownership. In particular, no TLS, allocator,
// atomics, callbacks or chunk walks are needed on the virtual thread.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_park(arena: *mut ParseArena) -> *mut Workspace {
    // SAFETY: the caller ends every borrow before transferring the live lease.
    // The arena holds untyped storage. No old AST or input pointer is followed again.
    let lease = unsafe { &mut *arena.cast::<Lease>() };
    lease.regions.clear();
    arena.cast()
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_dispose(workspace: *mut Workspace) {
    // SAFETY: the idle workspace came from park and is transferred exactly once.
    unsafe { drop(Box::from_raw(workspace.cast::<Lease>())) };
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_release(arena: *mut ParseArena) {
    if !arena.is_null() {
        // SAFETY: returned once on the creating thread after the last read.
        unsafe { drop(Box::from_raw(arena.cast::<Lease>())) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_reuses_the_parse_buffer_ownership_contract() {
        for (code, expected) in [(&b"{}"[..], 0), (b"{", 1), (b"\xff", INVALID)] {
            let mut data = ptr::dangling_mut();
            let mut size = usize::MAX;
            let source = code.to_vec();
            // SAFETY: source and the two output cells are valid for this call.
            let status =
                unsafe { graaljs_ts_config(source.as_ptr(), source.len(), &mut data, &mut size) };
            drop(source);
            assert_eq!(status, expected);
            if status < 0 {
                assert!(data.is_null() && size == 0);
            } else {
                assert!(!data.is_null() && size > 0);
                // SAFETY: success and config diagnostics both publish an owned byte slice.
                let bytes = unsafe { slice::from_raw_parts(data, size) };
                if status == 0 {
                    assert_eq!(bytes, super::super::config::parse("{}").unwrap());
                } else {
                    assert!(str::from_utf8(bytes).unwrap().contains("tsconfig"));
                }
            }
            // SAFETY: release the exact original pair once, including null on failure.
            unsafe { graaljs_ts_parse_free(data, size) };
        }
    }

    #[test]
    fn warm_lease_rewinds_and_does_not_retain_errors_or_large_arenas() {
        let mut view = empty_view();
        let mut active = ptr::null_mut();
        let mut idle = ptr::null_mut();
        let mut first = ptr::null_mut::<u8>();
        // SAFETY: each new input lives until park or release. The next open
        // consumes only the idle workspace, never an active handle.
        unsafe {
            for flags in [0, 16, 32, 1, 0] {
                let code = String::from("const x: number = 42");
                assert_eq!(
                    graaljs_ts_open(
                        code.as_ptr(),
                        code.len(),
                        flags,
                        idle,
                        &mut active,
                        &mut view
                    ),
                    0
                );
                assert_eq!((view.status, view.reusable), (0, 1));
                if flags == 0 {
                    if first.is_null() {
                        first = view.root;
                    } else {
                        assert_eq!(first, view.root, "bump cursor must rewind");
                    }
                }
                assert_eq!(view.factCount, if flags == 16 { 0 } else { 2 });
                idle = graaljs_ts_park(active);
            }
            let bad = b"const x: = ;";
            assert_eq!(
                graaljs_ts_open(bad.as_ptr(), bad.len(), 0, idle, &mut active, &mut view),
                0
            );
            assert_eq!((view.status, view.reusable), (1, 0));
            graaljs_ts_release(active);
            let big = "x;".repeat(4096);
            assert_eq!(
                graaljs_ts_open(
                    big.as_ptr(),
                    big.len(),
                    0,
                    ptr::null_mut(),
                    &mut active,
                    &mut view
                ),
                0
            );
            assert_eq!((view.status, view.reusable), (0, 0));
            graaljs_ts_release(active);
        }
    }

    #[test]
    fn failed_open_clears_outputs() {
        for (code, flags) in [
            (&b"\xff"[..], 0),
            (b"42", 3),
            (b"42", 5),
            (b"42", 7),
            (b"42", 13),
            (b"42", 18),
            (b"42", 48),
            (b"42", 64),
            (b"42", 129),
        ] {
            let mut arena = ptr::dangling_mut();
            let mut view = empty_view();
            view.root = ptr::dangling_mut();
            // SAFETY: invalid requests supply live inputs and two writable outputs.
            let status = unsafe {
                graaljs_ts_open(
                    code.as_ptr(),
                    code.len(),
                    flags,
                    ptr::null_mut(),
                    &mut arena,
                    &mut view,
                )
            };
            assert_eq!(status, INVALID);
            assert!(arena.is_null() && view.root.is_null() && view.unusedCount == 0);
        }
    }

    #[test]
    fn borrowed_root_facts_and_unused_bindings_share_one_lease() {
        use oxc_ast::ast::Program;
        let code = "import {x, y} from 'm'; const v: number = (x + 2); v";
        let mut view = empty_view();
        // SAFETY: the Myna scope holds input and the descriptor through the last inspection.
        unsafe {
            bindings::ownership::ParseArena::with_create(
                code.as_bytes(),
                0,
                ptr::null_mut(),
                &mut view,
                |_| {
                    assert_eq!(view.status, 0);
                    assert_eq!(view.isModule, 1);
                    for address in [view.root.addr(), view.facts.addr(), view.unused.addr()] {
                        assert!(
                            view.regions().iter().any(
                                |r| (r.base.addr()..r.base.addr() + r.bytes).contains(&address)
                            )
                        );
                    }
                    assert_eq!(view.facts().len(), 2);
                    assert_eq!(view.unused(), [code.find('y').unwrap() as u32]);
                    let program = &*view.root.cast::<Program<'_>>();
                    assert_eq!(program.source_text.as_ptr(), code.as_ptr());
                    assert!(program.source_type.is_module());
                    assert_eq!(program.body.len(), 3);
                },
            )
            .unwrap();
        }
    }

    #[test]
    fn cooked_literal_bytes_borrow_the_source_or_an_arena_chunk() {
        use oxc_ast::ast::{Expression, Program, Statement};
        // Identity escapes can borrow source bytes. Unicode escapes, including
        // lone surrogates, can require a separate arena-backed WTF-8 string.
        let code = r"0; 'plain'; '\''; '\qed'; '\n'; '\u{1f680}'; '\ud800'; ''";
        let mut view = empty_view();
        // SAFETY: the scope holds all regions live until the closure returns.
        unsafe {
            bindings::ownership::ParseArena::with_create(
                code.as_bytes(),
                0,
                ptr::null_mut(),
                &mut view,
                |_| {
                    assert_eq!(view.status, 0);
                    let program = &*view.root.cast::<Program<'_>>();
                    let regions = view.regions();
                    let source = code.as_ptr().addr();
                    assert_eq!(regions.len(), 1);
                    assert_ne!(regions[0].base.cast_const(), code.as_ptr());
                    for expr in &program.body[1..] {
                        let Statement::ExpressionStatement(stmt) = expr else {
                            panic!()
                        };
                        let Expression::StringLiteral(literal) = &stmt.expression else {
                            panic!()
                        };
                        let bytes = literal.value.as_bytes();
                        if !bytes.is_empty() {
                            let start = bytes.as_ptr().addr();
                            let end = start + bytes.len();
                            assert!(
                                (source <= start && end <= source + code.len())
                                    || regions.iter().any(|r| r.base.addr() <= start
                                        && end <= r.base.addr() + r.bytes)
                            );
                        }
                    }
                },
            )
            .unwrap();
        }
    }

    #[test]
    fn modes_share_ownership_including_guest_errors() {
        for (code, flags, expected) in [
            ("const x: number = 42", 16, 0),
            ("const x: number = 42", 32, 0),
            ("const x: = 1", 16, 1),
            ("const x: = 1", 0, 1),
            ("export {}", 2, 1),
            ("enum T { X }", 0, 0),
            ("enum T { X }", 16, 1),
            ("import 'ok'; export default new Foo(...args)", 1, 0),
            ("return 42;", 4, 0),
            ("import type { X } from 'absent'; return 42;", 6, 0),
        ] {
            let mut view = empty_view();
            // SAFETY: held bytes stay live and output is exclusive until automatic release.
            unsafe {
                bindings::ownership::ParseArena::with_create(
                    code.as_bytes(),
                    flags,
                    ptr::null_mut(),
                    &mut view,
                    |_| {
                        assert_eq!(view.status, expected, "{code}");
                        if expected != 0 {
                            assert!(view.root.is_null() && view.regions.is_null());
                            assert_eq!(
                                (view.unusedCount, view.editCount, view.factCount),
                                (0, 0, 0)
                            );
                            assert!(!str::from_utf8(view.diagnostic()).unwrap().is_empty());
                        } else if flags >= 16 {
                            assert_eq!(view.editCount, 1);
                            assert_eq!(view.factCount, if flags == 32 { 2 } else { 0 });
                        } else {
                            assert!(!view.root.is_null());
                            assert_eq!(view.isModule, u32::from(flags == 1));
                        }
                    },
                )
                .unwrap();
            }
        }
    }
}
