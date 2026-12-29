use std::{ptr, slice, str};

#[allow(dead_code, non_snake_case)]
pub(super) mod bindings {
    include!(concat!(env!("OUT_DIR"), "/myna/seam.rs"));
}
bindings::assert_implementations!(bindings);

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

// The FFM caller lends a valid input slice and two non-aliasing output cells.
// Transfer one boxed byte slice back on success or diagnostic.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_parse(
    code: *const u8,
    len: usize,
    flags: u32,
    out: *mut *mut u8,
    size: *mut usize,
) -> i32 {
    // SAFETY: propagate the caller's input and ownership contract.
    unsafe {
        owned_bytes(code, len, out, size, flags & !3 == 0, |text| {
            super::parse(text, flags & 1 != 0, flags & 2 != 0)
        })
    }
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_config(
    code: *const u8,
    len: usize,
    out: *mut *mut u8,
    size: *mut usize,
) -> i32 {
    // SAFETY: config borrows UTF-8 and publishes an owned slice exactly like parse.
    unsafe { owned_bytes(code, len, out, size, true, super::config::parse) }
}

unsafe fn owned_bytes(
    code: *const u8,
    len: usize,
    out: *mut *mut u8,
    size: *mut usize,
    valid: bool,
    read: impl FnOnce(&str) -> Result<Vec<u8>, String> + std::panic::UnwindSafe,
) -> i32 {
    if out.is_null() || size.is_null() {
        return INVALID;
    }
    // SAFETY: out cells are writable, aligned and non-aliasing per the seam.
    unsafe {
        *out = ptr::null_mut();
        *size = 0;
    }
    if code.is_null() || len > i32::MAX as usize || !valid {
        return INVALID;
    }
    // SAFETY: the caller lends a readable buffer of len bytes for this call.
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return INVALID;
    };
    let Ok(result) = std::panic::catch_unwind(|| read(text)) else {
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

// Input and out cells are borrowed for this call. No record contains an AST
// pointer or a reference to text. The caller releases the allocator exactly once.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_lower(
    code: *const u8,
    len: usize,
    flags: u32,
    arena: *mut *mut u8,
    records: *mut *mut bindings::IrOp,
    count: *mut usize,
) -> i32 {
    if arena.is_null() || records.is_null() || count.is_null() {
        return INVALID;
    }
    // SAFETY: all three output cells are exclusively borrowed by the caller.
    unsafe {
        *arena = ptr::null_mut();
        *records = ptr::null_mut();
        *count = 0;
    }
    const VERBATIM: u32 = 8;
    let goal = match flags & !VERBATIM {
        0 => super::direct::Goal::Auto,
        1 => super::direct::Goal::Module,
        2 => super::direct::Goal::Script,
        4 => super::direct::Goal::AutoCommonJs,
        6 => super::direct::Goal::CommonJs,
        _ => return INVALID,
    };
    if code.is_null() || len > i32::MAX as usize {
        return INVALID;
    }
    // SAFETY: the caller lends a readable buffer of len bytes for this call.
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return INVALID;
    };
    let result = std::panic::catch_unwind(|| {
        let owner = Box::new(oxc_allocator::Allocator::default());
        let ops = super::direct::lower_configured(&owner, text, goal, flags & VERBATIM != 0)?;
        let data = ops.as_mut_ptr();
        let len = ops.len();
        Ok((owner, data, len))
    });
    let (owner, data, len) = match result {
        Ok(Ok(output)) => output,
        Ok(Err(status)) => return status,
        Err(_) => return PANIC,
    };
    // SAFETY: the records are arena-owned and contain no input references.
    unsafe {
        *count = len;
        *records = data;
        *arena = Box::into_raw(owner).cast();
    }
    0
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_release(arena: *mut u8) {
    if !arena.is_null() {
        // SAFETY: caller returns the original owner after its last record read.
        unsafe { drop(Box::from_raw(arena.cast::<oxc_allocator::Allocator>())) };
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
    fn failed_lowering_publishes_no_lease() {
        for (code, flags, expected) in [
            (&b"\xff"[..], 0, INVALID),
            (&b"42"[..], 3, INVALID),
            (&b"42"[..], 5, INVALID),
            (&b"42"[..], 7, INVALID),
            (&b"42"[..], 13, INVALID),
            (&b"42"[..], 16, INVALID),
            (&b"export {}"[..], 2, 1),
            (&b"import 'ok'; export default new Foo(...args)"[..], 1, 2),
            (&b"const x: = 1"[..], 0, 1),
            (&b"const x = 1; f(...xs)"[..], 0, 2),
        ] {
            let mut arena = ptr::dangling_mut();
            let mut records = ptr::dangling_mut();
            let mut count = usize::MAX;
            // SAFETY: all buffers and exclusive cells live through this call.
            let status = unsafe {
                graaljs_ts_lower(
                    code.as_ptr(),
                    code.len(),
                    flags,
                    &mut arena,
                    &mut records,
                    &mut count,
                )
            };
            assert_eq!(status, expected);
            assert!(arena.is_null() && records.is_null() && count == 0);
        }
    }

    #[test]
    fn commonjs_flags_enable_wrapped_returns() {
        for (flags, code) in [
            (4, "return 42;"),
            (6, "import type { X } from 'absent'; return 42;"),
        ] {
            let mut arena = ptr::null_mut();
            let mut records = ptr::null_mut();
            let mut count = 0;
            // SAFETY: the input and three exclusive outputs live through the call.
            let status = unsafe {
                graaljs_ts_lower(
                    code.as_ptr(),
                    code.len(),
                    flags,
                    &mut arena,
                    &mut records,
                    &mut count,
                )
            };
            assert_eq!(status, 0);
            assert_eq!(count, 2);
            // SAFETY: the lease owns the literal and return until its release.
            let ops = unsafe { slice::from_raw_parts(records, count) };
            assert_eq!((ops[0].tag, ops[1].tag), (1, 16));
            // SAFETY: no references survive the lease.
            unsafe { graaljs_ts_release(arena) };
        }
    }

    #[test]
    fn records_outlive_input_and_have_stable_tags() {
        let mut arena = ptr::null_mut();
        let mut records = ptr::null_mut();
        let mut count = 0;
        {
            let code = String::from("const x: number = (40 + 2); x");
            // SAFETY: input and output cells are valid until return.
            let status = unsafe {
                graaljs_ts_lower(
                    code.as_ptr(),
                    code.len(),
                    0,
                    &mut arena,
                    &mut records,
                    &mut count,
                )
            };
            assert_eq!(status, 0);
        }
        assert!(!arena.is_null() && !records.is_null());
        assert_eq!(count, 8);
        // SAFETY: the successful lease owns count records until release.
        let ops = unsafe { slice::from_raw_parts(records, count) };
        assert_eq!(
            ops.iter().map(|op| op.tag).collect::<Vec<_>>(),
            [6, 1, 1, 4, 3, 7, 2, 5]
        );
        assert_eq!(ops[3].aux, u32::from(b'+'));
        assert_eq!(f64::from_bits(ops[2].bits), 2.);
        // SAFETY: no borrowers remain and the lease is released exactly once.
        unsafe { graaljs_ts_release(arena) };
    }

    #[test]
    fn strip_and_diagnostics_share_the_same_ownership_contract() {
        for (code, flags, expected) in [
            ("const x: number = 42", 1, 0),
            ("const x: = 1", 0, 1),
            ("1", 4, INVALID),
        ] {
            let mut data = ptr::dangling_mut();
            let mut len = usize::MAX;
            // SAFETY: the input slice and both out cells live through the call.
            let status =
                unsafe { graaljs_ts_parse(code.as_ptr(), code.len(), flags, &mut data, &mut len) };
            assert_eq!(status, expected);
            if status < 0 {
                assert!(data.is_null() && len == 0);
            } else {
                assert!(!data.is_null() && len > 0);
                // SAFETY: data and len come from the same successful transfer.
                unsafe { graaljs_ts_parse_free(data, len) };
            }
        }
    }
}
