package com.aplusconnect.companion.net

/**
 * Whether the service may still act, and the one retry it may have waiting.
 *
 * Turning the phone off happens on the main thread, while the connection
 * reports its end from its own thread. "Is it still on?" followed by "then post
 * the notification" is therefore not enough: the switch can move in between,
 * and the notification comes back on a phone that is off. Everything that dials,
 * retries or shows the status runs inside [whileOpen], and [close] waits its
 * turn, so nothing of the kind can happen after it returns.
 *
 * One gate belongs to one service instance and never reopens. Switching the
 * phone back on starts a new service with a gate of its own, so a late callback
 * of the old connection stays shut out.
 *
 * Pure, so this can be tested without a phone.
 */
class LinkGate(
    private val isOn: () -> Boolean,
    private val post: (Runnable, Long) -> Unit,
    private val unpost: (Runnable) -> Unit,
) {
    private var closed = false
    private var retry: Runnable? = null

    /** False once closed, and while the user's switch is off. */
    @get:Synchronized
    val isOpen: Boolean
        get() = !closed && isOn()

    /** Runs [block] unless the gate is shut, holding it open meanwhile. */
    @Synchronized
    fun whileOpen(block: () -> Unit) {
        if (isOpen) block()
    }

    /** Plans one retry. A retry that is already waiting keeps its time. */
    @Synchronized
    fun scheduleRetry(delayMs: Long, action: () -> Unit) {
        if (!isOpen || retry != null) return
        val runnable = object : Runnable {
            override fun run() {
                // It may have been cancelled after it left the queue.
                synchronized(this@LinkGate) {
                    if (retry !== this) return
                    retry = null
                }
                whileOpen(action)
            }
        }
        retry = runnable
        post(runnable, delayMs)
    }

    @Synchronized
    fun cancelRetry() {
        retry?.let(unpost)
        retry = null
    }

    /** Shuts the gate for good. True the first time, false when already shut. */
    @Synchronized
    fun close(): Boolean {
        cancelRetry()
        if (closed) return false
        closed = true
        return true
    }
}

/**
 * Why the service must not run at all, in words for the user, or null when it
 * may: a phone that is switched off, or one with no computer to dial, has no
 * use for a service, a notification or a queue.
 */
fun serviceBlockedReason(enabled: Boolean, host: String): String? = when {
    !enabled -> "Phone connection is off"
    host.isEmpty() -> "No computer is paired"
    else -> null
}
