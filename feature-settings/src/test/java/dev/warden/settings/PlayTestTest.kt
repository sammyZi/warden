package dev.warden.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayTestTest {
    private val day = 24 * 60 * 60 * 1000L
    private val now = 100 * day

    @Test fun onlyTheMarkerInTheReleaseNotesOpensIt() {
        assertTrue(PlayTest.isOpen("What's new\r\n<!-- play-test: on -->\r\n"))
        assertFalse(PlayTest.isOpen("What's new"))
        assertFalse(PlayTest.isOpen("<!-- play-test: off -->"))
        assertFalse(PlayTest.isOpen(""))
    }

    @Test fun asksOnceADayUntilToldNever() {
        assertTrue(PlayTest.isDue(askedAt = 0, now = now))
        assertFalse(PlayTest.isDue(askedAt = now, now = now))
        assertFalse(PlayTest.isDue(askedAt = now - day + 1, now = now))
        assertTrue(PlayTest.isDue(askedAt = now - day, now = now))
        assertTrue(PlayTest.isDue(askedAt = now + day, now = now)) // clock set back
        assertFalse(PlayTest.isDue(askedAt = -1, now = now))
    }

    @Test fun notNowKeepsAnEarlierNever() {
        assertEquals(now, PlayTest.nextAsked(askedAt = 0, never = false, now = now))
        assertEquals(-1, PlayTest.nextAsked(askedAt = 0, never = true, now = now))
        assertEquals(-1, PlayTest.nextAsked(askedAt = -1, never = false, now = now))
    }
}
