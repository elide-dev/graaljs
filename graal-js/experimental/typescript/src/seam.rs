use std::{ptr, slice, str};

#[allow(dead_code, non_snake_case)]
pub(super) mod bindings {
    include!(concat!(env!("OUT_DIR"), "/myna/seam.rs"));
}
bindings::assert_implementations!(bindings);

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
    if out.is_null() || size.is_null() || code.is_null() || len > i32::MAX as usize {
        return -1;
    }
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return -1;
    };
    let (status, bytes) = match super::parse(text, flags & 1 != 0, flags & 2 != 0) {
        Ok(data) => (0, data),
        Err(message) => (1, message.into_bytes()),
    };
    unsafe {
        *size = bytes.len();
        *out = Box::into_raw(bytes.into_boxed_slice()).cast();
    }
    status
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_parse_free(data: *mut u8, len: usize) {
    if !data.is_null() {
        unsafe { drop(Box::from_raw(ptr::slice_from_raw_parts_mut(data, len))) };
    }
}

// Input and out cells are borrowed for this call. No record contains an AST
// pointer or a reference to text. The caller releases the allocator exactly once.
#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_lower(
    code: *const u8,
    len: usize,
    arena: *mut *mut u8,
    records: *mut *mut bindings::IrOp,
    count: *mut usize,
) -> i32 {
    if code.is_null()
        || len > i32::MAX as usize
        || arena.is_null()
        || records.is_null()
        || count.is_null()
    {
        return -1;
    }
    let Ok(text) = str::from_utf8(unsafe { slice::from_raw_parts(code, len) }) else {
        return -1;
    };
    let owner = Box::new(oxc_allocator::Allocator::default());
    let ops = match super::direct::lower(&owner, text) {
        Ok(ops) => ops,
        Err(status) => return status,
    };
    unsafe {
        *count = ops.len();
        *records = ops.as_mut_ptr();
        *arena = Box::into_raw(owner).cast();
    }
    0
}

#[unsafe(no_mangle)]
unsafe extern "C" fn graaljs_ts_release(arena: *mut u8) {
    if !arena.is_null() {
        unsafe { drop(Box::from_raw(arena.cast::<oxc_allocator::Allocator>())) };
    }
}
