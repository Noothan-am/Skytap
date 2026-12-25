package com.skytap.core

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection
import com.skytap.core.commands.StreamingLineParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandParserTest {

    @Test
    fun `parses incremental streamed chunks line by line`() {
        val parser = StreamingLineParser(validElementIds = setOf(1, 2, 3), maxWidth = 1080, maxHeight = 2400)

        val c1 = parser.feed("say \"Opening ")
        assertTrue(c1.isEmpty())

        val c2 = parser.feed("search\"\ntype #1 \"coffee\"\npre")
        assertEquals(2, c2.size)
        assertEquals(MobileCommand.Say("Opening search"), c2[0])
        assertEquals(MobileCommand.ElementType(1, "coffee"), c2[1])

        val c3 = parser.feed("ss #2\ndone \"Found cafes\"")
        assertEquals(1, c3.size)
        assertEquals(MobileCommand.ElementPress(2), c3[0])

        val flushed = parser.flush()
        assertEquals(1, flushed.size)
        assertEquals(MobileCommand.Done("Found cafes"), flushed[0])
    }

    @Test
    fun `accepts markdown bullets backticks aliases and function style`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        val cmds = parser.feed(
            """
            ```text
            1. `click(500, 900)`
            - drag 500 1800 500 600 400
            * sleep 250
            go_back
            ```
            """.trimIndent() + "\n"
        )

        assertEquals(4, cmds.size)
        assertEquals(MobileCommand.Tap(500, 900), cmds[0])
        assertEquals(MobileCommand.Swipe(500, 1800, 500, 600, 400L), cmds[1])
        assertEquals(MobileCommand.Wait(250L), cmds[2])
        assertEquals(MobileCommand.Nav(MobileNavAction.BACK), cmds[3])
    }

    @Test
    fun `rejects unknown element ids and records prose without crashing`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)
        val cmds = parser.feed("I will tap the search button now.\npress #99\nscroll down 0.5\n")

        assertEquals(1, cmds.size)
        assertEquals(MobileCommand.Scroll(ScrollDirection.DOWN, 0.5f), cmds[0])
        assertEquals(1, parser.prose.size)
        assertEquals(1, parser.errors.size)
    }

    @Test
    fun `parses guide drawing commands`() {
        val parser = StreamingLineParser(validElementIds = setOf(4), maxWidth = 1080, maxHeight = 2400)
        val cmds = parser.feed(
            "point #4 \"Tap settings\"\ncircle 540 1200 70\nhighlight 100 200 300 80\narrow 100 100 400 400\nclear\n"
        )
        assertEquals(5, cmds.size)
        assertTrue(cmds.all { it.isGuideAllowed && !it.isMutating })
    }
}
