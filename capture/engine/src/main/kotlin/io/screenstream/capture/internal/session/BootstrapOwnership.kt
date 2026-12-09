package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread

/**
 * Owns the accepted projection and constructed lanes until the coordinator commits their transfer.
 * After cutoff, Bootstrap retains any untransferred resources for retirement.
 *
 * Runnable entry can race the return from posting. The coordinator binds Capture to the projection and commits the
 * ownership transfer before installing the prepared graph. If cutoff wins, entry records arrival without transferring
 * ownership.
 *
 * The first Control task claims entry before reading the startup clock. A false post or an ordinary post exception
 * that wins before entry revokes the exact task and releases its graph. A revoked runnable is inert. An entry claim
 * or task release detaches the runnable's reference to Bootstrap. If entry is claimed during posting, Bootstrap
 * retains the task identity until the submission settles. If entry wins, the entered task retains its settlement
 * obligations. An ordinary submission failure offers `InternalFailure` through the owner in effect. First `Active`
 * still requires both normal acceptance returns. If an accepted post is still awaiting entry, entry or a cutoff
 * Control quit attempt that returns `false` releases the retained task references. Cutoff can revoke unentered work
 * after an interrupted submission. Until then, a later entry of that work is refused.
 */
internal class BootstrapOwnership {
    internal enum class LaneStartDecision { Admitted, Cutoff, }

    internal enum class Lane { Control, Capture, }

    internal sealed interface FirstControlEntry {
        class TransferAllowed(
            internal val acceptedProjection: MediaProjection,
            internal val graph: SessionBootstrap.PreparedGraph,
        ) : FirstControlEntry

        data object CutoffInert : FirstControlEntry
    }

    internal class ProjectionStopClaim(internal val projection: MediaProjection)

    internal class LaneQuitClaim(internal val lane: Lane, internal val thread: HandlerThread)

    private enum class FirstControlTransferState { Pending, Transferred, CutoffInert, }

    private enum class ProjectionStopState { NotOwned, Owned, StopClaimed, StopFailed, }

    private enum class LaneState { Absent, Constructed, StartCalling, Started, StartFailed, QuitCalling, QuitAttemptFinished, }

    private enum class FirstControlPostState { Absent, Calling, EntryObservedDuringCall, AwaitingEntry, Interrupted, Settled, }

    private val gate = Any()

    private var firstControlTransferState: FirstControlTransferState = FirstControlTransferState.Pending
    private var projectionStopState: ProjectionStopState = ProjectionStopState.NotOwned
    private var firstControlPostState: FirstControlPostState = FirstControlPostState.Absent

    private var acceptedProjection: MediaProjection? = null

    private var controlThread: HandlerThread? = null
    private var controlHandler: Handler? = null
    private var controlLaneState: LaneState = LaneState.Absent

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var captureLaneState: LaneState = LaneState.Absent

    private var laneHandlerSetup: Lane? = null
    private var firstControlTask: SessionBootstrap.FirstControlTask? = null
    private var preparedFirstControlEntry: FirstControlEntry.TransferAllowed? = null

