package io.screenstream.capture.jpeg

import android.graphics.Bitmap
import android.graphics.ColorSpace
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegCompressor
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegCompressor.Result
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

internal const val TIMEOUT_MS = 10_000L

internal fun CountDownLatch.awaitSignal() {
    assertTrue(await(TIMEOUT_MS, TimeUnit.MILLISECONDS), "Timed out waiting for signal")
}

internal class TestBarrier {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun stopHere() {
        entered.countDown()
        released.awaitSignal()
    }

    fun awaitEntry() = entered.awaitSignal()
    fun release() = released.countDown()
}

internal class TestPreparation(
    override val layout: Rgba8888Layout,
    private val recordWorker: () -> Unit,
    private val onReady: () -> Unit,
) : RgbaPreparation {
    val reported = CountDownLatch(1)
    val reports = AtomicInteger()
    val availabilitySignals = AtomicInteger()
    var onInputAvailable: (Int) -> Unit = {}
    var rejection: InputFailure? = null
        private set
    val failures = LinkedBlockingQueue<InputFailure>()
    lateinit var borrow: () -> BorrowResult
        private set

    override fun ready(tryBorrow: () -> BorrowResult) {
        recordWorker()
        borrow = tryBorrow
        reports.incrementAndGet()
        reported.countDown()
        onReady()
    }

    override fun reject(failure: InputFailure) {
        rejection = failure
        reports.incrementAndGet()
        reported.countDown()
    }

    override fun inputAvailable() = onInputAvailable(availabilitySignals.incrementAndGet())

    override fun reportLayoutFailure(failure: InputFailure) {
        failures.add(failure)
    }

    fun loan(): RgbaLoan {
        val loan = assertIs<RgbaLoan>(borrow())
        val buffer = loan.buffer
        assertTrue(buffer.isDirect)
        assertFalse(buffer.isReadOnly)
        assertEquals(0, buffer.position())
        assertEquals(layout.byteCount, buffer.limit())
        assertEquals(layout.byteCount, buffer.capacity())
        return loan
    }

    fun assertClosedRejection() {
        reported.awaitSignal()
        assertEquals(1, reports.get())
        assertSame(ScreenCaptureProblem.InternalFailure, rejection?.problem)
        assertIs<IllegalStateException>(rejection?.cause)
    }
}

internal fun RgbaLoan.fill(red: Int) {
    for (offset in 0 until buffer.capacity() step 4) {
        buffer.put(offset, red.toByte())
        buffer.put(offset + 1, 0)
        buffer.put(offset + 2, 0)
        buffer.put(offset + 3, 0xff.toByte())
    }
}

/** Each synthetic codec writes the red sample and quality. Only device tests judge JPEG pixels. */
internal class RgbaSessionFixture(mode: JpegBackendMode, quality: Int = 80) : AutoCloseable {
    private val revisions = CopyOnWriteArrayList<TestRevision>()

    inner class TestRevision(val imageKey: Int = 0) {
        @Volatile
        var status = CaptureRevision.Status.Active
        val info = mockk<CaptureOutputInfo>()
        val value = mockk<CaptureRevision>()
        val failures = LinkedBlockingQueue<Pair<ScreenCaptureProblem, Throwable?>>()

        init {
            every { info.hasSameImageConfigurationAs(any()) } answers {
                val other = firstArg<CaptureOutputInfo>()
                revisions.single { it.info === other }.imageKey == imageKey
            }
            every { value.outputInfo } returns info
            every { value.status } answers { status }
            every { value.reportSessionFailure(any(), any()) } answers {
                failures.put(firstArg<ScreenCaptureProblem>() to secondArg<Throwable?>())
            }
            revisions.add(this)
        }
    }

    val encoder = JpegEncoder(quality = quality, backendMode = mode)
    val layout = Rgba8888Layout.create(3, 2)
    var revision = TestRevision()
        private set
    private lateinit var session: RgbaSession
    lateinit var input: TestPreparation
        private set

    @Volatile
    private var admission = true
    private var cutoffRequested = false

    @Volatile
    private var worker: Thread? = null
    private var workerFailure: Throwable? = null
    private val workerAdmissionChecks = Semaphore(0)
    private val preparations = mutableListOf<TestPreparation>()
    private val completions = AtomicInteger()
    private val barriers = mutableListOf<TestBarrier>()

