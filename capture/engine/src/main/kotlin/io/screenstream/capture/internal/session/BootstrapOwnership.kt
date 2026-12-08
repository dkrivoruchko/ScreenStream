package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread

/**
 * Owns the accepted projection and constructed lanes until the coordinator commits their transfer.
 * After cutoff, Bootstrap retains any untransferred resources for retirement.
 *
 * Runnable entry can race the return from posting. The coordinator calls [commitFirstControlTransfer] only
 * after it installs the graph and Capture adopts the projection. If cutoff wins, entry records arrival
 * without transferring ownership.
 *
 * Once entry is observed during posting, the post return or throw releases the retained references. With no
 * observed entry, false proves non-entry. After a thrown [Exception], retain the references until entry or
 * a Control quit attempt returns false during cutoff. Cutoff observed before the post attempt releases the
 * unposted references. Cutoff racing that check can still leave a post to settle.
 */
internal class BootstrapOwnership {
    internal enum class LaneStartDecision { Admitted, Cutoff, }

    internal enum class Lane { Control, Capture, }

    internal sealed interface FirstControlEntry {
        class TransferAllowed(internal val acceptedProjection: MediaProjection) : FirstControlEntry
        data object CutoffInert : FirstControlEntry
    }

    internal class ProjectionStopClaim(internal val projection: MediaProjection)

    internal class LaneQuitClaim(internal val lane: Lane, internal val thread: HandlerThread)

    private enum class FirstControlTransferState { Pending, Transferred, CutoffInert, }

    private enum class ProjectionStopState { NotOwned, Owned, StopClaimed, StopFailed, }

    private enum class LaneState { Absent, Constructed, StartCalling, Started, StartFailed, QuitCalling, RetainedAfterQuitAttempt, }

    private enum class FirstControlPostState { Absent, Rooted, Calling, EntryObservedDuringCall, AwaitingEntry, Settled, }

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

    private var firstControlExecutor: SessionControlExecutor? = null
    private var firstControlTask: Runnable? = null
    private var preparedFirstControlEntry: FirstControlEntry.TransferAllowed? = null

