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
        if ((failure != null) && ownership.hasUnclaimedProjectionStop()) projectionStopCompletion.completeExceptionally(failure)
    }

    private fun runBootstrap() {
        val controlThread = handlerThreadPlatform.newThread(CONTROL_THREAD_NAME)
        ownership.recordControlThread(controlThread)
        if (!startControlThread(controlThread)) return
        if (retireIfCutoff()) return
        val controlLooper = handlerThreadPlatform.looper(controlThread)
            ?: throw IllegalStateException("Control HandlerThread returned no Looper")
        if (retireIfCutoff()) return
        val controlHandler = handlerThreadPlatform.handler(controlLooper)
        ownership.recordControlHandler(controlThread, controlHandler)
        if (retireIfCutoff()) return

        val captureThread = handlerThreadPlatform.newThread(CAPTURE_THREAD_NAME)
        ownership.recordCaptureThread(captureThread)
        if (!startCaptureThread(captureThread)) return
        if (retireIfCutoff()) return
        val captureLooper = handlerThreadPlatform.looper(captureThread)
            ?: throw IllegalStateException("Capture HandlerThread returned no Looper")
        if (retireIfCutoff()) return
        val captureHandler = handlerThreadPlatform.handler(captureLooper)
        ownership.recordCaptureHandler(captureThread, captureHandler)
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
            projectionCallbackHandler = Handler(Looper.getMainLooper()),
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
        val firstControlTask = object : Runnable {
            override fun run() {
                val entry = try {
                    coordinator.enterFirstControlTask(ownership, executor, this, preparedGraph)
                } catch (failure: Exception) {
                    try {
                        coordinator.onBootstrapFailure(ownership, failure)
                    } catch (_: Exception) {
                    }
                    retireAfterCutoff()
                    return
                }
                when (entry) {
                    is BootstrapOwnership.FirstControlEntry.TransferAllowed -> executor.enterTurn()
                    BootstrapOwnership.FirstControlEntry.CutoffInert -> retireAfterCutoff()
                }
            }
        }
        ownership.retainFirstControlTask(executor, firstControlTask)
        if (discardFirstControlTaskAndRetireIfCutoff(executor, firstControlTask)) return
        ownership.recordFirstControlPostAttempt(executor, firstControlTask)
        val accepted = try {
            handlerTaskPoster.post(controlHandler, firstControlTask)
        } catch (failure: Exception) {
            try {
                ownership.recordFirstControlPostException(executor, firstControlTask)
            } catch (_: Exception) {
            }
            throw failure
        }
        ownership.recordFirstControlPostResult(executor, firstControlTask, accepted)
        if (accepted) {
            coordinator.onFirstControlPostAccepted(ownership)
        } else {
            coordinator.onBootstrapFailure(ownership, IllegalStateException("First Control post was rejected"))
        }
        retireIfCutoff()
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

    private fun discardFirstControlTaskAndRetireIfCutoff(executor: SessionControlExecutor, task: Runnable): Boolean {
        if (!coordinator.fenceBootstrapIfAdmissionClosed(ownership)) return false
        ownership.discardUnpostedFirstControlTask(executor, task)
        retireAfterCutoff()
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
        val quitRequested = try {
            claim.thread.quitSafely()
        } catch (_: Exception) {
            try {
                ownership.recordLaneQuitFailure(claim)
            } catch (_: Exception) {
            }
            return
        }
        ownership.recordLaneQuitReturned(claim, quitRequested)
    }

    private companion object {
        private const val CONTROL_THREAD_NAME: String = AndroidCaptureRuntime.THREAD_NAME_PREFIX + "Control"
        private const val CAPTURE_THREAD_NAME: String = AndroidCaptureRuntime.THREAD_NAME_PREFIX + "Capture"
    }
}
