package com.aplusconnect.companion.service

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * One named background thread that ignores work handed to it after a shutdown.
 *
 * The default is to throw at the caller, and here the caller is a callback of
 * something that is still winding down when the phone is switched off - a media
 * session, a file transfer. That must be a no-op, not a crash.
 */
internal fun quietWorker(name: String): ExecutorService = ThreadPoolExecutor(
    1, 1, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
    { runnable -> Thread(runnable, name).apply { isDaemon = true } },
    ThreadPoolExecutor.DiscardPolicy(),
)