    internal fun adoptAcceptedProjection(mediaProjection: MediaProjection) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(projectionStopState == ProjectionStopState.NotOwned)
        acceptedProjection = mediaProjection
        projectionStopState = ProjectionStopState.Owned
    }

    /** Closes ownership transfer while retaining any existing first-post settlement obligation. */
    internal fun fenceFirstControlTransfer(): Boolean = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Pending) return false
        firstControlTransferState = FirstControlTransferState.CutoffInert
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

    internal fun recordControlHandler(thread: HandlerThread, handler: Handler) = synchronized(gate) {
        check(controlThread === thread)
        check(controlLaneState == LaneState.Started || controlLaneState == LaneState.QuitCalling || controlLaneState == LaneState.RetainedAfterQuitAttempt)
        check(controlHandler == null)
        controlHandler = handler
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

    internal fun recordCaptureHandler(thread: HandlerThread, handler: Handler) = synchronized(gate) {
        check(captureThread === thread)
        check(captureLaneState == LaneState.Started || captureLaneState == LaneState.QuitCalling || captureLaneState == LaneState.RetainedAfterQuitAttempt)
        check(captureHandler == null)
        captureHandler = handler
    }

    internal fun retainFirstControlTask(executor: SessionControlExecutor, task: Runnable) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending || firstControlTransferState == FirstControlTransferState.CutoffInert)
        check(firstControlPostState == FirstControlPostState.Absent)
        check(firstControlExecutor == null && firstControlTask == null && preparedFirstControlEntry == null)
        val preparedEntry = if (firstControlTransferState == FirstControlTransferState.Pending) {
            FirstControlEntry.TransferAllowed(requireTransferableProjection())
        } else {
            null
        }
        firstControlExecutor = executor
        firstControlTask = task
        preparedFirstControlEntry = preparedEntry
        firstControlPostState = FirstControlPostState.Rooted
    }

    internal fun recordFirstControlPostAttempt(executor: SessionControlExecutor, task: Runnable) = synchronized(gate) {
        check(firstControlExecutor === executor && firstControlTask === task)
        check(firstControlPostState == FirstControlPostState.Rooted)
        firstControlPostState = FirstControlPostState.Calling
    }

    internal fun recordFirstControlPostResult(executor: SessionControlExecutor, task: Runnable, accepted: Boolean) = synchronized(gate) {
        check(firstControlExecutor === executor && firstControlTask === task)
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferences()

            FirstControlPostState.Calling -> if (accepted) {
                firstControlPostState = FirstControlPostState.AwaitingEntry
            } else {
                releaseFirstControlPostReferences()
                check(firstControlTransferState != FirstControlTransferState.Transferred)
            }

            else -> error("First Control post returned from an invalid state: $firstControlPostState")
        }
    }

    internal fun recordFirstControlPostException(executor: SessionControlExecutor, task: Runnable) = synchronized(gate) {
        check(firstControlExecutor === executor && firstControlTask === task)
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferences()
            FirstControlPostState.Calling -> firstControlPostState = FirstControlPostState.AwaitingEntry
            else -> error("First Control post threw from an invalid state: $firstControlPostState")
        }
    }

    internal fun discardUnpostedFirstControlTask(executor: SessionControlExecutor, task: Runnable) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.CutoffInert)
        check(firstControlExecutor === executor && firstControlTask === task)
        check(firstControlPostState == FirstControlPostState.Rooted)
        releaseFirstControlPostReferences()
    }

    internal fun enterFirstControlTask(executor: SessionControlExecutor, task: Runnable): FirstControlEntry = synchronized(gate) {
        check(firstControlExecutor === executor && firstControlTask === task)
        check(firstControlPostState == FirstControlPostState.Calling || firstControlPostState == FirstControlPostState.AwaitingEntry) {
            "First Control task entered from an invalid post state: $firstControlPostState"
        }

        if (firstControlPostState == FirstControlPostState.Calling) {
            firstControlPostState = FirstControlPostState.EntryObservedDuringCall
        }

        val entry = when (firstControlTransferState) {
            FirstControlTransferState.Pending -> checkNotNull(preparedFirstControlEntry)
            FirstControlTransferState.CutoffInert -> FirstControlEntry.CutoffInert
            FirstControlTransferState.Transferred -> error("First Control task entered more than once")
        }
        if (firstControlPostState == FirstControlPostState.AwaitingEntry) {
            releaseFirstControlPostReferences()
        }
        return entry
    }

    internal fun commitFirstControlTransfer() = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(firstControlPostState == FirstControlPostState.EntryObservedDuringCall || firstControlPostState == FirstControlPostState.Settled)
        firstControlTransferState = FirstControlTransferState.Transferred
        projectionStopState = ProjectionStopState.NotOwned
        preparedFirstControlEntry = null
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

    internal fun recordLaneQuitReturned(claim: LaneQuitClaim, quitRequested: Boolean) = synchronized(gate) {
        when (claim.lane) {
            Lane.Control -> {
                check(controlThread === claim.thread && controlLaneState == LaneState.QuitCalling)
                controlLaneState = LaneState.RetainedAfterQuitAttempt
                if (!quitRequested) {
                    if (firstControlTransferState == FirstControlTransferState.CutoffInert &&
                        firstControlPostState == FirstControlPostState.AwaitingEntry
                    ) {
                        releaseFirstControlPostReferences()
                    }
                }
            }

            Lane.Capture -> {
                check(captureThread === claim.thread && captureLaneState == LaneState.QuitCalling)
                captureLaneState = LaneState.RetainedAfterQuitAttempt
            }
        }
    }

    internal fun recordLaneQuitFailure(claim: LaneQuitClaim) = synchronized(gate) {
        when (claim.lane) {
            Lane.Control -> {
                check(controlThread === claim.thread && controlLaneState == LaneState.QuitCalling)
                controlLaneState = LaneState.RetainedAfterQuitAttempt
            }

            Lane.Capture -> {
                check(captureThread === claim.thread && captureLaneState == LaneState.QuitCalling)
                captureLaneState = LaneState.RetainedAfterQuitAttempt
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
                if (firstControlPostState == FirstControlPostState.Rooted || firstControlPostState == FirstControlPostState.Calling) {
                    return null
                }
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
        firstControlExecutor = null
        firstControlTask = null
        preparedFirstControlEntry = null
    }
}
