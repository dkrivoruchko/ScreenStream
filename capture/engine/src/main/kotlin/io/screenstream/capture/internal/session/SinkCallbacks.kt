package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation

/** The predicate can escape even a throwing attachment. Its owner fences it under the session gate. */
internal class SinkAdmission(private val sessionGate: Any, lifecycle: SessionLifecycle) : () -> Boolean {
    private var lifecycle: SessionLifecycle? = lifecycle
    internal val isClosedLocked: Boolean get() = lifecycle == null

    override fun invoke(): Boolean = synchronized(sessionGate) { lifecycle?.isOrdinaryAdmissionOpen == true }

    internal fun closeLocked() {
        lifecycle = null
    }
}

/**
 * A sink may retain a submission or revision indefinitely. Freeze disconnects the session while preserving
 * status and diagnostic reporting. A pending preparation has its own route for physical settlement.
 */
internal class SinkCallbacks(
    private val sessionGate: Any,
    binding: SinkBinding,
    observations: SessionFlowPublisher,
) : CaptureRevision.Callbacks {
    private val diagnostics = observations.diagnostics
    private var binding: SinkBinding? = binding
    private var finalSettledRevision: Long? = null

    internal class Preparation(
        internal val id: PreparationId,
        binding: SinkBinding,
    ) : RgbaPreparation {
        // A caller may already have read this route when it is revoked. Binding checks identity under the gate.
        @Volatile
        private var binding: SinkBinding? = binding

        override val layout: Rgba8888Layout get() = id.layout

        override fun ready(tryBorrow: () -> BorrowResult) {
            binding?.reportPreparation(this, tryBorrow, null)
        }

        override fun reject(failure: InputFailure) {
            binding?.reportPreparation(this, null, failure)
        }

        override fun inputAvailable() {
            binding?.inputAvailable(this)
        }

        override fun reportLayoutFailure(failure: InputFailure) {
            binding?.reportLayoutFailure(id, failure)
        }

        internal fun detachLocked() {
            binding = null
        }
    }

    /** The same identity spans lender reservation and deferred completion. The slot holds the loan separately. */
    internal class ProductionRequest(
        private val callbacks: SinkCallbacks,
        override val revision: CaptureRevision,
        override val readGrantTimeNs: Long,
    ) : FrameSubmission {
        private enum class HandbackAction { Submit, Discard }

        private var handbackAction: HandbackAction? = null
        internal val isSubmitReserved: Boolean get() = checkNotNull(handbackAction) == HandbackAction.Submit

        internal fun reserveHandbackLocked(submit: Boolean) {
            check(handbackAction == null)
            handbackAction = if (submit) HandbackAction.Submit else HandbackAction.Discard
        }

        override fun complete(result: Handback.Immediate) = callbacks.complete(this, result)

        override fun completeAndInvalidateReadiness() = callbacks.complete(this, null)
    }

    private fun complete(request: ProductionRequest, result: Handback.Immediate?) {
        val admission: SinkFrameSlot.CompletionAdmission
        val coordinator = synchronized(sessionGate) {
            val sinkBinding = binding ?: return
            admission = sinkBinding.frameSlot.recordCompletionLocked(request, result)
            sinkBinding.coordinator ?: return
        }
        when (admission) {
            SinkFrameSlot.CompletionAdmission.Recorded -> coordinator.requestControlTurn()
            SinkFrameSlot.CompletionAdmission.MismatchOrDuplicate -> coordinator.offerFailure(
                ScreenCaptureProblem.InternalFailure,
                IllegalStateException("Sink completion does not match a deferred submission"),
            )

            SinkFrameSlot.CompletionAdmission.Provisional, SinkFrameSlot.CompletionAdmission.Inert -> Unit
        }
    }

    override fun readStatus(configRevision: Long, revision: CaptureRevision): CaptureRevision.Status = synchronized(sessionGate) {
        binding?.coordinator?.sinkRevisionStatusLocked(configRevision, revision)
            ?: if (configRevision == finalSettledRevision) CaptureRevision.Status.Closed else CaptureRevision.Status.Obsolete
    }

    override fun reportSessionFailure(problem: ScreenCaptureProblem, cause: Throwable?) {
        val coordinator = synchronized(sessionGate) { binding?.coordinator }
        coordinator?.offerFailure(problem, cause)
    }

    override fun reportDiagnostic(source: String, eventName: String, message: String, cause: Throwable?) {
        try {
            diagnostics.tryPublish(SessionFlowPublisher.DiagnosticRequest(source, eventName, message, cause))
        } catch (_: Exception) {
            // Invalid or undeliverable diagnostics cannot change the session outcome.
        }
    }

    internal fun freezeLocked(settledRevision: Long?) {
        finalSettledRevision = settledRevision
        binding = null
    }
}
