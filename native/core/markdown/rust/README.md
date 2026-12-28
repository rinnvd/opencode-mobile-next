# oc-markdown native core

Rust port of the `:core:markdown` stateless block + inline parser. It works on UTF-16 code units so block offsets,
span offsets, and `Inlines.text` match Kotlin `String` indices exactly. The output is a compact binary block tree
(`src/codec.rs`) decoded by `NativeMarkdownCodec` in `:core:markdown`.

The crate is `#![no_std]` with `alloc` for Android and uses a raw JNI bridge (`src/jni.rs`) plus the libc allocator, so
it builds without an NDK. The Kotlin entry point is `parseMarkdownNative` in `:core:common`:

- `androidMain`: loads `liboc_markdown.so` and calls `MarkdownNativeBridge.nativeParse`; any load/parse failure returns
  `null` and `MarkdownBlocks.parse` falls back to `StreamingMarkdown`.
- `desktopMain` / `iosMain`: return `null` (Kotlin parser only).

Incremental streaming state stays in Kotlin (`StreamingMarkdown`); only one-shot `MarkdownBlocks.parse` calls use the
native parser.

## Build

Host check (aarch64 Linux):

```sh
cargo build --release --offline
```

Android libraries (Cargo targets `aarch64-linux-android` and `x86_64-linux-android` are installed in the phone's
toolchain; `rust-lld` is used as the linker, no NDK):

```sh
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=rust-lld \
  cargo build --release --target aarch64-linux-android --offline
RUSTFLAGS="-C link-arg=-zmax-page-size=0x4000" \
  CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER=rust-lld \
  cargo build --release --target x86_64-linux-android --offline
```

Copy `target/aarch64-linux-android/release/liboc_markdown.so` and
`target/x86_64-linux-android/release/liboc_markdown.so` to
`native/androidApp/src/main/jniLibs/{arm64-v8a,x86_64}/liboc_markdown.so` (mode 644). `VerifyNativeLibraries` checks
both ABIs are present in the APK and 16 KB LOAD-aligned.

## Tests

```sh
cargo test --release --offline --features std
cargo clippy --release --offline --all-targets -- -D warnings
```

- Rust unit tests cover blocks, inline spans, code fences/lists/quotes, streaming, comments and the binary header.
- Kotlin parser tests live in `:core:markdown` (`commonTest`).
- The host differential oracle compares Rust JNI output decoded by `NativeMarkdownCodec` against the Kotlin parser on
  fixed and fuzz inputs.
- Benchmarks compare Kotlin fallback, JNI parse + encode, binary decode, and full `MarkdownBlocks.parse` cost.

## Performance notes

- Ordinary lines borrow their range of the input buffer; only streaming-drawn or comment-blanked lines are owned.
- `ParseLines::line()`/`raw_line()` return slices instead of cloning a `Vec` on every scanner access.
- Plain inline lines without marks/links bypass the scanner, and inline/delimiter bookkeeping avoids per-line maps.
- The JNI bridge parses pinned Java strings in place and writes UTF-16 strings with a pre-sized output buffer.
