use std::{ptr, slice, str};

#[allow(dead_code, non_snake_case)]
mod bindings {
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
