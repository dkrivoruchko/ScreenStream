package io.screenstream.capture.testutil

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import io.screenstream.capture.internal.session.SessionCoordinator
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A one-attachment source that keeps the observer reachable to exercise late callback fencing. */
internal class ControllableMetricsSource(
    private val closeAction: () -> Unit = { },
) : CaptureMetricsSource {
    private val observer = AtomicReference<CaptureMetricsSource.Observer?>()
    private val handleCloses = AtomicInteger()

    override fun subscribe(observer: CaptureMetricsSource.Observer): AutoCloseable {
        check(this.observer.compareAndSet(null, observer)) { "Metrics source subscribed more than once" }
        return AutoCloseable {
            handleCloses.incrementAndGet()
            closeAction()
        }
    }

    internal fun isSubscribed(): Boolean = observer.get() != null

    internal fun emit(metrics: CaptureMetrics?) {
        checkNotNull(observer.get()).onMetricsChanged(metrics)
    }

    internal fun complete() {
        checkNotNull(observer.get()).onComplete()
    }

    internal fun fail(cause: Throwable) {
        checkNotNull(observer.get()).onFailure(cause)
    }

    /** Number of close entries, including an action still held by a test latch. */
    internal fun handleCloseCount(): Int = handleCloses.get()
}

internal class CoordinatorMetricsHarness(
    source: ControllableMetricsSource,
    platform: CapturePlatformFixture,
    platformSdkInt: Int,
    executionClock: ElapsedRealtimeClock = { 0L },
    afterMetricsSuspensionPrepared: (() -> Unit)? = null,
) : AutoCloseable {
    private val handlerEnvironment = ManualHandlerEnvironment()
    private val workerDispatcher = ControlledNonInlineDispatcher(workerThreadCount = 2)
    internal val delayedEntryScheduler = ManualDelayedEntryScheduler()

    private val inputAcquisitions = AtomicInteger()
    private val encoder = ControlledEncoderSession(SerialTaskSlot(workerDispatcher))
    private val coordinator = SessionCoordinator(
        metricsSourceSelection = SessionMetricsSourceSelection.Explicit(source),
        encoderSession = object : EncoderSession by encoder {
            override fun tryBorrow(): EncoderInputResult {
                inputAcquisitions.incrementAndGet()
                return encoder.tryBorrow()
            }
        },
        workerDispatcher = workerDispatcher,
        handlerThreadPlatform = handlerEnvironment,
        handlerTaskPoster = handlerEnvironment,
        delayedEntryScheduler = delayedEntryScheduler,
        elapsedRealtimeClock = executionClock,
        currentEpochMillis = { 0L },
        platformSdkInt = platformSdkInt,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        afterMetricsSuspensionPrepared = afterMetricsSuspensionPrepared,
    )

    internal val session: ScreenCaptureSession = ScreenCaptureSession.create(coordinator)

    init {
        coordinator.adoptProjection(platform.projection)
    }

    internal fun inputAcquisitionCount(): Int = inputAcquisitions.get()

    internal fun observeDeliveredFrame(consumer: (DeliveredFrame) -> Unit): RgbaObservation =
        encoder.observeDeliveredFrame(consumer)

    internal fun driveUntil(condition: () -> Boolean) {
        repeat(DRIVE_LIMIT) {
            if (condition()) return
            var progressed = enterNextWorkerSuccessfully()
            if (condition()) return
            progressed = handlerEnvironment.enterNextControl() || progressed
            if (condition()) return
            progressed = handlerEnvironment.enterNextCapture() || progressed
            if (!progressed) {
                check(condition()) { "Controlled Coordinator work became idle before the requested condition" }
            }
        }
        check(condition()) { "Controlled Coordinator work did not reach the requested condition" }
    }

    /** Enters the Metrics notification and the resulting Control turn. Close and Capture work have separate entry. */
    internal fun processMetricsNotification() {
        check(enterNextWorkerSuccessfully()) { "Metrics callback did not schedule its owner turn" }
        check(handlerEnvironment.enterNextControl()) { "Metrics owner did not request its Control turn" }
    }

    internal fun enterNextWorker(): ControlledNonInlineDispatcher.TaskHandle =
        workerDispatcher.enterNext() ?: error("Controlled Coordinator worker task was not retained")

    internal fun drainAcceptedWork() {
        repeat(DRIVE_LIMIT) {
            var progressed = enterNextWorkerSuccessfully()
            progressed = handlerEnvironment.enterNextControl() || progressed
            progressed = handlerEnvironment.enterNextCapture() || progressed
            if (!progressed) return
        }
        error("Controlled Coordinator work did not quiesce")
    }

    private fun enterNextWorkerSuccessfully(): Boolean {
        val task = workerDispatcher.enterNext() ?: return false
        task.awaitSuccessfulCompletion()
        return true
    }

    override fun close() {
        try {
            if ((session.state.value !is ScreenCaptureState.Stopped) &&
                (session.state.value !is ScreenCaptureState.Failed)
            ) {
                session.requestStop()
                driveUntil {
                    session.state.value is ScreenCaptureState.Stopped ||
                            session.state.value is ScreenCaptureState.Failed
                }
            }
            drainAcceptedWork()
        } finally {
            delayedEntryScheduler.close()
            workerDispatcher.close()
        }
    }

    private companion object {
        private const val DRIVE_LIMIT: Int = 64
    }
}

