package de.finn.phonecast

import de.finn.phonecast.MdParse.Kind.*
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    private fun kinds(s: String) = MdParse.blocks(s).map { it.kind }

    @Test fun mixed() {
        val b = MdParse.blocks("# Title\nText one\nline two\n\n- a\n- b\n```kotlin\nval x = 1\n\nval y\n```\nend\n\n---\n| a | b |\n|---|:-:|\n| 1 | 2 |")
        assertEquals(listOf(HEADING, TEXT, TEXT, CODE, TEXT, RULE, TABLE), b.map { it.kind })
        assertEquals("kotlin" to "val x = 1\n\nval y", b[3].info to b[3].text)
        assertEquals("| a | b |\n| 1 | 2 |", b.last().text)
    }
    // half an answer: the code block is open, a table has only its first line
    @Test fun streaming() {
        assertEquals(listOf(TEXT, CODE), kinds("Look:\n```py\nprint("))
        assertEquals(listOf(TEXT), kinds("| a | b |"))
        assertEquals(emptyList<Any>(), kinds(""))
    }
    @Test fun innerFence() = assertEquals("```\nx\n```", MdParse.blocks("````md\n```\nx\n```\n````").single().text)
    @Test fun cells() = assertEquals(listOf("a", "b|c", ""), MdParse.cells("| a | b\\|c |  |"))
    @Test fun notATable() = assertEquals(listOf(TEXT), kinds("a | b\nc | d"))
    // the dashboard counts characters, Kotlin UTF-16 units
    @Test fun emojiPositions() {
        assertEquals(3, MdParse.cut("a👋b", 2))
        assertEquals(4, MdParse.cut("a👋b", 99))
        assertEquals(0, MdParse.cut("a👋b", 0))
    }
}
