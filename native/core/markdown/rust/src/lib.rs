//! Pure Markdown parser core shared by the Kotlin `:core:markdown` fallback.
//!
//! The parser works on UTF-16 code units so offsets match Kotlin `String` indices exactly. It is
//! `no_std` (with `alloc`) on Android, where it is built as a small JNI cdylib without an NDK.
#![cfg_attr(not(feature = "std"), no_std)]

extern crate alloc;

mod block;
mod codec;
mod inline;
mod jni;
mod model;
mod picture;
mod tables;
mod text;
mod unfinished;

use alloc::vec::Vec;

/// Parses `text` and returns the binary encoding decoded by `NativeMarkdownCodec` on the Kotlin side.
pub fn parse_to_bytes(part_id: &[u16], text: &[u16], streaming: bool) -> Vec<u8> {
    let blocks = block::parse_document(part_id, text, streaming);
    // The compact tree is typically about 2-2.6 bytes per source code unit; reserving avoids
    // repeatedly growing the output buffer while encoding large blocks.
    let mut out = Vec::with_capacity(text.len().saturating_mul(3).saturating_add(128));
    codec::encode_blocks_into(&blocks, &mut out);
    out
}

#[cfg(all(not(feature = "std"), not(test)))]
mod allocator {
    use core::alloc::{GlobalAlloc, Layout};

    extern "C" {
        fn malloc(size: usize) -> *mut u8;
        fn free(ptr: *mut u8);
    }

    struct LibcAlloc;

    unsafe impl GlobalAlloc for LibcAlloc {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            // malloc returns suitably aligned memory for any layout; store no header.
            malloc(layout.size().max(1))
        }
        unsafe fn dealloc(&self, ptr: *mut u8, _layout: Layout) {
            free(ptr);
        }
        unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
            let new = self.alloc(Layout::from_size_align_unchecked(new_size, layout.align()));
            if !new.is_null() {
                core::ptr::copy_nonoverlapping(ptr, new, core::cmp::min(layout.size(), new_size));
                self.dealloc(ptr, layout);
            }
            new
        }
    }

    #[global_allocator]
    static ALLOC: LibcAlloc = LibcAlloc;

    extern "C" {
        fn abort() -> !;
    }

    #[panic_handler]
    fn panic(_info: &core::panic::PanicInfo) -> ! {
        // Rust panics are bugs; aborting matches release `panic = "abort"` instead of hanging a bridge call.
        unsafe { abort() }
    }
}

// Some precompiled core/alloc code still references this even with panic=abort; it is never called.
#[cfg(all(not(feature = "std"), not(test)))]
#[no_mangle]
pub extern "C" fn rust_eh_personality() {}

#[cfg(test)]
mod tests;
