package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.lang.AutoCloseable

internal sealed interface SessionMetricsSourceSelection {
    class Explicit(internal val source: CaptureMetricsSource) : SessionMetricsSourceSelection

    class DefaultDisplay(internal val source: BuiltInCaptureMetricsSource) : SessionMetricsSourceSelection
}

internal enum class MetricsAttachmentLifecycle { Attaching, Live, Completed, Failed, Retired, }

/**
 * Immutable attachment evidence. Lifecycle and cleanup changes can replace the snapshot while metrics stay equal.
 * [hasAdoptedHandle] stays true after close succeeds. [isCompletionCloseSuccessful] records a successful
 * completion-driven close. An adopted handle and positive frozen metrics remain ready while that close is pending.
 * A close failure can make the attachment unready.
 */
internal class MetricsSnapshot(
    internal val metrics: CaptureMetrics?,
    internal val lifecycle: MetricsAttachmentLifecycle,
    internal val hasAdoptedHandle: Boolean,
    internal val isCompletionCloseSuccessful: Boolean,
    internal val failure: Throwable?,
) {
    internal fun isReady(): Boolean =
        (metrics != null) && (hasAdoptedHandle) && (lifecycle != MetricsAttachmentLifecycle.Failed) && (lifecycle != MetricsAttachmentLifecycle.Retired)
}

/**
 * Callbacks may arrive inline, reentrantly, concurrently, or on source-owned threads. The owner records changes
 * under its gate. A single worker slot coalesces work. Each turn selects at most one action, prioritizing Control
 * notification, handle close, attachment, and refresh in that order. Calls to the source and Control run outside
 * the owner gate. Session can read [MetricsSnapshot] under its own gate.
 *
 * The default display selection starts and closes its [defaultObservation] through the owner-specific entry points.
 * An explicit source uses its public subscription and exact returned close handle, including an explicitly supplied
 * built-in source.
 *
 * Completion freezes availability. Completion, failure, and retirement fence callbacks and request close.
 * An observer failure retains the first exact [Throwable] as data, including an [Error].
 *
 * The owner adopts the exact handle before later fallible work, even if completion or retirement beat its return.
 * It attempts close at most once. Success clears the handle. A thrown close [Exception] or one returned by the
 * owner-bound observation retains the handle and can fail the attachment before retirement.
 */
