package io.screenstream.capture.internal.session

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.session.SinkCallbacks.Preparation
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession

/** A fresh identity for every preparation, even after readiness loss with no configuration change. */
internal class PreparationId(internal val configRevision: Long, internal val layout: Rgba8888Layout)

/**
 * Owns the attachment, the right to invoke one installed lender and the obligations gating physical close.
 * All decisions share the session gate. Sink calls, Control wakes and close dispatch happen outside it.
 */
internal class SinkBinding(
    private val sessionGate: Any,
    private val session: RgbaSession,
    private val admission: SinkAdmission,
    private val closeDispatcher: NonInlineDispatcher,
    coordinator: SessionCoordinator,
    observations: SessionFlowPublisher,
) {
    internal class PreparationFact(internal val preparationId: PreparationId, internal val failure: InputFailure?)

    private class PendingPreparation(val input: Preparation) {
        var prepareReturned = false
        var abandoned = false
        var reportReceived = false
        var duplicateReportReceived = false
        var lender: (() -> BorrowResult)? = null
        var failure: InputFailure? = null
    }

    private enum class Cutoff { NotStarted, Running, Returned, Threw }

    private val callbacks = SinkCallbacks(sessionGate, this, observations)
    internal val frameSlot = SinkFrameSlot(callbacks)
    internal var coordinator: SessionCoordinator? = coordinator
        private set

    private var pending: PendingPreparation? = null
    private var installed: Preparation? = null
    private var lender: (() -> BorrowResult)? = null
    private var preparationFact: PreparationFact? = null
    private var cutoff = Cutoff.NotStarted
    private var retirementRequested = false
    private var closeDispatchClaimed = false

    internal fun reservePreparationLocked(id: PreparationId): RgbaPreparation {
        check(!admission.isClosedLocked && pending == null && preparationFact == null && frameSlot.isFreeLocked)
        val input = Preparation(id, this)
        val next = PendingPreparation(input)
        revokeLenderLocked()
        pending = next
        return input
    }

    internal fun invokePrepare(input: RgbaPreparation) {
        val invocationFailure = try {
            session.prepare(input)
            null
        } catch (cause: Exception) {
            InputFailure(ScreenCaptureProblem.InternalFailure, cause)
        } catch (fatal: Throwable) {
            // No normal return or settlement. Keep the obligation and fence reports from the throwing invocation.
            synchronized(sessionGate) {
                val current = checkNotNull(pending)
                check(current.input === input)
                current.abandoned = true
                current.input.detachLocked()
                current.lender = null
                current.failure = null
            }
            throw fatal
        }

        var duplicateReport = false
        val sessionCoordinator = synchronized(sessionGate) {
            val current = checkNotNull(pending)
            check(current.input === input && !current.prepareReturned)
            if (invocationFailure != null) {
                current.failure = invocationFailure
                current.lender = null
            } else {
                current.prepareReturned = true
                if (!current.reportReceived) return
                duplicateReport = current.duplicateReportReceived
            }
            finishPreparationLocked(current)
        }
        if (duplicateReport) sessionCoordinator?.offerFailure(ScreenCaptureProblem.InternalFailure, duplicatePreparationReport())
        if (sessionCoordinator != null) sessionCoordinator.requestControlTurn() else dispatchCloseIfReady()
    }

    internal fun reportPreparation(input: Preparation, tryBorrow: (() -> BorrowResult)?, failure: InputFailure?) {
        var duplicateReport = false
        val sessionCoordinator = synchronized(sessionGate) {
            val current = pending
            if (installed === input) {
                duplicateReport = true
                coordinator
            } else {
                if (current == null || current.input !== input || current.abandoned) return
                if (current.reportReceived) {
                    current.duplicateReportReceived = true
                    return
                }
                current.reportReceived = true
                if (!admission.isClosedLocked) {
                    current.lender = tryBorrow
                    current.failure = failure
                }
                if (!current.prepareReturned) return
                finishPreparationLocked(current)
            }
        }
        when {
            duplicateReport -> sessionCoordinator?.offerLayoutFailure(
                input.id,
                InputFailure(ScreenCaptureProblem.InternalFailure, duplicatePreparationReport()),
            )

            sessionCoordinator != null -> sessionCoordinator.requestControlTurn()
            else -> dispatchCloseIfReady()
        }
    }

    private fun duplicatePreparationReport() = IllegalStateException("Sink reported preparation twice")

    /** Join invocation and first report. Cutoff preserves the join but cannot install a new lender. */
    private fun finishPreparationLocked(current: PendingPreparation): SessionCoordinator? {
        pending = null
        if (!admission.isClosedLocked && current.failure == null) {
            installed = current.input
            lender = checkNotNull(current.lender)
        } else {
            current.input.detachLocked()
        }
        if (admission.isClosedLocked) return null
        preparationFact = PreparationFact(current.input.id, current.failure)
        return coordinator
    }

    internal fun takePreparationFactLocked(): PreparationFact? = preparationFact.also { preparationFact = null }

    internal fun inputAvailable(input: Preparation) {
        val sessionCoordinator = synchronized(sessionGate) {
            if (installed !== input) return
            coordinator
        }
        sessionCoordinator?.requestControlTurn()
    }

    internal fun reportLayoutFailure(id: PreparationId, failure: InputFailure) {
        val sessionCoordinator = synchronized(sessionGate) { coordinator }
        sessionCoordinator?.offerLayoutFailure(id, failure)
    }

    internal fun isPreparationLiveLocked(id: PreparationId): Boolean {
        val current = pending
        return !admission.isClosedLocked && (installed?.id === id || (current != null && !current.abandoned && current.input.id === id))
    }

    internal fun lenderLocked(id: PreparationId): () -> BorrowResult {
        check(!admission.isClosedLocked && installed?.id === id)
        return checkNotNull(lender)
    }

    internal fun invalidateReadinessLocked(id: PreparationId) {
        if (installed?.id === id) revokeLenderLocked()
    }

    private fun revokeLenderLocked() {
        installed?.detachLocked()
        installed = null
        lender = null
    }

    internal fun newRevision(configRevision: Long, outputInfo: CaptureOutputInfo): CaptureRevision =
        CaptureRevision(outputInfo, configRevision, callbacks)

    internal fun notifyCaptureInputChanged(change: CaptureInputChange) = session.onCaptureInputChanged(change)

    internal fun closeAdmissionLocked() {
        admission.closeLocked()
        revokeLenderLocked()
        // The exact preparation still owes its report and invocation return, even after semantic freeze.
        pending?.lender = null
        pending?.failure = null
    }

    internal fun freezeTerminalLocked(settledRevision: Long?) {
        preparationFact = null
        callbacks.freezeLocked(settledRevision)
        coordinator = null
        frameSlot.freezeTerminalLocked()
    }

    /** A concurrent caller cannot finish termination until the one entered cutoff attempt has returned. */
    internal fun tryFinishCutoffAttempt(): Boolean {
        synchronized(sessionGate) {
            when (cutoff) {
                Cutoff.Running -> return false
                Cutoff.Returned, Cutoff.Threw -> return true
                Cutoff.NotStarted -> cutoff = Cutoff.Running
            }
        }
        val result = try {
            session.requestCutoff()
            Cutoff.Returned
        } catch (_: Exception) {
            Cutoff.Threw
        }
        synchronized(sessionGate) { cutoff = result }
        return true
    }

    internal fun requestRetirement() {
        synchronized(sessionGate) { retirementRequested = true }
        dispatchCloseIfReady()
    }

    /** Rechecked after late preparation or detached discard. Deferred work already belongs to the sink. */
    internal fun dispatchCloseIfReady() {
        val attachment = synchronized(sessionGate) {
            if (!retirementRequested || cutoff != Cutoff.Returned || closeDispatchClaimed || pending != null || frameSlot.mayHoldLoanLocked) return
            closeDispatchClaimed = true
            session
        }
        try {
            closeDispatcher.tryDispatch {
                try {
                    attachment.requestClose()
                } catch (_: Exception) {
                    // Physical closure is independent of logical termination.
                }
            }
        } catch (_: Exception) {
            // Dispatch failure proves no release and authorizes no retry.
        }
    }
}
