package io.github.eslamasabry.oc.core.common

/** JNI entry point implemented by `liboc_markdown.so` (native/core/markdown/rust/src/jni.rs). */
internal object MarkdownNativeBridge {
    external fun nativeParse(partId: String, text: String, streaming: Boolean): ByteArray?
}

private val markdownNativeLoaded: Boolean =
    try {
        System.loadLibrary("oc_markdown")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

public actual fun parseMarkdownNative(partId: String, text: String, streaming: Boolean): ByteArray? {
    if (!markdownNativeLoaded) return null
    return try {
        MarkdownNativeBridge.nativeParse(partId, text, streaming)
    } catch (_: LinkageError) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
