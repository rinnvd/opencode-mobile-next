//! Minimal raw JNI bridge (no NDK or jni crate needed): the only calls are reading two UTF-16 strings
//! and returning a byte array.
use alloc::vec::Vec;
use core::ffi::c_void;

const GET_STRING_LENGTH: usize = 164;
const GET_STRING_CHARS: usize = 165;
const RELEASE_STRING_CHARS: usize = 166;
const NEW_BYTE_ARRAY: usize = 176;
const SET_BYTE_ARRAY_REGION: usize = 208;

#[inline]
unsafe fn table_slot(env: *mut c_void, index: usize) -> usize {
    let table = *(env as *const *const usize);
    *table.add(index)
}

unsafe fn get_string(env: *mut c_void, string: *mut c_void) -> Option<Vec<u16>> {
    if string.is_null() {
        return Some(Vec::new());
    }
    let length_fn: extern "system" fn(*mut c_void, *mut c_void) -> i32 =
        core::mem::transmute(table_slot(env, GET_STRING_LENGTH));
    let chars_fn: extern "system" fn(*mut c_void, *mut c_void, *mut u8) -> *const u16 =
        core::mem::transmute(table_slot(env, GET_STRING_CHARS));
    let release_fn: extern "system" fn(*mut c_void, *mut c_void, *const u16) =
        core::mem::transmute(table_slot(env, RELEASE_STRING_CHARS));

    let len = length_fn(env, string);
    if len <= 0 {
        return Some(Vec::new());
    }
    let mut is_copy: u8 = 0;
    let ptr = chars_fn(env, string, &mut is_copy as *mut u8);
    if ptr.is_null() {
        return None;
    }
    let mut out = Vec::with_capacity(len as usize);
    out.extend_from_slice(core::slice::from_raw_parts(ptr, len as usize));
    release_fn(env, string, ptr);
    Some(out)
}

#[no_mangle]
pub unsafe extern "system" fn Java_io_github_eslamasabry_oc_core_common_MarkdownNativeBridge_nativeParse(
    env: *mut c_void,
    _this: *mut c_void,
    part_id: *mut c_void,
    text: *mut c_void,
    streaming: u8,
) -> *mut c_void {
    let part = match get_string(env, part_id) {
        Some(s) => s,
        None => return core::ptr::null_mut(),
    };
    let source = match get_string(env, text) {
        Some(s) => s,
        None => return core::ptr::null_mut(),
    };
    let bytes = crate::parse_to_bytes(&part, &source, streaming != 0);
    let new_array_fn: extern "system" fn(*mut c_void, i32) -> *mut c_void =
        core::mem::transmute(table_slot(env, NEW_BYTE_ARRAY));
    let set_region_fn: extern "system" fn(*mut c_void, *mut c_void, i32, i32, *const i8) =
        core::mem::transmute(table_slot(env, SET_BYTE_ARRAY_REGION));
    let array = new_array_fn(env, bytes.len() as i32);
    if array.is_null() {
        return core::ptr::null_mut();
    }
    set_region_fn(
        env,
        array,
        0,
        bytes.len() as i32,
        bytes.as_ptr() as *const i8,
    );
    array
}
