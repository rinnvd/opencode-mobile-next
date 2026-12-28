package io.github.eslamasabry.oc.core.markdown

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/**
 * Decoder for the compact binary block tree produced by the Rust parser (`rust/`). Offsets and string lengths are
 * UTF-16 code units, so every value maps one-to-one onto the Kotlin model. Keys are rebuilt from `partId` and each
 * block's start offset, exactly as `BlockParser` does.
 */
internal object NativeMarkdownCodec {
    fun decode(partId: String, bytes: ByteArray): ImmutableList<Block> = Reader(bytes, partId).blocks()

    private class Reader(private val bytes: ByteArray, private val partId: String) {
        private var at = 0

        private fun byte(): Int {
            require(at < bytes.size) { "truncated markdown block tree" }
            return bytes[at++].toInt() and 0xFF
        }

        private fun varint(): Int {
            var value = 0
            var shift = 0
            while (true) {
                require(shift < 35) { "invalid varint" }
                val b = byte()
                value = value or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
        }

        private fun optInt(): Int? = if (byte() != 0) varint() else null

        private fun bool(): Boolean = byte() != 0

        private fun optBool(): Boolean? =
            when (byte()) {
                0 -> null
                1 -> false
                2 -> true
                else -> throw IllegalArgumentException("invalid optional bool")
            }

        private fun string(): String {
            var len = 0
            var shift = 0
            while (true) {
                require(shift < 35) { "invalid varint" }
                val b = byte()
                len = len or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            var pos = at
            require(len >= 0 && pos + len * 2 <= bytes.size) { "truncated string" }
            val chars = CharArray(len)
            var i = 0
            while (i < len) {
                val lo = bytes[pos++].toInt() and 0xFF
                val hi = bytes[pos++].toInt() and 0xFF
                chars[i++] = ((hi shl 8) or lo).toChar()
            }
            at = pos
            return String(chars)
        }

        private fun optString(): String? = if (byte() != 0) string() else null

        private fun picture(): MarkdownPicture {
            val alt = string()
            val target = string()
            val kind =
                when (byte()) {
                    0 -> PictureKind.File
                    1 -> PictureKind.Web
                    2 -> PictureKind.Inert
                    else -> throw IllegalArgumentException("invalid picture kind")
                }
            val path = optString()
            val url = optString()
            return MarkdownPicture(alt, target, kind, path, url)
        }

        private fun inlines(): Inlines {
            val text = string()
            val count = varint()
            if (count == 0) return Inlines(text, persistentListOf())
            val spans = ArrayList<InlineSpan>(count)
            repeat(count) {
                val start = varint()
                val end = varint()
                val kind =
                    when (byte()) {
                        1 -> SpanKind.Bold
                        2 -> SpanKind.Italic
                        3 -> SpanKind.Strike
                        4 -> SpanKind.Code
                        5 -> SpanKind.Link(string())
                        6 -> SpanKind.PathCandidate(string(), optInt())
                        7 -> SpanKind.Picture(picture())
                        else -> throw IllegalArgumentException("invalid span kind")
                    }
                spans += InlineSpan(start, end, kind)
            }
            return Inlines(text, spans.toImmutableList())
        }

        private fun key(start: Int): String = "$partId:$start"

        fun blocks(): ImmutableList<Block> {
            val count = varint()
            if (count == 0) return persistentListOf()
            val out = ArrayList<Block>(count)
            repeat(count) { out += block() }
            return out.toImmutableList()
        }

        private fun block(): Block {
            val start = varint()
            val end = varint()
            val key = key(start)
            return when (byte()) {
                1 -> Block.Prose(key, start, end, inlines())
                2 -> {
                    val level = varint()
                    Block.Heading(key, start, end, level, inlines())
                }
                3 -> Block.Quote(key, start, end, blocks())
                4 -> {
                    val ordered = bool()
                    val number = optInt()
                    val depth = varint()
                    val firstInList = bool()
                    val inlines = inlines()
                    val children = blocks()
                    val checked = optBool()
                    Block.ListItem(key, start, end, ordered, number, depth, firstInList, inlines, children, checked)
                }
                5 -> {
                    val info = optString()
                    val text = string()
                    val copyText = string()
                    val open = bool()
                    val whole = bool()
                    Block.Code(key, start, end, info, text, copyText, open, if (whole) CodeKind.WholePart else CodeKind.Fence)
                }
                6 -> {
                    val headerCount = varint()
                    val headers = ArrayList<Inlines>(headerCount)
                    repeat(headerCount) { headers += inlines() }
                    val alignCount = varint()
                    val aligns = ArrayList<Align>(alignCount)
                    repeat(alignCount) {
                        aligns +=
                            when (byte()) {
                                0 -> Align.None
                                1 -> Align.Start
                                2 -> Align.Center
                                3 -> Align.End
                                else -> throw IllegalArgumentException("invalid align")
                            }
                    }
                    val rowCount = varint()
                    val rows = ArrayList<ImmutableList<Inlines>>(rowCount)
                    repeat(rowCount) {
                        val cellCount = varint()
                        val cells = ArrayList<Inlines>(cellCount)
                        repeat(cellCount) { cells += inlines() }
                        rows += if (cellCount == 0) persistentListOf() else cells.toImmutableList()
                    }
                    Block.Table(
                        key,
                        start,
                        end,
                        if (headerCount == 0) persistentListOf() else headers.toImmutableList(),
                        if (alignCount == 0) persistentListOf() else aligns.toImmutableList(),
                        if (rowCount == 0) persistentListOf() else rows.toImmutableList(),
                    )
                }
                7 -> {
                    val count = varint()
                    val pictures = ArrayList<MarkdownPicture>(count)
                    repeat(count) { pictures += picture() }
                    Block.PictureGroup(key, start, end, if (count == 0) persistentListOf() else pictures.toImmutableList())
                }
                8 -> {
                    val type =
                        when (byte()) {
                            0 -> AgentBlockType.Choices
                            1 -> AgentBlockType.Checklist
                            2 -> AgentBlockType.Command
                            else -> throw IllegalArgumentException("invalid agent block type")
                        }
                    val count = varint()
                    val items = ArrayList<AgentItem>(count)
                    repeat(count) { items += AgentItem(string(), optBool()) }
                    Block.AgentBlock(key, start, end, type, if (count == 0) persistentListOf() else items.toImmutableList())
                }
                9 -> Block.Rule(key, start, end)
                else -> throw IllegalArgumentException("invalid block tag")
            }
        }
    }
}
