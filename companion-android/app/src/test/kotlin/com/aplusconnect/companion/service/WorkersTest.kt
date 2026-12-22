package com.aplusconnect.companion.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WorkersTest {

    @Test
    fun `work handed in before a shutdown runs, and work after it is dropped quietly`() {
        val ran = AtomicInteger()
        val worker = quietWorker("test")
        worker.execute { ran.incrementAndGet() }
        worker.shutdown()
        worker.execute { ran.incrementAndGet() }

        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, ran.get())
    }
}
