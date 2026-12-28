package io.github.eslamasabry.oc.core.common

/**
 * Runs the optional native Markdown block parser and returns its compact encoded block tree, or null when this target
 * has no native parser (desktop, iOS) or the library could not be loaded. Callers fall back to the Kotlin parser.
 */
public expect fun parseMarkdownNative(partId: String, text: String, streaming: Boolean): ByteArray?
