package com.aplusconnect.companion.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Off means off: nothing dials, retries or notifies once the gate is shut. */
class LinkGateTest {

    private var on = true
    private val queue = ArrayList<Pair<Runnable, Long>>()
    private var dials = 0

    private fun gate() = LinkGate(
        isOn = { on },
        post = { runnable, delay -> queue.add(runnable to delay) },
        unpost = { runnable -> queue.removeAll { it.first === runnable } },
    )

    private fun runQueue() {
        val due = queue.toList()
        queue.clear()
        due.forEach { it.first.run() }
    }

    @Test
    fun `a retry dials once, after its delay`() {
        val gate = gate()
        gate.scheduleRetry(5_000) { dials++ }
        gate.scheduleRetry(5_000) { dials++ }

        assertEquals("one retry at a time", listOf(5_000L), queue.map { it.second })
        runQueue()
        assertEquals(1, dials)

        gate.scheduleRetry(30_000) { dials++ }
        runQueue()
        assertEquals("the next failure can retry again", 2, dials)
    }

    @Test
    fun `closing cancels the waiting retry`() {
        val gate = gate()
        gate.scheduleRetry(5_000) { dials++ }
        assertTrue(gate.close())

        assertTrue("a timer is still pending on a phone that is off", queue.isEmpty())
        assertFalse("already shut", gate.close())
    }

    @Test
    fun `a retry already leaving the queue does not dial after a close`() {
        val gate = gate()
        gate.scheduleRetry(5_000) { dials++ }
        val leaving = queue.single().first
        gate.close()
        leaving.run()
        assertEquals(0, dials)
    }

    @Test
    fun `nothing is planned or run while the switch is off`() {
        val gate = gate()
        gate.scheduleRetry(5_000) { dials++ }
        on = false

        runQueue()
        gate.scheduleRetry(5_000) { dials++ }
        gate.whileOpen { dials++ }

        assertFalse(gate.isOpen)
        assertTrue(queue.isEmpty())
        assertEquals(0, dials)
    }

    @Test
    fun `switching back on does not revive a service that was shut`() {
        val old = gate()
        on = false
        old.close()
        on = true

        old.whileOpen { dials++ }
        old.scheduleRetry(5_000) { dials++ }
        assertTrue(queue.isEmpty())

        gate().whileOpen { dials++ }
        assertEquals("only the new service dials", 1, dials)
    }

    @Test
    fun `cancelling a retry leaves room for the next one`() {
        // Reconnect dials at once; if that fails, a retry must still follow.
        val gate = gate()
        gate.scheduleRetry(30_000) { dials++ }
        gate.cancelRetry()
        gate.scheduleRetry(5_000) { dials++ }
        assertEquals(listOf(5_000L), queue.map { it.second })
    }

    @Test
    fun `closing waits for a callback that is halfway through`() {
        val gate = gate()
        val inside = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())

        val callback = Thread {
            gate.whileOpen {
                inside.countDown()
                finish.await(5, TimeUnit.SECONDS)
                order.add("notified")
            }
        }.apply { start() }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        val off = Thread {
            gate.close()
            order.add("closed")
        }.apply { start() }
        Thread.sleep(100)
        finish.countDown()
        callback.join(5_000)
        off.join(5_000)

        // The other order would put the notification back after it was removed.
        assertEquals(listOf("notified", "closed"), order.toList())
    }

    @Test
    fun `the service runs only when it is on and has a computer`() {
        assertNotNull(serviceBlockedReason(enabled = false, host = "10.0.0.2"))
        assertNotNull(serviceBlockedReason(enabled = true, host = ""))
        assertNull(serviceBlockedReason(enabled = true, host = "10.0.0.2"))
    }
}
