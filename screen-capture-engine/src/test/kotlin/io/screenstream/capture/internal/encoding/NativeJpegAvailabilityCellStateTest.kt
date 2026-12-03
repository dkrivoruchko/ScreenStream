package io.screenstream.capture.internal.encoding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class NativeJpegAvailabilityCellStateTest {
    // Verification: ENC-02
    @Test
    fun successfulInitialLoadPublishesAvailableOnce() {
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(initialLoad = { loadCalls.incrementAndGet() })

        repeat(2) {
            assertSame(NativeJpegProcess.Availability.Available, cell.resolve())
        }
        assertEquals(1, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun exactUnsatisfiedLinkErrorPublishesCleanUnavailableOnce() {
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                loadCalls.incrementAndGet()
                throw UnsatisfiedLinkError("missing optional DSO")
            },
        )

        repeat(2) {
            assertSame(NativeJpegProcess.Availability.CleanUnavailable, cell.resolve())
        }
        assertEquals(1, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun concurrentCallersShareOneInitialLoad() {
        val loadEntered = CountDownLatch(1)
        val allowLoadFailure = CountDownLatch(1)
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                if (loadCalls.incrementAndGet() != 1) throw AssertionError("Initial load ran more than once")
                loadEntered.countDown()
                allowLoadFailure.await()
                throw UnsatisfiedLinkError("missing optional DSO")
            },
        )
        val firstResult = FutureTask { cell.resolve() }
        val contenderResult = FutureTask { cell.resolve() }
        val first = Thread(firstResult, "NativeJpeg-first-load").apply { isDaemon = true }
        val contender = Thread(contenderResult, "NativeJpeg-competing-load").apply { isDaemon = true }

        try {
            try {
                first.start()
                assertTrue(loadEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                contender.start()
                awaitCompetingResolve(cell, first, contender, loadCalls)
            } finally {
                allowLoadFailure.countDown()
            }

            for (result in listOf(firstResult, contenderResult)) {
                assertSame(
                    NativeJpegProcess.Availability.CleanUnavailable,
                    result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
                )
            }
            assertEquals(1, loadCalls.get())
        } finally {
            first.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            contender.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            check(!first.isAlive && !contender.isAlive) { "Availability callers did not finish" }
        }
    }

    private fun awaitCompetingResolve(
        cell: NativeJpegAvailabilityCell,
        first: Thread,
        contender: Thread,
        loadCalls: AtomicInteger,
    ) {
        val threads = ManagementFactory.getThreadMXBean()
        val cellClassName = cell.javaClass.name
        val cellIdentityHash = System.identityHashCode(cell)
        val firstId = first.id
        val contenderId = contender.id
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        // Observe overlap before releasing the first load. A duplicate load also overlaps and fails the test.
        while (loadCalls.get() == 1) {
            val contenderInfo = threads.getThreadInfo(contenderId)
            val monitor = contenderInfo?.lockInfo
            if (contenderInfo != null && monitor != null &&
                contenderInfo.threadState == Thread.State.BLOCKED &&
                contenderInfo.lockOwnerId == firstId &&
                monitor.className == cellClassName &&
                monitor.identityHashCode == cellIdentityHash
            ) {
                return
            }
            check(contender.isAlive && System.nanoTime() - deadlineNanos < 0L) {
                "Competing resolve did not reach the held initial load"
            }
            Thread.yield()
        }
    }

    // Verification: ENC-02
    @Test
    fun securityExceptionPublishesCleanUnavailableOnce() {
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                loadCalls.incrementAndGet()
                throw SecurityException("load denied")
            },
        )

        repeat(2) {
            assertSame(NativeJpegProcess.Availability.CleanUnavailable, cell.resolve())
        }
        assertEquals(1, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun ordinaryExceptionPublishesPoisonedOnce() {
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                loadCalls.incrementAndGet()
                throw IllegalStateException("loader failed")
            },
        )

        repeat(2) {
            assertSame(NativeJpegProcess.Availability.Poisoned, cell.resolve())
        }
        assertEquals(1, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun unsatisfiedLinkErrorSubclassPropagatesWithoutPublicationAndNextCallRetries() {
        val loadCalls = AtomicInteger()
        val failure = DerivedUnsatisfiedLinkError()
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                if (loadCalls.incrementAndGet() == 1) throw failure
                throw UnsatisfiedLinkError("missing optional DSO")
            },
        )

        assertSame(failure, assertThrows(DerivedUnsatisfiedLinkError::class.java) { cell.resolve() })
        assertSame(NativeJpegProcess.Availability.CleanUnavailable, cell.resolve())
        assertEquals(2, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun siblingLinkageErrorPropagatesWithoutPublicationAndNextCallRetries() {
        val loadCalls = AtomicInteger()
        val failure = NoClassDefFoundError("initial load dependency")
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                if (loadCalls.incrementAndGet() == 1) throw failure
                throw UnsatisfiedLinkError("missing optional DSO")
            },
        )

        assertSame(failure, assertThrows(NoClassDefFoundError::class.java) { cell.resolve() })
        assertSame(NativeJpegProcess.Availability.CleanUnavailable, cell.resolve())
        assertEquals(2, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun nonLinkageErrorPropagatesWithoutPublicationAndNextCallRetries() {
        val loadCalls = AtomicInteger()
        val failure = AssertionError("initial load failed")
        val cell = NativeJpegAvailabilityCell(
            initialLoad = {
                if (loadCalls.incrementAndGet() == 1) throw failure
                throw UnsatisfiedLinkError("missing optional DSO")
            },
        )

        assertSame(failure, assertThrows(AssertionError::class.java) { cell.resolve() })
        assertSame(NativeJpegProcess.Availability.CleanUnavailable, cell.resolve())
        assertEquals(2, loadCalls.get())
    }

    // Verification: ENC-02
    @Test
    fun availabilityGuardDoesNotLoadAndAcceptsPublishedSuccess() {
        val loadCalls = AtomicInteger()
        val cell = NativeJpegAvailabilityCell(initialLoad = { loadCalls.incrementAndGet() })

        assertThrows(IllegalStateException::class.java) { cell.requireAvailable() }
        assertEquals(0, loadCalls.get())
        assertSame(NativeJpegProcess.Availability.Available, cell.resolve())
        cell.requireAvailable()
        assertEquals(1, loadCalls.get())
    }

    private companion object {
        private const val TIMEOUT_SECONDS: Long = 5L
    }

    private class DerivedUnsatisfiedLinkError : UnsatisfiedLinkError("derived load failure")
}
