package io.screenstream.mjpeg.http.media

import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.http.media.JpegStore.ImageKind
import io.screenstream.mjpeg.http.newCaptureAttemptId
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class JpegStoreTest {
    @Test
    fun logoIsInstalledOnlyOnceBeforeCapture() {
        withStore { store ->
            assertNull(store.openReader())
            val logo = byteArrayOf(10, 11, 12)
            store.installLogo(logo)
            for (policy in PostStopImage.entries) {
                store.updateFallbackPolicy(policy)
                assertSelection(store, ImageKind.Logo, logo)
            }
            assertFailsWith<IllegalStateException> { store.installLogo(byteArrayOf(99)) }
            assertSelection(store, ImageKind.Logo, logo)
        }
        withStore { store ->
            store.registerCapture(newCaptureAttemptId(), Any())
            assertFailsWith<IllegalStateException> { store.installLogo(byteArrayOf(1)) }
            assertNull(store.openReader())
        }
        withStore { store ->
            store.dispose()
            assertFailsWith<IllegalStateException> { store.installLogo(byteArrayOf(1)) }
            assertNull(store.openReader())
        }
    }

    @Test
    fun captureGenerationDeterminesWhetherTheLastImageIsLive() = withStore { store ->
        val id = newCaptureAttemptId()
        val initial = Any()
        val logo = byteArrayOf(10)
        val real = byteArrayOf(1, 2, 3)
        store.installLogo(logo)
        assertTrue(store.registerCapture(id, initial))
        assertEquals(Status.Starting, store.snapshot().captureStatus)

        fun applyPhase(status: Status, generation: Any?) {
            store.updateCaptureStatus(id, status, generation)
            val snapshot = store.snapshot()
            assertEquals(status, snapshot.captureStatus)
            assertSame(generation, snapshot.captureGeneration)
        }

        for (phase in listOf(Status.WaitingForPermission, Status.Starting)) {
            applyPhase(phase, initial)
            for (policy in PostStopImage.entries) {
                store.updateFallbackPolicy(policy)
                assertSelection(store, ImageKind.Logo, logo)
            }
        }
        applyPhase(Status.Active, initial)
        assertTrue(publish(store, initial, byteArrayOf(5)))
        // A second live frame replaces the bytes without changing the image kind.
        assertFalse(publish(store, initial, real))
        for (phase in listOf(Status.Active, Status.Reconfiguring)) {
            applyPhase(phase, initial)
            for (policy in PostStopImage.entries) {
                store.updateFallbackPolicy(policy)
                assertSelection(store, ImageKind.Live, real)
            }
        }
        applyPhase(Status.Suspended, null)
        assertFallbacks(store, logo, real)
        applyPhase(Status.Reconfiguring, null)
        assertFallbacks(store, logo, real)
        val resumed = Any()
        applyPhase(Status.Active, resumed)
        assertFallbacks(store, logo, real)
        val next = byteArrayOf(4, 5)
        assertTrue(publish(store, resumed, next))
        assertSelection(store, ImageKind.Live, next)
    }

    @Test
    fun terminalPhasesRetainTheImageEvenWhenTheLogoIsSelected() {
        for (phase in listOf(Status.Failed, Status.Stopping, Status.Stopped)) withStore { store ->
            val id = newCaptureAttemptId()
            val generation = Any()
            val logo = byteArrayOf(0)
            val image = byteArrayOf(4, 5, 6)
            store.installLogo(logo)
            store.registerCapture(id, generation)
            publish(store, generation, image)
            store.updateCaptureStatus(id, phase, null)
            assertEquals(phase, store.snapshot().captureStatus)
            assertNull(store.snapshot().captureGeneration)
            assertFallbacks(store, logo, image)
        }
    }

    private fun assertFallbacks(store: JpegStore, logo: ByteArray, retained: ByteArray) {
        store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
        assertSelection(store, ImageKind.Retained, retained)
        store.updateFallbackPolicy(PostStopImage.Placeholder)
        assertSelection(store, ImageKind.Logo, logo)
        store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
        assertSelection(store, ImageKind.Retained, retained)
    }

    @Test
    fun replacementRejectsObsoleteStatusAndCopies() = withStore { store ->
        val old = newCaptureAttemptId()
        val next = newCaptureAttemptId()
        val oldGeneration = Any()
        val nextGeneration = Any()
        store.installLogo(byteArrayOf(10))
        store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
        store.registerCapture(old, oldGeneration)
        publish(store, oldGeneration, byteArrayOf(1, 2))
        store.registerCapture(next, nextGeneration)
        val before = store.snapshot()
        store.updateCaptureStatus(old, Status.Failed, null)
        assertEquals(before, store.snapshot())
        assertEquals(ImageKind.Retained, before.imageKind)
        assertFalse(store.offerJpeg(oldGeneration, 2) { throw AssertionError("Stale copier entered") })
        assertSelected(store, byteArrayOf(1, 2))
        publish(store, nextGeneration, byteArrayOf(3, 4, 5))
        assertSelection(store, ImageKind.Live, byteArrayOf(3, 4, 5))
    }

    @Test
    fun disposalRejectsFurtherReadersAttemptsAndCopies() = withStore { store ->
        val next = newCaptureAttemptId()
        val nextGeneration = Any()
        store.registerCapture(next, nextGeneration)
        store.dispose()
        assertFalse(store.registerCapture(newCaptureAttemptId(), Any()))
        store.updateCaptureStatus(next, Status.Active, nextGeneration)
        store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
        assertEquals(Status.Starting, store.snapshot().captureStatus)
        assertEquals(ImageKind.None, store.snapshot().imageKind)
        assertNull(store.snapshot().captureGeneration)
        assertNull(store.openReader())
        assertFalse(store.offerJpeg(nextGeneration, 1) { throw AssertionError("Disposed copier entered") })
    }

    @Test
    fun failedCopyPreservesThePublishedFrameAndReturnsItsBuffer() = withStore { store ->
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        assertFalse(store.offerJpeg(Any(), 0) { throw AssertionError("Stale copier entered") })
        publish(store, generation, byteArrayOf(1, 2, 3, 4))
        var reserved: ByteArray? = null
        val failure = IllegalStateException("Fixture copy failure")
        withFrame(store) { held ->
            val version = held.publicationVersion
            var copies = 0
            assertSame(
                failure,
                assertFailsWith<IllegalStateException> {
                    store.offerJpeg(generation, 4) {
                        copies++
                        reserved = it
                        it[0] = 99
                        throw failure
                    }
                },
            )
            assertEquals(1, copies)
            assertPayload(byteArrayOf(1, 2, 3, 4), held)
            withFrame(store) { selected -> assertEquals(version, selected.publicationVersion) }
            store.offerJpeg(generation, 3) {
                assertSame(reserved, it)
                byteArrayOf(4, 5, 6).copyInto(it)
            }
            withFrame(store) { selected -> assertEquals(version + 1, selected.publicationVersion) }
        }
        assertSelected(store, byteArrayOf(4, 5, 6))
    }

    private enum class CopyCutoff { NewAttempt, Resume, Stop, Dispose }

    @Test
    fun concurrentCutoffDoesNotWaitForACopyAndRejectsItsResult() {
        for (cutoff in CopyCutoff.entries) {
            withStore { store ->
                val id = newCaptureAttemptId()
                val generation = Any()
                val successor = Any()
                store.registerCapture(id, generation)
                store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
                publish(store, generation, byteArrayOf(1, 2, 3))
                withFrame(store) { held ->
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val executor = Executors.newFixedThreadPool(2)
                    lateinit var discarded: ByteArray
                    try {
                        val publication = executor.submit<Boolean> {
                            store.offerJpeg(generation, 3) {
                                discarded = it
                                entered.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                                byteArrayOf(99, 98, 97).copyInto(it)
                            }
                        }
                        assertTrue(entered.await(5, TimeUnit.SECONDS))
                        executor.submit {
                            assertSelected(store, byteArrayOf(1, 2, 3))
                            store.updateFallbackPolicy(PostStopImage.Placeholder)
                            store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
                            when (cutoff) {
                                CopyCutoff.NewAttempt -> store.registerCapture(newCaptureAttemptId(), successor)
                                CopyCutoff.Resume -> {
                                    store.updateCaptureStatus(id, Status.Suspended, null)
                                    store.updateCaptureStatus(id, Status.Active, successor)
                                }

                                CopyCutoff.Stop -> store.updateCaptureStatus(id, Status.Stopping, null)
                                CopyCutoff.Dispose -> store.dispose()
                            }
                        }.get(5, TimeUnit.SECONDS)
                        release.countDown()
                        assertFalse(publication.get(5, TimeUnit.SECONDS))
                        assertPayload(byteArrayOf(1, 2, 3), held)
                        if (cutoff == CopyCutoff.Dispose) assertNull(store.openReader()) else {
                            assertSelected(store, byteArrayOf(1, 2, 3))
                            withFrame(store) { selected -> assertEquals(held.publicationVersion, selected.publicationVersion) }
                        }
                        if (cutoff != CopyCutoff.Dispose) {
                            if (cutoff == CopyCutoff.Stop) assertTrue(store.registerCapture(newCaptureAttemptId(), successor))
                            store.offerJpeg(successor, 2) {
                                assertSame(discarded, it)
                                byteArrayOf(4, 5).copyInto(it)
                            }
                            withFrame(store) { selected ->
                                assertEquals(held.publicationVersion + 1, selected.publicationVersion)
                                assertPayload(byteArrayOf(4, 5), selected)
                            }
                        }
                    } finally {
                        release.countDown()
                        executor.shutdownNow()
                        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
                    }
                }
            }
        }
    }

    @Test
    fun oneReaderFollowsFallbackEditsAndReplacementWithoutRepublishingRetainedBytes() = withStore { store ->
        val id = newCaptureAttemptId()
        val initial = Any()
        val successor = Any()
        val logo = byteArrayOf(0)
        val first = byteArrayOf(1, 2)
        val next = byteArrayOf(3, 4, 5)
        store.installLogo(logo)
        store.registerCapture(id, initial)
        publish(store, initial, first)
        val reader = checkNotNull(store.openReader())
        fun read(expected: ByteArray, generation: Any?): Long {
            val frame = checkNotNull(reader.acquireFrame())
            try {
                assertPayload(expected, frame)
                assertSame(generation, frame.captureGeneration)
                return frame.publicationVersion
            } finally {
                reader.releaseFrame(frame)
            }
        }
        try {
            val liveVersion = read(first, initial)
            val beforeStop = reader.changeRevision.value
            store.updateCaptureStatus(id, Status.Stopped, null)
            assertTrue(reader.changeRevision.value > beforeStop)
            assertEquals(liveVersion - 1, read(logo, null))
            val beforePolicy = reader.changeRevision.value
            store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
            assertTrue(reader.changeRevision.value > beforePolicy)
            assertEquals(liveVersion, read(first, initial))
            store.registerCapture(newCaptureAttemptId(), successor)
            assertEquals(liveVersion, read(first, initial))
            publish(store, successor, next)
            assertEquals(liveVersion + 1, read(next, successor))
        } finally {
            reader.close()
        }
    }

    @Test
    fun pinnedBytesSurviveReselectionReaderClosureAndDisposal() = withStore { store ->
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        val original = byteArrayOf(1, 2, 3, 4, 5, 6)
        publish(store, generation, original)
        val first = checkNotNull(store.openReader())
        val second = checkNotNull(store.openReader())
        publish(store, generation, byteArrayOf(7, 8, 9))
        val leaseA = checkNotNull(first.acquireFrame())
        val leaseB = checkNotNull(second.acquireFrame())
        try {
            assertEquals(original.size, first.initialByteCount)
            assertPayload(original, leaseA)
            assertPayload(original, leaseB)
            first.close()
            assertNull(first.acquireFrame())
            publish(store, generation, byteArrayOf(10, 11, 12))
            val latest = checkNotNull(second.acquireFrame())
            try {
                assertPayload(byteArrayOf(10, 11, 12), latest)
            } finally {
                second.releaseFrame(latest)
            }
            store.dispose()
            assertPayload(original, leaseA)
            assertPayload(original, leaseB)
            assertNull(first.acquireFrame())
            assertNull(second.acquireFrame())
        } finally {
            first.releaseFrame(leaseA)
            second.releaseFrame(leaseB)
            first.close()
            second.close()
        }
    }

    @Test
    fun oldArrayBecomesReusableOnlyAfterItsLastReaderReleasesIt() = withStore { store ->
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        val original = byteArrayOf(1, 2, 3, 4)
        publish(store, generation, original)
        lateinit var originalBuffer: ByteArray
        val first = checkNotNull(store.openReader())
        var replacement: JpegStore.Reader? = null
        try {
            withFrame(store) { second ->
                originalBuffer = second.bytes
                publish(store, generation, ByteArray(4) { 2 })
                first.close()
                // Keep the replacement out of the single spare slot until the final reuse check.
                replacement = checkNotNull(store.openReader())
                store.offerJpeg(generation, 4) {
                    assertNotSame(second.bytes, it)
                    it.fill(3)
                }
                assertPayload(original, second)
            }
            store.offerJpeg(generation, 4) {
                assertSame(originalBuffer, it)
                it.fill(4)
            }
        } finally {
            first.close()
            replacement?.close()
        }
        assertSelected(store, ByteArray(4) { 4 })
    }

    @Test
    fun closingAnUnclaimedReaderReturnsTheArrayWithoutExtendingTheNextPayload() = withStore { store ->
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        lateinit var original: ByteArray
        store.offerJpeg(generation, 6) {
            original = it
            it.fill(1)
        }
        val reader = checkNotNull(store.openReader())
        publish(store, generation, ByteArray(6) { 2 })
        reader.close()
        reader.close()
        assertEquals(6, reader.initialByteCount)
        assertNull(reader.acquireFrame())
        val prefix = byteArrayOf(3, 4, 5)
        store.offerJpeg(generation, prefix.size) {
            assertSame(original, it)
            prefix.copyInto(it)
        }
        assertSelected(store, prefix)
        publish(store, generation, byteArrayOf(6))
        assertSelected(store, byteArrayOf(6))
    }

    @Test
    fun reuseRequiresCapacityBetweenOneAndTwoPayloads() {
        for (size in listOf(15, 16, 32, 33)) withStore { store ->
            val generation = Any()
            store.registerCapture(newCaptureAttemptId(), generation)
            var original: ByteArray? = null
            store.offerJpeg(generation, 32) {
                assertEquals(32, it.size)
                original = it
                it.fill(1)
            }
            publish(store, generation, byteArrayOf(2))
            store.offerJpeg(generation, size) {
                if (size == 16 || size == 32) assertSame(original, it) else {
                    assertNotSame(original, it)
                    assertEquals(if (size == 33) 37 else 15, it.size)
                }
                it.fill(3, toIndex = size)
            }
            assertSelected(store, ByteArray(size) { 3 })
        }
    }

    @Test
    fun undersizedSpareGrowsByOneEighthAndCanServeTheNextLargerPayload() {
        for ((size, capacity) in listOf(7 to 7, 8 to 9, 15 to 16, 16 to 18)) withStore { store ->
            val generation = Any()
            store.registerCapture(newCaptureAttemptId(), generation)
            publish(store, generation, byteArrayOf(1))
            publish(store, generation, byteArrayOf(2))
            lateinit var grown: ByteArray
            store.offerJpeg(generation, size) {
                assertEquals(capacity, it.size)
                grown = it
                it.fill(3, toIndex = size)
            }
            assertSelected(store, ByteArray(size) { 3 })
            publish(store, generation, byteArrayOf(4))
            store.offerJpeg(generation, capacity) {
                assertSame(grown, it)
                it.fill(5)
            }
            assertSelected(store, ByteArray(capacity) { 5 })
        }
    }

    @Test
    fun invalidSizeRestoresTheReservedBufferWithoutPublishing() {
        for (invalid in listOf(0, -1)) withStore { store ->
            val generation = Any()
            store.registerCapture(newCaptureAttemptId(), generation)
            var original: ByteArray? = null
            store.offerJpeg(generation, 8) {
                original = it
                it.fill(1)
            }
            publish(store, generation, byteArrayOf(2))
            var version = 0L
            withFrame(store) { version = it.publicationVersion }
            assertFailsWith<IllegalArgumentException> {
                store.offerJpeg(generation, invalid) { throw AssertionError("Invalid copier entered") }
            }
            withFrame(store) {
                assertPayload(byteArrayOf(2), it)
                assertEquals(version, it.publicationVersion)
            }
            store.offerJpeg(generation, 4) {
                assertSame(original, it)
                byteArrayOf(3, 4, 5, 6).copyInto(it)
            }
            assertSelected(store, byteArrayOf(3, 4, 5, 6))
        }
    }

    private enum class ReaderChange { Publish, Close, Dispose }
    private enum class ChangePoint { BeforeAcquire, BeforeWait, Waiting }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun readerObservesChangesAroundAcquisitionAndSuspension() = runTest(timeout = 5.seconds) {
        for (change in ReaderChange.entries) {
            for (point in ChangePoint.entries) withStore { store ->
                val id = newCaptureAttemptId()
                val generation = Any()
                store.registerCapture(id, generation)
                publish(store, generation, byteArrayOf(1))
                val reader = checkNotNull(store.openReader())
                reader.releaseFrame(checkNotNull(reader.acquireFrame()))
                // Without a logo, a suspended capture can leave this reader with no selection.
                store.updateCaptureStatus(id, Status.Suspended, null)
                // Isolate the publication wakeup from the earlier status change.
                val successor = Any()
                if (change == ReaderChange.Publish) store.updateCaptureStatus(id, Status.Active, successor)
                val successorBytes = byteArrayOf(7, 8)
                fun applyChange() {
                    when (change) {
                        ReaderChange.Publish -> publish(store, successor, successorBytes)
                        ReaderChange.Close -> reader.close()
                        ReaderChange.Dispose -> store.dispose()
                    }
                }
                try {
                    val revision = reader.changeRevision.value
                    if (point == ChangePoint.BeforeAcquire) applyChange()
                    if (point == ChangePoint.BeforeWait || point == ChangePoint.Waiting) {
                        assertNull(reader.acquireFrame())
                        assertFalse(reader.isClosed)
                        if (point == ChangePoint.BeforeWait) applyChange()
                        val wake = async { reader.changeRevision.first { it != revision } }
                        runCurrent()
                        if (point == ChangePoint.Waiting) {
                            assertFalse(wake.isCompleted)
                            applyChange()
                            runCurrent()
                        }
                        assertTrue(wake.isCompleted, "Missed $change at $point")
                        wake.await()
                    }
                    val frame = reader.acquireFrame()
                    if (change == ReaderChange.Publish) {
                        checkNotNull(frame)
                        try {
                            assertPayload(successorBytes, frame)
                        } finally {
                            reader.releaseFrame(frame)
                        }
                    } else {
                        assertNull(frame)
                        assertTrue(reader.isClosed)
                    }
                } finally {
                    reader.close()
                }
            }
        }
    }

    private fun publish(store: JpegStore, generation: Any, bytes: ByteArray): Boolean =
        store.offerJpeg(generation, bytes.size) { bytes.copyInto(it) }

    private fun assertSelection(store: JpegStore, kind: ImageKind, expected: ByteArray) {
        assertEquals(kind, store.snapshot().imageKind)
        assertSelected(store, expected)
    }

    private fun assertSelected(store: JpegStore, expected: ByteArray) {
        withFrame(store) { frame -> assertPayload(expected, frame) }
    }

    private fun assertPayload(expected: ByteArray, frame: JpegStore.Frame) {
        assertEquals(expected.size, frame.byteCount)
        assertContentEquals(expected, frame.bytes.copyOf(frame.byteCount))
    }

    private inline fun withStore(block: (JpegStore) -> Unit) {
        val store = JpegStore()
        try {
            block(store)
        } finally {
            store.dispose()
        }
    }

    private inline fun withFrame(store: JpegStore, block: (JpegStore.Frame) -> Unit) {
        val reader = checkNotNull(store.openReader())
        try {
            val frame = checkNotNull(reader.acquireFrame())
            try {
                block(frame)
            } finally {
                reader.releaseFrame(frame)
            }
        } finally {
            reader.close()
        }
    }
}
