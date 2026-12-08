package io.screenstream.capture.jpeg.internal.encoding

import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class NativeLibraryLoadCellStateTest {
    // Verification: ENC-02
    @Test
    fun classifiedLoadOutcomesAreSticky() {
        val cases = listOf(
            null to NativeJpegProcess.LibraryLoadStatus.Loaded,
            UnsatisfiedLinkError("missing optional DSO") to NativeJpegProcess.LibraryLoadStatus.CleanUnavailable,
            SecurityException("load denied") to NativeJpegProcess.LibraryLoadStatus.CleanUnavailable,
            IllegalStateException("loader failed") to NativeJpegProcess.LibraryLoadStatus.Poisoned,
        )
        for ((failure, expected) in cases) {
            val label = failure?.javaClass?.simpleName ?: "successful load"
            var loadCalls = 0
            val cell = NativeLibraryLoadCell {
                loadCalls++
                failure?.let { throw it }
            }

            assertSame(expected, cell.resolve(), label)
            assertSame(expected, cell.resolve(), label)
            assertEquals(1, loadCalls, label)
        }
    }

    // Verification: ENC-02
    @Test
    fun concurrentCallersShareOneInitialLoad() {
        val loadEntered = CountDownLatch(1)
        val allowLoadFailure = CountDownLatch(1)
        val loadCalls = AtomicInteger()
        val cell = NativeLibraryLoadCell {
            check(loadCalls.incrementAndGet() == 1) { "Initial load ran more than once" }
            loadEntered.countDown()
            check(allowLoadFailure.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Test did not release the loader" }
            throw UnsatisfiedLinkError("missing optional DSO")
        }
        val firstResult = FutureTask { cell.resolve() }
        val contenderResult = FutureTask { cell.resolve() }
        val first = Thread(firstResult, "NativeJpeg-first-load").apply { isDaemon = true }
        val contender = Thread(contenderResult, "NativeJpeg-competing-load").apply { isDaemon = true }

        try {
            first.start()
            assertTrue(loadEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            contender.start()
            awaitCompetingResolve(cell, first, contender, loadCalls)
            allowLoadFailure.countDown()

            for (result in listOf(firstResult, contenderResult)) {
                assertSame(NativeJpegProcess.LibraryLoadStatus.CleanUnavailable, result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            assertEquals(1, loadCalls.get())
        } finally {
            allowLoadFailure.countDown()
            first.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            contender.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        }
        assertTrue(!first.isAlive && !contender.isAlive, "Both load callers must exit")
    }

    private fun awaitCompetingResolve(
        cell: NativeLibraryLoadCell,
        first: Thread,
        contender: Thread,
        loadCalls: AtomicInteger,
    ) {
        val threads = ManagementFactory.getThreadMXBean()
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        // Establish that the contender reached the occupied loader, even if a duplicate entry violates the gate.
        while (loadCalls.get() == 1) {
            val contenderInfo = threads.getThreadInfo(contender.id)
            val monitor = contenderInfo?.lockInfo
            if ((contenderInfo != null) && (monitor != null) &&
                (contenderInfo.threadState == Thread.State.BLOCKED) &&
                (contenderInfo.lockOwnerId == first.id) &&
                (monitor.className == cell.javaClass.name) &&
                (monitor.identityHashCode == System.identityHashCode(cell))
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
    fun uncontainedLoadErrorsEscapeAndAllowRetry() {
        val failures = listOf(
            DerivedUnsatisfiedLinkError(),
            NoClassDefFoundError("initial load dependency"),
            AssertionError("initial load failed"),
        )
        for (failure in failures) {
            val label = failure.javaClass.simpleName
            var loadCalls = 0
            val cell = NativeLibraryLoadCell {
                if (++loadCalls == 1) throw failure
                throw UnsatisfiedLinkError("missing optional DSO")
            }

            assertSame(failure, assertFailsWith<Throwable> { cell.resolve() }, label)
            assertSame(NativeJpegProcess.LibraryLoadStatus.CleanUnavailable, cell.resolve(), label)
            assertSame(NativeJpegProcess.LibraryLoadStatus.CleanUnavailable, cell.resolve(), label)
            assertEquals(2, loadCalls, label)
        }
    }

    // Verification: ENC-02
    @Test
    fun requireLibraryLoadedChecksPublishedSuccessWithoutLoading() {
        var successfulLoads = 0
        val loaded = NativeLibraryLoadCell { successfulLoads++ }
        assertFailsWith<IllegalStateException> { loaded.requireLibraryLoaded() }
        assertEquals(0, successfulLoads)
        assertSame(NativeJpegProcess.LibraryLoadStatus.Loaded, loaded.resolve())
        loaded.requireLibraryLoaded()
        assertEquals(1, successfulLoads)

        var unavailableLoads = 0
        val unavailable = NativeLibraryLoadCell {
            unavailableLoads++
            throw UnsatisfiedLinkError("missing optional DSO")
        }
        assertSame(NativeJpegProcess.LibraryLoadStatus.CleanUnavailable, unavailable.resolve())
        assertFailsWith<IllegalStateException> { unavailable.requireLibraryLoaded() }
        assertEquals(1, unavailableLoads)
    }

    private companion object {
        private const val TIMEOUT_SECONDS: Long = 5L
    }

    private class DerivedUnsatisfiedLinkError : UnsatisfiedLinkError("derived load failure")
}
