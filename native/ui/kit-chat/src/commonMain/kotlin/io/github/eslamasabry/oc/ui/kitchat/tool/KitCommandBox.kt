package io.github.eslamasabry.oc.ui.kitchat.tool

import io.github.eslamasabry.oc.ui.design.style.SurfaceRole
import io.github.eslamasabry.oc.ui.kit.foundation.KitSurfaceInput
import io.github.eslamasabry.oc.ui.kit.foundation.kitDressedLook
import io.github.eslamasabry.oc.ui.kit.foundation.kitSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.eslamasabry.oc.core.security.Redactor
import io.github.eslamasabry.oc.core.common.terminal.TerminalRole
import io.github.eslamasabry.oc.core.common.terminal.TerminalSpan
import io.github.eslamasabry.oc.core.common.terminal.TerminalText
import io.github.eslamasabry.oc.ui.design.tokens.KitShapeId
import io.github.eslamasabry.oc.ui.design.tokens.Space
import io.github.eslamasabry.oc.ui.design.type.TextTone
import io.github.eslamasabry.oc.ui.design.type.TypeRole
import io.github.eslamasabry.oc.ui.kit.KitText
import io.github.eslamasabry.oc.ui.kit.KitTextKind
import io.github.eslamasabry.oc.ui.kit.foundation.KitTappable
import io.github.eslamasabry.oc.ui.kit.foundation.shape
import io.github.eslamasabry.oc.ui.kit.theme.KitColors
import io.github.eslamasabry.oc.ui.kit.theme.LocalKitColors
import io.github.eslamasabry.oc.ui.kit.theme.LocalKitTypography
import io.github.eslamasabry.oc.ui.kitchat.LocalKitRedactor
import io.github.eslamasabry.oc.ui.kitchat.code.CodeOverflow

/**
 * Lines of output shown in place before "Show all" (plan 09 §9.5: output is cut at 12 lines before
 * the row).
 */
public const val KIT_COMMAND_OUTPUT_LINES: Int = 12

/** Lines "Show all" expands in place; longer output opens in full instead (Dart `inlineCap`). */
public const val KIT_COMMAND_INLINE_CAP: Int = 200

/**
 * A shell step's opened body (plan 09 §9.5; Dart `_CommandBox`): one box with the command after a
 * `$` prompt sign and the first [maxLines] lines of what it printed, all mono and left to right in
 * any interface language. The prompt sign is drawn outside the command's own text: selection skips
 * it and a screen reader does not read it. Command and output display redacted (R18). When the
 * output has more lines, [moreLabel] opens the rest ([onMore]); [exitLabel] says how it ended
 * ("Exit code 1"); [emptyLabel] ("No output") shows when it printed nothing and the caller says it ended.
 *
 * Text: command and output reading mono (full size, left to right); the more button and exit line
 * frame.
 */
@Composable
public fun KitCommandBox(
    command: String,
    output: String?,
    maxLines: Int = KIT_COMMAND_OUTPUT_LINES,
    moreLabel: String,
    onMore: () -> Unit,
    exitLabel: String?,
    modifier: Modifier = Modifier,
    emptyLabel: String? = null,
) {
    val colors = LocalKitColors.current
    val shape = KitShapeId.Code.shape()
    val redactor = LocalKitRedactor.current
    // glass-truth 2026-11-16: output inside the transcript's reading flow is a quiet inset like a code block, never a
    // pane of glass: Glass keeps this face, as it keeps the code block's. Brutal and Paper dress it as they dress code.
    val dressed = kitDressedLook(KitSurfaceInput(role = SurfaceRole.Code, shape = KitShapeId.Code, color = colors.surface1))
    val fullMode = maxLines > KIT_COMMAND_INLINE_CAP
    val commandSpans = remember(command, redactor) {
        TerminalText.command(redactor.redact(TerminalText.strip(command))).drop(1)
    }
    Column(
        modifier
            .fillMaxWidth()
            .then(dressed?.let { Modifier.kitSurface(it) } ?: Modifier.clip(shape).background(colors.surface1).border(1.dp, colors.hairline, shape))
            .padding(horizontal = Space.S3.dp, vertical = Space.S2.dp),
        verticalArrangement = Arrangement.spacedBy(Space.S1.dp),
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(Modifier.fillMaxWidth()) {
                DisableSelection {
                    BasicText(
                        "$ ",
                        Modifier.clearAndSetSemantics {},
                        style =
                            LocalKitTypography.current
                                .style(TypeRole.Mono)
                                .copy(
                                    color = colors.text3,
                                    textDirection = TextDirection.Ltr,
                                ),
                    )
                }
                SelectionContainer(Modifier.weight(1f)) {
                    TerminalStyledText(commandSpans, colors)
                }
            }
        }
        if (fullMode) {
            CommandFullOutput(output, exitLabel, emptyLabel, redactor, colors)
        } else {
            CommandInlineOutput(command, output, maxLines, moreLabel, onMore, exitLabel, emptyLabel, redactor, colors)
        }
    }
}

