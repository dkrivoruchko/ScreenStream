package io.screenstream.capture.internal.session

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import java.util.concurrent.ConcurrentLinkedQueue

/** A real binding with queued physical retirement. Session-level failure decisions need the integrated graph. */
internal class SinkBindingFixture(
    session: RgbaSession,
    closeDispatcher: NonInlineDispatcher? = null,
) {
    private val gate = Any()
    private val closeTasks = ConcurrentLinkedQueue<Runnable>()
    val failureOffers = mutableListOf<ScreenCaptureProblem>()
    val admission = SinkAdmission(gate, SessionLifecycle())
    val observations = SessionFlowPublisher { 0L }
    val binding = SinkBinding(
        sessionGate = gate,
        session = session,
        admission = admission,
        closeDispatcher = closeDispatcher ?: NonInlineDispatcher(closeTasks::offer),
        coordinator = mockk<SessionCoordinator> {
            every { requestControlTurn() } just Runs
            every { offerFailure(any(), any()) } answers { failureOffers += firstArg<ScreenCaptureProblem>() }
            every { offerLayoutFailure(any(), any()) } answers { failureOffers += secondArg<InputFailure>().problem }
        },
        observations = observations,
    )

    fun <T> locked(action: SinkBinding.() -> T): T = synchronized(gate) { binding.action() }

    fun prepare(id: PreparationId): RgbaPreparation {
        val input = locked { reservePreparationLocked(id) }
        binding.invokePrepare(input)
        return input
    }

    fun retire(settledRevision: Long? = 1L) {
        locked { closeAdmissionLocked() }
        check(binding.tryFinishCutoffAttempt())
        locked { freezeTerminalLocked(settledRevision) }
        binding.requestRetirement()
    }

    fun drainClose() {
        while (true) (closeTasks.poll() ?: return).run()
    }
}

/** The owned layout stands for a physical resource. The fake never allocates native storage. */
internal class LayoutTrackingSession : RgbaSession {
    var onPrepare: (RgbaPreparation) -> Unit = {}
    var onCutoff: () -> Unit = {}
    var onClose: () -> Unit = {}
    var ownedLayout: Rgba8888Layout? = null
    var cutoffCount = 0
    val closeAttempts = mutableListOf<Rgba8888Layout?>()

    override fun prepare(input: RgbaPreparation) = onPrepare(input)

    fun install(input: RgbaPreparation) {
        ownedLayout = input.layout
        input.ready { BorrowResult.Busy }
    }

    override fun requestCutoff() {
        cutoffCount++
        onCutoff()
    }

    override fun requestClose() {
        closeAttempts += ownedLayout
        onClose()
        ownedLayout = null
    }
}
