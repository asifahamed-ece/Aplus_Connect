package com.aplusconnect.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Off means off, in the parts that need an Android runtime to execute.
 *
 * LinkGateTest proves the rule; this keeps the service using it. A source-text
 * guard, like NoMainThreadSendTest.
 */
class OffSwitchGuardTest {

    private fun source(path: String): String {
        var dir = File("").absoluteFile
        val full = "src/main/kotlin/com/aplusconnect/companion/$path"
        while (!File(dir, full).exists()) {
            dir = dir.parentFile ?: throw AssertionError("could not find $path")
        }
        return File(dir, full).readText()
    }

    private val service by lazy { source("service/CompanionService.kt") }

    /** From a function's signature to the closing brace at its own indent. */
    private fun body(signature: String): String {
        val start = service.indexOf(signature)
        assertTrue("$signature is missing", start >= 0)
        val lineStart = service.lastIndexOf('\n', start) + 1
        val indent = service.substring(lineStart).takeWhile { it == ' ' }
        return service.substring(start, service.indexOf("\n$indent}\n", start))
    }

    @Test
    fun `dialling, retrying and the status notification go through the gate`() {
        for (function in listOf("private fun connect()", "private fun updateNotification(", "private fun raiseForegroundWith(")) {
            assertTrue("$function acts on a phone that is off", body(function).contains("gate.whileOpen"))
        }
        assertTrue(body("private fun scheduleReconnect()").contains("gate.scheduleRetry"))
        assertEquals(
            "a delayed dial that the gate cannot cancel",
            1,
            Regex("postDelayed\\(").findAll(service.replace("mediaSettled.postDelayed(", "")).count(),
        )
    }

    /** PairingSettingsTest proves which refusals wait; this keeps them waiting. */
    @Test
    fun `a refused pairing is not redialled, and a phone with nothing to offer does not dial`() {
        val dial = body("private fun dial()")
        assertTrue(dial.contains("if (next.redials) scheduleReconnect()"))
        val nothing = dial.indexOf("if (dial == null)")
        assertTrue(nothing in 0 until dial.indexOf("CompanionClient("))
    }

    @Test
    fun `switching off and being destroyed share one teardown that stops everything`() {
        assertTrue(body("private fun goDormant()").contains("shutDown("))
        assertTrue(body("override fun onDestroy()").contains("shutDown("))

        val teardown = body("private fun shutDown(")
        for (step in listOf(
            "gate.close()",
            "stopDeviceInfoTimer()",
            "closeOffMainThread(",
            "stopMirror(",
            "mediaBridge?.stop()",
            "unregisterContentObserver",
            "mediaSettled.removeCallbacks",
        )) {
            assertTrue("the teardown misses $step", teardown.contains(step))
        }
        assertTrue(
            "the gate must shut before anything is taken down behind it",
            teardown.trimStart().substringAfter("{").trimStart().startsWith("if (!gate.close())"),
        )
    }

    @Test
    fun `a service started while off stops instead of staying`() {
        val start = body("override fun onStartCommand(")
        assertTrue(start.contains("if (!gate.isOpen)"))
        assertTrue(start.contains("START_NOT_STICKY"))
    }

    @Test
    fun `no way in starts the service without asking whether it may run`() {
        for (function in listOf(
            "fun start(context: Context)",
            "fun deliverNotification(",
            "fun deliverNotificationRemoved(",
            "fun deliverClipboard(",
            "fun deliverSendFile(",
        )) {
            val text = body(function)
            val check = text.indexOf("blockedReason(context)")
            assertTrue("$function does not check the switch", check >= 0)
            for (action in listOf("startForegroundService", "earlyNotifications", "instance")) {
                val at = text.indexOf(action)
                assertTrue("$function reaches $action before checking", at < 0 || check < at)
            }
        }
        assertTrue(source("clip/ClipboardBridgeReceiver.kt").contains("CompanionService.blockedReason("))
    }
}
