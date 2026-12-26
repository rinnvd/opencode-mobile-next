package io.github.eslamasabry.oc.ui.kitchat.tool

/** Lines in one page of a full ("Show all") tool output. */
public const val KIT_OUTPUT_PAGE_LINES: Int = 200

/** Characters in one page of a full tool output; one huge line is cut into chunks at this width. */
public const val KIT_OUTPUT_PAGE_CHARS: Int = 20_000

/** One page's character range in the page source; [nextStart] is null on the last page. */
public data class KitOutputWindow(val start: Int, val end: Int, val nextStart: Int?)

/** Allocation-free line count, matching `text.lines().size` for a non-empty text (CRLF counts once). */
public fun outputLineCount(text: String): Int {
    if (text.isEmpty()) return 0
    var lines = 1
    var i = 0
    val len = text.length
    while (i < len) {
        when (text[i]) {
            '\n' -> lines++
            '\r' -> {
                lines++
                if (i + 1 < len && text[i + 1] == '\n') i++
            }
        }
        i++
    }
    return lines
}

/** Line count once trailing whitespace is ignored, matching `trimEnd().lines().size` for a non-empty result. */
internal fun visibleOutputLineCount(text: String): Int {
    var end = text.length
    while (end > 0 && text[end - 1].isWhitespace()) end--
    if (end == 0) return 0
    var lines = 1
    var i = 0
    while (i < end) {
        when (text[i]) {
            '\n' -> lines++
            '\r' -> {
                lines++
                if (i + 1 < end && text[i + 1] == '\n') i++
            }
        }
        i++
    }
    return lines
}

/** Whether any line in [text] is wider than [maxChars]; such a line would be cut mid-line by a page. */
public fun hasLongOutputLine(text: String, maxChars: Int = KIT_OUTPUT_PAGE_CHARS): Boolean {
    var width = 0
    var i = 0
    val len = text.length
    while (i < len) {
        when (text[i]) {
            '\n' -> width = 0
            '\r' -> {
                width = 0
                if (i + 1 < len && text[i + 1] == '\n') i++
            }
            else -> {
                width++
                if (width > maxChars) return true
            }
        }
        i++
    }
    return false
}

/**
 * The next page at [start]: whole lines up to [maxLines], no wider than [maxChars]; a single line wider than
 * [maxChars] becomes chunks of at most [maxChars]. Line-aligned pages let a caller redact one page at a time without
 * leaking a secret split at the page's edge (the multiline and long-line cases are handled by redacting the whole text
 * once, see [rememberPagedOutputSource]).
 */
public fun outputWindow(
    text: String,
    start: Int,
    maxLines: Int = KIT_OUTPUT_PAGE_LINES,
    maxChars: Int = KIT_OUTPUT_PAGE_CHARS,
): KitOutputWindow {
    val len = text.length
    val from = start.coerceIn(0, len)
    if (from >= len || maxLines <= 0 || maxChars <= 0) return KitOutputWindow(from, from, null)
    var pos = from
    var lines = 0
    var chars = 0
    var sepLen = 0
    var lastEnd = from
    var nextStart: Int? = null
    while (pos < len && lines < maxLines) {
        var j = pos
        while (j < len && text[j] != '\n' && text[j] != '\r') j++
        val lineLen = j - pos
        if (lineLen > maxChars) {
            if (lines == 0) {
                val end = minOf(len, from + maxChars)
                return KitOutputWindow(from, end, if (end < len) end else null)
            }
            nextStart = pos
            break
        }
        val added = sepLen + lineLen
        if (chars + added > maxChars) {
            nextStart = pos
            break
        }
        chars += added
        lines++
        lastEnd = j
        if (j >= len) {
            pos = len
            nextStart = null
            break
        }
        var next = j + 1
        val sep = if (text[j] == '\r' && next < len && text[next] == '\n') {
            next++
            2
        } else {
            1
        }
        if (next >= len) {
            pos = len
            nextStart = null
            break
        }
        sepLen = sep
        pos = next
        nextStart = if (pos < len) pos else null
    }
    val next = nextStart?.takeIf { it in (from + 1) until len }
    return KitOutputWindow(from, lastEnd, next)
}
