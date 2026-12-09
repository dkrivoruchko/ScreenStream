package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns stable Flows for state, statistics, and diagnostics. Off-gate publication can run collectors inline.
 * Terminal publication assigns final statistics, attempts any optional diagnostic, and assigns terminal state.
 * Observers see each Flow independently.
 *
 * A private gate reserves diagnostic sequence numbers. Concurrent emission can deliver events out of sequence,
 * and lost events can leave gaps. Diagnostic publication contains [Exception] from clock sampling, event
 * construction, and emission; State and Stats assignment exceptions propagate to the caller.
 */
internal class SessionObservationPublisher(private val currentEpochMillis: () -> Long) {
    internal class DiagnosticRequest(
        internal val source: String,
        internal val eventName: String,
        internal val message: String,
        internal val cause: Throwable?,
    ) {
        init {
            require(source.isNotEmpty())
            require(eventName.isNotEmpty())
            require((message.isNotEmpty()) && (message.length <= MAX_DIAGNOSTIC_MESSAGE_LENGTH))
        }
    }

    private val diagnosticSequenceGate = Any()
    private var lastReservedDiagnosticSequence = 0L
    private val mutableState = MutableStateFlow<ScreenCaptureState>(ScreenCaptureState.NotStarted)
    private val mutableStats = MutableStateFlow(ScreenCaptureStats.EMPTY)
    private val mutableDiagnosticEvents = MutableSharedFlow<ScreenCaptureDiagnosticEvent>(
        replay = 0,
        extraBufferCapacity = DIAGNOSTIC_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    internal val state: StateFlow<ScreenCaptureState> = mutableState.asStateFlow()
    internal val stats: StateFlow<ScreenCaptureStats> = mutableStats.asStateFlow()
    internal val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent> = mutableDiagnosticEvents.asSharedFlow()

    internal fun publishState(state: ScreenCaptureState) {
        mutableState.value = state
    }

    internal fun publishStats(stats: ScreenCaptureStats) {
        mutableStats.value = stats
    }

    internal fun tryPublishDiagnostic(request: DiagnosticRequest) {
        val sequence = synchronized(diagnosticSequenceGate) {
            if (lastReservedDiagnosticSequence == Long.MAX_VALUE) return
            lastReservedDiagnosticSequence += 1L
            lastReservedDiagnosticSequence
        }
        try {
            mutableDiagnosticEvents.tryEmit(
                ScreenCaptureDiagnosticEvent.create(
                    sequence = sequence,
                    timestampEpochMillis = currentEpochMillis(),
                    source = request.source,
                    eventName = request.eventName,
                    message = request.message,
                    cause = request.cause,
                ),
            )
        } catch (_: Exception) {
        }
    }

    internal fun publishTerminal(
        finalStats: ScreenCaptureStats,
        terminalState: ScreenCaptureState,
        buildDiagnosticRequest: () -> DiagnosticRequest?,
    ) {
        publishStats(finalStats)
        try {
            buildDiagnosticRequest()?.let(::tryPublishDiagnostic)
        } catch (_: Exception) {
        }
        publishState(terminalState)
    }

    private companion object {
        private const val MAX_DIAGNOSTIC_MESSAGE_LENGTH: Int = 224
        private const val DIAGNOSTIC_BUFFER_CAPACITY: Int = 128
    }
}
