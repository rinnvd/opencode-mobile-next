//! Minimal raw JNI bridge (no NDK or jni crate needed): the only calls are reading two UTF-16 strings
//! and returning a byte array.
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

/// A Java string pinned for the duration of one parse. `GetStringChars` may return the JVM's own
/// array (`is_copy == 0`), so the bytes are parsed in place instead of copied into a `Vec` first.
struct JString {
    env: *mut c_void,
    string: *mut c_void,
    ptr: *const u16,
    len: usize,
    release: Option<extern "system" fn(*mut c_void, *mut c_void, *const u16)>,
}

impl JString {
    unsafe fn get(env: *mut c_void, string: *mut c_void) -> Option<Self> {
        if string.is_null() {
            return Some(Self {
                env,
                string,
                ptr: core::ptr::null(),
                len: 0,
                release: None,
            });
        }
        let length_fn: extern "system" fn(*mut c_void, *mut c_void) -> i32 =
            core::mem::transmute(table_slot(env, GET_STRING_LENGTH));
        let chars_fn: extern "system" fn(*mut c_void, *mut c_void, *mut u8) -> *const u16 =
            core::mem::transmute(table_slot(env, GET_STRING_CHARS));
        let release_fn: extern "system" fn(*mut c_void, *mut c_void, *const u16) =
            core::mem::transmute(table_slot(env, RELEASE_STRING_CHARS));

        let len = length_fn(env, string);
        if len <= 0 {
            return Some(Self {
                env,
                string,
                ptr: core::ptr::null(),
                len: 0,
                release: None,
            });
        }
        let mut is_copy: u8 = 0;
        let ptr = chars_fn(env, string, &mut is_copy as *mut u8);
        if ptr.is_null() {
            return None;
        }
        Some(Self {
            env,
            string,
            ptr,
            len: len as usize,
            release: Some(release_fn),
        })
    }

    #[inline]
    fn as_slice(&self) -> &[u16] {
        if self.len == 0 {
            &[]
        } else {
            // SAFETY: `ptr` is the JVM-owned UTF-16 buffer for `len` code units and stays valid
            // until `Drop` calls `ReleaseStringChars`.
            unsafe { core::slice::from_raw_parts(self.ptr, self.len) }
        }
    }
}

impl Drop for JString {
    fn drop(&mut self) {
        if let Some(release) = self.release {
            // SAFETY: `env`, `string` and `ptr` came from `GetStringChars` on the same JNI env.
            release(self.env, self.string, self.ptr);
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_io_github_eslamasabry_oc_core_common_MarkdownNativeBridge_nativeParse(
    env: *mut c_void,
    _this: *mut c_void,
    part_id: *mut c_void,
    text: *mut c_void,
    streaming: u8,
) -> *mut c_void {
    let part = match JString::get(env, part_id) {
        Some(s) => s,
        None => return core::ptr::null_mut(),
    };
    let source = match JString::get(env, text) {
        Some(s) => s,
        None => return core::ptr::null_mut(),
    };
    let bytes = crate::parse_to_bytes(part.as_slice(), source.as_slice(), streaming != 0);
    drop(source);
    drop(part);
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
