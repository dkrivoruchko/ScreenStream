package io.screenstream.capture.vnc.fixture

import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.fixture.WorkerSync.Barrier
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitExit
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitSignal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class RgbaFixture(private val encoder: VncEncoder) : AutoCloseable {
    val run = encoder.newRun()

    @Volatile
    var admission = true
    val session = run.attach { admission }
    private val inputs = mutableListOf<Input>()
    private val barriers = mutableListOf<Barrier>()
    private val completions = AtomicInteger()
    private val revisions = CopyOnWriteArrayList<Revision>()
    private val workerFailures = LinkedBlockingQueue<Throwable>()
    private val pendingLoans = mutableSetOf<RgbaLoan>()

    @Volatile
    private var inputWorker: Thread? = null

    inner class Revision(val imageKey: Int) {
        @Volatile
        var status = CaptureRevision.Status.Active
        val info = mockk<CaptureOutputInfo>()
        val value = mockk<CaptureRevision>()

        init {
            every { value.status } answers { status }
            every { value.outputInfo } returns info
            every { info.hasSameImageConfigurationAs(any()) } answers {
                val other = firstArg<CaptureOutputInfo>()
                revisions.single { it.info === other }.imageKey == imageKey
            }
            revisions.add(this)
        }
    }

    var revision = Revision(0)
        private set

    inner class Input(
        val size: FramebufferSize,
        private val onReady: () -> Unit,
    ) : RgbaPreparation {
        override val layout = Rgba8888Layout.create(size.width, size.height)
        val reportCount = AtomicInteger()
        val reported = CountDownLatch(1)
        val availabilitySignals = Semaphore(0)
        var onAvailable: () -> Unit = {}
        var rejected: InputFailure? = null
            private set
        lateinit var borrow: () -> BorrowResult
            private set

        override fun ready(tryBorrow: () -> BorrowResult) {
            val current = Thread.currentThread()
            current.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> workerFailures.add(failure) }
            inputWorker = current
            borrow = tryBorrow
            reportCount.incrementAndGet()
            reported.countDown()
            onReady()
        }

        override fun reject(failure: InputFailure) {
            rejected = failure
            reportCount.incrementAndGet()
            reported.countDown()
        }

        override fun inputAvailable() {
            availabilitySignals.release()
            onAvailable()
        }

        override fun reportLayoutFailure(failure: InputFailure) {
            workerFailures.add(AssertionError("Layout failed: ${failure.problem}", failure.cause))
        }

        fun loan(): RgbaLoan {
            val loan = assertIs<RgbaLoan>(borrow())
            pendingLoans.add(loan)
            assertTrue(loan.buffer.isDirect)
            assertFalse(loan.buffer.isReadOnly)
            assertEquals(0, loan.buffer.position())
            assertEquals(layout.byteCount, loan.buffer.limit())
            assertEquals(layout.byteCount, loan.buffer.capacity())
            return loan
        }

        fun submit(bytes: ByteArray, loan: RgbaLoan = loan(), source: Revision = revision) {
            assertEquals(layout.byteCount, bytes.size)
            loan.buffer.duplicate().put(bytes)
            check(pendingLoans.remove(loan))
            val result = loan.submit(
                object : FrameSubmission {
                    override val revision = source.value
                    override val readGrantTimeNs = 1234L
                    override fun complete(result: Handback.Immediate) {
                        completions.incrementAndGet()
                    }

                    override fun completeAndInvalidateReadiness() {
                        completions.incrementAndGet()
                    }
                },
            )
            assertSame(Handback.Done, result)
        }

        fun publishAndAwaitAvailability(bytes: ByteArray) {
            submit(bytes)
            // The next loan is possible only after this candidate has left the comparison slot.
            // Borrow once per signal, allowing a stale signal to overlap the next reservation.
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
            while (true) {
                when (val attempt = borrow()) {
                    is RgbaLoan -> {
                        assertSame(Handback.Done, attempt.discard())
                        return
                    }

                    BorrowResult.Busy -> assertTrue(
                        availabilitySignals.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS),
                        "Candidate did not free the input slot",
                    )

                    is InputFailure -> throw AssertionError("Borrow failed", attempt.cause)
                }
            }
        }
    }

    fun barrier(): Barrier = Barrier().also { barriers.add(it) }

    fun <T> withRetainedFrame(action: () -> T): T {
        val frame = synchronized(encoder.gate) { checkNotNull(encoder.screen).retainLocked() }
        return try {
            action()
        } finally {
            synchronized(encoder.gate) { frame.releaseLocked() }
        }
    }

    fun discard(loan: RgbaLoan) {
        check(pendingLoans.remove(loan))
        assertSame(Handback.Done, loan.discard())
    }

    fun requestPreparation(size: FramebufferSize, onReady: () -> Unit = {}): Input {
        val input = Input(size, onReady)
        inputs.add(input)
        session.prepare(input)
        return input
    }

    fun prepareAndAwaitReady(size: FramebufferSize, onReady: () -> Unit = {}): Input {
        val input = requestPreparation(size, onReady)
        input.reported.awaitSignal()
        assertNull(input.rejected)
        return input
    }

    fun pause(lost: Boolean) {
        revision.status = CaptureRevision.Status.Obsolete
        session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = lost, frameRateChanged = !lost))
    }

    fun activate(imageKey: Int = revision.imageKey) {
        revision.status = CaptureRevision.Status.Obsolete
        revision = Revision(imageKey)
        session.onCaptureInputChanged(CaptureInputChange.Active(revision.value))
    }

    override fun close() {
        barriers.forEach { it.release() }
        admission = false
        run.stop()
        pendingLoans.forEach { it.discard() }
        session.requestClose()
        inputWorker?.awaitExit()
        workerFailures.peek()?.let { throw AssertionError("Capture worker failed", it) }
        inputs.forEach { assertEquals(1, it.reportCount.get()) }
        assertEquals(0, completions.get(), "Immediate handbacks must not be completed separately")
    }
}
