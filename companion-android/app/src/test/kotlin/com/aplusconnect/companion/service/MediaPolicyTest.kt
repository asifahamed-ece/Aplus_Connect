package com.aplusconnect.companion.service

import com.aplusconnect.companion.protocol.FeaturePayloads
import com.aplusconnect.companion.service.MediaPolicy.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which apps get a player on the computer, and when one goes away. */
class MediaPolicyTest {

    @Test
    fun `every app in use is followed, paused ones too`() {
        val sessions = listOf("spotify" to PAUSED, "youtube" to PLAYING, "game" to NONE, "tab" to null)
        assertEquals(listOf(0, 1), MediaPolicy.pickPerApp(sessions))
    }

    @Test
    fun `an app with several sessions gets the one that plays`() {
        assertEquals(listOf(1), MediaPolicy.pickPerApp(listOf("a" to PAUSED, "a" to PLAYING)))
        assertEquals(listOf(1), MediaPolicy.pickPerApp(listOf("a" to STOPPED, "a" to PAUSED, "a" to PAUSED)))
    }

    @Test
    fun `buffering and skipping do not end a player`() {
        for (state in listOf(PLAYING, PAUSED, BUFFERING, CONNECTING, SKIPPING_NEXT)) {
            assertTrue("$state", MediaPolicy.isLive(state))
        }
        for (state in listOf(null, NONE, STOPPED, ERROR)) assertFalse("$state", MediaPolicy.isLive(state))
    }

    @Test
    fun `the computer decides how many players there are`() {
        assertEquals(Mode.PerApp, MediaPolicy.mode(true, 0))
        assertEquals(Mode.Single, MediaPolicy.mode(false, 0))
        assertEquals(Mode.PerApp, MediaPolicy.mode(true, 60_000))
    }

    @Test
    fun `a computer that never asks gets one player after a moment`() {
        assertEquals(Mode.Waiting, MediaPolicy.mode(null, null))
        assertEquals(Mode.Waiting, MediaPolicy.mode(null, 0))
        assertEquals(Mode.Waiting, MediaPolicy.mode(null, MediaPolicy.WAIT_FOR_REQUEST_MS - 1))
        assertEquals(Mode.Single, MediaPolicy.mode(null, MediaPolicy.WAIT_FOR_REQUEST_MS))
    }

    @Test
    fun `a player goes only after a whole quiet spell`() {
        val quiet = QuietSpell(3_000)
        assertFalse(quiet.isOver(present = false, now = 10_000))
        assertFalse(quiet.isOver(present = false, now = 12_999))
        assertTrue(quiet.isOver(present = false, now = 13_000))
        // Back between two tracks: the spell starts over.
        assertFalse(quiet.isOver(present = true, now = 13_500))
        assertFalse(quiet.isOver(present = false, now = 14_000))
        assertFalse(quiet.isOver(present = false, now = 16_999))
        assertTrue(quiet.isOver(present = false, now = 17_000))
    }

    @Test
    fun `the payloads say which app, and only new computers see the flag`() {
        fun state(perApp: Boolean) = FeaturePayloads.mediaState(
            pkg = "a.one", app = "One", title = "T", artist = "", album = "",
            playing = true, positionMs = 0, durationMs = 0, perApp = perApp,
        )
        assertTrue(state(perApp = true).getBoolean("perApp"))
        assertFalse(state(perApp = false).has("perApp"))
        val off = FeaturePayloads.mediaOff("a.one")
        assertEquals("media-off", off.getString("type"))
        assertEquals("a.one", off.getString("pkg"))
    }

    private companion object {
        const val NONE = 0
        const val STOPPED = 1
        const val PAUSED = 2
        const val PLAYING = 3
        const val BUFFERING = 6
        const val ERROR = 7
        const val CONNECTING = 8
        const val SKIPPING_NEXT = 10
    }
}
