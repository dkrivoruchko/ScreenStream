package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import io.screenstream.capture.internal.capture.SessionCaptureOwner
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.internal.encoding.EncoderSessionOwner
import io.screenstream.capture.internal.metrics.SessionMetricsOwner
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import java.util.concurrent.atomic.AtomicReference

/**
 * Builds one session's owner graph and starts its Control and Capture lanes off the caller thread.
 *
 * The application main Looper receives projection notifications and can outlive both lanes. Bootstrap retains
 * the projection and lanes until actual first Control entry and transfer through [BootstrapOwnership]. First
 * Active independently requires an acceptance return from both Bootstrap dispatch and the first Control post.
 *
 * Before transfer, a Bootstrap path that claims projection stop reports its result before requesting lane quit.
 * After cleanup dispatch fails, Bootstrap can report that failure to the shared result if it observes an
 * unclaimed stop. After transfer, Capture reports the stop result.
 */
internal class SessionBootstrap(
    private val coordinator: SessionCoordinator,
    private val ownership: BootstrapOwnership,
    private val workerDispatcher: NonInlineDispatcher,
    private val handlerThreadPlatform: HandlerThreadPlatform,
    private val handlerTaskPoster: HandlerTaskPoster,
    private val metricsSourceSelection: SessionMetricsSourceSelection,
    private val readbackClock: ElapsedRealtimeClock,
    private val platformSdkInt: Int,
    private val projectionPlatform: ProjectionPlatform,
    private val eglPlatform: EglPlatform,
    private val glesPlatform: GlesPlatform,
    private val targetPlatform: TargetPlatform,
    private val encoderSessionOwner: EncoderSessionOwner,
    private val projectionStopCompletion: ProjectionStopCompletion,
    private val projectionStop: ProjectionStop = AndroidBootstrapProjectionStop,
) {
    internal fun interface ProjectionStop {
        fun stop(projection: MediaProjection)
    }

    internal class PreparedGraph(
        internal val executor: SessionControlExecutor,
        internal val captureLink: SessionCaptureLink,
        internal val captureOwner: SessionCaptureOwner,
        internal val metricsOwner: SessionMetricsOwner,
        internal val encodingLink: SessionEncodingLink,
    )

    internal class FirstControlTask(bootstrap: SessionBootstrap) : Runnable {
        private val bootstrap = AtomicReference<SessionBootstrap?>(bootstrap)

        override fun run() {
            bootstrap.get()?.runFirstControlTask(this)
        }

        internal fun detach() {
            bootstrap.set(null)
        }
    }

    internal fun dispatch() {
        val accepted = try {
            workerDispatcher.tryDispatch {
                try {
                    runBootstrap()
                } catch (failure: Exception) {
                    try {
                        coordinator.onBootstrapFailure(ownership, failure)
                    } catch (_: Exception) {
                    }
                    retireAfterCutoff()
                }
            }
        } catch (failure: Exception) {
            try {
                coordinator.onBootstrapFailure(ownership, failure)
            } catch (_: Exception) {
            }
            return
        }
        if (!accepted) {
            try {
                coordinator.onBootstrapFailure(ownership, IllegalStateException("Bootstrap dispatch was rejected"))
            } catch (_: Exception) {
            }
            return
        }
        coordinator.onBootstrapDispatchAccepted(ownership)
    }

    internal fun requestBootstrapRetirement() {
        val failure = try {
            if (workerDispatcher.tryDispatch(::retireAfterCutoff)) null
            else IllegalStateException("Bootstrap retirement dispatch was rejected")
        } catch (failure: Exception) {
            failure
        }
        // A retained retirement path can claim stop and race this failure to complete the shared result.
        if ((failure != null) && ownership.hasUnclaimedProjectionStop()) {
            try {
                projectionStopCompletion.completeExceptionally(failure)
            } catch (completionFailure: Exception) {
                if (!projectionStopCompletion.isCompleted) throw completionFailure
            }
        }
    }

    private fun runBootstrap() {
        if (retireIfCutoff()) return
        val controlThread = handlerThreadPlatform.newThread(CONTROL_THREAD_NAME)
        ownership.recordControlThread(controlThread)
        if (!startControlThread(controlThread)) return
        if (retireIfCutoff()) return
        val controlHandler = prepareLaneHandler(BootstrapOwnership.Lane.Control, controlThread) ?: return
        if (retireIfCutoff()) return

        val captureThread = handlerThreadPlatform.newThread(CAPTURE_THREAD_NAME)
        ownership.recordCaptureThread(captureThread)
        if (!startCaptureThread(captureThread)) return
        if (retireIfCutoff()) return
        val captureHandler = prepareLaneHandler(BootstrapOwnership.Lane.Capture, captureThread) ?: return
        if (retireIfCutoff()) return

        val executor = SessionControlExecutor(
            coordinator = coordinator,
            controlThread = controlThread,
            controlHandler = controlHandler,
            handlerTaskPoster = handlerTaskPoster,
        )
        val captureLink = SessionCaptureLink(coordinator)
        val captureOwner = SessionCaptureOwner(
            captureThread = captureThread,
            captureHandler = captureHandler,
            projectionCallbackHandler = handlerThreadPlatform.handler(Looper.getMainLooper()),
            handlerTaskPoster = handlerTaskPoster,
            factPort = captureLink,
            readbackClock = readbackClock,
            platformSdkInt = platformSdkInt,
            projectionPlatform = projectionPlatform,
            eglPlatform = eglPlatform,
            glesPlatform = glesPlatform,
            targetPlatform = targetPlatform,
            projectionStopCompletion = projectionStopCompletion,
        )
        val preparedGraph = PreparedGraph(
            executor = executor,
            captureLink = captureLink,
            captureOwner = captureOwner,
            metricsOwner = SessionMetricsOwner(
                workerDispatcher = workerDispatcher,
                sourceSelection = metricsSourceSelection,
                requestControlTurn = coordinator::signalControl,
            ),
            encodingLink = SessionEncodingLink(
                coordinator = coordinator,
                owner = encoderSessionOwner,
            ),
        )
        val firstControlTask = FirstControlTask(this)
        if (!coordinator.reserveFirstControlPost(ownership, firstControlTask, preparedGraph)) {
            retireAfterCutoff()
            return
        }
        val accepted = try {
            handlerTaskPoster.post(controlHandler, firstControlTask)
        } catch (failure: Exception) {
            try {
                ownership.recordFirstControlPostResult(firstControlTask, accepted = false)
            } catch (_: Exception) {
            }
            throw failure
        } catch (failure: Throwable) {
            ownership.recordFirstControlPostInterruption(firstControlTask)
            throw failure
        }
        ownership.recordFirstControlPostResult(firstControlTask, accepted)
        if (accepted) {
            coordinator.onFirstControlPostAccepted(ownership)
        } else {
            coordinator.onBootstrapFailure(ownership, IllegalStateException("First Control post was rejected"))
        }
        retireIfCutoff()
    }

    private fun runFirstControlTask(task: FirstControlTask) {
        val entry = try {
            coordinator.enterFirstControlTask(ownership, task)
        } catch (failure: Exception) {
            try {
                coordinator.onBootstrapFailure(ownership, failure)
            } catch (_: Exception) {
            }
            retireAfterCutoff()
            return
        } ?: return
        when (entry) {
            is BootstrapOwnership.FirstControlEntry.TransferAllowed -> entry.graph.executor.enterTurn()
            BootstrapOwnership.FirstControlEntry.CutoffInert -> retireAfterCutoff()
        }
    }

    private fun prepareLaneHandler(lane: BootstrapOwnership.Lane, thread: HandlerThread): Handler? {
        if (!ownership.claimLaneHandlerSetup(lane, thread)) {
            retireAfterCutoff()
            return null
        }
        var handler: Handler? = null
        try {
            val looper = handlerThreadPlatform.looper(thread)
                ?: throw IllegalStateException("$lane HandlerThread returned no Looper")
            if (retireIfCutoff()) return null
            handler = handlerThreadPlatform.handler(looper)
            return handler
        } finally {
            ownership.finishLaneHandlerSetup(lane, thread, handler)
        }
    }

    private fun startControlThread(thread: HandlerThread): Boolean {
        if (coordinator.claimControlThreadStart(ownership, thread) == BootstrapOwnership.LaneStartDecision.Cutoff) {
            retireAfterCutoff()
            return false
        }
        try {
            handlerThreadPlatform.start(thread)
        } catch (failure: Exception) {
            try {
                ownership.recordControlThreadStartFailure(thread)
            } catch (_: Exception) {
            }
            throw failure
        }
        ownership.recordControlThreadStarted(thread)
        return true
    }

    private fun startCaptureThread(thread: HandlerThread): Boolean {
        if (coordinator.claimCaptureThreadStart(ownership, thread) == BootstrapOwnership.LaneStartDecision.Cutoff) {
            retireAfterCutoff()
            return false
        }
        try {
            handlerThreadPlatform.start(thread)
        } catch (failure: Exception) {
            try {
                ownership.recordCaptureThreadStartFailure(thread)
            } catch (_: Exception) {
            }
            throw failure
        }
        ownership.recordCaptureThreadStarted(thread)
        return true
    }

    private fun retireIfCutoff(): Boolean {
        if (!coordinator.fenceBootstrapIfAdmissionClosed(ownership)) return false
        retireAfterCutoff()
        return true
    }

    private fun retireAfterCutoff() {
        try {
            retireProjection()
        } catch (_: Exception) {
        }
        try {
            ownership.claimCaptureLaneQuit()?.let(::requestLaneQuit)
        } catch (_: Exception) {
        }
        try {
            ownership.claimControlLaneQuit()?.let(::requestLaneQuit)
        } catch (_: Exception) {
        }
    }

    private object AndroidBootstrapProjectionStop : ProjectionStop {
        override fun stop(projection: MediaProjection) {
            projection.stop()
        }
    }

    private fun retireProjection() {
        val claim = ownership.claimProjectionStop() ?: return
        try {
            projectionStop.stop(claim.projection)
        } catch (failure: Exception) {
            try {
                ownership.recordProjectionStopFailure(claim)
            } catch (_: Exception) {
            }
            projectionStopCompletion.completeExceptionally(failure)
            return
        }
        ownership.recordProjectionStopReturned(claim)
        projectionStopCompletion.complete()
    }

    private fun requestLaneQuit(claim: BootstrapOwnership.LaneQuitClaim) {
        var quitRequested: Boolean? = null
        try {
            quitRequested = claim.thread.quitSafely()
        } finally {
            ownership.finishLaneQuitAttempt(claim, quitRequested)
        }
    }

    private companion object {
        private const val CONTROL_THREAD_NAME: String = AndroidCaptureRuntime.THREAD_NAME_PREFIX + "Control"
        private const val CAPTURE_THREAD_NAME: String = AndroidCaptureRuntime.THREAD_NAME_PREFIX + "Capture"
    }
}
