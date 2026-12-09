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
            internal val projection: MediaProjection,
            internal val graph: SessionGraph,
        ) : FirstControlEntry

        data object CutoffInert : FirstControlEntry
    }

    internal class ProjectionStopClaim(internal val projection: MediaProjection)

    internal class LaneQuitClaim(internal val lane: Lane, internal val thread: HandlerThread)

    private enum class FirstControlTransferState { Pending, Transferred, Cutoff, }

    private enum class ProjectionStopState { NotOwned, Owned, StopClaimed, StopFailed, }

    private enum class LaneState { Absent, Constructed, StartClaimed, Started, StartFailed, QuitClaimed, QuitAttemptFinished, }

    private enum class FirstControlPostState { Absent, Calling, EntryObservedDuringCall, AwaitingEntry, Interrupted, Settled, }

    private class LaneRecord {
        var state = LaneState.Absent
        var thread: HandlerThread? = null
        var handler: Handler? = null

        fun checkReady() {
            check(state == LaneState.Started && thread != null && handler != null)
        }

        fun clearReferences() {
            thread = null
            handler = null
        }
    }

    private val gate = Any()

    private var firstControlTransferState: FirstControlTransferState = FirstControlTransferState.Pending
    private var projectionStopState: ProjectionStopState = ProjectionStopState.NotOwned
    private var firstControlPostState: FirstControlPostState = FirstControlPostState.Absent

    private var ownedProjection: MediaProjection? = null

    private val control = LaneRecord()
    private val capture = LaneRecord()

    private var handlerSetupLane: Lane? = null
    private var firstControlTask: SessionBootstrap.FirstControlTask? = null
    private var preparedFirstControlEntry: FirstControlEntry.TransferAllowed? = null

    internal fun adoptProjection(mediaProjection: MediaProjection) = synchronized(gate) {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(projectionStopState == ProjectionStopState.NotOwned)
        ownedProjection = mediaProjection
        projectionStopState = ProjectionStopState.Owned
    }

    /**
     * Closes ownership transfer and drops the prepared entry. An interrupted post is released.
     * Any other pending first-post settlement obligation remains.
     */
    internal fun fenceFirstControlTransfer(): Boolean = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Pending) return false
        firstControlTransferState = FirstControlTransferState.Cutoff
        preparedFirstControlEntry = null
        if (firstControlPostState == FirstControlPostState.Interrupted) releaseFirstControlPostReferencesLocked()
        return true
    }

    internal fun recordLaneThread(lane: Lane, thread: HandlerThread) = synchronized(gate) {
        // Construction can finish after cutoff. Retirement still owns the unstarted thread.
        check(firstControlTransferState != FirstControlTransferState.Transferred)
        val record = recordFor(lane)
        check(record.state == LaneState.Absent && record.thread == null)
        record.thread = thread
        record.state = LaneState.Constructed
    }

    internal fun claimLaneStart(lane: Lane, thread: HandlerThread): LaneStartDecision = synchronized(gate) {
        if (firstControlTransferState == FirstControlTransferState.Cutoff) return LaneStartDecision.Cutoff
        check(firstControlTransferState == FirstControlTransferState.Pending)
        val record = recordFor(lane)
        check(record.thread === thread && record.state == LaneState.Constructed)
        record.state = LaneState.StartClaimed
        LaneStartDecision.Admitted
    }

    internal fun finishLaneStart(lane: Lane, thread: HandlerThread, started: Boolean) = synchronized(gate) {
        val record = recordFor(lane)
        check(record.thread === thread && record.state == LaneState.StartClaimed)
        record.state = if (started) LaneState.Started else LaneState.StartFailed
    }

    internal fun claimLaneHandlerSetup(lane: Lane, thread: HandlerThread): Boolean = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Pending) return false
        check(handlerSetupLane == null)
        val record = recordFor(lane)
        check(record.thread === thread && record.state == LaneState.Started && record.handler == null)
        handlerSetupLane = lane
        true
    }

    internal fun finishLaneHandlerSetup(lane: Lane, thread: HandlerThread, handler: Handler?) = synchronized(gate) {
        val record = recordFor(lane)
        check(handlerSetupLane == lane && record.thread === thread)
        handlerSetupLane = null
        if (firstControlTransferState == FirstControlTransferState.Pending) record.handler = handler
        clearLaneReferencesIfSettledLocked(lane)
    }

    internal fun reserveFirstControlPost(task: SessionBootstrap.FirstControlTask, graph: SessionGraph) = synchronized(gate) {
        check(firstControlPostState == FirstControlPostState.Absent)
        check(firstControlTask == null && preparedFirstControlEntry == null)
        preparedFirstControlEntry = FirstControlEntry.TransferAllowed(checkTransferableProjectionLocked(), graph)
        firstControlTask = task
        firstControlPostState = FirstControlPostState.Calling
    }

    internal fun recordFirstControlPostResult(task: SessionBootstrap.FirstControlTask, accepted: Boolean) = synchronized(gate) {
        check(firstControlTask === task)
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferencesLocked()

            FirstControlPostState.Calling -> if (accepted && firstControlTransferState == FirstControlTransferState.Pending) {
                firstControlPostState = FirstControlPostState.AwaitingEntry
            } else {
                releaseFirstControlPostReferencesLocked()
            }

            else -> error("First Control post returned from an invalid state: $firstControlPostState")
        }
        clearLaneReferencesIfSettledLocked(Lane.Control)
    }

    internal fun recordFirstControlPostInterruption(task: SessionBootstrap.FirstControlTask) = synchronized(gate) {
        if (firstControlTask !== task) return@synchronized
        when (firstControlPostState) {
            FirstControlPostState.EntryObservedDuringCall -> releaseFirstControlPostReferencesLocked()

            FirstControlPostState.Calling -> if (firstControlTransferState == FirstControlTransferState.Cutoff) {
                releaseFirstControlPostReferencesLocked()
            } else {
                firstControlPostState = FirstControlPostState.Interrupted
            }

            else -> Unit
        }
        clearLaneReferencesIfSettledLocked(Lane.Control)
    }

    internal fun claimFirstControlEntry(task: SessionBootstrap.FirstControlTask): FirstControlEntry? = synchronized(gate) {
        if (firstControlTask !== task) return null
        if (firstControlPostState != FirstControlPostState.Calling && firstControlPostState != FirstControlPostState.AwaitingEntry) return null

        val entry = when (firstControlTransferState) {
            FirstControlTransferState.Pending -> checkNotNull(preparedFirstControlEntry)
            FirstControlTransferState.Cutoff -> FirstControlEntry.CutoffInert
            FirstControlTransferState.Transferred -> error("First Control task entered more than once")
        }
        if (firstControlPostState == FirstControlPostState.Calling) {
            firstControlPostState = FirstControlPostState.EntryObservedDuringCall
            preparedFirstControlEntry = null
            task.detach()
        } else {
            releaseFirstControlPostReferencesLocked()
        }
        return entry
    }

    internal fun prevalidateFirstControlTransfer(projection: MediaProjection) = synchronized(gate) {
        check(checkTransferableProjectionLocked() === projection)
        check(firstControlPostState == FirstControlPostState.EntryObservedDuringCall || firstControlPostState == FirstControlPostState.Settled)
    }

    internal fun commitFirstControlTransfer() = synchronized(gate) {
        firstControlTransferState = FirstControlTransferState.Transferred
        projectionStopState = ProjectionStopState.NotOwned
        ownedProjection = null
        control.clearReferences()
        capture.clearReferences()
        control.state = LaneState.Absent
        capture.state = LaneState.Absent
    }

    internal fun claimProjectionStop(): ProjectionStopClaim? = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Cutoff || projectionStopState != ProjectionStopState.Owned) {
            return null
        }
        val projection = checkNotNull(ownedProjection)
        projectionStopState = ProjectionStopState.StopClaimed
        return ProjectionStopClaim(projection)
    }

    internal fun hasUnclaimedProjectionStop(): Boolean = synchronized(gate) {
        firstControlTransferState == FirstControlTransferState.Cutoff && projectionStopState == ProjectionStopState.Owned
    }

    internal fun recordProjectionStopReturned(claim: ProjectionStopClaim) = synchronized(gate) {
        check(projectionStopState == ProjectionStopState.StopClaimed)
        check(ownedProjection === claim.projection)
        ownedProjection = null
        projectionStopState = ProjectionStopState.NotOwned
    }

    internal fun recordProjectionStopFailure(claim: ProjectionStopClaim) = synchronized(gate) {
        check(projectionStopState == ProjectionStopState.StopClaimed)
        check(ownedProjection === claim.projection)
        projectionStopState = ProjectionStopState.StopFailed
    }

    internal fun claimLaneQuit(lane: Lane): LaneQuitClaim? = synchronized(gate) {
        if (firstControlTransferState != FirstControlTransferState.Cutoff) return null
        val record = recordFor(lane)
        // An in-flight start must settle before its thread can be claimed for quit.
        when (record.state) {
            LaneState.Constructed, LaneState.Started, LaneState.StartFailed -> {
                val thread = checkNotNull(record.thread)
                record.state = LaneState.QuitClaimed
                LaneQuitClaim(lane, thread)
            }

            LaneState.Absent, LaneState.StartClaimed, LaneState.QuitClaimed, LaneState.QuitAttemptFinished -> null
        }
    }

    internal fun finishLaneQuitAttempt(claim: LaneQuitClaim, quitRequested: Boolean?) = synchronized(gate) {
        val record = recordFor(claim.lane)
        check(record.thread === claim.thread && record.state == LaneState.QuitClaimed)
        record.state = LaneState.QuitAttemptFinished
        if (claim.lane == Lane.Control && quitRequested == false && firstControlPostState == FirstControlPostState.AwaitingEntry) {
            releaseFirstControlPostReferencesLocked()
        }
        clearLaneReferencesIfSettledLocked(claim.lane)
    }

    private fun recordFor(lane: Lane): LaneRecord = when (lane) {
        Lane.Control -> control
        Lane.Capture -> capture
    }

    private fun clearLaneReferencesIfSettledLocked(lane: Lane) {
        val record = recordFor(lane)
        if (record.state != LaneState.QuitAttemptFinished || handlerSetupLane == lane) return
        val postInFlight = firstControlPostState == FirstControlPostState.Calling ||
                firstControlPostState == FirstControlPostState.EntryObservedDuringCall
        if (lane == Lane.Control && postInFlight) return
        record.clearReferences()
    }

    private fun checkTransferableProjectionLocked(): MediaProjection {
        check(firstControlTransferState == FirstControlTransferState.Pending)
        check(projectionStopState == ProjectionStopState.Owned)
        control.checkReady()
        capture.checkReady()
        return checkNotNull(ownedProjection)
    }

    private fun releaseFirstControlPostReferencesLocked() {
        firstControlPostState = FirstControlPostState.Settled
        firstControlTask?.detach()
        firstControlTask = null
        preparedFirstControlEntry = null
    }
}
