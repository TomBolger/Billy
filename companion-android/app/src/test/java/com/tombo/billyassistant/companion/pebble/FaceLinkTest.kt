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

    /**
     * The numbers in the face's build/js/message_keys.json: array keys (widget[3]) are numbered first, so
     * cmd is 10003. With 10000 here, Billy took none of the face's messages for its own.
     */
    @Test
    fun keyNumbersMatchTheWatchface() {
        assertEquals(10003u, FaceLink.KEY_CMD)
        assertEquals(listOf(10100u, 10101u, 10102u, 10103u, 10104u),
            listOf(FaceLink.KEY_KIND, FaceLink.KEY_ID, FaceLink.KEY_PART, FaceLink.KEY_OF, FaceLink.KEY_TEXT))
        assertEquals(41, FaceLink.CMD_CX_DOWN)
        assertEquals(42, FaceLink.CMD_CX_UP)
    }

    @Test
    fun theCheckNamesTheFirstStepThatHasNotHappened() {
        val s = FaceLinkLog.State()
        assertEquals(FaceLinkLog.Broken.NOT_OPENED, FaceLinkLog.broken(s))
        assertEquals(FaceLinkLog.Broken.SEND_FAILED, FaceLinkLog.broken(s.copy(sentAt = 5, sentResult = "FailedNoPermissions")))
        assertEquals(FaceLinkLog.Broken.NO_MESSAGES, FaceLinkLog.broken(s.copy(openedAt = 5)))
        assertEquals(FaceLinkLog.Broken.NONE_FOR_BILLY, FaceLinkLog.broken(s.copy(openedAt = 5, anyAt = 6)))
        val heard = s.copy(anyAt = 6, forBillyAt = 6)
        assertEquals(FaceLinkLog.Broken.NOT_SENT_YET, FaceLinkLog.broken(heard))
        assertEquals(FaceLinkLog.Broken.SEND_FAILED, FaceLinkLog.broken(heard.copy(sentAt = 7, sentResult = "FailedTimeout")))
        val sent = heard.copy(sentAt = 100_000, sentOkAt = 100_000, sentResult = "Success")
        assertEquals(FaceLinkLog.Broken.NOT_PASSED_ON, FaceLinkLog.broken(sent))
        assertEquals(FaceLinkLog.Broken.NONE, FaceLinkLog.broken(sent.copy(passedOnAt = 99_900)))
    }
}