internal class SessionMetricsOwner(
    workerDispatcher: NonInlineDispatcher,
    private val sourceSelection: SessionMetricsSourceSelection,
    private val requestControlTurn: () -> Unit,
    private val submitTurn: (task: () -> Unit, afterSlotReleased: () -> Unit) -> SerialTaskSlot.Submission = SerialTaskSlot(workerDispatcher)::trySubmit,
) : BuiltInCaptureMetricsSink {
    private enum class CloseState { Open, Requested, Entered, Succeeded, Failed, }

    private sealed interface Action {
        data object Attach : Action
        class Refresh(val task: Runnable) : Action
        data object Close : Action
        data object NotifyControl : Action
    }

    private val ownerGate = Any()
    private val builtInDispatcher = BuiltInMetricsOwnerDispatcher(::requestRefresh)
    private var submissionInFlight = false
    private var releaseObservedDuringSubmission = false
    private var attachRequested = false
    private var attachEntered = false
    private var retired = false
    private var pendingRefresh: Runnable? = null
    private var selectedRefresh: Runnable? = null
    private var controlNotificationPending = false
    private var subscriptionHandle: AutoCloseable? = null
    private var defaultObservation: BuiltInCaptureMetricsObservation? = null
    private var closeState = CloseState.Open
    private var latestMetrics: CaptureMetrics? = null
    private var lifecycle = MetricsAttachmentLifecycle.Attaching
    private var handleAdopted = false
    private var failure: Throwable? = null
    private var snapshot = MetricsSnapshot(
        metrics = null,
        lifecycle = lifecycle,
        hasAdoptedHandle = handleAdopted,
        isCompletionCloseSuccessful = false,
        failure = failure,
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
            check((lifecycle == MetricsAttachmentLifecycle.Attaching) && !attachRequested && !attachEntered && !handleAdopted && !retired) {
                "Metrics source attachment is start-once"
            }
            attachRequested = true
        }
        requestOwnerTurn()
    }

    internal fun readSnapshot(): MetricsSnapshot = synchronized(ownerGate) { snapshot }

    internal fun retire() {
        val schedule = synchronized(ownerGate) {
            if (retired) return
            retired = true
            attachRequested = false
            pendingRefresh = null
            controlNotificationPending = false
            failure = null
            lifecycle = MetricsAttachmentLifecycle.Retired
            installSnapshotLocked()
            if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
            hasPendingActionLocked()
        }
        if (schedule) requestOwnerTurn()
    }

    override fun onMetricsChanged(metrics: CaptureMetrics?) {
        recordMetrics(metrics)
    }

    override fun onObservationFailure(cause: Exception) {
        recordFailure(cause)
    }

    private fun recordMetrics(metrics: CaptureMetrics?) {
        val changed = synchronized(ownerGate) {
            if (retired || !acceptsIngressLocked()) return
            if (latestMetrics == metrics) return
            latestMetrics = metrics
            installSnapshotLocked()
            controlNotificationPending = true
            true
        }
        if (changed) requestOwnerTurn()
    }

    private fun recordCompletion() {
        val changed = synchronized(ownerGate) {
            if (retired || !acceptsIngressLocked()) return
            lifecycle = MetricsAttachmentLifecycle.Completed
            if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
            installSnapshotLocked()
            controlNotificationPending = true
            true
        }
        if (changed) requestOwnerTurn()
    }

    private fun recordFailure(cause: Throwable) {
        val changed = synchronized(ownerGate) {
            if (retired || !acceptsIngressLocked()) return
            recordFailureLocked(cause)
            true
        }
        if (changed) requestOwnerTurn()
    }

    private fun requestRefresh(task: Runnable) {
        val changed = synchronized(ownerGate) {
            if (retired || !acceptsIngressLocked()) return
            val known = pendingRefresh ?: selectedRefresh
            if ((known != null) && (known !== task)) {
                recordFailureLocked(IllegalStateException("Built-in Metrics refresh identity changed"))
            } else {
                pendingRefresh = task
            }
            true
        }
        if (changed) requestOwnerTurn()
    }

    private fun requestOwnerTurn() {
        synchronized(ownerGate) {
            if (!hasPendingActionLocked() || submissionInFlight) return
            submissionInFlight = true
            releaseObservedDuringSubmission = false
        }

        val submission = try {
            submitTurn(::runTurn, ::onOwnerTurnReleased)
        } catch (failure: Exception) {
            settleDispatchFailure(failure)
            throw failure
        }
        when (submission) {
            SerialTaskSlot.Submission.Accepted,
            SerialTaskSlot.Submission.Occupied,
                -> if (finishSubmission()) requestOwnerTurn()

            is SerialTaskSlot.Submission.Rejected ->
                settleDispatchFailure(submission.cause ?: IllegalStateException("Metrics worker dispatch was rejected"))
        }
    }

    private fun finishSubmission(): Boolean = synchronized(ownerGate) {
        check(submissionInFlight)
        submissionInFlight = false
        releaseObservedDuringSubmission.also { releaseObservedDuringSubmission = false }
    }

    private fun onOwnerTurnReleased() {
        // If slot release arrives before the submitting caller settles the outcome under the gate, that caller
        // handles the successor request.
        val requestNow = synchronized(ownerGate) {
            if (submissionInFlight) {
                releaseObservedDuringSubmission = true
                false
            } else {
                true
            }
        }
        if (requestNow) requestOwnerTurn()
    }

    private fun settleDispatchFailure(cause: Exception) {
        val notify = synchronized(ownerGate) {
            check(submissionInFlight)
            submissionInFlight = false
            releaseObservedDuringSubmission = false
            attachRequested = false
            pendingRefresh = null
            if (!retired) {
                recordFailureLocked(cause)
                controlNotificationPending = false
                true
            } else {
                false
            }
        }
        if (notify) try {
            requestControlTurn()
        } catch (_: Exception) {
        }
    }

    private fun runTurn() {
        try {
            when (val action = takeAction()) {
                Action.Attach -> runAttachment()
                is Action.Refresh -> runRefresh(action.task)
                Action.Close -> runClose()
                Action.NotifyControl -> notifyControl()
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
                Action.NotifyControl
            }

            (closeState == CloseState.Requested) && (subscriptionHandle != null) -> {
                closeState = CloseState.Entered
                Action.Close
            }

            attachRequested && !retired -> {
                attachRequested = false
                attachEntered = true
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
        var unadoptedObservation: BuiltInCaptureMetricsObservation? = null
        val handle: AutoCloseable? = try {
            when (val selection = sourceSelection) {
                is SessionMetricsSourceSelection.Explicit -> selection.source.subscribe(observer)
                is SessionMetricsSourceSelection.DefaultDisplay -> {
                    BuiltInCaptureMetricsObservation(
                        source = selection.source,
                        sink = this,
                        ownerDispatcher = builtInDispatcher,
                    ).also { observation ->
                        unadoptedObservation = observation
                        synchronized(ownerGate) { defaultObservation = observation }
                        observation.startOnMetricsOwner()
                    }
                }
            }
        } catch (failure: Exception) {
            closeUnadoptedBuiltIn(unadoptedObservation)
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
            handleAdopted = true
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

    private fun closeUnadoptedBuiltIn(observation: BuiltInCaptureMetricsObservation?) {
        if (observation == null) return
        try {
            observation.closeOnMetricsOwner()
        } catch (_: Exception) {
        }
        synchronized(ownerGate) {
            if (defaultObservation === observation) defaultObservation = null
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
        lateinit var handle: AutoCloseable
        var ownerBoundObservation: BuiltInCaptureMetricsObservation? = null
        synchronized(ownerGate) {
            check(closeState == CloseState.Entered)
            handle = checkNotNull(subscriptionHandle)
            ownerBoundObservation = defaultObservation?.takeIf { it === handle }
        }
        val observation = ownerBoundObservation
        var failure: Exception? = null
        try {
            if (observation != null) {
                failure = observation.closeOnMetricsOwner()
            } else {
                handle.close()
            }
        } catch (cause: Exception) {
            failure = cause
        }

        val closeFailure = failure
        synchronized(ownerGate) {
            check((subscriptionHandle === handle) && (closeState == CloseState.Entered))
            if (closeFailure == null) {
                closeState = CloseState.Succeeded
                subscriptionHandle = null
                if (defaultObservation === handle) defaultObservation = null
                installSnapshotLocked()
                if (!retired) controlNotificationPending = true
            } else {
                closeState = CloseState.Failed
                if (!retired) recordFailureLocked(closeFailure)
            }
        }
    }

    private fun notifyControl() {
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
        if (failure == null) failure = cause
        pendingRefresh = null
        lifecycle = MetricsAttachmentLifecycle.Failed
        if ((subscriptionHandle != null) && (closeState == CloseState.Open)) closeState = CloseState.Requested
        installSnapshotLocked()
        controlNotificationPending = true
    }

    private fun acceptsIngressLocked(): Boolean {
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
        val completionCloseSucceeded = (lifecycle == MetricsAttachmentLifecycle.Completed) && (closeState == CloseState.Succeeded)
        val nextMetrics = latestMetrics
        if ((current.metrics == nextMetrics) && (current.lifecycle == lifecycle) && (current.hasAdoptedHandle == handleAdopted) &&
            (current.isCompletionCloseSuccessful == completionCloseSucceeded) && (current.failure === failure)
        ) {
            return
        }
        snapshot = MetricsSnapshot(
            metrics = nextMetrics,
            lifecycle = lifecycle,
            hasAdoptedHandle = handleAdopted,
            isCompletionCloseSuccessful = completionCloseSucceeded,
            failure = failure,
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
