package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.ProjectionStopCompletion

/**
 * Fixed result of terminal publication. A required wake can fail before claim, in which case the
 * outcome stays null even if a later turn publishes a terminal state.
 */
internal sealed interface TerminalReceipt {
    class Published(internal val outcome: ScreenCaptureState.Terminal) : TerminalReceipt

    class Failed(internal val outcome: ScreenCaptureState.Terminal?, internal val cause: ScreenCaptureException) : TerminalReceipt
}

/** Each waiter gets its own shutdown exception. Cancellation leaves all shared results intact. */
internal suspend fun TerminalReceipt.awaitStopped(
    startWaiter: SessionLifecycle.StartWaiter,
    projectionStopCompletion: ProjectionStopCompletion,
): ScreenCaptureState.Terminal {
    val terminal = when (this) {
        is TerminalReceipt.Failed -> throw ScreenCaptureShutdownException.create(outcome, cause)
        is TerminalReceipt.Published -> this.outcome
    }
    // Active settlement may have issued startup success while Control still owes its notification.
    startWaiter.awaitCompletion()
    try {
        projectionStopCompletion.await()
    } catch (failure: ScreenCaptureException) {
        throw ScreenCaptureShutdownException.create(terminal, failure)
    }
    return terminal
}
