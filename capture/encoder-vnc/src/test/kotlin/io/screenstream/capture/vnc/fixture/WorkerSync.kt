package io.screenstream.capture.vnc.fixture

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal object WorkerSync {
    const val TIMEOUT_MS = 10_000L

    fun CountDownLatch.awaitSignal() {
        assertTrue(await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "Missing worker signal")
    }

    fun Thread.awaitExit() {
        join(TIMEOUT_MS)
        assertFalse(isAlive, "Worker did not exit")
    }

    class Barrier {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            check(released.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Barrier was not released" }
        }

        fun awaitEntry() = entered.awaitSignal()
        fun release() = released.countDown()
    }
}
