package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.lang.AutoCloseable

internal sealed interface SessionMetricsSourceSelection {
    class Explicit(internal val source: CaptureMetricsSource) : SessionMetricsSourceSelection

    class DefaultDisplay(internal val source: DisplayMetricsSource) : SessionMetricsSourceSelection
}

internal enum class MetricsAttachmentLifecycle { Attaching, Live, Completed, Failed, Retired, }

/**
 * Immutable attachment evidence. Lifecycle changes can replace the snapshot while metrics stay equal.
 * [hasAdoptedHandle] stays true after close succeeds. An adopted handle and positive frozen metrics remain ready
 * while completion-driven close is pending.
 * A close failure can make the attachment unready.
 */
internal class MetricsSnapshot(
    internal val metrics: CaptureMetrics?,
    internal val lifecycle: MetricsAttachmentLifecycle,
    internal val hasAdoptedHandle: Boolean,
    internal val failure: Throwable?,
) {
    internal fun isReady(): Boolean =
        (metrics != null) && hasAdoptedHandle &&
                (lifecycle != MetricsAttachmentLifecycle.Failed) && (lifecycle != MetricsAttachmentLifecycle.Retired)
}

/**
 * Owns one session's metrics subscription. Callbacks may arrive inline, reentrantly, concurrently, or on
 * source-owned threads. The attachment records changes under its gate and coalesces work on one worker slot.
 * A non-[Exception] from submission clears only the submission bookkeeping and escapes unchanged. Each turn
 * selects at most one action, prioritizing Control notification, handle close, attachment, and refresh in that
 * order. Calls to the source and Control run outside the owner gate. Session can read [MetricsSnapshot] under
 * its own gate.
 *
 * The default selection retains [defaultDisplayObservation] before starting it on the attachment turn, then schedules
 * refreshes through this same slot. Every explicit source uses its public subscription and exact returned close
 * handle, including a source from [CaptureMetricsSource.fromDisplay].
 *
 * Completion freezes availability. Completion, failure, and retirement fence callbacks and request close.
 * An observer failure retains the first exact [Throwable] as data, including an [Error], until retirement.
 *
 * The owner adopts the exact handle before later fallible work, even if completion or retirement beat its return.
 * It attempts close at most once. Success clears the handle without replacing the snapshot or requesting Control.
 * A thrown close [Exception] or one returned by the owner-bound observation retains the handle and can fail the
 * attachment before retirement.
 */
