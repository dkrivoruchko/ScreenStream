package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.withStateCollectorDispatchFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class SessionObservationPublisherLifecycleTest {
    // Verification: OBS-01
    @Test
    fun diagnosticsHaveNoReplayAndPublishPositiveDistinctSequences() = runTest {
        var epochMillis = 100L
        val publisher = SessionObservationPublisher { epochMillis }
        publisher.tryPublishDiagnostic(
            diagnosticRequest(source = "Before", eventName = "BeforeSubscription", message = "not replayed"),
        )
        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            publisher.diagnosticEvents.take(2).toList()
        }
        val cause = IllegalStateException("opaque diagnostic cause")

        epochMillis = 101L
        publisher.tryPublishDiagnostic(
            diagnosticRequest(source = "Capture", eventName = "First", message = "first live", cause = cause),
        )
        epochMillis = 102L
        publisher.tryPublishDiagnostic(
            diagnosticRequest(source = "Encoding", eventName = "Second", message = "second live"),
        )
        val events = withTimeout(1.seconds) { collected.await() }

        assertEquals(2, events.size)
        val first = events[0]
        val second = events[1]
        assertTrue(first.sequence > 0L)
        assertTrue(second.sequence > 0L)
        assertNotEquals(first.sequence, second.sequence)
        assertEquals(101L, first.timestampEpochMillis)
        assertEquals("Capture", first.source)
        assertEquals("First", first.eventName)
        assertSame(cause, first.cause)
        assertEquals(102L, second.timestampEpochMillis)
        assertEquals("Encoding", second.source)
        assertEquals("Second", second.eventName)
        assertNull(second.cause)
    }

    // Verification: OBS-01
    @Test
    fun slowDiagnosticCollectorDoesNotBlockTerminalPublication() = runTest {
        val publisher = SessionObservationPublisher { 1L }
        val firstDiagnosticObserved = CompletableDeferred<Unit>()
        val resumeDiagnosticCollector = CompletableDeferred<Unit>()
        val terminalEventObserved = CompletableDeferred<Unit>()
        val observedEvents = mutableListOf<ScreenCaptureDiagnosticEvent>()
        val finalEventName = "Terminal"
        val finalStats = stats(capturedFrameCount = 11, averageReadbackNanos = 11)
        val initialStats = publisher.stats.value
        val initialState = publisher.state.value
        val terminalState = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.Requested,
            requestedParameters = ScreenCaptureParameters.DEFAULT,
            lastOutputInfo = null,
        )
        val burstSize = 130
        ControlledNonInlineDispatcher().use { driver ->
            val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                publisher.diagnosticEvents.collect { event ->
                    observedEvents += event
                    if (observedEvents.size == 1) {
                        firstDiagnosticObserved.complete(Unit)
                        resumeDiagnosticCollector.await()
                    }
                    if (event.eventName == finalEventName) terminalEventObserved.complete(Unit)
                }
            }
            try {
                check(driver.tryDispatch { publisher.tryPublishDiagnostic(diagnosticRequest(eventName = "BlockingCollector")) })
                checkNotNull(driver.enterNext()).awaitSuccessfulCompletion()
                withTimeout(1.seconds) { firstDiagnosticObserved.await() }

                check(driver.tryDispatch {
                    repeat(burstSize) { index ->
                        publisher.tryPublishDiagnostic(diagnosticRequest(eventName = "Burst-$index"))
                    }
                    assertEquals(initialStats, publisher.stats.value)
                    assertEquals(initialState, publisher.state.value)
                    publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = finalEventName) }
                })
                checkNotNull(driver.enterNext()).awaitSuccessfulCompletion()
                assertEquals(finalStats, publisher.stats.value)
                assertEquals(terminalState, publisher.state.value)

                resumeDiagnosticCollector.complete(Unit)
                withTimeout(1.seconds) { terminalEventObserved.await() }
            } finally {
                resumeDiagnosticCollector.complete(Unit)
                withContext(NonCancellable) {
                    withTimeout(1.seconds) { collector.cancelAndJoin() }
                }
            }
        }

        val observedEventNames = observedEvents.map { it.eventName }
        assertTrue(finalEventName in observedEventNames)
        assertTrue((0 until burstSize).any { "Burst-$it" !in observedEventNames })
        assertEquals(finalStats, publisher.stats.value)
        assertEquals(terminalState, publisher.state.value)
    }

    // Verification: SES-02
    // Verification: SES-07
    // Verification: OBS-01
    @Test
    fun terminalAssignsStatsBeforeDiagnosticAndState() {
        val finalStats = stats(capturedFrameCount = 7, averageReadbackNanos = 7)
        val terminalState = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.Requested,
            requestedParameters = ScreenCaptureParameters.DEFAULT,
            lastOutputInfo = null,
        )
        lateinit var publisher: SessionObservationPublisher
        var valuesAtDiagnostic: Pair<ScreenCaptureStats, ScreenCaptureState>? = null
        // The clock runs at diagnostic attempt, so these snapshots show assignment order independently
        // of a diagnostic collector running.
        publisher = SessionObservationPublisher {
            valuesAtDiagnostic = publisher.stats.value to publisher.state.value
            42L
        }
        publisher.publishState(ScreenCaptureState.Starting)

        publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = "Terminal") }

        assertEquals(finalStats, publisher.stats.value)
        assertEquals(terminalState, publisher.state.value)
        assertEquals(finalStats to ScreenCaptureState.Starting, valuesAtDiagnostic)
    }

    // Verification: SES-02
    // Verification: OBS-01
    @Test
    fun caughtOrdinaryDiagnosticExceptionCannotBlockTerminalState() = runTest {
        val finalStats = stats(capturedFrameCount = 3, averageReadbackNanos = 3)
        val terminalState = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.ProjectionStopped,
            requestedParameters = ScreenCaptureParameters.DEFAULT,
            lastOutputInfo = null,
        )
        for (throwFromBuilder in listOf(true, false)) {
            var statsAtFault: ScreenCaptureStats? = null
            lateinit var publisher: SessionObservationPublisher
            publisher = SessionObservationPublisher {
                if (throwFromBuilder) throw AssertionError("Clock sampled after the builder threw")
                statsAtFault = publisher.stats.value
                throw IllegalStateException("ordinary diagnostic clock exception")
            }
            publisher.publishState(ScreenCaptureState.Starting)
            val events = mutableListOf<ScreenCaptureDiagnosticEvent>()
            val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                publisher.diagnosticEvents.collect { events += it }
            }
            try {
                publisher.publishTerminal(finalStats, terminalState) {
                    if (throwFromBuilder) {
                        statsAtFault = publisher.stats.value
                        throw IllegalArgumentException("ordinary diagnostic builder exception")
                    }
                    diagnosticRequest(eventName = "Terminal")
                }
                testScheduler.runCurrent()
                assertEquals(finalStats, statsAtFault)
                assertEquals(finalStats, publisher.stats.value)
                assertEquals(terminalState, publisher.state.value)
                assertTrue(events.isEmpty())
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    // Verification: OBS-01
    @Test
    fun diagnosticErrorEscapesAfterFinalStatsWhileStateStaysPrior() {
        val sentinel = SentinelDiagnosticError()
        val publisher = SessionObservationPublisher { throw sentinel }
        val finalStats = stats(capturedFrameCount = 5, averageReadbackNanos = 5)
        val priorState = ScreenCaptureState.Starting
        val terminalState = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.Requested,
            requestedParameters = ScreenCaptureParameters.DEFAULT,
            lastOutputInfo = null,
        )
        publisher.publishState(priorState)

        val escaped = assertFailsWith<SentinelDiagnosticError> {
            publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = "Terminal") }
        }

        assertSame(sentinel, escaped)
        assertEquals(finalStats, publisher.stats.value)
        assertEquals(priorState, publisher.state.value)
    }

    // Verification: OBS-01
    @Test
    fun finalStatsAssignmentFailureSkipsDiagnosticAndTerminalState() = runTest {
        val publisher = SessionObservationPublisher { 1L }
        val priorState = ScreenCaptureState.Starting
        val terminalState = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.Requested,
            requestedParameters = ScreenCaptureParameters.DEFAULT,
            lastOutputInfo = null,
        )
        val finalStats = stats(capturedFrameCount = 7, averageReadbackNanos = 11)
        val failure = IllegalStateException("final Stats collector dispatch failed")
        publisher.publishState(priorState)

        withStateCollectorDispatchFailure(publisher.stats, matchesPublication = { it == finalStats }, failure = failure) {
            val escaped = assertFailsWith<Exception> {
                publisher.publishTerminal(finalStats, terminalState) {
                    throw AssertionError("The terminal diagnostic builder ran after a final Stats assignment failure")
                }
            }
            assertTrue(generateSequence<Throwable>(escaped) { it.cause }.any { it === failure })
            assertEquals(finalStats, publisher.stats.value)
            assertEquals(priorState, publisher.state.value)
        }
    }

    @Test
    fun diagnosticSummaryListsFieldsAndCauseClassWithoutCauseMessage() {
        val cause = UnsupportedOperationException("private-cause-detail")
        val event = ScreenCaptureDiagnosticEvent.create(
            sequence = 4381L,
            timestampEpochMillis = 109672L,
            source = "FixtureSource",
            eventName = "FixtureEvent",
            message = "fixture event description",
            cause = cause,
        )
        val summary = event.toString()

        for (field in listOf("4381", "109672", event.source, event.eventName, event.message, cause.javaClass.name)) {
            assertTrue(field in summary, "Missing diagnostic field value: $field")
        }
        assertFalse(checkNotNull(cause.message) in summary)
    }

    private fun stats(
        capturedFrameCount: Int,
        averageReadbackNanos: Int,
    ): ScreenCaptureStats = ScreenCaptureStats.create(
        capturedFrameCount = capturedFrameCount.toLong(),
        averageReadbackDuration = averageReadbackNanos.nanoseconds,
        staleInputDropCount = 0L,
        failedInputDropCount = 0L,
    )

    private fun diagnosticRequest(
        source: String = "Session",
        eventName: String,
        message: String = "diagnostic",
        cause: Throwable? = null,
    ): SessionObservationPublisher.DiagnosticRequest = SessionObservationPublisher.DiagnosticRequest(
        source = source,
        eventName = eventName,
        message = message,
        cause = cause,
    )

    private class SentinelDiagnosticError : Error()
}