    val probes = AtomicInteger()
    var probeFailure: Throwable? = null
    val nativeCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
    val nativeLayouts = CopyOnWriteArrayList<Rgba8888Layout>()
    val frameworkCalls = CopyOnWriteArrayList<Pair<Int, Int>>()
    val bitmap by lazy { mockk<Bitmap>() }
    var nativeResult: (Int) -> Result = { Result.Success }
    var frameworkEncode: (Int, Int, OutputStream) -> Boolean = { red, quality, output ->
        output.write(byteArrayOf(red.toByte(), quality.toByte()))
        true
    }
    var beforeCopy: () -> Unit = {}
    var beforeEncode: (Int) -> Unit = {}
    var beforeRecycle: () -> Unit = {}

    fun barrier(): TestBarrier = TestBarrier().also { barriers.add(it) }

    fun attach() {
        session = encoder.attach {
            // The worker rechecks admission on its next iteration even after an unpublished attempt.
            if (Thread.currentThread() === worker) workerAdmissionChecks.release()
            admission
        }
    }

    fun start() {
        attach()
        prepare()
        activate(revision)
    }

    fun requestPreparation(shape: Rgba8888Layout = layout, onReady: () -> Unit = {}): TestPreparation {
        val preparation = TestPreparation(shape, ::recordWorker, onReady)
        preparations.add(preparation)
        session.prepare(preparation)
        return preparation
    }

    fun prepare(shape: Rgba8888Layout = layout, onReady: () -> Unit = {}) {
        input = requestPreparation(shape, onReady)
        input.reported.awaitSignal()
        check(input.rejection == null) { "Unexpected rejection: ${input.rejection?.cause}" }
    }

    fun activate(next: TestRevision = TestRevision(revision.imageKey)) {
        if (next !== revision) revision.status = CaptureRevision.Status.Obsolete
        revision = next
        session.onCaptureInputChanged(CaptureInputChange.Active(next.value))
    }

    fun pause(lost: Boolean = false, rateChanged: Boolean = true) {
        revision.status = CaptureRevision.Status.Obsolete
        session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = lost, frameRateChanged = rateChanged))
    }

    fun closeAdmission() {
        admission = false
        if (revision.status == CaptureRevision.Status.Active) revision.status = CaptureRevision.Status.Closed
    }

    fun cutoff() {
        if (cutoffRequested) return
        closeAdmission()
        session.requestCutoff()
        cutoffRequested = true
    }

    fun submit(red: Int, grantNs: Long = red.toLong(), loan: RgbaLoan = input.loan(), source: TestRevision = revision) {
        loan.fill(red)
        submitPixels(loan, grantNs, source)
    }

    fun submitPixels(loan: RgbaLoan, grantNs: Long, source: TestRevision = revision) {
        val submission = object : FrameSubmission {
            override val revision = source.value
            override val readGrantTimeNs = grantNs
            override fun complete(result: Handback.Immediate) {
                completions.incrementAndGet()
            }

            override fun completeAndInvalidateReadiness() {
                completions.incrementAndGet()
            }
        }
        assertSame(Handback.Done, loan.submit(submission))
    }

    fun awaitCounts(success: Long, published: Long, failed: Long = 0): JpegStats {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (true) {
            val stats = encoder.snapshotStats()
            if (stats.encodedFrameCount + stats.encodingFailureCount >= success + failed) {
                assertEquals(success, stats.encodedFrameCount)
                assertEquals(published, stats.publishedFrameCount)
                assertEquals(failed, stats.encodingFailureCount)
                return stats
            }
            val remaining = deadline - System.nanoTime()
            assertTrue(
                remaining > 0 && workerAdmissionChecks.tryAcquire(remaining, TimeUnit.NANOSECONDS),
                "No worker progress, expected $success successes, $failed failures",
            )
        }
    }

    // Park the worker outside its lock in a same-size preparation. The first admission check
    // after release is inside work selection, so the next change cannot overtake that decision.
    fun changeBeforeWorkerSelection(change: () -> Unit) {
        val ready = barrier()
        prepare { ready.stopHere() }
        ready.awaitEntry()
        change()
        workerAdmissionChecks.drainPermits()
        ready.release()
        assertTrue(workerAdmissionChecks.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    fun resumeAndDrain() {
        changeBeforeWorkerSelection { activate() }
        // This preparation can only finish after any encode selected on resumption.
        prepare()
    }

    private fun recordWorker() {
        val current = Thread.currentThread()
        if (worker === current) return
        current.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> workerFailure = failure }
        worker = current
    }

    fun joinWorker() {
        val thread = checkNotNull(worker)
        thread.join(TIMEOUT_MS)
        assertFalse(thread.isAlive, "JPEG worker did not stop")
        workerFailure?.let { throw AssertionError("Uncaught JPEG worker failure", it) }
    }

    fun installNative(nativeAvailable: Boolean) {
        val native = mockk<NativeJpegCompressor>()
        every { NativeJpegCompressor.createIfAvailable() } answers {
            probes.incrementAndGet()
            probeFailure?.let { throw it }
            if (nativeAvailable) native else null
        }
        every { native.compress(any(), any(), any(), any()) } answers {
            val buffer = firstArg<ByteBuffer>()
            val red = buffer[0].toInt()
            nativeLayouts.add(secondArg())
            val quality = thirdArg<Int>()
            nativeCalls.add(red to quality)
            beforeEncode(red)
            nativeResult(red).also { result ->
                if (result == Result.Success) arg<OutputStream>(3).write(byteArrayOf(buffer[0], quality.toByte()))
            }
        }
    }

    fun installFramework() {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        var recycled = false
        var copiedRed = -1
        every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
        every { bitmap.width } returns layout.widthPx
        every { bitmap.height } returns layout.heightPx
        every { bitmap.isMutable } returns true
        every { bitmap.config } returns Bitmap.Config.ARGB_8888
        every { bitmap.colorSpace } returns srgb
        every { bitmap.rowBytes } returns layout.rowByteCount
        every { bitmap.byteCount } returns layout.byteCount
        every { bitmap.allocationByteCount } returns layout.byteCount
        every { bitmap.isRecycled } answers { recycled }
        every { bitmap.recycle() } answers {
            beforeRecycle()
            recycled = true
        }
        every { bitmap.copyPixelsFromBuffer(any()) } answers {
            beforeCopy()
            val buffer = firstArg<ByteBuffer>()
            copiedRed = buffer[buffer.position()].toInt()
            buffer.position(buffer.position() + layout.byteCount)
        }
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, any(), any()) } answers {
            val quality = secondArg<Int>()
            frameworkCalls.add(copiedRed to quality)
            beforeEncode(copiedRed)
            frameworkEncode(copiedRed, quality, thirdArg())
        }
    }

    override fun close() {
        barriers.forEach { it.release() }
        if (::session.isInitialized) {
            cutoff()
            session.requestClose()
        }
        if (worker != null) joinWorker()
        assertEquals(0, completions.get(), "An immediate handback must not be completed separately")
        preparations.forEach {
            assertEquals(1, it.reports.get())
            assertTrue(it.failures.isEmpty(), "Unexpected layout failure: ${it.failures.peek()}")
        }
        revisions.forEach { assertTrue(it.failures.isEmpty(), "Unexpected session failure: ${it.failures.peek()}") }
    }
}

