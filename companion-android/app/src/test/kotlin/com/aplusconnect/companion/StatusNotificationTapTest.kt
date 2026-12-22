package com.aplusconnect.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Tapping the persistent notification opens the app.
 *
 * A notification without a content intent simply ignores the tap, and nothing
 * fails: it shipped that way. A source-text guard, like NoMainThreadSendTest,
 * because a notification cannot be built without an Android runtime.
 */
class StatusNotificationTapTest {

    private val source: String by lazy {
        var dir = File("").absoluteFile
        val path = "src/main/kotlin/com/aplusconnect/companion/service/CompanionService.kt"
        while (!File(dir, path).exists()) {
            dir = dir.parentFile ?: throw AssertionError("could not find CompanionService.kt")
        }
        File(dir, path).readText()
    }

    /** From the function's signature to the closing brace at its own indent. */
    private fun body(signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature is missing", start >= 0)
        return source.substring(start, source.indexOf("\n    }\n", start))
    }

    @Test
    fun `the status notification opens the app in every state`() {
        val build = body("private fun buildNotification(")
        val tap = build.indexOf(".setContentIntent(openAppIntent())")
        assertTrue("the status notification ignores a tap", tap >= 0)
        assertTrue(
            "the tap must not depend on whether the screen is being mirrored",
            tap < build.indexOf("if (withStop)"),
        )
    }

    @Test
    fun `the tap reuses the open app instead of stacking a second one`() {
        val open = body("private fun openAppIntent()")
        assertTrue(open.contains("MainActivity::class.java"))
        for (flag in listOf("NEW_TASK", "CLEAR_TOP", "SINGLE_TOP")) {
            assertTrue("FLAG_ACTIVITY_$flag is missing", open.contains("FLAG_ACTIVITY_$flag"))
        }
        // MainActivity raises the screen-capture dialog for this action.
        assertFalse(open.contains("ACTION_MIRROR"))
    }

    @Test
    fun `no two pending intents share a request code`() {
        val codes = Regex("PendingIntent\\.get(?:Activity|Service)\\(\\s*\\w+,\\s*(\\d+),")
            .findAll(source).map { it.groupValues[1].toInt() }.toList()
        assertEquals("a fixed request code is reused: $codes", codes.distinct(), codes)
        assertTrue("the open-app intent is missing: $codes", codes.size >= 5)
        assertTrue("transfer notifications own the codes from 1000 up", codes.all { it < 1000 })
    }
}
