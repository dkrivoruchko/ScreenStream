package io.screenstream.capture.jpeg.internal.output

import io.screenstream.capture.FrameRate
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.jpeg.EncodedJpegFrame
import io.screenstream.capture.jpeg.JpegEncoderStats
import io.screenstream.capture.jpeg.JpegFrameRegistration
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.JpegWorkers
import io.screenstream.capture.jpeg.internal.encoding.EncodingResult
import io.screenstream.capture.jpeg.internal.encoding.EncodingResultCallback
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Owns one pending JPEG commit, one cached commit, and one callback handoff. The JPEG gate protects those
 * slots. The capture revision and JPEG options govern whether output can be committed or offered. Once a
 * handoff is reserved, unregister and terminal cutoff can fence entry without revoking an entered callback.
 */
internal class JpegOutput(
    initialOptions: JpegOptions = JpegOptions(),
    private val worker: Executor = JpegWorkers,
    private val schedule: (Runnable, Long) -> Future<*> = { task, delay -> pacingScheduler.schedule(task, delay, TimeUnit.NANOSECONDS) },
) {
    /** A changed value gets a new identity even when its options equal an older setting. */
    internal class OptionsRevision(internal val value: JpegOptions)

    private class Registration(var callback: ((EncodedJpegFrame) -> Unit)?) {
        val unregisterCompletion = CompletableDeferred<Unit>()
        var cacheCheckPending = true
        var retired = false
    }

    private class Handoff(
        val registration: Registration,
        val revision: CaptureRevision,
        var frame: EncodedFrameRecord?,
    ) {
        var callbackThread: Thread? = null
    }

    private class PendingCommit(
        val revision: CaptureRevision,
        val options: OptionsRevision,
        val encoded: EncodingResult.Encoded,
        val completion: (TransferredInputResult) -> Unit,
    )

    private class CommitResolution(
        val pending: PendingCommit,
        val result: TransferredInputResult,
        val handoff: Handoff? = null,
    )

    private val gate = Any()
    private val accounting = JpegStatsAccumulator()
    private val mutableStats = MutableStateFlow(accounting.snapshot())
    internal val stats: StateFlow<JpegEncoderStats> = mutableStats.asStateFlow()
    private var pendingStats: JpegEncoderStats? = null
    private var statsPublisherRunning = false
    private var clock: ElapsedRealtimeClock? = null
    private var lastStatsSampleNanos = 0L

    private var currentOptions = OptionsRevision(initialOptions)
    private var cutoffApplied = false
    private var admissionOpen: (() -> Boolean)? = null
    private var activeCaptureRevision: CaptureRevision? = null
    private var registration: Registration? = null
    private var handoff: Handoff? = null
    private var cached: EncodedFrameRecord? = null
    private var pendingCommit: PendingCommit? = null
    private var wake: Future<*>? = null
    private var sequence = 0L
    private var appliedFrameRate: FrameRate? = null
    private var cadence: CadenceHistory? = null

    internal fun attach(clock: ElapsedRealtimeClock, isAdmissionOpen: () -> Boolean) {
        val now = clock.nowNanos()
        require(now >= 0L)
        synchronized(gate) {
            check((this.clock == null) && (admissionOpen == null) && !cutoffApplied)
            this.clock = clock
            admissionOpen = isAdmissionOpen
            lastStatsSampleNanos = now
        }
    }

    internal fun readOptionsRevision(): OptionsRevision = synchronized(gate) { currentOptions }

    internal fun submit(
        input: JpegEncodingInput,
        revision: CaptureRevision,
        onComplete: (TransferredInputResult) -> Unit,
    ): EncodingInputSettlement {
        val options = readOptionsRevision()
        val submission = Submission(revision, options, onComplete)
        return input.submitForEncoding(options.value.quality, submission).also(submission::afterSubmit)
    }

    /** The result may arrive before submission returns. Process it only after both result and transfer are known. */
    private inner class Submission(
        private val revision: CaptureRevision,
        private val options: OptionsRevision,
        private val completion: (TransferredInputResult) -> Unit,
    ) : EncodingResultCallback {
        private val submissionGate = Any()
        private var returnedResult: EncodingResult? = null
        private var transferred = false

        fun afterSubmit(settlement: EncodingInputSettlement) {
            if (settlement !== EncodingInputSettlement.Transferred) return
            val early = synchronized(submissionGate) {
                transferred = true
                returnedResult
            }
            early?.let { handleEncodingResult(revision, options, it, completion) }
        }

        override fun onResult(result: EncodingResult) {
            val ready = synchronized(submissionGate) {
                check(returnedResult == null)
                returnedResult = result
                transferred
            }
            if (ready) handleEncodingResult(revision, options, result, completion)
        }
    }

    internal fun updateOptions(options: JpegOptions) {
        val progress = synchronized(gate) {
            if (cutoffApplied || currentOptions.value == options || admissionOpen?.invoke() == false) return
            currentOptions = OptionsRevision(options)
            cached = null
            pendingCommit?.let(::discardLocked)
        } ?: return
        finish(progress)
        sampleStatsIfDue()
    }

    internal fun register(callback: (EncodedJpegFrame) -> Unit): JpegFrameRegistration {
        val next = Registration(callback)
        val handle = JpegFrameRegistration { unregister(next) }
        val delivery = synchronized(gate) {
            check(!cutoffApplied && admissionOpen?.invoke() != false) { "A terminal JPEG encoder cannot accept a frame consumer" }
            check(registration == null) { "Only one unresolved frame registration is allowed" }
            registration = next
            checkCachedFirstLocked()
        }
        dispatch(delivery)
        sampleStatsIfDue()
        return handle
    }

    internal fun captureInputChanged(change: CaptureInputChange) {
        val (progress, delivery) = synchronized(gate) {
            if (cutoffApplied) return
            when (change) {
                is CaptureInputChange.Active -> {
                    val revision = change.revision
                    activeCaptureRevision = revision
                    val rate = revision.outputInfo.parameters.frameRate
                    if (appliedFrameRate != rate) {
                        appliedFrameRate = rate
                        cadence = null
                    }
                    val previous = cached
                    if (previous != null && !isCompatible(previous, revision)) cached = null
                }

                is CaptureInputChange.Paused -> {
                    activeCaptureRevision = null
                    if (change.imageContinuityLost) cached = null
                    if (change.frameRateChanged) cadence = null
                }
            }
            val stale = pendingCommit?.takeIf { it.revision.status != CaptureRevision.Status.Active }?.let(::discardLocked)
            stale to checkCachedFirstLocked()
        }
        finish(progress)
        dispatch(delivery)
        sampleStatsIfDue()
    }

    internal fun handleEncodingResult(
        revision: CaptureRevision,
        options: OptionsRevision,
        result: EncodingResult,
        completion: (TransferredInputResult) -> Unit,
    ) {
        var candidate: PendingCommit? = null
        val immediate = synchronized(gate) {
            if (cutoffApplied) {
                EncodingInputSettlement.Settled
            } else when (result) {
                is EncodingResult.Encoded -> {
                    accounting.recordEncodeSuccess(result.encodeDurationNanos, result.payload.byteCount)
                    check(pendingCommit == null)
                    val next = PendingCommit(revision, options, result, completion)
                    pendingCommit = next
                    candidate = next
                    null
                }

                EncodingResult.CompressionRejected -> {
                    accounting.recordFailedProductionDrop()
                    EncodingInputSettlement.Settled
                }

                EncodingResult.TargetReadinessInvalidated -> {
                    cached = null
                    accounting.recordFailedProductionDrop()
                    TransferredInputResult.TargetReadinessInvalidated
                }

                is EncodingResult.Failed -> {
                    accounting.recordFailedProductionDrop()
                    EncoderInputFailure(result.problem, result.cause)
                }

                EncodingResult.SuppressedByCutoff -> {
                    accounting.recordStaleProductionDrop()
                    EncodingInputSettlement.Settled
                }
            }
        }
        if (immediate == null) advanceCommit(checkNotNull(candidate)) else {
            completion(immediate)
            sampleStatsIfDue()
        }
    }

    internal fun cutoff() {
        val discarded = synchronized(gate) {
            if (cutoffApplied) return
            val discarded = pendingCommit?.let(::discardLocked)
            activeCaptureRevision = null
            admissionOpen = null
            cached = null
            // Unregister or an entered callback's return completes the registration waiter.
            registration?.let(::retireRegistrationLocked)
            pendingStats = accounting.snapshot()
            cutoffApplied = true
            discarded
        }
        dispatchStats()
        discarded?.pending?.completion?.invoke(EncodingInputSettlement.Settled)
    }

    private fun advanceCommit(ready: PendingCommit) {
        val progress = synchronized(gate) {
            if (pendingCommit !== ready) return
            val revision = ready.revision
            if (ready.options !== currentOptions || revision.status != CaptureRevision.Status.Active || activeCaptureRevision !== revision) {
                return@synchronized discardLocked(ready)
            }
            try {
                val now = checkNotNull(clock).nowNanos()
                if (pendingCommit !== ready) return
                when (val decision = PacingCalculator.freshOutput(revision.outputInfo.parameters.frameRate, now, cadence)) {
                    PacingDecision.InvalidEvidence -> error("Invalid fresh output evidence")
                    is PacingDecision.Deferred -> {
                        if (wake == null) {
                            val scheduled = schedule(Runnable { enterWake(ready) }, decision.eligibleAtNanos - now)
                            if (pendingCommit === ready) wake = scheduled else scheduled.cancel(false)
                        }
                        null
                    }

                    is PacingDecision.Eligible -> {
                        val nextSequence = Math.incrementExact(sequence)
                        val frame = EncodedFrameRecord(ready.encoded.payload, revision.outputInfo, ready.options.value, nextSequence, now)
                        // Clock work and candidate construction can race a new capture revision.
                        if (revision.status != CaptureRevision.Status.Active) return@synchronized discardLocked(ready)
                        sequence = nextSequence
                        cadence = decision.nextPhase?.let { CadenceHistory(now, it, decision.nextRequiredGapNanos) }
                        cached = frame
                        accounting.recordCommit(now)
                        clearPendingLocked()
                        val delivery = registration?.let {
                            it.cacheCheckPending = false
                            offerLocked(it, revision, frame)
                        }
                        CommitResolution(ready, EncodingInputSettlement.Settled, delivery)
                    }
                }
            } catch (failure: Exception) {
                if (pendingCommit !== ready) return
                clearPendingLocked()
                CommitResolution(ready, EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure))
            }
        }
        finish(progress)
        sampleStatsIfDue()
    }

    private fun enterWake(expected: PendingCommit) {
        synchronized(gate) {
            if (pendingCommit !== expected) return
            wake = null
        }
        advanceCommit(expected)
    }

    private fun discardLocked(expected: PendingCommit): CommitResolution {
        if (expected.options !== currentOptions || expected.revision.status == CaptureRevision.Status.Obsolete) {
            accounting.recordStaleProductionDrop()
        }
        clearPendingLocked()
        return CommitResolution(expected, EncodingInputSettlement.Settled)
    }

    private fun clearPendingLocked() {
        pendingCommit = null
        wake?.cancel(false)
        wake = null
    }

    private fun finish(progress: CommitResolution?) {
        if (progress == null) return
        progress.pending.completion(progress.result)
        dispatch(progress.handoff)
    }

    private fun checkCachedFirstLocked(): Handoff? {
        val current = registration ?: return null
        val revision = activeCaptureRevision ?: return null
        if (!current.cacheCheckPending || revision.status != CaptureRevision.Status.Active) return null
        val frame = cached
        if (frame != null && !isCompatible(frame, revision)) return null
        current.cacheCheckPending = false
        return frame?.let { offerLocked(current, revision, it) }
    }

    private fun offerLocked(current: Registration, revision: CaptureRevision, frame: EncodedFrameRecord): Handoff? {
        if (handoff != null) {
            accounting.recordHandoffBusyDrop()
            return null
        }
        return Handoff(current, revision, frame).also { handoff = it }
    }

    private fun dispatch(next: Handoff?) {
        if (next == null) return
        try {
            worker.execute { runCallback(next) }
        } catch (failure: Exception) {
            synchronized(gate) {
                if (handoff === next) handoff = null
                next.frame = null
            }
            next.revision.reportFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
    }

    private fun runCallback(exact: Handoff) {
        val current = exact.registration
        val (frame, callback) = synchronized(gate) {
            check(handoff === exact)
            if (current.retired || cutoffApplied) {
                exact.frame = null
                handoff = null
                return
            }
            exact.callbackThread = Thread.currentThread()
            EncodedJpegFrame(checkNotNull(exact.frame)) to checkNotNull(current.callback)
        }
        val failure = try {
            callback(frame)
            null
        } catch (exception: Exception) {
            exception
        } finally {
            frame.revoke()
            exact.frame = null
        }
        var reportFailure = false
        val signalReturned = synchronized(gate) {
            exact.callbackThread = null
            if (failure != null && !cutoffApplied) {
                accounting.recordCallbackFailureDrop()
                reportFailure = true
            }
            if (current.retired) {
                if (registration === current) registration = null
                current.callback = null
            }
            current.retired
        }
        if (signalReturned) current.unregisterCompletion.complete(Unit)
        try {
            if (reportFailure) exact.revision.reportDiagnostic("Delivery", "CallbackFailure", "Frame callback failed", failure)
        } catch (reportingFailure: Exception) {
            exact.revision.reportFailure(ScreenCaptureProblem.InternalFailure, reportingFailure)
        } finally {
            synchronized(gate) {
                check(handoff === exact)
                handoff = null
            }
        }
        if (reportFailure) sampleStatsIfDue()
    }

    private suspend fun unregister(exact: Registration) {
        val safe = synchronized(gate) {
            check(handoff?.takeIf { it.registration === exact }?.callbackThread !== Thread.currentThread()) {
                "Cannot unregister from the JPEG callback"
            }
            retireRegistrationLocked(exact)
        }
        safe?.unregisterCompletion?.complete(Unit)
        exact.unregisterCompletion.await()
    }

    /** Callback safety and registration detach are independent of the physical handoff slot. */
    private fun retireRegistrationLocked(exact: Registration): Registration? {
        exact.retired = true
        val entered = handoff?.takeIf { it.registration === exact }?.callbackThread != null
        if (!entered) {
            if (registration === exact) registration = null
            exact.callback = null
        }
        return exact.takeUnless { entered }
    }

    private fun sampleStatsIfDue() {
        val revision = synchronized(gate) {
            activeCaptureRevision?.takeIf { !cutoffApplied && accounting.hasUnsampledChanges && it.status == CaptureRevision.Status.Active }
        } ?: return
        try {
            val now = checkNotNull(clock).nowNanos()
            require(now >= 0L)
            synchronized(gate) {
                if (cutoffApplied || activeCaptureRevision !== revision || revision.status != CaptureRevision.Status.Active ||
                    !accounting.hasUnsampledChanges || now < Math.addExact(lastStatsSampleNanos, STATS_INTERVAL_NANOS)
                ) return
                pendingStats = accounting.snapshot()
                accounting.markSampled()
                lastStatsSampleNanos = now
            }
        } catch (failure: Exception) {
            revision.reportFailure(ScreenCaptureProblem.InternalFailure, failure)
            return
        }
        dispatchStats()
    }

    private fun dispatchStats() {
        synchronized(gate) {
            if (pendingStats == null || statsPublisherRunning) return
            statsPublisherRunning = true
        }
        try {
            worker.execute(::publishPendingStats)
        } catch (_: Exception) {
            synchronized(gate) { statsPublisherRunning = false }
        }
    }

    private fun publishPendingStats() {
        while (true) {
            val next = synchronized(gate) {
                val value = pendingStats
                if (value == null) {
                    statsPublisherRunning = false
                    return
                }
                pendingStats = null
                value
            }
            try {
                mutableStats.value = next
            } catch (_: Exception) {
                // Stats publication is independent of capture and codec outcome reporting.
            }
        }
    }

    private fun isCompatible(frame: EncodedFrameRecord, revision: CaptureRevision): Boolean {
        val left = frame.outputInfo
        val right = revision.outputInfo
        return frame.encoderOptions == currentOptions.value && sameImageParameters(left.parameters, right.parameters) &&
                left.captureGeometry == right.captureGeometry && left.appliedSourceRect == right.appliedSourceRect &&
                left.finalImageSize == right.finalImageSize
    }

    private fun sameImageParameters(left: ScreenCaptureParameters, right: ScreenCaptureParameters): Boolean =
        left.sourceRegion == right.sourceRegion && left.crop == right.crop && left.outputSize == right.outputSize &&
                left.rotation == right.rotation && left.mirror == right.mirror && left.colorMode == right.colorMode

    private companion object {
        const val STATS_INTERVAL_NANOS = 1_000_000_000L
        val pacingScheduler = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "ScreenCaptureJpeg-Cadence").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
