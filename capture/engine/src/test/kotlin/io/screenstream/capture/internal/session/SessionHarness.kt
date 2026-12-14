package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import io.mockk.mockk
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.internal.capture.AndroidEglPlatform
import io.screenstream.capture.internal.capture.AndroidGlesPlatform
import io.screenstream.capture.internal.capture.AndroidProjectionPlatform
import io.screenstream.capture.internal.capture.AndroidTargetPlatform
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DelayedEntryScheduler
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.ManualDelayedEntryScheduler
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import io.screenstream.capture.sink.ControlledRgbaSession
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaSession
import java.lang.AutoCloseable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.Any
import kotlin.AssertionError
import kotlin.Boolean
import kotlin.Exception
import kotlin.Int
import kotlin.Long
import kotlin.String
import kotlin.Throwable
import kotlin.Unit
import kotlin.also
import kotlin.check
import kotlin.checkNotNull
import kotlin.let
import kotlin.repeat
import kotlin.require
import kotlin.synchronized
import kotlin.test.assertTrue
import kotlin.use

/** Drives one real coordinator. Worker, handler and timer entry are independent of the elapsed clock. */
internal class SessionHarness(
    workerOutcome: DispatchOutcome = DispatchOutcome.Accept,
    workerThreadCount: Int = 1,
    platform: SessionCapturePlatform? = null,
    bootstrapMode: BootstrapMode = if (platform == null) BootstrapMode.FailFast else BootstrapMode.ImmediateMetrics,
    bootstrapFault: BootstrapFault = BootstrapFault.None,
    delayedControlOutcome: DelayedControlOutcome = DelayedControlOutcome.FailFast,
    metrics: CaptureMetrics? = CaptureMetrics(100, 200, 300),
    platformSdkInt: Int = Build.VERSION_CODES.CINNAMON_BUN,
    projectionPlatform: ProjectionPlatform = platform?.projectionPlatform ?: AndroidProjectionPlatform,
    eglPlatform: EglPlatform = platform?.eglPlatform ?: AndroidEglPlatform,
    glesPlatform: GlesPlatform = platform?.glesPlatform ?: AndroidGlesPlatform,
    targetPlatform: TargetPlatform = platform?.targetPlatform ?: AndroidTargetPlatform,
    sinkSession: RgbaSession? = null,
    projection: MediaProjection? = platform?.projection,
    delayedEntryScheduler: ManualDelayedEntryScheduler? = null,
    wrapDelayedEntryScheduler: (DelayedEntryScheduler) -> DelayedEntryScheduler = { it },
    afterWorkerDispatch: (Boolean) -> Unit = {},
    metricsSource: CaptureMetricsSource? = null,
    executionClock: ElapsedRealtimeClock? = null,
    afterMetricsSuspensionPrepared: (() -> Unit)? = null,
    internal val sessionGate: Any = Any(),
    laneLooperToken: Looper? = null,
) : AutoCloseable {
    private val ownsDelayedEntryScheduler = delayedEntryScheduler == null
    internal val delayedEntryScheduler: ManualDelayedEntryScheduler = delayedEntryScheduler ?: ManualDelayedEntryScheduler()

    internal enum class BootstrapMode {
        FailFast,
        ImmediateMetrics,
        BlockingMetrics,
    }

    internal enum class BootstrapFault {
        None,
        ControlThreadStartThrows,
        ControlLooperReturnsNull,
        ControlHandlerConstructionThrows,
        CaptureThreadStartThrows,
        CaptureLooperReturnsNull,
        CaptureHandlerConstructionThrows,
        ProjectionCallbackHandlerConstructionThrows,
    }

    internal enum class BootstrapPlatformCall {
        ConstructControlThread,
        ConstructCaptureThread,
        StartControlThread,
        StartCaptureThread,
        AwaitControlLooper,
        AwaitCaptureLooper,
        ConstructControlHandler,
        ConstructCaptureHandler,
        ConstructProjectionCallbackHandler,
    }

    /** Hands the submitted runnable to a separate driver while the poster's return is held. */
    internal class HeldFirstControlPost {
        private val call = HeldCall("First Control post")
        private lateinit var task: Runnable
        private var failure: Throwable? = null

        fun post(task: Runnable): Boolean {
            this.task = task
            call.hold()
            failure?.let { throw it }
            return true
        }

        fun awaitSubmittedTask(): Runnable {
            call.awaitEntered()
            return task
        }

        fun release(failure: Throwable? = null) {
            if (call.isReleased) return
            this.failure = failure
            call.release()
        }
    }

    internal sealed interface DelayedControlOutcome {
        data object FailFast : DelayedControlOutcome
        data object Accept : DelayedControlOutcome
        data object Reject : DelayedControlOutcome
        class Throw(val failure: Exception) : DelayedControlOutcome
    }

    private sealed interface ClockOutcome {
        class Value(
            val nanos: Long,
            val afterRead: () -> Unit = {},
        ) : ClockOutcome

        class Failure(val exception: Exception) : ClockOutcome
    }

    /**
     * Supplies elapsed-realtime samples in nanoseconds independently of task and coroutine scheduling. A scripted
     * read removes its outcome before running its hook, so a test can hold the read open while other lanes progress.
     */
    internal class ScriptedClock : ElapsedRealtimeClock {
        private val gate = Any()
        private val outcomes = ArrayDeque<ClockOutcome>()
        private var defaultNanos = 0L

        override fun nowNanos(): Long {
            val outcome = synchronized(gate) {
                outcomes.removeFirstOrNull() ?: ClockOutcome.Value(defaultNanos)
            }
            return when (outcome) {
                is ClockOutcome.Value -> outcome.nanos.also { outcome.afterRead() }
                is ClockOutcome.Failure -> throw outcome.exception
            }
        }

        internal fun enqueueValue(nanos: Long, afterRead: () -> Unit = {}) = synchronized(gate) {
            outcomes.addLast(ClockOutcome.Value(nanos, afterRead))
        }

        internal fun enqueueFailure(exception: Exception) = synchronized(gate) {
            outcomes.addLast(ClockOutcome.Failure(exception))
        }

        internal fun setDefaultNanos(nanos: Long) = synchronized(gate) {
            require(nanos >= 0L) { "default clock value must be nonnegative" }
            defaultNanos = nanos
        }
    }

    internal val clock = ScriptedClock()
    internal val workerDispatcher = ControlledNonInlineDispatcher(
        initialOutcome = workerOutcome,
        workerThreadCount = workerThreadCount,
    )

    private val metricsSubscriptions = AtomicInteger()
    private val metricsSubscribeEntered = CountDownLatch(1)
    private val metricsSubscribeMayReturn = CountDownLatch(1)
    private val metricsHandleCloses = AtomicInteger()
    private val metricsObserver = AtomicReference<CaptureMetricsSource.Observer?>()
    private val sessionProjection = projection ?: mockk<MediaProjection>(relaxed = true)
    private val poster = ManualHandlerTaskPoster(delayedControlOutcome)
    private var constructed = false
    private val handlerThreads = ManualHandlerThreadPlatform(
        bootstrapFault = bootstrapFault,
        checkSessionConstructed = {
            if (bootstrapMode == BootstrapMode.FailFast && bootstrapFault == BootstrapFault.None && metricsSource == null) {
                throw AssertionError("Bootstrap lane setup was not expected")
            }
            assertTrue(constructed, "Bootstrap ran before session construction finished")
        },
        registerHandler = poster::registerHandler,
        laneLooperToken = laneLooperToken,
    )
    private val coordinator: SessionCoordinator
    internal val session: ScreenCaptureSession
    internal val isAdmissionOpen: () -> Boolean

    init {
        val observedWorkerDispatcher = NonInlineDispatcher { task ->
            workerDispatcher.tryDispatch(task).also(afterWorkerDispatch)
        }
        val source = metricsSource ?: CaptureMetricsSource { observer ->
            metricsSubscriptions.incrementAndGet()
            assertTrue(metricsObserver.compareAndSet(null, observer), "Metrics observer was installed more than once")
            when (bootstrapMode) {
                BootstrapMode.FailFast -> throw AssertionError("Metrics subscription was not expected")
                BootstrapMode.ImmediateMetrics -> observer.onMetricsChanged(metrics)
                BootstrapMode.BlockingMetrics -> {
                    metricsSubscribeEntered.countDown()
                    if (!metricsSubscribeMayReturn.await(10L, TimeUnit.SECONDS)) {
                        throw AssertionError("Metrics subscribe return was not released")
                    }
                }
            }
            AutoCloseable { metricsHandleCloses.incrementAndGet() }
        }
        val lifecycle = SessionLifecycle()
        val admission = SinkAdmission(sessionGate, lifecycle)
        isAdmissionOpen = admission
        coordinator = SessionCoordinator(
            metricsSourceSelection = SessionMetricsSourceSelection.Explicit(source),
            sinkSession = sinkSession ?: ControlledRgbaSession(SerialTaskSlot(observedWorkerDispatcher)),
            workerDispatcher = observedWorkerDispatcher,
            handlerThreadPlatform = handlerThreads,
            handlerTaskPoster = poster,
            delayedEntryScheduler = wrapDelayedEntryScheduler(this.delayedEntryScheduler),
            elapsedRealtimeClock = executionClock ?: clock,
            currentEpochMillis = { 0L },
            platformSdkInt = platformSdkInt,
            projectionPlatform = projectionPlatform,
            eglPlatform = eglPlatform,
            glesPlatform = glesPlatform,
            targetPlatform = targetPlatform,
            sessionGate = sessionGate,
            lifecycle = lifecycle,
            sinkAdmission = admission,
            afterMetricsSuspensionPrepared = afterMetricsSuspensionPrepared,
        )
        session = ScreenCaptureSession.create(coordinator)
        coordinator.adoptProjection(sessionProjection)
        constructed = true
    }

    internal fun signalControl(): Unit = coordinator.requestControlTurn()

    /** A layout-failure offer already selected by the sink can reach the coordinator after displacement. */
    internal fun offerLayoutFailure(id: PreparationId, failure: InputFailure) = coordinator.offerLayoutFailure(id, failure)

    internal fun projection(): MediaProjection = sessionProjection

    internal fun metricsSubscriptionCount(): Int = metricsSubscriptions.get()

    internal fun metricsHandleCloseCount(): Int = metricsHandleCloses.get()

    internal fun emitMetrics(metrics: CaptureMetrics?) {
        checkNotNull(metricsObserver.get()) { "Metrics observer is not attached" }.onMetricsChanged(metrics)
    }

    internal fun completeMetrics() {
        checkNotNull(metricsObserver.get()) { "Metrics observer is not attached" }.onComplete()
    }

    internal fun failMetrics(cause: Throwable) {
        checkNotNull(metricsObserver.get()) { "Metrics observer is not attached" }.onFailure(cause)
    }

    internal fun awaitMetricsSubscribeEntered(): Boolean = metricsSubscribeEntered.await(5L, TimeUnit.SECONDS)

    internal fun releaseMetricsSubscribeReturn() {
        metricsSubscribeMayReturn.countDown()
    }

    internal fun enterNextWorker(): ControlledNonInlineDispatcher.TaskHandle? = workerDispatcher.enterNext()

    internal fun enterNextWorkerSuccessfully(): Boolean {
        val handle = enterNextWorker() ?: return false
        handle.awaitSuccessfulCompletion()
        return true
    }

    internal fun drainWorkerTasks(limit: Int = 16) {
        repeat(limit) {
            if (!enterNextWorkerSuccessfully()) return
        }
        check(workerDispatcher.pendingCount() == 0) { "Worker tasks did not drain within $limit entries" }
    }

    internal fun enterNextControlTask(): Boolean = poster.enterNextControl()

    internal fun scriptFirstControlPost(action: (Runnable) -> Boolean) =
        poster.scriptFirstControlPost(action)

    internal val injectedLaneFault: ManualHandlerThreadPlatform.InjectedFault? get() = handlerThreads.injectedFault

    internal fun onBootstrapPlatformCall(action: (BootstrapPlatformCall) -> Unit) {
        handlerThreads.onCall = action
    }

    internal fun enterNextCaptureTask(): Boolean = poster.enterNextCapture()

    internal fun pendingControlDelaysMillis(): List<Long> = poster.pendingControlDelaysMillis()

    internal fun enterNextDelayedControlTask(): Boolean =
        poster.enterNextDelayedControl()

    /** Removes the queued Capture task and leaves actual entry to the test. */
    internal fun claimNextCaptureTask(): Runnable? = poster.claimNextCapture()

    internal fun setNextControlPostOutcome(outcome: DispatchOutcome) =
        poster.setNextControlPostOutcome(outcome)

    internal fun setNextCapturePostOutcome(outcome: DispatchOutcome) =
        poster.setNextCapturePostOutcome(outcome)

    /** Enters accepted delayed work without advancing [clock]. The returned handle tracks the outer task. */
    internal fun enterNextDelayedEntry(): ManualDelayedEntryScheduler.TaskHandle? = delayedEntryScheduler.enterNext()

    internal fun runBeforeNextControlPost(action: () -> Unit) {
        poster.runBeforeNextControlPost(action)
    }

    internal fun runBeforeNextCapturePost(action: () -> Unit) {
        poster.runBeforeNextCapturePost(action)
    }

    /** Runs after the next accepted ordinary Control task is queued and before post returns. */
    internal fun runAfterNextAcceptedControlPost(action: () -> Unit) {
        poster.runAfterNextAcceptedControlPost(action)
    }

    internal fun runAfterNextControlCallbackRemoval(action: () -> Unit) {
        poster.runAfterNextControlCallbackRemoval(action)
    }

    internal fun driveUntil(condition: () -> Boolean) = driveImmediateWork(until = condition)

    internal fun drainAcceptedWork() = driveImmediateWork()

    /** Only immediate work is eligible. A dequeued task, timer or pacing wake belongs to its own driver. */
    internal fun driveImmediateWork(
        limit: Int = DRIVE_ROUND_LIMIT,
        includeWorker: Boolean = true,
        until: (() -> Boolean)? = null,
    ) {
        repeat(limit) {
            if (until?.invoke() == true) return
            if (!enterImmediateRound(includeWorker, until)) {
                check(until == null || until()) { "Session became idle before the requested condition" }
                return
            }
        }
        val finished = until?.invoke() ?: (!poster.hasImmediateWork() && (!includeWorker || workerDispatcher.pendingCount() == 0))
        check(finished) { "Session work exceeded the bounded drive of $limit rounds" }
    }

    internal fun enterImmediateRound(includeWorker: Boolean = true, until: (() -> Boolean)? = null): Boolean {
        var progressed = includeWorker && enterNextWorkerSuccessfully()
        if (until?.invoke() == true) return true
        progressed = enterNextControlTask() || progressed
        return until?.invoke() == true || enterNextCaptureTask() || progressed
    }

    internal fun pendingCaptureTaskCount(): Int = poster.pendingCaptureCount()

    internal fun controlThread(): HandlerThread = handlerThreads.controlThread

    internal fun captureThread(): HandlerThread = handlerThreads.captureThread

    override fun close() {
        metricsSubscribeMayReturn.countDown()
        workerDispatcher.use {
            if (ownsDelayedEntryScheduler) delayedEntryScheduler.close()
        }
    }

    private companion object {
        private const val DRIVE_ROUND_LIMIT = 32
    }
}

/** Signals entry before holding a platform or dispatch call open on another thread. */
internal class HeldCall(private val label: String) {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    @Volatile
    private var releaseObserved = false

    val isReleased: Boolean get() = released.count == 0L

    fun hold() {
        entered.countDown()
        if (!released.await(10L, TimeUnit.SECONDS)) throw AssertionError("$label was not released")
        releaseObserved = true
    }

    /** Check after the enclosing task returns when that task can swallow a timeout. */
    fun checkReleaseObserved() {
        check(releaseObserved) { "$label did not observe its release" }
    }

    fun awaitEntered() {
        check(entered.await(5L, TimeUnit.SECONDS)) { "$label was not entered" }
    }

    fun release() = released.countDown()
}