private class ManualHandlerEnvironment : HandlerThreadPlatform, HandlerTaskPoster {
    private val gate = Any()
    private val controlThread: HandlerThread = mockk()
    private val captureThread: HandlerThread = mockk()
    private val looper: Looper = Looper.getMainLooper()
    private val controlTasks = ArrayDeque<Runnable>()
    private val captureTasks = ArrayDeque<Runnable>()
    private var controlHandler: Handler? = null
    private var captureHandler: Handler? = null
    private var threadCount: Int = 0
    private var handlerCount: Int = 0

    init {
        every { controlThread.quitSafely() } returns true
        every { captureThread.quitSafely() } returns true
    }

    override fun newThread(name: String): HandlerThread = when (threadCount++) {
        0 -> controlThread
        1 -> captureThread
        else -> error("Unexpected HandlerThread request: $name")
    }

    override fun start(thread: HandlerThread) {
        check(thread === controlThread || thread === captureThread)
    }

    override fun looper(thread: HandlerThread): Looper {
        check(thread === controlThread || thread === captureThread)
        return looper
    }

    override fun handler(looper: Looper): Handler {
        check(looper === this.looper)
        return Handler(looper).also { handler ->
            when (handlerCount++) {
                0 -> controlHandler = handler
                1 -> captureHandler = handler
                2 -> Unit // Projection-callback Handler, requested through this seam with the main Looper.
                else -> error("Unexpected Handler request")
            }
        }
    }

    override fun post(handler: Handler, task: Runnable): Boolean = synchronized(gate) {
        queueFor(handler).addLast(task)
        true
    }

    override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean =
        error("Auto capture must not schedule a Handler pacing wake")

    override fun removeCallbacks(handler: Handler, task: Runnable) {
        synchronized(gate) {
            queueFor(handler).removeAll { candidate -> candidate === task }
        }
    }

    fun enterNextControl(): Boolean = enterNext(controlTasks)

    fun enterNextCapture(): Boolean = enterNext(captureTasks)

    private fun enterNext(tasks: ArrayDeque<Runnable>): Boolean {
        val task = synchronized(gate) { tasks.removeFirstOrNull() } ?: return false
        task.run()
        return true
    }

    private fun queueFor(handler: Handler): ArrayDeque<Runnable> = when {
        handler === controlHandler -> controlTasks
        handler === captureHandler -> captureTasks
        else -> error("Unexpected Handler")
    }
}