internal fun withSession(
    mode: JpegBackendMode = JpegBackendMode.Auto,
    nativeAvailable: Boolean = true,
    mockFramework: Boolean = mode == JpegBackendMode.FrameworkOnly || !nativeAvailable,
    quality: Int = 80,
    test: RgbaSessionFixture.() -> Unit,
) {
    val fixture = RgbaSessionFixture(mode, quality)
    mockkObject(NativeJpegCompressor.Companion)
    try {
        if (mockFramework) mockkStatic(Bitmap::class)
        try {
            fixture.use {
                fixture.installNative(nativeAvailable)
                if (mockFramework) fixture.installFramework()
                fixture.test()
            }
        } finally {
            if (mockFramework) unmockkStatic(Bitmap::class)
        }
    } finally {
        unmockkObject(NativeJpegCompressor.Companion)
    }
}

internal class FrameCopy(frame: JpegFrame) {
    private val bytes = ByteArray(frame.byteCount).also { assertEquals(it.size, frame.copyTo(it)) }
    private val quality = frame.quality
    private val readGrantTimeNs = frame.readGrantTimeNs
    private val info: CaptureOutputInfo = frame.outputInfo

    fun checkFrame(red: Int, expectedQuality: Int, expectedInfo: CaptureOutputInfo, expectedGrantNs: Long = red.toLong()) {
        assertContentEquals(byteArrayOf(red.toByte(), expectedQuality.toByte()), bytes)
        assertEquals(expectedQuality, quality)
        assertEquals(expectedGrantNs, readGrantTimeNs)
        assertSame(expectedInfo, info)
    }
}

internal fun RgbaSessionFixture.latest(): FrameCopy = runBlocking {
    withTimeout(TIMEOUT_MS.milliseconds) {
        val copy = CompletableDeferred<FrameCopy>()
        val consumer = launch(start = CoroutineStart.UNDISPATCHED) {
            encoder.consumeFrames { copy.complete(FrameCopy(it)) }
        }
        try {
            copy.await()
        } finally {
            consumer.cancelAndJoin()
        }
    }
}
