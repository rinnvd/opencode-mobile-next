package io.github.eslamasabry.oc.core.common

/** Desktop keeps the Kotlin Markdown parser: the native core is packaged for Android only. */
public actual fun parseMarkdownNative(partId: String, text: String, streaming: Boolean): ByteArray? = null