internal class MetricsAttachment(
    workerDispatcher: NonInlineDispatcher,
    private val sourceSelection: SessionMetricsSourceSelection,
    requestControlTurn: () -> Unit,
    private val submitTurn: (task: () -> Unit, afterSlotReleased: () -> Unit) -> SerialTaskSlot.Submission =
        SerialTaskSlot(workerDispatcher)::trySubmit,
) {
    private enum class CloseState { Open, Requested, Entered, Succeeded, Failed, }

    private sealed interface Action {
        data object Attach : Action
        class Refresh(val task: Runnable) : Action
        data object Close : Action
        class NotifyControl(val request: () -> Unit) : Action
    }

    private val ownerGate = Any()
    private val ownerTurn: () -> Unit = ::runTurn
    private val afterSlotReleased: () -> Unit = ::onSlotReleased
    private var submissionInFlight = false
    private var releaseObservedDuringSubmission = false
    private var attachRequested = false
    private var attachClaimed = false
    private var retired = false
    private var pendingRefresh: Runnable? = null
    private var selectedRefresh: Runnable? = null
    private var controlNotification: Action.NotifyControl? = Action.NotifyControl(requestControlTurn)
    private var controlNotificationPending = false
    private var subscriptionHandle: AutoCloseable? = null
    private var defaultDisplayObservation: DisplayMetricsObservation? = null
    private var closeState = CloseState.Open
    private var latestMetrics: CaptureMetrics? = null
    private var lifecycle = MetricsAttachmentLifecycle.Attaching
    private var hasAdoptedHandle = false
    private var firstFailure: Throwable? = null

    // Writers serialize on ownerGate. Control reads only this immutable snapshot while holding the session gate.
    @Volatile
    private var snapshot = MetricsSnapshot(
        metrics = null,
        lifecycle = lifecycle,
        hasAdoptedHandle = hasAdoptedHandle,
        failure = firstFailure,
    )

    private val observer = object : CaptureMetricsSource.Observer {
        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            recordMetrics(metrics)
        }

        override fun onComplete() {
            recordCompletion()
        }

        override fun onFailure(cause: Throwable) {
            recordFailure(cause)
        }
    }

    /** Records the start-once attachment request. Subscription enters on a separate Metrics owner turn. */
    internal fun requestAttachment() {
        synchronized(ownerGate) {
            check((lifecycle == MetricsAttachmentLifecycle.Attaching) && !attachRequested && !attachClaimed && !hasAdoptedHandle && !retired) {
                "Metrics source attachment is start-once"
            }
            attachRequested = true
        }
        requestOwnerTurn()
    }

    internal fun readSnapshot(): MetricsSnapshot = snapshot

    internal fun retire() {
        val shouldRequestTurn = synchronized(ownerGate) {
            if (retired) return
            retired = true
            attachRequested = false
            pendingRefresh = null
            // A source can retain its observer after close. Only an already selected notification needs Control.
            controlNotification = null
            controlNotificationPending = false
            firstFailure = null
            lifecycle = MetricsAttachmentLifecycle.Retired
            installSnapshotLocked()
            if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
            hasPendingActionLocked()
        }
        if (shouldRequestTurn) requestOwnerTurn()
    }

    private fun recordMetrics(metrics: CaptureMetrics?) {
        synchronized(ownerGate) {
            if (retired || !acceptsSourceUpdatesLocked()) return
            if (latestMetrics == metrics) return
            latestMetrics = metrics
            installSnapshotLocked()
            controlNotificationPending = true
        }
        requestOwnerTurn()
    }

    private fun recordCompletion() {
        synchronized(ownerGate) {
            if (retired || !acceptsSourceUpdatesLocked()) return
            lifecycle = MetricsAttachmentLifecycle.Completed
            if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
            installSnapshotLocked()
            controlNotificationPending = true
        }
        requestOwnerTurn()
    }

    private fun recordFailure(cause: Throwable) {
        synchronized(ownerGate) {
            if (retired || !acceptsSourceUpdatesLocked()) return
            recordFailureLocked(cause)
        }
        requestOwnerTurn()
    }

    private fun requestRefresh(task: Runnable) {
        synchronized(ownerGate) {
            if (retired || !acceptsSourceUpdatesLocked()) return
            val existingRefresh = pendingRefresh ?: selectedRefresh
            if ((existingRefresh != null) && (existingRefresh !== task)) {
                recordFailureLocked(IllegalStateException("Built-in Metrics refresh identity changed"))
            } else {
                pendingRefresh = task
            }
        }
        requestOwnerTurn()
    }

    private fun requestOwnerTurn() {
        while (true) {
            synchronized(ownerGate) {
                if (!hasPendingActionLocked() || submissionInFlight) return
                submissionInFlight = true
                releaseObservedDuringSubmission = false
            }

            val submission = try {
                submitTurn(ownerTurn, afterSlotReleased)
            } catch (failure: Exception) {
                settleDispatchFailure(failure)
                throw failure
            } catch (failure: Throwable) {
                finishSubmissionAndCheckRelease()
                throw failure
            }
            when (submission) {
                SerialTaskSlot.Submission.Accepted,
                SerialTaskSlot.Submission.Occupied,
                    -> if (!finishSubmissionAndCheckRelease()) return

                is SerialTaskSlot.Submission.Rejected -> {
                    settleDispatchFailure(submission.cause ?: IllegalStateException("Metrics worker dispatch was rejected"))
                    return
                }
            }
        }
    }

    private fun finishSubmissionAndCheckRelease(): Boolean = synchronized(ownerGate) {
        check(submissionInFlight)
        submissionInFlight = false
        releaseObservedDuringSubmission.also { releaseObservedDuringSubmission = false }
    }

    private fun onSlotReleased() {
        // If slot release arrives before the submitting caller settles the outcome under the gate, that caller
        // handles the successor request.
        val shouldRequestTurn = synchronized(ownerGate) {
            if (submissionInFlight) {
                releaseObservedDuringSubmission = true
                false
            } else {
                true
            }
        }
        if (shouldRequestTurn) requestOwnerTurn()
    }

    private fun settleDispatchFailure(cause: Exception) {
        val notification = synchronized(ownerGate) {
            check(submissionInFlight)
            submissionInFlight = false
            releaseObservedDuringSubmission = false
            attachRequested = false
            pendingRefresh = null
            if (retired) return
            recordFailureLocked(cause)
            controlNotificationPending = false
            checkNotNull(controlNotification)
        }
        try {
            notification.request()
        } catch (_: Exception) {
        }
    }

    private fun runTurn() {
        try {
            when (val action = takeAction()) {
                Action.Attach -> runAttachment()
                is Action.Refresh -> runRefresh(action.task)
                Action.Close -> runClose()
                is Action.NotifyControl -> notifyControl(action.request)
                null -> Unit
            }
        } catch (failure: Exception) {
            synchronized(ownerGate) {
                if (!retired) recordFailureLocked(failure)
            }
        }
    }

    private fun takeAction(): Action? = synchronized(ownerGate) {
        when {
            controlNotificationPending && !retired -> {
                controlNotificationPending = false
                checkNotNull(controlNotification)
            }

            (closeState == CloseState.Requested) && (subscriptionHandle != null) -> {
                closeState = CloseState.Entered
                Action.Close
            }

            attachRequested && !retired -> {
                attachRequested = false
                attachClaimed = true
                Action.Attach
            }

            (pendingRefresh != null) && !retired -> {
                val task = checkNotNull(pendingRefresh)
                pendingRefresh = null
                selectedRefresh = task
                Action.Refresh(task)
            }

            else -> null
        }
    }

    private fun runAttachment() {
        val handle: AutoCloseable? = try {
            when (val selection = sourceSelection) {
                is SessionMetricsSourceSelection.Explicit -> selection.source.subscribe(observer)
                is SessionMetricsSourceSelection.DefaultDisplay -> startDefaultObservation(selection.source)
            }
        } catch (failure: Exception) {
            synchronized(ownerGate) { if (!retired) recordFailureLocked(failure) }
            return
        }

        @Suppress("SENSELESS_COMPARISON")
        if (handle == null) {
            synchronized(ownerGate) {
                if (!retired) recordFailureLocked(IllegalStateException("Metrics source returned no close handle"))
            }
            return
        }

        synchronized(ownerGate) {
            check(subscriptionHandle == null)
            subscriptionHandle = handle
            hasAdoptedHandle = true
            if (!retired && (lifecycle == MetricsAttachmentLifecycle.Attaching)) {
                lifecycle = MetricsAttachmentLifecycle.Live
            }
            if (retired || (lifecycle == MetricsAttachmentLifecycle.Completed) || (lifecycle == MetricsAttachmentLifecycle.Failed)) {
                closeState = CloseState.Requested
            }
            installSnapshotLocked()
            if (!retired) controlNotificationPending = true
        }
    }

    private fun startDefaultObservation(source: DisplayMetricsSource): DisplayMetricsObservation {
        val observation = DisplayMetricsObservation.prepareForAttachment(source, observer, ::requestRefresh)
        synchronized(ownerGate) { defaultDisplayObservation = observation }
        try {
            observation.startOnAttachmentTurn()
        } catch (failure: Exception) {
            closeUnadoptedObservation(observation)
            throw failure
        }
        return observation
    }

    private fun closeUnadoptedObservation(observation: DisplayMetricsObservation) {
        try {
            observation.closeOnAttachmentTurn()
        } catch (_: Exception) {
        }
        synchronized(ownerGate) {
            if (defaultDisplayObservation === observation) defaultDisplayObservation = null
        }
    }

    private fun runRefresh(task: Runnable) {
        try {
            task.run()
        } catch (failure: Exception) {
            synchronized(ownerGate) {
                if (selectedRefresh === task) selectedRefresh = null
            }
            throw failure
        }
        synchronized(ownerGate) {
            if (selectedRefresh === task) selectedRefresh = null
        }
    }

    private fun runClose() {
        val handle: AutoCloseable
        val observation: DisplayMetricsObservation?
        synchronized(ownerGate) {
            check(closeState == CloseState.Entered)
            handle = checkNotNull(subscriptionHandle)
            observation = defaultDisplayObservation?.takeIf { it === handle }
        }
        val closeFailure = try {
            if (observation != null) {
                observation.closeOnAttachmentTurn()
            } else {
                handle.close()
                null
            }
        } catch (cause: Exception) {
            cause
        }

        synchronized(ownerGate) {
            check((subscriptionHandle === handle) && (closeState == CloseState.Entered))
            if (closeFailure == null) {
                closeState = CloseState.Succeeded
                subscriptionHandle = null
                if (defaultDisplayObservation === handle) defaultDisplayObservation = null
            } else {
                closeState = CloseState.Failed
                if (!retired) recordFailureLocked(closeFailure)
            }
        }
    }

    private fun notifyControl(requestControlTurn: () -> Unit) {
        try {
            requestControlTurn()
        } catch (failure: Exception) {
            synchronized(ownerGate) {
                if (!retired) {
                    recordFailureLocked(failure)
                    controlNotificationPending = false
                }
            }
        }
    }

    private fun recordFailureLocked(cause: Throwable) {
        check(Thread.holdsLock(ownerGate))
        if (firstFailure == null) firstFailure = cause
        pendingRefresh = null
        lifecycle = MetricsAttachmentLifecycle.Failed
        if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
        installSnapshotLocked()
        controlNotificationPending = true
    }

    private fun acceptsSourceUpdatesLocked(): Boolean {
        check(Thread.holdsLock(ownerGate))
        return when (lifecycle) {
            MetricsAttachmentLifecycle.Attaching,
            MetricsAttachmentLifecycle.Live -> true

            MetricsAttachmentLifecycle.Completed,
            MetricsAttachmentLifecycle.Failed,
            MetricsAttachmentLifecycle.Retired -> false
        }
    }

    private fun installSnapshotLocked() {
        check(Thread.holdsLock(ownerGate))
        val current = snapshot
        val nextMetrics = latestMetrics
        if ((current.metrics == nextMetrics) && (current.lifecycle == lifecycle) && (current.hasAdoptedHandle == hasAdoptedHandle) &&
            (current.failure === firstFailure)
        ) {
            return
        }
        snapshot = MetricsSnapshot(
            metrics = nextMetrics,
            lifecycle = lifecycle,
            hasAdoptedHandle = hasAdoptedHandle,
            failure = firstFailure,
        )
    }

    private fun hasPendingActionLocked(): Boolean {
        check(Thread.holdsLock(ownerGate))
        return ((closeState == CloseState.Requested) && (subscriptionHandle != null)) ||
                (attachRequested && !retired) ||
                ((pendingRefresh != null) && !retired) ||
                (controlNotificationPending && !retired)
    }
}
