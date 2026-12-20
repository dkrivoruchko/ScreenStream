package io.screenstream.mjpeg.http.media

import android.os.SystemClock
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.runTestApplication
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.asByteWriteChannel
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.http.CioHttpListener
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo
import io.screenstream.mjpeg.http.HttpDelivery.MediaFormat
import io.screenstream.mjpeg.http.HttpListener
import io.screenstream.mjpeg.http.HttpRequests
import io.screenstream.mjpeg.http.HttpResponseHeaders
import io.screenstream.mjpeg.http.UnstartedHttpListenerFixture
import io.screenstream.mjpeg.http.assertHttpFailure
import io.screenstream.mjpeg.http.readCrlfLine
import io.screenstream.mjpeg.http.readHttpResponseHeaders
import io.screenstream.mjpeg.http.unusedLoopbackPort
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import kotlinx.io.readByteArray
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** Deterministic writer output, storage ownership, timing and request accounting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class JpegResponseTest {
    @Test
    fun revokingTheReaderBeforeHandoffCancelsTheSingleJpeg(): Unit = runBlocking {
        val store = JpegStore().apply { installLogo(byteArrayOf(1, 2, 3, 4)) }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        writer.close()
        try {
            val output = ResponseSink()
            val failure = assertFailsWith<CancellationException> { writeJpegResponse(writer, output.asByteWriteChannel()) }
            assertFalse(failure is TimeoutCancellationException)
            assertContentEquals(byteArrayOf(), output.bytes())
            assertEquals(0L, writer.progress.completedJpegs)
            assertEquals(0L, writer.progress.completedJpegBytes)
        } finally {
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun revokedMultipartReaderReleasesItsPinBeforeHandoffAndWritesNoPart() = runBlocking {
        val store = JpegStore()
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        lateinit var pinned: ByteArray
        store.offerJpeg(generation, 4) {
            pinned = it
            it.fill(1)
        }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        try {
            store.offerJpeg(generation, 1) { it[0] = 2 }
            writer.close()
            store.offerJpeg(generation, 4) {
                assertSame(pinned, it)
                it.fill(3)
            }
            val output = ResponseSink()
            writeJpegResponse(writer, output.flushingChannel())
            assertContentEquals(multipartBytes(emptyList()), output.bytes())
            assertEquals(JpegResponse.Progress(), writer.progress)
        } finally {
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun overlappingWritesContributeOnceInEitherRetirementOrder() = runBlocking {
        val store = JpegStore()
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        val owner = UnstartedHttpListenerFixture()
        val listeners = setOf(owner.listener)
        val images = listOf(byteArrayOf(3, 4, 5), byteArrayOf(7, 8))
        try {
            for (reverse in listOf(false, true)) {
                val requests = HttpRequests()
                val server = Uuid.random()
                val calls = images.map { image ->
                    store.offerJpeg(generation, image.size) { image.copyInto(it) }
                    val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
                    val job = Job()
                    requests.registerMedia(writer, owner.listener, server, "192.0.2.1", 8000, job, 0)
                    writer to job
                }

                fun assertTotals(count: Long, bytes: Long) {
                    val sample = requests.sample(0, generation, listeners)
                    assertEquals(count, sample.completedJpegs)
                    assertEquals(bytes, sample.completedJpegBytes)
                    assertEquals(bytes, sample.clients.single().completedJpegBytes)
                }
                try {
                    calls.forEachIndexed { index, (writer, _) ->
                        val sink = ResponseSink()
                        writeJpegResponse(writer, sink.asByteWriteChannel())
                        assertContentEquals(images[index], sink.bytes())
                        if (index == 0) assertTotals(1, 3) else assertTotals(2, 5)
                    }
                    for ((writer, job) in if (reverse) calls.asReversed() else calls) {
                        job.complete()
                        repeat(2) {
                            requests.retireMedia(writer, 0, listeners)
                            assertTotals(2, 5)
                        }
                    }
                } finally {
                    requests.closeAll()
                    calls.forEach { (_, job) -> job.cancel() }
                }
            }
        } finally {
            store.dispose()
            owner.close()
        }
    }

    @Test
    fun rotationDuringWriteKeepsOldBytesOutOfTheReplacementRow() = runBlocking {
        val image = byteArrayOf(7, 0, 8)
        val store = JpegStore().apply { installLogo(image) }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        val owner = UnstartedHttpListenerFixture()
        val requests = HttpRequests()
        val server = Uuid.random()
        val listeners = setOf(owner.listener)
        val oldJob = Job()
        val newJob = Job()
        requests.registerMedia(writer, owner.listener, server, "192.0.2.1", 8000, oldJob, 0)
        val oldId = requests.sample(0, null, listeners).clients.single().id
        val sink = ResponseSink()
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val buffered = sink.asByteWriteChannel()
        val output = object : ByteWriteChannel by buffered {
            override val autoFlush = true
            override suspend fun flush() {
                if (acquired.complete(Unit)) release.await()
                buffered.flush()
            }
        }
        try {
            coroutineScope {
                val writing = async { writeJpegResponse(writer, output) }
                try {
                    withTimeout(5.seconds) { acquired.await() }
                    assertEquals(0L, writer.progress.completedJpegs)
                    requests.closeMediaReaders()
                    requests.clearEndpointsAndGetWebSocketJobs()
                    val fresh = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
                    requests.registerMedia(fresh, owner.listener, server, "192.0.2.1", 8000, newJob, 1)
                    assertTrue(oldId != requests.sample(1, null, listeners).clients.single().id)
                } finally {
                    release.complete(Unit)
                }
                writing.await()
            }
            assertContentEquals(image, sink.bytes())
            fun assertDetached() {
                val sample = requests.sample(2, null, listeners)
                assertEquals(1L, sample.completedJpegs)
                assertEquals(3L, sample.completedJpegBytes)
                assertEquals(0L, sample.clients.single().completedJpegBytes)
            }
            assertDetached()
            oldJob.complete()
            repeat(2) {
                requests.retireMedia(writer, 2, listeners)
                assertDetached()
            }
        } finally {
            requests.closeAll()
            oldJob.cancel()
            newJob.cancel()
            output.cancel(null)
            store.dispose()
            owner.close()
        }
    }

    private enum class FailurePoint { Payload, Footer, Flush }

    @Test
    fun onlyFailureWithinThePayloadPreventsAccounting() = runBlocking {
        val payload = byteArrayOf(21, 22, 23, 24)
        val prefix = "--screenstream-jpeg\r\nContent-Type: image/jpeg\r\nContent-Length: 4\r\n\r\n".toByteArray()
        val footer = "\r\n--screenstream-jpeg\r\n".toByteArray()
        for (stage in FailurePoint.entries) {
            val store = JpegStore()
            val generation = Any()
            store.registerCapture(newCaptureAttemptId(), generation)
            lateinit var pinned: ByteArray
            store.offerJpeg(generation, payload.size) {
                pinned = it
                payload.copyInto(it)
            }
            val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
            store.offerJpeg(generation, 1) { it[0] = 9 }
            val fault = IOException("Arranged $stage failure")
            val expected = when (stage) {
                FailurePoint.Payload -> prefix + payload.take(2).toByteArray()
                FailurePoint.Footer -> prefix + payload + footer.take(2).toByteArray()
                FailurePoint.Flush -> prefix + payload + footer
            }
            val completed = if (stage == FailurePoint.Payload) 0L else 1L
            fun assertProgress() {
                assertEquals(completed, writer.progress.completedJpegs, stage.name)
                assertEquals(completed * payload.size, writer.progress.completedJpegBytes, stage.name)
            }

            fun assertLeaseReturned() {
                store.offerJpeg(generation, payload.size) {
                    assertSame(pinned, it, stage.name)
                    it.fill(5)
                }
            }

            val sink = ResponseSink(fault, if (stage == FailurePoint.Flush) null else expected.size) {
                assertProgress()
                // Footer and flush failures must see the buffer available before unwinding the write.
                if (stage != FailurePoint.Payload) assertLeaseReturned()
            }
            val channel = if (stage == FailurePoint.Flush) sink.asByteWriteChannel() else sink.flushingChannel()
            try {
                assertHttpFailure(fault, assertFailsWith<IOException>(stage.name) { writeJpegResponse(writer, channel) })
                assertContentEquals(expected, sink.bytes(), stage.name)
                assertProgress()
                if (stage == FailurePoint.Payload) assertLeaseReturned()
            } finally {
                channel.cancel(null)
                writer.close()
                store.dispose()
            }
        }
    }

    @Test
    fun fiveAccumulatedSkipsMarkTheResponseSlowUntilRecovery() = runBlocking {
        val generation = Any()
        val successor = Any()
        val store = JpegStore()
        val attempt = newCaptureAttemptId()
        store.registerCapture(attempt, generation)
        fun publish(range: IntRange, captureGeneration: Any = generation) {
            for (value in range) store.offerJpeg(captureGeneration, 1) { it[0] = value.toByte() }
        }
        publish(1..1)
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        val sink = ResponseSink()
        val buffered = sink.asByteWriteChannel()
        val channel = object : ByteWriteChannel by buffered {
            override suspend fun flush() {
                buffered.flush()
                val progress = writer.progress
                assertEquals(progress.completedJpegs in 4L..5L, progress.isSlow)
                assertSame(if (progress.completedJpegs < 7) generation else successor, progress.observedCaptureGeneration)
                when (progress.completedJpegs) {
                    1L -> publish(2..4) // Two skipped.
                    2L -> publish(5..7) // Four in total.
                    3L -> publish(8..9) // Five in total.
                    4L -> publish(10..12)
                    5L -> publish(13..13) // Consecutive.
                    6L -> {
                        store.updateCaptureStatus(attempt, Status.Suspended, null)
                        store.updateCaptureStatus(attempt, Status.Active, successor)
                        publish(14..20, successor)
                    }

                    7L -> writer.close()
                    else -> throw AssertionError("Unexpected extra part")
                }
            }
        }
        try {
            writeJpegResponse(writer, channel)
            val expected = listOf(1, 4, 7, 9, 12, 13, 20).map { byteArrayOf(it.toByte()) }
            assertContentEquals(multipartBytes(expected), sink.bytes())
            assertEquals(7L, writer.progress.completedJpegBytes)
        } finally {
            channel.cancel(null)
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun onlyCurrentWritersCanMarkASharedClientSlow() = runBlocking {
        var generation = Any()
        val store = JpegStore()
        val attempt = newCaptureAttemptId()
        store.registerCapture(attempt, generation)
        store.updateCaptureStatus(attempt, Status.Active, generation)
        fun publish(value: Int) {
            store.offerJpeg(generation, 1) { it[0] = value.toByte() }
        }
        publish(1)
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        val owner = UnstartedHttpListenerFixture()
        val obsoleteOwner = UnstartedHttpListenerFixture()
        val job = Job()
        val requests = HttpRequests()
        val server = Uuid.random()
        val otherJob = Job()
        val fast = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        requests.registerMedia(writer, owner.listener, server, "192.0.2.1", 8000, job, 0)
        requests.registerMedia(fast, owner.listener, server, "192.0.2.1", 8000, otherJob, 0)
        fun sampledSlow(captureGeneration: Any? = store.snapshot().captureGeneration, listeners: Set<HttpListener> = setOf(owner.listener)): Boolean =
            requests.sample(0, captureGeneration, listeners).clients.single().isSlow

        val sink = ResponseSink()
        val buffered = sink.asByteWriteChannel()
        var completedParts = 0
        var generationBeforeReplacement: Any? = null
        val channel = object : ByteWriteChannel by buffered {
            override suspend fun flush() {
                buffered.flush()
                when (++completedParts) {
                    1 -> repeat(6) { publish(2 + it) } // Five skipped publications.
                    2 -> {
                        assertTrue(writer.progress.isSlow)
                        assertTrue(sampledSlow())
                        assertFalse(sampledSlow(captureGeneration = null))
                        assertFalse(sampledSlow(listeners = setOf(obsoleteOwner.listener)))
                        publish(8)
                    }

                    3 -> {
                        assertFalse(writer.progress.isSlow)
                        assertFalse(sampledSlow())
                        repeat(6) { publish(9 + it) }
                    }

                    4 -> {
                        assertTrue(writer.progress.isSlow)
                        assertTrue(sampledSlow())
                        generationBeforeReplacement = checkNotNull(store.snapshot().captureGeneration)
                        generation = Any()
                        store.updateCaptureStatus(attempt, Status.Suspended, null)
                        store.updateCaptureStatus(attempt, Status.Active, generation)
                        assertTrue(writer.progress.isSlow) // The observation still belongs to the previous source.
                        assertFalse(sampledSlow())
                        writer.close()
                    }

                    else -> throw AssertionError("Unexpected extra part")
                }
            }
        }
        try {
            writeJpegResponse(writer, channel)
            assertContentEquals(multipartBytes(listOf(1, 7, 8, 14).map { byteArrayOf(it.toByte()) }), sink.bytes())
            job.complete()
            requests.retireMedia(writer, 0, setOf(owner.listener))
            // With even its former source supplied, a retired response cannot contribute slow state.
            assertFalse(sampledSlow(captureGeneration = checkNotNull(generationBeforeReplacement)))
        } finally {
            channel.cancel(null)
            writer.close()
            store.dispose()
            job.cancel()
            job.join()
            fast.close()
            otherJob.cancel()
            try {
                owner.close()
            } finally {
                obsoleteOwner.close()
            }
        }
    }

    private enum class RepeatChange { Publish, Close, Cancel }

    @Test(timeout = 15_000)
    fun publicationClosureAndCancellationInterruptTheRepeatWait() {
        for (change in RepeatChange.entries) {
            val store = JpegStore()
            val id = newCaptureAttemptId()
            val generation = Any()
            store.registerCapture(id, generation)
            store.offerJpeg(generation, 2) { byteArrayOf(1, 2).copyInto(it) }
            val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
            val sink = ResponseSink()
            val buffered = sink.asByteWriteChannel()
            var flushes = 0
            val channel = object : ByteWriteChannel by buffered {
                override suspend fun flush() {
                    buffered.flush()
                    if (++flushes == 2) writer.close()
                }
            }
            try {
                withWriterOnTestScheduler(writer, channel) { writing, scheduler ->
                    // The initial write has returned from flush; the unchanged publication now
                    // suspends on its repeat deadline, rather than receiving a change inside flush.
                    assertEquals(1, flushes)
                    assertFalse(writing.isCompleted)
                    val elapsedBeforeChange = SystemClock.elapsedRealtime()
                    val virtualBeforeChange = scheduler.currentTime
                    when (change) {
                        RepeatChange.Publish -> store.offerJpeg(generation, 3) { byteArrayOf(3, 4, 5).copyInto(it) }
                        RepeatChange.Close -> writer.close()
                        RepeatChange.Cancel -> writing.cancel()
                    }
                    scheduler.runCurrent()
                    assertTrue(writing.isCompleted)
                    if (change == RepeatChange.Cancel) assertTrue(writing.isCancelled) else writing.await()
                    assertEquals(elapsedBeforeChange, SystemClock.elapsedRealtime())
                    assertEquals(virtualBeforeChange, scheduler.currentTime)
                }
                val payloads = if (change == RepeatChange.Publish) listOf(byteArrayOf(1, 2), byteArrayOf(3, 4, 5)) else listOf(byteArrayOf(1, 2))
                assertContentEquals(multipartBytes(payloads), sink.bytes())
                assertEquals(payloads.size, flushes)
                assertEquals(payloads.size.toLong(), writer.progress.completedJpegs)
                assertEquals(payloads.sumOf { it.size.toLong() }, writer.progress.completedJpegBytes)
                assertFalse(writer.progress.isSlow)
            } finally {
                channel.cancel(null)
                writer.close()
                store.dispose()
            }
        }
    }

    @Test
    fun partialOutputDuringFinalFlushStillCountsTheWholeJpeg() = runBlocking {
        val image = byteArrayOf(1, 2, 3, 4)
        val store = JpegStore().apply { installLogo(image) }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        val failure = IOException("Buffered output failed")
        val sink = ResponseSink(failure, 2) { assertEquals(JpegResponse.Progress(1, 4), writer.progress) }
        try {
            assertHttpFailure(failure, assertFailsWith<IOException> { writeJpegResponse(writer, sink.asByteWriteChannel()) })
            assertContentEquals(image.copyOf(2), sink.bytes())
            assertEquals(JpegResponse.Progress(1, 4), writer.progress)
        } finally {
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun interruptedPayloadReturnsTheArrayBeforeRetirement() = runBlocking {
        val store = JpegStore()
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        lateinit var initial: ByteArray
        store.offerJpeg(generation, 4) {
            initial = it
            it.fill(42)
        }
        val owner = UnstartedHttpListenerFixture()
        val listeners = setOf(owner.listener)
        val job = Job()
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        val requests = HttpRequests()
        requests.registerMedia(writer, owner.listener, Uuid.random(), "192.0.2.1", 8000, job, 0)
        val failure = IOException("Interrupted JPEG")
        val sink = ResponseSink(failure, 2) {
            assertEquals(JpegResponse.Progress(), writer.progress)
            store.offerJpeg(generation, 1) { it[0] = 7 }
        }
        try {
            assertHttpFailure(failure, assertFailsWith<IOException> { writeJpegResponse(writer, sink.flushingChannel()) })
            assertContentEquals(byteArrayOf(42, 42), sink.bytes())
            store.offerJpeg(generation, 4) {
                assertSame(initial, it)
                it.fill(9)
            }
            job.complete()
            requests.retireMedia(writer, 10, listeners)
            val sample = requests.sample(11, generation, listeners)
            assertEquals(0L, sample.clients.single().completedJpegBytes)
            assertEquals(0L, sample.completedJpegBytes)
            assertEquals(0L, sample.completedJpegs)
        } finally {
            writer.close()
            store.dispose()
            job.cancel()
            owner.close()
        }
    }

    @Test
    fun skippedPublicationsAreObservedBeforeTheSecondPayloadFails() = runBlocking {
        val store = JpegStore()
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        store.offerJpeg(generation, 1) { it[0] = 1 }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        val failure = IOException("Second payload interrupted")
        val firstPart = multipartBytes(listOf(byteArrayOf(1)))
        val expected = firstPart +
                "Content-Type: image/jpeg\r\nContent-Length: 4\r\n\r\n".toByteArray(Charsets.US_ASCII) + byteArrayOf(7, 7, 7)
        val progress = JpegResponse.Progress(1, 1, isSlow = true, observedCaptureGeneration = generation)
        val sink = ResponseSink(failure, expected.size) { assertEquals(progress, writer.progress) }
        val buffered = sink.asByteWriteChannel()
        var published = false
        val channel = object : ByteWriteChannel by buffered {
            override val autoFlush = true
            override suspend fun flush() {
                buffered.flush()
                // The first automatic flush only carries the opening delimiter.
                if (!published && sink.bytes().size == firstPart.size) {
                    published = true
                    repeat(6) { index -> store.offerJpeg(generation, 4) { it.fill((index + 2).toByte()) } }
                }
            }
        }
        try {
            assertHttpFailure(failure, assertFailsWith<IOException> { writeJpegResponse(writer, channel) })
            assertTrue(published)
            assertContentEquals(expected, sink.bytes())
            assertEquals(progress, writer.progress)
        } finally {
            writer.close()
            store.dispose()
        }
    }

    private enum class EmptySelectionChange { BeforeAcquire, Publish, Close, Dispose, Cancel }

    @Test(timeout = 15_000)
    fun writerResumesOrEndsWhenNoImageIsSelected() {
        for (change in EmptySelectionChange.entries) {
            val store = JpegStore()
            val id = newCaptureAttemptId()
            val generation = Any()
            val successor = Any()
            store.registerCapture(id, generation)
            store.offerJpeg(generation, 1) { it[0] = 1 }
            val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
            val sink = ResponseSink()
            val buffered = sink.asByteWriteChannel()
            var flushes = 0
            fun publishSuccessor() {
                store.updateCaptureStatus(id, Status.Active, successor)
                store.offerJpeg(successor, 2) { byteArrayOf(7, 8).copyInto(it) }
            }

            val output = object : ByteWriteChannel by buffered {
                override suspend fun flush() {
                    buffered.flush()
                    flushes++
                    if (flushes == 1) {
                        store.updateCaptureStatus(id, Status.Suspended, null)
                        assertEquals(JpegStore.ImageKind.None, store.snapshot().imageKind)
                        if (change == EmptySelectionChange.BeforeAcquire) publishSuccessor()
                    } else if (flushes == 2) writer.close() else throw AssertionError("Unexpected part")
                }
            }
            try {
                withWriterOnTestScheduler(writer, output) { writing, scheduler ->
                    assertEquals(if (change == EmptySelectionChange.BeforeAcquire) 2 else 1, flushes)
                    if (change != EmptySelectionChange.BeforeAcquire) {
                        assertFalse(writing.isCompleted)
                        assertEquals(1L, writer.progress.completedJpegs)
                        assertEquals(JpegStore.ImageKind.None, store.snapshot().imageKind)
                        when (change) {
                            EmptySelectionChange.BeforeAcquire -> error("Already published")
                            EmptySelectionChange.Publish -> publishSuccessor()
                            EmptySelectionChange.Close -> writer.close()
                            EmptySelectionChange.Dispose -> store.dispose()
                            EmptySelectionChange.Cancel -> writing.cancel()
                        }
                        scheduler.runCurrent()
                    }
                    assertTrue(writing.isCompleted, change.name)
                    if (change == EmptySelectionChange.Cancel) assertTrue(writing.isCancelled) else writing.await()
                }
                val payloads = if (change == EmptySelectionChange.Publish || change == EmptySelectionChange.BeforeAcquire) {
                    listOf(byteArrayOf(1), byteArrayOf(7, 8))
                } else listOf(byteArrayOf(1))
                assertContentEquals(multipartBytes(payloads), sink.bytes())
                assertEquals(payloads.size.toLong(), writer.progress.completedJpegs)
            } finally {
                output.cancel(null)
                writer.close()
                store.dispose()
            }
        }
    }

    private enum class PartChange { Headers, Payload, CloseAfterAcquisition }

    @Test
    fun acquiredImageSurvivesNewPublicationsAndReaderCutoff() = runBlocking {
        for (stage in PartChange.entries) {
            val store = JpegStore()
            val generation = Any()
            val id = newCaptureAttemptId()
            store.registerCapture(id, generation)
            val pinned = byteArrayOf(1, 0, 13, 10, 4, 5)
            val newer = byteArrayOf(7, 0, 8)
            lateinit var original: ByteArray
            store.offerJpeg(generation, pinned.size) {
                original = it
                pinned.copyInto(it)
            }
            val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
            store.offerJpeg(generation, newer.size) { it.fill(6) }
            val received = ByteArrayOutputStream()
            val images = if (stage == PartChange.CloseAfterAcquisition) listOf(pinned) else listOf(pinned, newer)
            val expected = multipartBytes(images)
            val headerLength = multipartBytes(listOf(pinned)).size - pinned.size - "\r\n--screenstream-jpeg\r\n".length
            val changeAt = if (stage == PartChange.Payload) headerLength + pinned.size / 2 else headerLength - 5
            var changed = false
            val sink = object : RawSink {
                override fun write(source: Buffer, byteCount: Long) {
                    var remaining = byteCount
                    if (!changed) {
                        val beforeChange = minOf(remaining, (changeAt - received.size()).toLong())
                        received.write(source.readByteArray(beforeChange.toInt()))
                        remaining -= beforeChange
                        if (received.size() == changeAt) {
                            changed = true
                            if (stage == PartChange.CloseAfterAcquisition) writer.close()
                            // Some bytes may already be buffered. Check array ownership as well as output.
                            store.offerJpeg(generation, newer.size) {
                                assertNotSame(original, it)
                                it.fill(9)
                            }
                            store.offerJpeg(generation, newer.size) {
                                assertNotSame(original, it)
                                newer.copyInto(it)
                            }
                        }
                    }
                    received.write(source.readByteArray(remaining.toInt()))
                    if (received.size() == expected.size) writer.close()
                }

                override fun flush() = Unit
                override fun close() = Unit
            }
            val output = sink.flushingChannel()
            try {
                writeJpegResponse(writer, output)
                assertTrue(changed)
                assertContentEquals(expected, received.toByteArray())
                assertEquals(images.size.toLong(), writer.progress.completedJpegs)
                assertEquals(images.sumOf { it.size.toLong() }, writer.progress.completedJpegBytes)
            } finally {
                output.cancel(null)
                writer.close()
                store.dispose()
            }
        }
    }

    @Test(timeout = 15_000)
    fun cancellingAnAcquiredWriteReturnsItsBufferWithoutProgress() {
        for (format in MediaFormat.entries) cancelDuringPayload(format)
    }

    private fun cancelDuringPayload(format: MediaFormat) {
        val store = JpegStore()
        val generation = Any()
        store.registerCapture(newCaptureAttemptId(), generation)
        lateinit var original: ByteArray
        store.offerJpeg(generation, 4) {
            original = it
            it.fill(1)
        }
        val writer = JpegResponse(checkNotNull(store.openReader()), format)
        val entered = CompletableDeferred<Unit>()
        val sink = ResponseSink()
        val buffered = sink.asByteWriteChannel()
        val prefix = when (format) {
            MediaFormat.Jpeg -> byteArrayOf()
            MediaFormat.Mjpeg -> "--screenstream-jpeg\r\nContent-Type: image/jpeg\r\nContent-Length: 4\r\n\r\n".toByteArray()
        }
        val output = object : ByteWriteChannel by buffered {
            override val autoFlush = true
            override suspend fun flush() {
                buffered.flush()
                if (sink.bytes().size <= prefix.size) return
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            withWriterOnTestScheduler(writer, output) { writing, scheduler ->
                assertTrue(entered.isCompleted)
                assertFalse(writing.isCompleted)
                assertContentEquals(prefix + byteArrayOf(1, 1, 1, 1), sink.bytes())
                store.offerJpeg(generation, 1) { it[0] = 2 }
                writing.cancel()
                scheduler.runCurrent()
                assertTrue(writing.isCompleted && writing.isCancelled)
                store.offerJpeg(generation, 4) {
                    assertSame(original, it)
                    it.fill(3)
                }
                val observed = if (format == MediaFormat.Mjpeg) generation else null
                assertEquals(JpegResponse.Progress(observedCaptureGeneration = observed), writer.progress)
            }
        } finally {
            output.cancel(null)
            writer.close()
            store.dispose()
        }
    }

    @Test(timeout = 15_000)
    fun unchangedSelectionRepeatsOneSecondAfterFlush() {
        val store = JpegStore().apply { installLogo(byteArrayOf(5, 6)) }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        val owner = UnstartedHttpListenerFixture()
        val requests = HttpRequests()
        val job = Job()
        requests.registerMedia(writer, owner.listener, Uuid.random(), "192.0.2.1", 8000, job, 0)
        val sink = ResponseSink()
        val buffered = sink.asByteWriteChannel()
        var flushes = 0
        val output = object : ByteWriteChannel by buffered {
            override suspend fun flush() {
                buffered.flush()
                // A slow flush must not consume any of the following repeat interval.
                if (++flushes == 1) ShadowSystemClock.advanceBy(200, TimeUnit.MILLISECONDS)
                else writer.close()
            }
        }
        try {
            withWriterOnTestScheduler(writer, output) { writing, scheduler ->
                assertEquals(1, flushes)
                store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
                scheduler.runCurrent()
                assertEquals(1, flushes)
                ShadowSystemClock.advanceBy(999, TimeUnit.MILLISECONDS)
                scheduler.advanceTimeBy(999.milliseconds)
                scheduler.runCurrent()
                store.updateFallbackPolicy(PostStopImage.Placeholder)
                scheduler.runCurrent()
                assertEquals(1, flushes)
                assertFalse(writing.isCompleted)
                ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
                scheduler.advanceTimeBy(1.milliseconds)
                scheduler.runCurrent()
                assertTrue(writing.isCompleted)
                writing.await()
                val sample = requests.sample(1_000, null, setOf(owner.listener))
                assertEquals(2L, sample.completedJpegs)
                assertEquals(4L, sample.completedJpegBytes)
                assertEquals(4L, sample.clients.single().completedJpegBytes)
            }
            assertEquals(2, flushes)
            assertEquals(2L, writer.progress.completedJpegs)
            assertEquals(4L, writer.progress.completedJpegBytes)
            assertFalse(writer.progress.isSlow)
            assertNull(writer.progress.observedCaptureGeneration)
            assertContentEquals(multipartBytes(listOf(byteArrayOf(5, 6), byteArrayOf(5, 6))), sink.bytes())
        } finally {
            output.cancel(null)
            writer.close()
            store.dispose()
            job.cancel()
            runBlocking { owner.close() }
        }
    }

    @Test(timeout = 15_000)
    fun logoAndRetainedRepeatsKeepTheSlowObservationUntilGenerationChanges() {
        val store = JpegStore()
        val id = newCaptureAttemptId()
        val generation = Any()
        val successor = Any()
        store.installLogo(byteArrayOf(0))
        store.updateFallbackPolicy(PostStopImage.Placeholder)
        store.registerCapture(id, generation)
        store.offerJpeg(generation, 1) { it[0] = 1 }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Mjpeg)
        val sink = ResponseSink()
        val buffered = sink.asByteWriteChannel()
        var flushes = 0
        val output = object : ByteWriteChannel by buffered {
            override suspend fun flush() {
                buffered.flush()
                when (++flushes) {
                    1 -> repeat(6) { value -> store.offerJpeg(generation, 1) { it[0] = (value + 2).toByte() } }
                    2 -> {
                        assertTrue(writer.progress.isSlow)
                        store.updateCaptureStatus(id, Status.Suspended, null)
                    }

                    3 -> {
                        assertTrue(writer.progress.isSlow)
                        assertSame(generation, writer.progress.observedCaptureGeneration)
                        store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
                    }

                    4 -> {
                        assertTrue(writer.progress.isSlow)
                        assertSame(generation, writer.progress.observedCaptureGeneration)
                    }

                    5 -> {
                        assertTrue(writer.progress.isSlow)
                        assertSame(generation, writer.progress.observedCaptureGeneration)
                        store.updateCaptureStatus(id, Status.Active, successor)
                        store.offerJpeg(successor, 1) { it[0] = 9 }
                        store.updateCaptureStatus(id, Status.Suspended, null)
                    }

                    6 -> {
                        assertFalse(writer.progress.isSlow)
                        assertSame(successor, writer.progress.observedCaptureGeneration)
                        assertEquals(JpegStore.ImageKind.Retained, store.snapshot().imageKind)
                        writer.close()
                    }

                    else -> throw AssertionError("Unexpected part")
                }
            }
        }
        try {
            withWriterOnTestScheduler(writer, output) { writing, scheduler ->
                assertEquals(4, flushes)
                assertTrue(writer.progress.isSlow)
                ShadowSystemClock.advanceBy(1_000, TimeUnit.MILLISECONDS)
                scheduler.advanceTimeBy(1_000.milliseconds)
                scheduler.runCurrent()
                assertTrue(writing.isCompleted)
                writing.await()
            }
            assertContentEquals(multipartBytes(listOf(1, 7, 0, 7, 7, 9).map { byteArrayOf(it.toByte()) }), sink.bytes())
            assertEquals(6L, writer.progress.completedJpegs)
            assertEquals(6L, writer.progress.completedJpegBytes)
        } finally {
            output.cancel(null)
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun failureBeforeWritingReleasesTheInitialLeaseWhileTheCallIsOpen() = runBlocking {
        val store = JpegStore()
        val generation = Any()
        val id = newCaptureAttemptId()
        store.registerCapture(id, generation)
        var initialStorage: ByteArray? = null
        store.offerJpeg(generation, 8) {
            initialStorage = it
            it.fill(1)
        }
        val reader = checkNotNull(store.openReader())
        val writer = JpegResponse(reader, MediaFormat.Jpeg)
        store.offerJpeg(generation, 1) { it[0] = 2 }
        val revisionBeforeFailure = reader.changeRevision.value
        val owner = UnstartedHttpListenerFixture()
        val requests = HttpRequests()
        val gate = Any()
        val returned = CompletableDeferred<Throwable>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val failure = IOException("Engine failed before body invocation")
        try {
            testApplication {
                application {
                    sendPipeline.intercept(ApplicationSendPipeline.After) {
                        if (subject is OutgoingContent.WriteChannelContent) throw failure
                    }
                    routing {
                        get("/jpeg") {
                            val job = checkNotNull(call.coroutineContext[Job])
                            synchronized(gate) {
                                requests.registerMedia(writer, owner.listener, Uuid.random(), "192.0.2.1", 8000, job, 0)
                            }
                            job.invokeOnCompletion {
                                synchronized(gate) { requests.retireMedia(writer, 10_000, setOf(owner.listener)) }
                                completed.complete(Unit)
                            }
                            try {
                                writer.respond(call)
                                throw AssertionError("Arranged send failure was not observed")
                            } catch (cause: Throwable) {
                                returned.complete(cause)
                            }
                            release.await()
                            call.respond(HttpStatusCode.NoContent)
                        }
                    }
                }
                coroutineScope {
                    val response = async { client.get("/jpeg") }
                    try {
                        assertHttpFailure(failure, withTimeout(5.seconds) { returned.await() })
                        assertFalse(completed.isCompleted)
                        assertNull(reader.acquireFrame())
                        assertEquals(revisionBeforeFailure, reader.changeRevision.value, "Finishing a writer woke other readers")
                        store.offerJpeg(generation, 8) {
                            assertSame(initialStorage, it)
                            it.fill(3)
                        }
                        val active = synchronized(gate) { requests.sample(10_000, generation, setOf(owner.listener)) }
                        assertEquals(ClientInfo.State.Active, active.clients.single().state)
                        assertEquals(0L, active.completedJpegs)
                    } finally {
                        release.complete(Unit)
                    }
                    response.await()
                    withTimeout(5.seconds) { completed.await() }
                    val retired = synchronized(gate) { requests.sample(12_000, generation, setOf(owner.listener)) }
                    assertEquals(ClientInfo.State.Disconnected, retired.clients.single().state)
                    assertEquals(0L, retired.completedJpegBytes)
                }
            }
        } finally {
            release.complete(Unit)
            writer.close()
            store.dispose()
            owner.close()
        }
    }

    private fun withWriterOnTestScheduler(
        writer: JpegResponse,
        output: ByteWriteChannel,
        assertions: suspend CoroutineScope.(Deferred<Unit>, TestCoroutineScheduler) -> Unit,
    ): Unit = runBlocking {
        check(currentCoroutineContext()[TestCoroutineScheduler] == null)
        withResponseBody(writer) { content ->
            val scheduler = TestCoroutineScheduler()
            val writing = async(StandardTestDispatcher(scheduler) + scheduler, start = CoroutineStart.UNDISPATCHED) {
                content.writeTo(output)
            }
            try {
                assertions(writing, scheduler)
            } finally {
                writer.close()
                writing.cancel()
                scheduler.runCurrent()
                withContext(NonCancellable + Dispatchers.Default) {
                    withTimeout(5.seconds) { writing.join() }
                }
            }
        }
    }

    private fun multipartBytes(payloads: List<ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        write("--screenstream-jpeg\r\n".toByteArray(Charsets.US_ASCII))
        for (payload in payloads) {
            write("Content-Type: image/jpeg\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            write(payload)
            write("\r\n--screenstream-jpeg\r\n".toByteArray(Charsets.US_ASCII))
        }
    }.toByteArray()
}

internal suspend fun writeJpegResponse(writer: JpegResponse, output: ByteWriteChannel) {
    var result: Result<Unit>? = null
    try {
        withResponseBody(writer) { content ->
            // Keep the exact write failure separate from transport and test timeout failures.
            result = runCatching { content.writeTo(output) }
        }
        checkNotNull(result).getOrThrow()
    } finally {
        output.cancel(null)
    }
}

/** Keep respond alive until the controlled write completes, even if the body fails. */
private suspend fun withResponseBody(
    writer: JpegResponse,
    block: suspend CoroutineScope.(OutgoingContent.WriteChannelContent) -> Unit,
) {
    runTestApplication {
        val ready = CompletableDeferred<OutgoingContent.WriteChannelContent>()
        val written = CompletableDeferred<Unit>()
        application {
            sendPipeline.intercept(ApplicationSendPipeline.After) {
                val content = subject
                if (content is OutgoingContent.WriteChannelContent) {
                    check(ready.complete(content)) { "Response body handed off twice" }
                    written.await()
                    proceedWith(object : OutgoingContent.NoContent() {
                        override val status = HttpStatusCode.NoContent
                    })
                }
            }
            routing { get("/jpeg") { writer.respond(call) } }
        }
        coroutineScope {
            val response = async { client.get("/jpeg") }
            try {
                withTimeout(5.seconds) { block(ready.await()) }
            } finally {
                written.complete(Unit)
            }
            assertEquals(HttpStatusCode.NoContent, withTimeout(5.seconds) { response.await() }.status)
        }
    }
}

private class ResponseSink(
    private val fault: IOException? = null,
    private val failAt: Int? = null,
    private val onFailure: () -> Unit = {},
) : RawSink {
    private val received = ByteArrayOutputStream()
    fun bytes(): ByteArray = received.toByteArray()

    override fun write(source: Buffer, byteCount: Long) {
        val count = minOf(byteCount.toInt(), failAt?.minus(received.size()) ?: Int.MAX_VALUE)
        received.write(source.readByteArray(count))
        if (received.size() == failAt) fail()
    }

    override fun flush() {
        if (fault != null && failAt == null) fail()
    }

    private fun fail(): Nothing {
        onFailure()
        throw checkNotNull(fault)
    }

    override fun close() = Unit
}

private fun RawSink.flushingChannel(): ByteWriteChannel = object : ByteWriteChannel by asByteWriteChannel() {
    override val autoFlush = true
}

private fun newCaptureAttemptId() = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("MJPEG")))

/** Physical CIO handoff and wire termination, independent of deterministic writer interception. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class JpegResponseCioTest {
    @Test
    fun jpegSendsOnlyThePinnedPrefixAndEndsAtItsDeclaredLength() = runBlocking {
        val store = JpegStore()
        val attempt = newCaptureAttemptId()
        store.installLogo(byteArrayOf(1))
        val generation = Any()
        store.registerCapture(attempt, generation)
        store.updateCaptureStatus(attempt, Status.Active, generation)
        store.offerJpeg(generation, 16) { it.fill(0x55.toByte()) }
        store.offerJpeg(generation, 16) { it.fill(0x66.toByte()) }
        val expected = byteArrayOf(0x7f, 0, 1, 2, 3, 4, 5, 6)
        store.offerJpeg(generation, expected.size) {
            assertTrue(it.size > expected.size)
            expected.copyInto(it)
        }
        val reader = checkNotNull(store.openReader())
        val writer = JpegResponse(reader, MediaFormat.Jpeg)
        val latest = byteArrayOf(9, 10)
        store.offerJpeg(generation, latest.size) { latest.copyInto(it) }
        try {
            val response = receiveFromCio(writer, maximumBodyBytes = expected.size)
            assertEquals(200, response.status)
            assertEquals("image/jpeg", response.headers["content-type"])
            assertEquals(expected.size.toString(), response.headers["content-length"])
            assertContentEquals(expected, response.body)
            assertEquals(1L, writer.progress.completedJpegs)
            assertEquals(expected.size.toLong(), writer.progress.completedJpegBytes)
            assertFalse(writer.progress.isSlow)
            assertNull(writer.progress.observedCaptureGeneration)
            assertNull(reader.acquireFrame())
        } finally {
            writer.close()
            store.dispose()
        }
    }

    @Test
    fun revocationAfterHeadersEndsTheConnectionBeforeTheJpegBody() = runBlocking {
        val store = JpegStore().apply { installLogo(byteArrayOf(1, 2, 3, 4)) }
        val writer = JpegResponse(checkNotNull(store.openReader()), MediaFormat.Jpeg)
        try {
            val response = receiveFromCio(
                writer,
                maximumBodyBytes = 0,
                closeConnection = false,
                revokeAfterHeaders = true,
            )
            assertEquals(200, response.status)
            assertEquals("4", response.headers["content-length"])
            assertContentEquals(byteArrayOf(), response.body)
            assertEquals(0L, writer.progress.completedJpegs)
            assertEquals(0L, writer.progress.completedJpegBytes)
        } finally {
            writer.close()
            store.dispose()
        }
    }

    private suspend fun receiveFromCio(
        writer: JpegResponse,
        maximumBodyBytes: Int,
        closeConnection: Boolean = true,
        revokeAfterHeaders: Boolean = false,
    ): WireResponse = withContext(Dispatchers.IO) {
        val port = unusedLoopbackPort()
        val parent = Job()
        val writerEntered = CompletableDeferred<Unit>()
        val allowWrite = CompletableDeferred<Unit>()
        val listener = CioHttpListener(parent, "127.0.0.1", port) {
            if (revokeAfterHeaders) {
                sendPipeline.intercept(ApplicationSendPipeline.After) {
                    val content = subject
                    if (content is OutgoingContent.WriteChannelContent) {
                        proceedWith(object : OutgoingContent.WriteChannelContent() {
                            override val contentType = content.contentType
                            override val contentLength = content.contentLength
                            override val status = content.status
                            override val headers = content.headers

                            override suspend fun writeTo(channel: ByteWriteChannel) {
                                writerEntered.complete(Unit)
                                withTimeout(15.seconds) { allowWrite.await() }
                                content.writeTo(channel)
                            }
                        })
                    }
                }
            }
            routing { get("/jpeg") { writer.respond(call) } }
        }
        try {
            withTimeout(15.seconds) { listener.startListening() }
            Socket().use { socket ->
                socket.soTimeout = 15_000
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 15_000)
                socket.getOutputStream().apply {
                    val connectionHeader = if (closeConnection) "Connection: close\r\n" else ""
                    write("GET /jpeg HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n$connectionHeader\r\n".toByteArray(Charsets.US_ASCII))
                    flush()
                }
                // Read actual bytes to EOF, including connection termination after a revoked response.
                readResponse(
                    input = socket.getInputStream().buffered(),
                    maximumBodyBytes = maximumBodyBytes,
                    setReadTimeout = { socket.soTimeout = it },
                ) {
                    if (revokeAfterHeaders) {
                        withTimeout(5.seconds) { writerEntered.await() }
                        writer.close()
                        allowWrite.complete(Unit)
                    }
                }
            }
        } finally {
            allowWrite.complete(Unit)
            withContext(NonCancellable) {
                try {
                    withTimeout(15.seconds) { listener.stopAndAwaitCleanup() }
                } finally {
                    parent.cancel()
                    withTimeout(15.seconds) { parent.join() }
                }
            }
        }
    }
}

/** One host-time budget includes status, headers and the EOF needed by the cutoff history. */
private suspend fun readResponse(
    input: InputStream,
    setReadTimeout: (Int) -> Unit,
    clock: TimeSource = TimeSource.Monotonic,
    maximumBodyBytes: Int,
    timeout: Duration = 15.seconds,
    onHeadersRead: suspend () -> Unit = {},
): WireResponse {
    require(maximumBodyBytes in 0 until Int.MAX_VALUE)
    val deadline = clock.markNow() + timeout
    fun beforeRead() {
        val remaining = -deadline.elapsedNow()
        if (remaining <= Duration.ZERO) throw SocketTimeoutException("Overall CIO response read deadline expired")
        setReadTimeout(minOf(15.seconds, remaining).inWholeMilliseconds.coerceAtLeast(1).toInt())
    }

    fun afterRead() {
        if (deadline.hasPassedNow()) throw SocketTimeoutException("Overall CIO response read deadline expired")
    }

    val bounded = object : InputStream() {
        override fun read(): Int {
            beforeRead()
            val value = input.read()
            afterRead()
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            beforeRead()
            val count = input.read(bytes, offset, length)
            afterRead()
            return count
        }
    }
    val status = readCrlfLine(bounded).split(' ')[1].toInt()
    val headers = readHttpResponseHeaders { readCrlfLine(bounded) }
    onHeadersRead()
    val body = bounded.readNBytes(maximumBodyBytes + 1)
    check(body.size <= maximumBodyBytes) { "CIO response exceeded $maximumBodyBytes body bytes" }
    return WireResponse(status, headers, body)
}

private class WireResponse(val status: Int, val headers: HttpResponseHeaders, val body: ByteArray)

internal class JpegResponseReaderTest {
    @Test
    fun excessByteIsRejectedBeforeWaitingForEof(): Unit = runBlocking {
        val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nXY".toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length > 0 && available() == 0) throw AssertionError("Waited for EOF after exceeding the cap")
                return super.read(bytes, offset, length)
            }
        }
        assertFailsWith<IllegalStateException> {
            readResponse(input, setReadTimeout = {}, maximumBodyBytes = 1)
        }
        assertEquals(0, input.available())
    }

    @Test
    fun socketTimeoutWhileWaitingForEofIsPropagated(): Unit = runBlocking {
        val failure = SocketTimeoutException("Waiting for response EOF")
        val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw failure
        }
        val thrown = assertFailsWith<SocketTimeoutException> {
            readResponse(input, setReadTimeout = {}, maximumBodyBytes = 0)
        }
        assertSame(failure, thrown)
    }

    @Test
    fun progressingHeadersAndBodyShareOneReadDeadline(): Unit = runBlocking {
        for (duringHeaders in listOf(true, false)) {
            val clock = TestTimeSource()
            val budgets = mutableListOf<Int>()
            var headersRead = false
            var bodyReads = 0
            // The third body read returns EOF exactly at the deadline. No later read can catch an overrun.
            val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nX: y\r\n\r\nab".toByteArray()) {
                override fun read(): Int {
                    if (duringHeaders) clock += 1.milliseconds
                    return super.read()
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    bodyReads++
                    clock += 2.milliseconds
                    return super.read(bytes, offset, minOf(length, 1))
                }
            }
            assertFailsWith<SocketTimeoutException> {
                readResponse(
                    input,
                    setReadTimeout = { budgets += it },
                    clock = clock,
                    maximumBodyBytes = 2,
                    timeout = if (duringHeaders) 20.milliseconds else 8.milliseconds,
                ) {
                    headersRead = true
                    clock += 2.milliseconds
                }
            }
            assertEquals(!duringHeaders, headersRead)
            assertEquals(if (duringHeaders) 0 else 3, bodyReads)
            assertTrue(budgets.all { it > 0 })
            assertTrue(budgets.last() < budgets.first())
        }
    }
}
