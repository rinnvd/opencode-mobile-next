package io.github.eslamasabry.oc.ui.kitchat.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Bounds and line alignment of the paged full-output viewer (option B). */
class KitOutputWindowTest {
    private fun lines(range: IntRange) = range.joinToString("\n") { "line $it" }

    @Test
    fun `line counts match the text line rules without splitting`() {
        assertEquals(0, outputLineCount(""))
        assertEquals(1, outputLineCount("one"))
        assertEquals(2, outputLineCount("one\n"))
        assertEquals(2, outputLineCount("a\r\nb"))
        assertEquals(2, outputLineCount("a\rb"))
        assertEquals(3, outputLineCount("\n\na"))
        assertEquals("a\r\nb".lines().size, outputLineCount("a\r\nb"))
        assertEquals(0, visibleOutputLineCount(" \n\t "))
        assertEquals(2, visibleOutputLineCount("a\nb\n\n"))
    }

    @Test
    fun `a long output is split into whole 200-line pages without gaps`() {
        val text = lines(1..450)
        val first = outputWindow(text, 0)
        assertEquals(0, first.start)
        assertEquals(text.indexOf("\nline 201"), first.end)
        assertEquals(first.end + 1, first.nextStart)
        assertEquals(200, text.substring(first.start, first.end).lines().size)
        assertEquals("line 1", text.substring(first.start, first.end).lines().first())
        assertEquals("line 200", text.substring(first.start, first.end).lines().last())

        val second = outputWindow(text, first.nextStart!!)
        assertEquals("line 201", text.substring(second.start, second.end).lines().first())
        assertEquals("line 400", text.substring(second.start, second.end).lines().last())
        assertTrue(second.nextStart != null)

        val third = outputWindow(text, second.nextStart!!)
        assertEquals(50, text.substring(third.start, third.end).lines().size)
        assertEquals("line 450", text.substring(third.start, third.end).lines().last())
        assertNull(third.nextStart)
    }

    @Test
    fun `a page also stays under its character budget and never splits a line`() {
        val text = (1..10).joinToString("\n") { "x".repeat(100) }
        val first = outputWindow(text, 0, maxLines = 200, maxChars = 350)
        val page = text.substring(first.start, first.end)
        assertEquals(3, page.lines().size)
        assertTrue(page.length <= 350)
        assertEquals(first.end + 1, first.nextStart)
        var start: Int? = 0
        val seen = mutableListOf<String>()
        while (start != null) {
            val window = outputWindow(text, start, maxLines = 200, maxChars = 350)
            seen += text.substring(window.start, window.end)
            assertTrue(window.end - window.start <= 350)
            start = window.nextStart
        }
        assertEquals(text, seen.joinToString("\n"))
    }

    @Test
    fun `crlf pages stay within the character budget too`() {
        val text = (1..10).joinToString("\r\n") { "x".repeat(100) }
        var start: Int? = 0
        while (start != null) {
            val window = outputWindow(text, start, maxLines = 200, maxChars = 350)
            assertTrue(window.end - window.start <= 350)
            start = window.nextStart
        }
    }

    @Test
    fun `one oversized line becomes bounded chunks instead of one giant page`() {
        val text = "x".repeat(45_000)
        assertTrue(hasLongOutputLine(text, 20_000))
        assertFalse(hasLongOutputLine("x".repeat(20_000) + "\n" + "y".repeat(20_000), 20_000))
        val first = outputWindow(text, 0, maxLines = 200, maxChars = 20_000)
        assertEquals(KitOutputWindow(0, 20_000, 20_000), first)
        val second = outputWindow(text, first.nextStart!!, maxLines = 200, maxChars = 20_000)
        assertEquals(KitOutputWindow(20_000, 40_000, 40_000), second)
        val third = outputWindow(text, second.nextStart!!, maxLines = 200, maxChars = 20_000)
        assertEquals(KitOutputWindow(40_000, 45_000, null), third)
    }
}
