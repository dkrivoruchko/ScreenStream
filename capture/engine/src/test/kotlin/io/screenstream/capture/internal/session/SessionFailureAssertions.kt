package io.screenstream.capture.internal.session

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.collectTerminalDiagnostic(session: ScreenCaptureSession) =
    backgroundScope.async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
        // With one controlled failure and an eager subscriber, check cause transport separately
        // from the run outcome. The caller always checks the terminal state directly.
        session.diagnosticEvents.first { it.source == "SessionCoordinator" && it.eventName == "TerminalFailure" }
    }

internal fun assertCaptureFailure(
    session: ScreenCaptureSession,
    problem: ScreenCaptureProblem,
    requested: ScreenCaptureParameters,
    previousOutput: CaptureOutputInfo?,
) {
    val state = assertIs<ScreenCaptureState.Failed>(session.state.value)
    assertEquals(problem, state.problem)
    assertEquals(requested, state.requestedParameters)
    assertEquals(previousOutput, state.lastOutputInfo)
}
