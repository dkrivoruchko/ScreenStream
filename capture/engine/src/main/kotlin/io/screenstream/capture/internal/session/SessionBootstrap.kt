package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.screenstream.capture.internal.capture.CaptureOwner
import io.screenstream.capture.internal.capture.EglPlatform
import io.screenstream.capture.internal.capture.GlesPlatform
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.ProjectionStopCompletion
import io.screenstream.capture.internal.capture.TargetPlatform
import io.screenstream.capture.internal.metrics.MetricsAttachment
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.NonInlineDispatcher

/** Prepared before posting, then installed as a unit when first Control entry commits the transfer. */
internal class SessionGraph(
    internal val controlLane: ControlLane,
    internal val captureLink: CaptureLink,
    private val captureOwner: CaptureOwner,
    internal val metricsAttachment: MetricsAttachment,
) {
    internal fun bindProjectionLocked(projection: MediaProjection) {
        captureLink.bindOwnerLocked(captureOwner, projection)
    }
}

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
    private val projectionStopCompletion: ProjectionStopCompletion,
) {
    internal class FirstControlTask(bootstrap: SessionBootstrap) : Runnable {
        @Volatile
        private var bootstrap: SessionBootstrap? = bootstrap

        override fun run() {
            bootstrap?.runFirstControlTask(this)
        }

        internal fun detach() {
            bootstrap = null
        }
    }

    internal fun dispatch() {
        val accepted = try {
            workerDispatcher.tryDispatch {
                try {
                    runBootstrap()
                } catch (failure: Exception) {
                    reportBootstrapFailure(failure)
                    retireAfterCutoff()
                }
            }
        } catch (failure: Exception) {
            reportBootstrapFailure(failure)
            return
        }
        if (!accepted) {
            reportBootstrapFailure(IllegalStateException("Bootstrap dispatch was rejected"))
            return
        }
        coordinator.onBootstrapDispatchAccepted(ownership)
    }

    private fun reportBootstrapFailure(failure: Exception) {
        try {
            coordinator.onBootstrapFailure(ownership, failure)
        } catch (_: Exception) {
            // Failure reporting can run terminal publication inline. Keep any outstanding retirement obligations.
        }
    }

    internal fun requestRetirement() {
        val dispatchFailure = try {
            if (workerDispatcher.tryDispatch(::retireAfterCutoff)) null
            else IllegalStateException("Bootstrap retirement dispatch was rejected")
        } catch (failure: Exception) {
            failure
        }
        // A retained retirement path can claim stop and race this failure to complete the shared result.
        if ((dispatchFailure != null) && ownership.hasUnclaimedProjectionStop()) {
            projectionStopCompletion.completeExceptionally(dispatchFailure)
        }
    }

    private fun runBootstrap() {
        if (retireIfCutoff()) return
        val controlThread = handlerThreadPlatform.newThread(CONTROL_THREAD_NAME)
        val controlHandler = startLane(BootstrapOwnership.Lane.Control, controlThread) ?: return
        val captureThread = handlerThreadPlatform.newThread(CAPTURE_THREAD_NAME)
        val captureHandler = startLane(BootstrapOwnership.Lane.Capture, captureThread) ?: return

        val controlLane = ControlLane(
            controlThread = controlThread,
            controlHandler = controlHandler,
            handlerTaskPoster = handlerTaskPoster,
        )
        val captureLink = CaptureLink(coordinator)
        val captureOwner = CaptureOwner(
            captureThread = captureThread,
            captureHandler = captureHandler,
            projectionCallbackHandler = handlerThreadPlatform.newHandler(Looper.getMainLooper()),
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
        val graph = SessionGraph(
            controlLane = controlLane,
            captureLink = captureLink,
            captureOwner = captureOwner,
            metricsAttachment = MetricsAttachment(
                workerDispatcher = workerDispatcher,
                sourceSelection = metricsSourceSelection,
                requestControlTurn = coordinator::requestControlTurn,
            ),
        )
        postFirstControlTask(graph)
    }

    private fun postFirstControlTask(graph: SessionGraph) {
        val firstControlTask = FirstControlTask(this)
        if (!coordinator.reserveFirstControlPost(ownership, firstControlTask, graph)) {
            retireAfterCutoff()
            return
        }
        val accepted = try {
            graph.controlLane.post(firstControlTask)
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
            reportBootstrapFailure(failure)
            retireAfterCutoff()
            return
        } ?: return
        when (entry) {
            is BootstrapOwnership.FirstControlEntry.TransferAllowed -> coordinator.enterControlTurn(entry.graph.controlLane)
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
            val looper = handlerThreadPlatform.awaitLooper(thread)
                ?: throw IllegalStateException("$lane HandlerThread returned no Looper")
            if (retireIfCutoff()) return null
            handler = handlerThreadPlatform.newHandler(looper)
            return handler
        } finally {
            ownership.finishLaneHandlerSetup(lane, thread, handler)
        }
    }

    private fun startLane(lane: BootstrapOwnership.Lane, thread: HandlerThread): Handler? {
        ownership.recordLaneThread(lane, thread)
        if (coordinator.claimLaneStart(ownership, lane, thread) == BootstrapOwnership.LaneStartDecision.Cutoff) {
            retireAfterCutoff()
            return null
        }
        try {
            handlerThreadPlatform.start(thread)
        } catch (failure: Exception) {
            try {
                ownership.finishLaneStart(lane, thread, started = false)
            } catch (_: Exception) {
            }
            throw failure
        }
        ownership.finishLaneStart(lane, thread, started = true)
        if (retireIfCutoff()) return null
        val handler = prepareLaneHandler(lane, thread) ?: return null
        if (retireIfCutoff()) return null
        return handler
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
            ownership.claimLaneQuit(BootstrapOwnership.Lane.Capture)?.let(::requestLaneQuit)
        } catch (_: Exception) {
        }
        try {
            ownership.claimLaneQuit(BootstrapOwnership.Lane.Control)?.let(::requestLaneQuit)
        } catch (_: Exception) {
        }
    }

    private fun retireProjection() {
        val claim = ownership.claimProjectionStop() ?: return
        try {
            claim.projection.stop()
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
