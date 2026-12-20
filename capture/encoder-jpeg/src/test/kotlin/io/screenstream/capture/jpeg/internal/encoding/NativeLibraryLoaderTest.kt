package io.screenstream.capture.jpeg.internal.encoding

import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class NativeLibraryLoaderTest {
    @Test
    fun classifiedResultsAreCachedIncludingFailures() {
        val cases = listOf(
            null to NativeLibraryLoader.Status.Loaded,
            UnsatisfiedLinkError() to NativeLibraryLoader.Status.Unavailable,
            SecurityException() to NativeLibraryLoader.Status.Unavailable,
            IllegalStateException() to NativeLibraryLoader.Status.Failed,
        )
        for ((failure, expected) in cases) {
            val label = failure?.javaClass?.simpleName ?: "successful load"
            var calls = 0
            val loader = NativeLibraryLoader {
                calls++
                failure?.let { throw it }
            }
            assertEquals(expected, loader.loadIfNeeded(), label)
            assertEquals(expected, loader.loadIfNeeded(), label)
            assertEquals(1, calls, label)
        }
    }

    @Test
    fun unclassifiedErrorsEscapeAndAllowAnotherAttempt() {
        for (failure in listOf(DerivedUnsatisfiedLinkError(), NoClassDefFoundError(), AssertionError())) {
            var calls = 0
            val loader = NativeLibraryLoader {
                if (++calls == 1) throw failure
            }
            assertSame(failure, assertFailsWith<Error> { loader.loadIfNeeded() })
            assertEquals(NativeLibraryLoader.Status.Loaded, loader.loadIfNeeded())
            assertEquals(NativeLibraryLoader.Status.Loaded, loader.loadIfNeeded())
            assertEquals(2, calls)
        }
    }

    @Test
    fun concurrentCallersShareOneInitialLoad() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val loader = NativeLibraryLoader {
            calls.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Initial load was never released")
            throw UnsatisfiedLinkError()
        }
        val firstResult = FutureTask { loader.loadIfNeeded() }
        val secondResult = FutureTask { loader.loadIfNeeded() }
        val first = Thread(firstResult, "JPEG-first-load").apply { isDaemon = true }
        val second = Thread(secondResult, "JPEG-competing-load").apply { isDaemon = true }
        try {
            first.start()
            assertTrue(entered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Initial load did not start")
            second.start()
            awaitContention(first, second, calls)
            release.countDown()

            for (result in listOf(firstResult, secondResult)) {
                assertEquals(NativeLibraryLoader.Status.Unavailable, result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            first.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            second.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        }
        assertTrue(!first.isAlive && !second.isAlive, "Both load callers must exit")
    }

    @Suppress("DEPRECATION") // threadId() requires JDK 19. Tests compile against JDK 17.
    private fun awaitContention(first: Thread, second: Thread, calls: AtomicInteger) {
        // Starting the second thread alone could let both calls run sequentially.
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (true) {
            val info = threads.getThreadInfo(second.id)
            if (info?.threadState == Thread.State.BLOCKED && info.lockOwnerId == first.id) return
            assertEquals(1, calls.get(), "Concurrent caller entered the load function")
            assertTrue(second.isAlive && System.nanoTime() - deadline < 0L, "Second caller did not contend for the loader")
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
    }

    private class DerivedUnsatisfiedLinkError : UnsatisfiedLinkError()

    private companion object {
        private const val TIMEOUT_SECONDS = 5L
    }
}
