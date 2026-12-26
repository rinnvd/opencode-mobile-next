package io.github.eslamasabry.oc.ui.kitchat.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Navigation of the paged full-output viewer (option B). */
class KitOutputPagerTest {
    private fun lines(range: IntRange) = range.joinToString("\n") { "line $it" }

    @Test
    fun `pager navigation walks pages with previous and next and stops at the ends`() {
        val text = lines(1..450)
        val pager = KitOutputPagerState(text, KIT_OUTPUT_PAGE_LINES, KIT_OUTPUT_PAGE_CHARS)
        assertFalse(pager.hasPrevious)
        assertTrue(pager.hasNext)
        assertEquals(0, pager.window.start)

        pager.next()
        assertEquals(text.indexOf("\nline 201") + 1, pager.window.start)
        assertTrue(pager.hasPrevious)
        assertTrue(pager.hasNext)

        pager.next()
        assertEquals(text.indexOf("\nline 401") + 1, pager.window.start)
        assertTrue(pager.hasPrevious)
        assertFalse(pager.hasNext)

        pager.next() // stays on the last page
        assertEquals(text.indexOf("\nline 401") + 1, pager.window.start)

        pager.previous()
        assertEquals(text.indexOf("\nline 201") + 1, pager.window.start)
        pager.next()
        pager.previous()
        pager.previous()
        assertEquals(0, pager.window.start)
        assertFalse(pager.hasPrevious)
        assertTrue(pager.hasNext)
    }

    @Test
    fun `a one-page output has no controls`() {
        val pager = KitOutputPagerState("one\ntwo\n")
        assertFalse(pager.hasPrevious)
        assertFalse(pager.hasNext)
        pager.next()
        pager.previous()
        assertEquals(0, pager.window.start)
    }
}
