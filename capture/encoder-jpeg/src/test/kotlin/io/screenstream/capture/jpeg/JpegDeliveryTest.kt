package io.screenstream.capture.jpeg

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class JpegDeliveryTest {
    @Test
    fun subscriptionBeforeAttachmentRejectsCompetitorsAndReleasesSlotOnCancellation() = runBlocking {
        val encoder = JpegEncoder()
        withTimeout(TIMEOUT_MS.milliseconds) {
            // JDK 21 calls childValue during thread construction. This does not simulate an OS refusal to start.
            class ThreadConstructionFailure : RuntimeException()

            val failure = ThreadConstructionFailure()
            val local = object : InheritableThreadLocal<Unit>() {
                override fun childValue(parentValue: Unit): Unit = throw failure
            }
            local.set(Unit)
            val thrown = try {
                assertFailsWith<ThreadConstructionFailure> { encoder.consumeFrames {} }
            } finally {
                local.remove()
            }
            assertSame(failure, thrown)
            assertEquals(0L, encoder.snapshotStats().callbackFailureCount)

            val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
                encoder.consumeFrames { error("No JPEG before attachment") }
            }
            try {
                assertFailsWith<IllegalStateException> { encoder.consumeFrames {} }
            } finally {
                consumer.cancelAndJoin()
            }
            val open = AtomicBoolean(true)
            val session = encoder.attach(open::get)
            val replacement = launch(start = CoroutineStart.UNDISPATCHED) {
                encoder.consumeFrames { error("No JPEG before preparation") }
            }
            assertTrue(replacement.isActive)
            open.set(false)
            session.requestCutoff()
            replacement.join()
            assertFalse(replacement.isCancelled)
            session.requestClose()
            encoder.consumeFrames { error("Session is closed") }
        }
    }

    @Test
    fun slowCallbackPinsBytesWhileNewPublicationsCoalesce() = withSession {
        start()
        submit(1)
        awaitCounts(1, 1)
        val first = barrier()
        val copies = LinkedBlockingQueue<FrameCopy>()
        lateinit var borrowed: JpegFrame
        var callbackThread: Thread? = null
        var callbackCount = 0
        runBlocking {
            val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
                encoder.consumeFrames { frame ->
                    callbackCount++
                    if (callbackCount == 1) {
                        callbackThread = Thread.currentThread()
                        borrowed = frame
                        runBlocking {
                            withTimeout(TIMEOUT_MS.milliseconds) {
                                assertFailsWith<IllegalStateException> { encoder.consumeFrames {} }
                            }
                        }
                        first.stopHere()
                    } else {
                        // The old borrow must expire even on the original callback thread.
                        assertSame(callbackThread, Thread.currentThread())
                        assertFailsWith<IllegalStateException> { borrowed.byteCount }
                        assertFailsWith<IllegalStateException> { borrowed.copyTo(ByteArray(2)) }
                        val target = byteArrayOf(-1, -1)
                        assertFailsWith<IllegalStateException> { borrowed.copyTo(target, -1) }
                        assertContentEquals(byteArrayOf(-1, -1), target)
                        // The selected frame must keep its original quality through a reentrant update.
                        if (callbackCount == 2) assertTrue(encoder.tryUpdateQuality(65))
                    }
                    copies.add(FrameCopy(frame))
                }
            }
            try {
                first.awaitEntry()
                assertFailsWith<IllegalStateException> { borrowed.quality }
                assertFailsWith<IllegalStateException> { borrowed.copyTo(ByteArray(2)) }
                assertTrue(encoder.tryUpdateQuality(70))
                assertEquals(0L, awaitCounts(2, 2).staleFrameCount)
                submit(2)
                awaitCounts(3, 3)
                submit(3)
                assertEquals(0L, awaitCounts(4, 4).staleFrameCount)
                first.release()
                checkNotNull(copies.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)).checkFrame(1, 80, revision.info)
                checkNotNull(copies.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)).checkFrame(3, 70, revision.info)
                checkNotNull(copies.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)).checkFrame(3, 65, revision.info)
                assertEquals(0L, awaitCounts(5, 5).staleFrameCount)
            } finally {
                first.release()
                withTimeout(TIMEOUT_MS.milliseconds) { consumer.cancelAndJoin() }
            }
        }
        assertEquals(3L, encoder.snapshotStats().deliveredFrameCount)
        val original = revision.info
        pause()
        resumeAndDrain()
        latest().checkFrame(3, 65, original)
        val replay = awaitCounts(5, 5)
        assertEquals(4L, replay.deliveredFrameCount)
    }

    @Test
    fun cancellationHoldsSlotUntilCallbackReturnsEvenAfterCutoff() = withSession {
        start()
        submit(4)
        val callbackBarrier = barrier()
        val frameCopy = CompletableDeferred<FrameCopy>()
        val cancellationProcessed = CompletableDeferred<Unit>()
        // Start undispatched. With delivery blocked, cancellation is the first dispatched resumption.
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.Default.dispatch(context) {
                    block.run()
                    cancellationProcessed.complete(Unit)
                }
            }
        }
        runBlocking {
            val consumer = launch(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                encoder.consumeFrames {
                    callbackBarrier.stopHere()
                    frameCopy.complete(FrameCopy(it))
                }
            }
            try {
                callbackBarrier.awaitEntry()
                consumer.cancel()
                withTimeout(TIMEOUT_MS.milliseconds) { cancellationProcessed.await() }
                cutoff()
                joinWorker()
                assertFalse(consumer.isCompleted)
                withTimeout(TIMEOUT_MS.milliseconds) { assertFailsWith<IllegalStateException> { encoder.consumeFrames {} } }
                assertEquals(0L, encoder.snapshotStats().deliveredFrameCount)
            } finally {
                callbackBarrier.release()
                withTimeout(TIMEOUT_MS.milliseconds) { consumer.cancelAndJoin() }
            }
            withTimeout(TIMEOUT_MS.milliseconds) { frameCopy.await() }.checkFrame(4, 80, revision.info)
        }
        assertEquals(1L, encoder.snapshotStats().deliveredFrameCount)
    }

    private class CallbackFailure(val attempt: Int) : RuntimeException()

    @Test
    fun callbackFailureLeavesCachedPublicationAvailable() = withSession {
        start()
        submit(5)
        awaitCounts(1, 1)
        // A successful replay would mask a failure to count a throwing callback as a claim.
        repeat(2) { attempt ->
            val thrown = assertFailsWith<CallbackFailure> {
                runBlocking {
                    withTimeout(TIMEOUT_MS.milliseconds) {
                        encoder.consumeFrames { frame ->
                            val target = ByteArray(4) { -1 }
                            assertFailsWith<IndexOutOfBoundsException> { frame.copyTo(target, 3) }
                            assertEquals(2, frame.copyTo(target, 1))
                            assertContentEquals(byteArrayOf(-1, 5, 80, -1), target)
                            FrameCopy(frame).checkFrame(5, 80, revision.info)
                            throw CallbackFailure(attempt)
                        }
                    }
                }
            }
            assertEquals(attempt, thrown.attempt)
        }
        assertTrue(encoder.tryUpdateQuality(70))
        val stats = awaitCounts(2, 2)
        assertEquals(2L, stats.callbackFailureCount)
        assertEquals(0L, stats.deliveredFrameCount)
        assertEquals(0L, stats.staleFrameCount)
    }
}
