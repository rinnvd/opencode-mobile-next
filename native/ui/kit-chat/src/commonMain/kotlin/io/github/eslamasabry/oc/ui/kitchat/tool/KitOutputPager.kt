package io.github.eslamasabry.oc.ui.kitchat.tool

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.github.eslamasabry.oc.core.security.Redactor
import io.github.eslamasabry.oc.ui.design.tokens.Space
import io.github.eslamasabry.oc.ui.kit.KitButton
import io.github.eslamasabry.oc.ui.kit.KitButtonRole
import io.github.eslamasabry.oc.ui.words.res.Res
import io.github.eslamasabry.oc.ui.words.res.agentProjectNextLines
import io.github.eslamasabry.oc.ui.words.res.agentProjectPreviousLines
import org.jetbrains.compose.resources.stringResource

public const val KIT_OUTPUT_PREV_TAG: String = "kit-output-prev"
public const val KIT_OUTPUT_NEXT_TAG: String = "kit-output-next"

/** Paging state for one output text: a stack of previous page starts, no total-page scan. */
@Stable
public class KitOutputPagerState internal constructor(
    private val source: String,
    private val maxLines: Int = KIT_OUTPUT_PAGE_LINES,
    private val maxChars: Int = KIT_OUTPUT_PAGE_CHARS,
) {
    private var start by mutableStateOf(0)
    private val previous = mutableStateListOf<Int>()
    private var cachedFor: Int = -1
    private var cached: KitOutputWindow? = null

    public val window: KitOutputWindow
        get() {
            if (cachedFor != start || cached == null) {
                cached = outputWindow(source, start, maxLines, maxChars)
                cachedFor = start
            }
            return cached!!
        }

    public val hasPrevious: Boolean
        get() = previous.isNotEmpty()

    public val hasNext: Boolean
        get() = window.nextStart != null

    public fun next() {
        val nextStart = window.nextStart ?: return
        previous.add(start)
        start = nextStart
    }

    public fun previous() {
        if (previous.isEmpty()) return
        start = previous.removeAt(previous.lastIndex)
    }
}

@Composable
public fun rememberKitOutputPager(
    source: String,
    maxLines: Int = KIT_OUTPUT_PAGE_LINES,
    maxChars: Int = KIT_OUTPUT_PAGE_CHARS,
): KitOutputPagerState = remember(source, maxLines, maxChars) { KitOutputPagerState(source, maxLines, maxChars) }

/** The text a pager walks, and whether each page still needs redaction (true only when the whole text is safe). */
public class PagedOutputSource internal constructor(public val source: String, public val redactPages: Boolean)

/**
 * Whole text redacted once only when a secret shape could cross a page boundary (private key, multiline secret,
 * multiline credential quote or assignment) or a single line is wider than a page; otherwise pages are redacted as
 * they are shown.
 */
@Composable
public fun rememberPagedOutputSource(text: String, redactor: Redactor): PagedOutputSource =
    remember(text, redactor) {
        if (redactor.hasMultilineRisk(text) || hasLongOutputLine(text)) {
            PagedOutputSource(redactor.redact(text), redactPages = false)
        } else {
            PagedOutputSource(text, redactPages = true)
        }
    }

@Composable
public fun rememberSafePageText(source: PagedOutputSource, window: KitOutputWindow, redactor: Redactor): String =
    remember(source, window.start, window.end, redactor) {
        if (window.end <= window.start) ""
        else {
            val raw = source.source.substring(window.start, window.end)
            if (source.redactPages) redactor.redact(raw) else raw
        }
    }

/** "Previous 200 lines" / "Next 200 lines" under a paged full output. */
@Composable
public fun KitOutputPagerControls(state: KitOutputPagerState, modifier: Modifier = Modifier) {
    if (!state.hasPrevious && !state.hasNext) return
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(Space.S2.dp)) {
        if (state.hasPrevious) {
            KitButton(
                stringResource(Res.string.agentProjectPreviousLines),
                { state.previous() },
                role = KitButtonRole.Tertiary,
                modifier = Modifier.testTag(KIT_OUTPUT_PREV_TAG),
            )
        }
        if (state.hasNext) {
            KitButton(
                stringResource(Res.string.agentProjectNextLines),
                { state.next() },
                role = KitButtonRole.Tertiary,
                modifier = Modifier.testTag(KIT_OUTPUT_NEXT_TAG),
            )
        }
    }
}
