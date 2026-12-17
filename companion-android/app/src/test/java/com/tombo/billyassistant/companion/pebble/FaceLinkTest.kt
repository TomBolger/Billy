package com.tombo.billyassistant.companion.pebble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceLinkTest {
    @Test
    fun partsStayUnder400BytesAndKeepEveryCharacterWhole() {
        val text = "é".repeat(300) + "😀".repeat(150) + "abc"
        val parts = FaceLink.cut(text, 400)
        assertTrue(parts.size > 1)
        parts.forEach { assertTrue(it.toByteArray(Charsets.UTF_8).size <= 400) }
        assertEquals(text, parts.joinToString(""))
        parts.forEach { assertTrue("no half emoji", !Character.isHighSurrogate(it.last())) }
    }

    @Test
    fun emptyTextIsOneEmptyPart() {
        assertEquals(listOf(""), FaceLink.cut("", 400))
    }

    @Test
    fun keyNumbersMatchTheWatchface() {
        // The face's package.json: cmd is key 10000, cxKind..cxText are 10100..10104 (appended last).
        assertEquals(41, FaceLink.CMD_CX_DOWN)
        assertEquals(42, FaceLink.CMD_CX_UP)
    }
}
