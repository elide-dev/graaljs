use std::{ptr, slice, str};

// Myna 0.30 emits raw calls in its generated resource owner without inline
// safety comments. Keep the lint enabled for the entire handwritten seam.
#[allow(dead_code, non_snake_case, clippy::undocumented_unsafe_blocks)]
pub(super) mod bindings {
    include!(concat!(env!("OUT_DIR"), "/myna/seam.rs"));
}
bindings::assert_implementations!(bindings);
include!(concat!(env!("OUT_DIR"), "/myna/layout.rs"));

use crate::direct::{Goal, Output};
use bindings::{OxcRegion, OxcView, ParseArena};
use oxc_allocator::Allocator;
use oxc_ast::ast::Program;

// Negative statuses are bridge failures. Positive statuses are guest errors.
// Never unwind a parser panic through the C ABI into the JVM.
const INVALID: i32 = -1;
const PANIC: i32 = -2;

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
    root: *const u8,
    regions: Vec<OxcRegion>,
    diagnostic: String,
}

fn empty_view() -> OxcView {
    // SAFETY: the generated C descriptor contains only raw pointers and integers.
    let mut view: OxcView = unsafe { std::mem::zeroed() };
    view.layoutId = LAYOUT_ID;
    view
}

fn publish_records(view: &mut OxcView, result: Result<&mut [bindings::IrOp], i32>) {
    match result {
        Ok(records) => {
            view.recordCount = records.len();
            view.records = records.as_mut_ptr();
        }
        Err(status) => view.status = status as u32,
    }
}

fn prepare(lease: &mut Lease, text: &str, flags: u32) -> Result<OxcView, i32> {
    let mut view = empty_view();
    const STRIP: u32 = 16;
    const TYPED: u32 = 32;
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
            Err(message) => {
                lease.diagnostic = message;
                view.status = 1;
                view.diagnostic = lease.diagnostic.as_mut_ptr();
                view.diagnosticBytes = lease.diagnostic.len();
            }
        }
        return Ok(view);
    }
    const VERBATIM: u32 = 8;
    let goal = match flags & !VERBATIM {
        0 => Goal::Auto,
        1 => Goal::Module,
        2 => Goal::Script,
        4 => Goal::AutoCommonJs,
        6 => Goal::CommonJs,
        _ => return Err(INVALID),
    };
    match crate::direct::parse(&lease.arena, text, goal, flags & VERBATIM != 0) {
        Err(status) => view.status = status as u32,
        Ok(Output::Records(ops)) => publish_records(&mut view, Ok(ops)),
        Ok(Output::Ast(program, facts)) => {
            if !facts.is_empty() {
                view.facts = facts.as_mut_ptr();
                view.factCount = facts.len();
            }
            lease.root = ptr::from_ref(program).cast();
            view.root = lease.root.cast_mut();
            // Take this snapshot after the last allocation. These are bounds,
            // not byte strings: padding and inactive enum payloads are unreadable.
            lease.regions = lease
                .arena
                .used_ranges()
                .into_iter()
                .map(|range| OxcRegion {
                    base: range.start.cast_mut(),
                    bytes: range.end.addr() - range.start.addr(),
                })
                .collect();
            view.regions = lease.regions.as_mut_ptr();
            view.regionCount = lease.regions.len();
        }
    }
    Ok(view)
}