    internal fun adoptAcceptedProjection(mediaProjection: MediaProjection) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(projectionStopState == ProjectionStopState.NotOwned)
        acceptedProjection = mediaProjection
        projectionStopState = ProjectionStopState.Owned
    }

    /**
     * Closes ownership transfer and drops the prepared entry. An interrupted post is released; any other pending
     * first-post settlement obligation remains.
     */
    internal fun fenceFirstControlTransfer(): Boolean = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Pending) return false
        firstControlTransferState = FirstControlTransferState.CutoffInert
        preparedFirstControlEntry = null
        if (firstControlPostState == FirstControlPostState.Interrupted) releaseFirstControlPostReferences()
        return true
    }

    internal fun recordControlThread(thread: HandlerThread) = synchronized(gate) {
        check((firstControlTransferState == FirstControlTransferState.Pending) || (firstControlTransferState == FirstControlTransferState.CutoffInert))
        check((controlLaneState == LaneState.Absent) && (controlThread == null))
        controlThread = thread
        controlLaneState = LaneState.Constructed
    }

    internal fun claimControlThreadStart(thread: HandlerThread): LaneStartDecision =
        synchronized(gate) { claimLaneStart(Lane.Control, thread) }

    internal fun recordControlThreadStarted(thread: HandlerThread) = synchronized(gate) {
        check(controlThread === thread && controlLaneState == LaneState.StartCalling)
        controlLaneState = LaneState.Started
    }

    internal fun recordControlThreadStartFailure(thread: HandlerThread) = synchronized(gate) {
        check(controlThread === thread && controlLaneState == LaneState.StartCalling)
        controlLaneState = LaneState.StartFailed
    }

    internal fun recordCaptureThread(thread: HandlerThread) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending || firstControlTransferState == FirstControlTransferState.CutoffInert)
        check(captureLaneState == LaneState.Absent && captureThread == null)
        captureThread = thread
        captureLaneState = LaneState.Constructed
    }

    internal fun claimCaptureThreadStart(thread: HandlerThread): LaneStartDecision =
        synchronized(gate) { claimLaneStart(Lane.Capture, thread) }

    internal fun recordCaptureThreadStarted(thread: HandlerThread) = synchronized(gate) {
        check(captureThread === thread && captureLaneState == LaneState.StartCalling)
        captureLaneState = LaneState.Started
    }

    internal fun recordCaptureThreadStartFailure(thread: HandlerThread) = synchronized(gate) {
        check(captureThread === thread && captureLaneState == LaneState.StartCalling)
        captureLaneState = LaneState.StartFailed
    }

    internal fun claimLaneHandlerSetup(lane: Lane, thread: HandlerThread): Boolean = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Pending) return false
        check(laneHandlerSetup == null)
        when (lane) {
            Lane.Control -> check(controlThread === thread && controlLaneState == LaneState.Started && controlHandler == null)
            Lane.Capture -> check(captureThread === thread && captureLaneState == LaneState.Started && captureHandler == null)
        }
        laneHandlerSetup = lane
        true
    }

    internal fun finishLaneHandlerSetup(lane: Lane, thread: HandlerThread, handler: Handler?) = synchronized(gate) {
        check(laneHandlerSetup == lane)
        when (lane) {
            Lane.Control -> check(controlThread === thread)
            Lane.Capture -> check(captureThread === thread)
        }
        laneHandlerSetup = null
        if (firstControlTransferState == FirstControlTransferState.Pending) {
            when (lane) {
                Lane.Control -> controlHandler = handler
                Lane.Capture -> captureHandler = handler
            }
        }
        clearSettledLaneReferences(lane)
    }

    internal fun reserveFirstControlPost(task: SessionBootstrap.FirstControlTask, graph: SessionBootstrap.PreparedGraph) =
        synchronized(gate) {
            check(firstControlPostState == FirstControlPostState.Absent)
            check(firstControlTask == null && preparedFirstControlEntry == null)
            preparedFirstControlEntry = FirstControlEntry.TransferAllowed(requireTransferableProjection(), graph)
            firstControlTask = task
            firstControlPostState = FirstControlPostState.Calling
        }

    internal fun recordFirstControlPostResult(task: SessionBootstrap.FirstControlTask, accepted: Boolean) = synchronized(gate) {
        check(firstControlTask === task)
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferences()

            FirstControlPostState.Calling -> if (accepted && firstControlTransferState == FirstControlTransferState.Pending) {
                firstControlPostState = FirstControlPostState.AwaitingEntry
            } else {
                releaseFirstControlPostReferences()
            }

            else -> error("First Control post returned from an invalid state: $firstControlPostState")
        }
        clearSettledLaneReferences(Lane.Control)
    }

    internal fun recordFirstControlPostInterruption(task: SessionBootstrap.FirstControlTask) = synchronized(gate) {
        if (firstControlTask !== task) return@synchronized
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferences()

            FirstControlPostState.Calling -> if (firstControlTransferState == FirstControlTransferState.CutoffInert) {
                releaseFirstControlPostReferences()
            } else {
                firstControlPostState = FirstControlPostState.Interrupted
            }

            else -> Unit
        }
        clearSettledLaneReferences(Lane.Control)
    }

    internal fun claimFirstControlEntry(task: SessionBootstrap.FirstControlTask): FirstControlEntry? = synchronized(gate) {
        if (firstControlTask !== task) return null
        if (firstControlPostState != FirstControlPostState.Calling && firstControlPostState != FirstControlPostState.AwaitingEntry) return null

        val entry = when (firstControlTransferState) {
            FirstControlTransferState.Pending -> checkNotNull(preparedFirstControlEntry)
            FirstControlTransferState.CutoffInert -> FirstControlEntry.CutoffInert
            FirstControlTransferState.Transferred -> error("First Control task entered more than once")
        }
        if (firstControlPostState == FirstControlPostState.Calling) {
            firstControlPostState = FirstControlPostState.EntryObservedDuringCall
            preparedFirstControlEntry = null
            task.detach()
        } else {
            releaseFirstControlPostReferences()
        }
        return entry
    }

    internal fun prevalidateFirstControlTransfer(projection: MediaProjection) = synchronized(gate) {
        check(requireTransferableProjection() === projection)
        check(firstControlPostState == FirstControlPostState.EntryObservedDuringCall || firstControlPostState == FirstControlPostState.Settled)
    }

    internal fun commitFirstControlTransfer() = synchronized(gate) {
        firstControlTransferState = FirstControlTransferState.Transferred
        projectionStopState = ProjectionStopState.NotOwned
        acceptedProjection = null
        controlThread = null
        controlHandler = null
        controlLaneState = LaneState.Absent
        captureThread = null
        captureHandler = null
        captureLaneState = LaneState.Absent
    }

    internal fun claimProjectionStop(): ProjectionStopClaim? = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.CutoffInert || projectionStopState != ProjectionStopState.Owned) {
            return null
        }
        val projection = checkNotNull(acceptedProjection)
        projectionStopState = ProjectionStopState.StopClaimed
        return ProjectionStopClaim(projection)
    }

    internal fun hasUnclaimedProjectionStop(): Boolean = synchronized(gate) {
        firstControlTransferState == FirstControlTransferState.CutoffInert && projectionStopState == ProjectionStopState.Owned
    }

    internal fun recordProjectionStopReturned(claim: ProjectionStopClaim) = synchronized(gate) {
        check(projectionStopState == ProjectionStopState.StopClaimed)
        check(acceptedProjection === claim.projection)
        acceptedProjection = null
        projectionStopState = ProjectionStopState.NotOwned
    }

    internal fun recordProjectionStopFailure(claim: ProjectionStopClaim) = synchronized(gate) {
        check(projectionStopState == ProjectionStopState.StopClaimed)
        check(acceptedProjection === claim.projection)
        projectionStopState = ProjectionStopState.StopFailed
    }

    internal fun claimControlLaneQuit(): LaneQuitClaim? = synchronized(gate) { claimLaneQuit(Lane.Control) }

    internal fun claimCaptureLaneQuit(): LaneQuitClaim? = synchronized(gate) { claimLaneQuit(Lane.Capture) }

    internal fun finishLaneQuitAttempt(claim: LaneQuitClaim, quitRequested: Boolean?) = synchronized(gate) {
        when (claim.lane) {
            Lane.Control -> {
                check(controlThread === claim.thread && controlLaneState == LaneState.QuitCalling)
                controlLaneState = LaneState.QuitAttemptFinished
                if (quitRequested == false && firstControlPostState == FirstControlPostState.AwaitingEntry) {
                    releaseFirstControlPostReferences()
                }
            }

            Lane.Capture -> {
                check(captureThread === claim.thread && captureLaneState == LaneState.QuitCalling)
                captureLaneState = LaneState.QuitAttemptFinished
            }
        }
        clearSettledLaneReferences(claim.lane)
    }

    private fun clearSettledLaneReferences(lane: Lane) {
        if (laneHandlerSetup == lane) return
        when (lane) {
            Lane.Control -> {
                if (controlLaneState != LaneState.QuitAttemptFinished ||
                    firstControlPostState == FirstControlPostState.Calling ||
                    firstControlPostState == FirstControlPostState.EntryObservedDuringCall
                ) return
                controlThread = null
                controlHandler = null
            }

            Lane.Capture -> {
                if (captureLaneState != LaneState.QuitAttemptFinished) return
                captureThread = null
                captureHandler = null
            }
        }
    }

    private fun requireTransferableProjection(): MediaProjection {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(projectionStopState == ProjectionStopState.Owned)
        check(controlLaneState == LaneState.Started)
        check(captureLaneState == LaneState.Started)
        checkNotNull(controlThread)
        checkNotNull(controlHandler)
        checkNotNull(captureThread)
        checkNotNull(captureHandler)
        return checkNotNull(acceptedProjection)
    }

    private fun claimLaneQuit(lane: Lane): LaneQuitClaim? {
        if (firstControlTransferState != FirstControlTransferState.CutoffInert) return null
        val thread: HandlerThread
        when (lane) {
            Lane.Control -> {
                if (controlLaneState != LaneState.Constructed && controlLaneState != LaneState.Started && controlLaneState != LaneState.StartFailed) {
                    return null
                }
                thread = checkNotNull(controlThread)
                controlLaneState = LaneState.QuitCalling
            }

            Lane.Capture -> {
                if (captureLaneState != LaneState.Constructed && captureLaneState != LaneState.Started && captureLaneState != LaneState.StartFailed) {
                    return null
                }
                thread = checkNotNull(captureThread)
                captureLaneState = LaneState.QuitCalling
            }
        }
        return LaneQuitClaim(lane, thread)
    }

    private fun claimLaneStart(lane: Lane, thread: HandlerThread): LaneStartDecision {
        return when (firstControlTransferState) {
            FirstControlTransferState.Pending -> {
                when (lane) {
                    Lane.Control -> {
                        check(controlThread === thread && controlLaneState == LaneState.Constructed)
                        controlLaneState = LaneState.StartCalling
                    }

                    Lane.Capture -> {
                        check(captureThread === thread && captureLaneState == LaneState.Constructed)
                        captureLaneState = LaneState.StartCalling
                    }
                }
                LaneStartDecision.Admitted
            }

            FirstControlTransferState.CutoffInert -> LaneStartDecision.Cutoff
            FirstControlTransferState.Transferred -> error("$lane lane start claimed after Bootstrap ownership ended")
        }
    }

    private fun releaseFirstControlPostReferences() {
        firstControlPostState = FirstControlPostState.Settled
        firstControlTask?.detach()
        firstControlTask = null
        preparedFirstControlEntry = null
    }
}