/** In place: a bounded preview first (redacted after the cut when safe), unfolding in place up to the inline cap. */
@Composable
private fun CommandInlineOutput(
    command: String,
    output: String?,
    maxLines: Int,
    moreLabel: String,
    onMore: () -> Unit,
    exitLabel: String?,
    emptyLabel: String?,
    redactor: Redactor,
    colors: KitColors,
) {
    val text = output.orEmpty()
    val totalLines = remember(text) { visibleOutputLineCount(text) }
    val needsFull = totalLines > KIT_COMMAND_INLINE_CAP || text.length > KIT_OUTPUT_PAGE_CHARS
    var expanded by remember(command, output) { mutableStateOf(false) }
    val limit = if (expanded) KIT_COMMAND_INLINE_CAP else maxLines.coerceIn(0, KIT_COMMAND_INLINE_CAP)
    val preview = remember(text, limit, redactor) { redactor.redactedPreview(text, limit, KIT_OUTPUT_PAGE_CHARS) }
    val shownText = remember(preview.text) { preview.text.trimEnd() }
    val shownLines = remember(shownText) { if (shownText.isEmpty()) emptyList() else shownText.lines() }
    if (shownLines.isNotEmpty()) {
        Column(Modifier.fillMaxWidth()) {
            SelectionContainer {
                // Review 2026-11-13 #5: output wider than the box fades at its edge and scrolls sideways (the
                // code block's scroller) instead of stopping inside a glyph.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    CodeOverflow(colors.surface1, colors.text3) {
                        Column {
                            for (line in shownLines) TerminalStyledText(
                                TerminalText.line(line, redactor::redact),
                                colors,
                            )
                        }
                    }
                }
            }
        }
    }
    CommandLabels(emptyLabel, exitLabel, showEmpty = totalLines == 0)
    if (!expanded && (totalLines > maxLines || preview.truncated)) {
        KitTappable(
            onClick = { if (needsFull) onMore() else expanded = true },
            shape = KitShapeId.Button,
        ) {
            KitText(
                moreLabel,
                Modifier.padding(horizontal = Space.S2.dp),
                role = TypeRole.Label,
                tone = TextTone.Accent,
                kind = KitTextKind.Frame,
                maxLines = 2,
            )
        }
    }
}

/** The full output: one bounded page at a time, with Previous/Next 200 lines instead of one giant text block. */
@Composable
private fun CommandFullOutput(
    output: String?,
    exitLabel: String?,
    emptyLabel: String?,
    redactor: Redactor,
    colors: KitColors,
) {
    val text = output.orEmpty()
    val hasOutput = remember(text) { visibleOutputLineCount(text) > 0 }
    if (!hasOutput) {
        CommandLabels(emptyLabel, exitLabel, showEmpty = true)
        return
    }
    val source = rememberPagedOutputSource(text, redactor)
    val pager = rememberKitOutputPager(source.source)
    val window = pager.window
    val page = rememberSafePageText(source, window, redactor)
    val pageLines = remember(page) { if (page.isEmpty()) emptyList() else page.lines() }
    Column(Modifier.fillMaxWidth()) {
        SelectionContainer {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                CodeOverflow(colors.surface1, colors.text3) {
                    Column {
                        for (line in pageLines) TerminalStyledText(
                            TerminalText.line(line, redactor::redact),
                            colors,
                        )
                    }
                }
            }
        }
    }
    CommandLabels(emptyLabel, exitLabel, showEmpty = false)
    KitOutputPagerControls(pager, Modifier.padding(top = Space.S2.dp))
}

@Composable
private fun CommandLabels(emptyLabel: String?, exitLabel: String?, showEmpty: Boolean) {
    // A command that ended and printed nothing says so, so "ran, printed nothing" is not mistaken for lost output.
    if (showEmpty && !emptyLabel.isNullOrEmpty()) {
        KitText(
            emptyLabel,
            Modifier.testTag("kit-command-no-output"),
            role = TypeRole.Caption,
            tone = TextTone.Secondary,
            kind = KitTextKind.Frame,
        )
    }
    if (!exitLabel.isNullOrEmpty()) {
        KitText(
            exitLabel,
            role = TypeRole.Caption,
            tone = TextTone.Secondary,
            kind = KitTextKind.Frame,
        )
    }
}

/** Mask first across ANSI boundaries, then apply only semantic theme roles to the safe spans. */
@Composable
private fun TerminalStyledText(spans: List<TerminalSpan>, colors: KitColors) {
    val text = buildAnnotatedString {
        spans.forEach { span ->
            val color =
                when (span.role) {
                    TerminalRole.Text1,
                    null -> colors.text1
                    TerminalRole.Text2 -> colors.text2
                    TerminalRole.Text3 -> colors.text3
                    TerminalRole.Success -> colors.success
                    TerminalRole.Accent -> colors.accent
                    TerminalRole.CodeType -> colors.codeType
                    TerminalRole.CodeString -> colors.codeString
                }
            pushStyle(SpanStyle(color = color, fontWeight = FontWeight(span.weight)))
            append(span.text)
            pop()
        }
    }
    BasicText(
        text,
        style =
            LocalKitTypography.current.style(TypeRole.Mono).copy(textDirection = TextDirection.Ltr),
    )
}
