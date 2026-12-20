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
 * Terminal publication attempts final statistics, any optional diagnostic and terminal state in order.
 * Observers see each Flow independently.
 *
 * A private gate reserves diagnostic sequence numbers. Concurrent emission can deliver events out of sequence,
 * and lost events can leave gaps. Diagnostic publication contains [Exception] from clock sampling, event
 * construction, and emission. Outside terminal publication, State and Stats assignment exceptions propagate to the caller.
 */
internal class SessionFlowPublisher(currentEpochMillis: () -> Long) {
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

    // A retained sink revision needs late diagnostics without retaining the state and statistics flows.
    internal class Diagnostics(private val currentEpochMillis: () -> Long) {
        private val sequenceGate = Any()
        private var lastReservedSequence = 0L
        private val mutableEvents = MutableSharedFlow<ScreenCaptureDiagnosticEvent>(
            replay = 0,
            extraBufferCapacity = DIAGNOSTIC_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

        internal val events: SharedFlow<ScreenCaptureDiagnosticEvent> = mutableEvents.asSharedFlow()

        internal fun tryPublish(request: DiagnosticRequest) {
            val sequence = synchronized(sequenceGate) {
                if (lastReservedSequence == Long.MAX_VALUE) return
                lastReservedSequence += 1L
                lastReservedSequence
            }
            try {
                mutableEvents.tryEmit(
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
    }

    private val mutableState = MutableStateFlow<ScreenCaptureState>(ScreenCaptureState.NotStarted)
    private val mutableStats = MutableStateFlow(ScreenCaptureStats.EMPTY)
    internal val diagnostics = Diagnostics(currentEpochMillis)

    internal val state: StateFlow<ScreenCaptureState> = mutableState.asStateFlow()
    internal val stats: StateFlow<ScreenCaptureStats> = mutableStats.asStateFlow()
    internal val diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent> = diagnostics.events

    internal fun publishState(state: ScreenCaptureState) {
        mutableState.value = state
    }

    internal fun publishStats(stats: ScreenCaptureStats) {
        mutableStats.value = stats
    }

    internal fun tryPublishDiagnostic(request: DiagnosticRequest) = diagnostics.tryPublish(request)

    /** Attempts all three publications and returns the first State or Stats assignment [Exception], if any. */
    internal fun publishTerminal(
        finalStats: ScreenCaptureStats,
        terminalState: ScreenCaptureState.Terminal,
        buildDiagnosticRequest: () -> DiagnosticRequest?,
    ): Exception? {
        val statsFailure = try {
            publishStats(finalStats)
            null
        } catch (failure: Exception) {
            failure
        }
        try {
            buildDiagnosticRequest()?.let(::tryPublishDiagnostic)
        } catch (_: Exception) {
        }
        try {
            publishState(terminalState)
        } catch (failure: Exception) {
            return statsFailure ?: failure
        }
        return statsFailure
    }

    private companion object {
        private const val MAX_DIAGNOSTIC_MESSAGE_LENGTH: Int = 224
        private const val DIAGNOSTIC_BUFFER_CAPACITY: Int = 128
    }
}