// The caller holds the immutable source for the full lifetime of a successful
// open. Guest errors (view.status) own a lease too, including their diagnostic.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_open(
    code: *const u8,
    len: usize,
    flags: u32,
    arena: *mut *mut ParseArena,
    view: *mut OxcView,
) -> i32 {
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
    match std::panic::catch_unwind(|| {
        // Keep ordinary scripts in one chunk. Long comments/string literals
        // should not cause a reservation proportional to an entire large file.
        let capacity = (4096 + len * 16).min(256 * 1024);
        let mut lease = Box::new(Lease {
            arena: Allocator::with_capacity(capacity),
            ..Lease::default()
        });
        let result = prepare(&mut lease, text, flags)?;
        Ok((lease, result))
    }) {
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

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_project(arena: *const ParseArena, view: *mut OxcView) -> i32 {
    if arena.is_null() || view.is_null() {
        return INVALID;
    }
    let result = std::panic::catch_unwind(|| {
        // SAFETY: the caller holds the confined lease and original input.
        // Never take the Program pointer back from the foreign descriptor.
        let lease = unsafe { &*arena.cast::<Lease>() };
        if lease.root.is_null() {
            return Err(INVALID);
        }
        // SAFETY: only a checked, arena-allocated Program can populate root.
        let program = unsafe { &*lease.root.cast::<Program<'_>>() };
        let mut output = empty_view();
        publish_records(&mut output, crate::direct::project(&lease.arena, program));
        Ok(output)
    });
    match result {
        Ok(Ok(output)) => {
            // SAFETY: the caller supplies an exclusive writable output cell.
            unsafe { *view = output };
            0
        }
        Ok(Err(status)) => status,
        Err(_) => PANIC,
    }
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
    fn failed_open_clears_outputs() {
        for (code, flags) in [
            (&b"\xff"[..], 0),
            (b"42", 3),
            (b"42", 5),
            (b"42", 7),
            (b"42", 13),
            (b"42", 18),
            (b"42", 48),
        ] {
            let mut arena = ptr::dangling_mut();
            let mut view = empty_view();
            view.root = ptr::dangling_mut();
            // SAFETY: invalid requests supply live inputs and two writable outputs.
            let status =
                unsafe { graaljs_ts_open(code.as_ptr(), code.len(), flags, &mut arena, &mut view) };
            assert_eq!(status, INVALID);
            assert!(arena.is_null() && view.root.is_null() && view.recordCount == 0);
        }
    }

    #[test]
    fn borrowed_root_and_projection_share_one_lease() {
        let code = "const x: number = (40 + 2); x";
        let mut view = empty_view();
        // SAFETY: the Myna scope holds input and the descriptor through the last inspection.
        unsafe {
            bindings::ownership::ParseArena::with_create(code.as_bytes(), 0, &mut view, |owner| {
                assert_eq!(view.status, 0);
                assert!(view.records.is_null() && !view.root.is_null());
                assert!(
                    view.regions()
                        .iter()
                        .any(|r| (r.base.addr()..r.base.addr() + r.bytes)
                            .contains(&view.root.addr()))
                );
                assert_eq!(view.facts().len(), 2);
                let program = &*view.root.cast::<Program<'_>>();
                assert_eq!(program.source_text.as_ptr(), code.as_ptr());
                assert_eq!(graaljs_ts_project(owner.borrow().as_ptr(), &mut view), 0);
                assert!(view.root.is_null());
                assert_eq!(
                    view.records().iter().map(|op| op.tag).collect::<Vec<_>>(),
                    [6, 1, 1, 4, 3, 7, 2, 5]
                );
            })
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
            ("import 'ok'; export default new Foo(...args)", 1, 2),
            ("return 42;", 4, 0),
            ("import type { X } from 'absent'; return 42;", 6, 0),
        ] {
            let mut view = empty_view();
            // SAFETY: held bytes stay live and output is exclusive until automatic release.
            unsafe {
                bindings::ownership::ParseArena::with_create(
                    code.as_bytes(),
                    flags,
                    &mut view,
                    |owner| {
                        assert_eq!(view.status, expected, "{code}");
                        assert_eq!(
                            graaljs_ts_project(owner.borrow().as_ptr(), &mut empty_view()),
                            INVALID
                        );
                        if expected != 0 {
                            assert_eq!(
                                (view.recordCount, view.editCount, view.factCount),
                                (0, 0, 0)
                            );
                            assert_eq!(view.diagnosticBytes > 0, flags == 16);
                        } else if flags >= 16 {
                            assert_eq!(view.editCount, 1);
                            assert_eq!(view.factCount, if flags == 32 { 2 } else { 0 });
                        } else {
                            assert_eq!((view.records()[0].tag, view.records()[1].tag), (1, 16));
                        }
                    },
                )
                .unwrap();
            }
        }
    }
}
