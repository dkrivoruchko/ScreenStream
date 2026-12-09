package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class SessionFlowPublisherTest {
    private val terminalState = ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.Requested, ScreenCaptureParameters(), null)

    @Test
    fun diagnosticsHaveNoReplayAndPublishPositiveDistinctSequences() = runTest {
        var epochMillis = 100L
        val publisher = SessionFlowPublisher { epochMillis }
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
        epochMillis = 92L
        publisher.tryPublishDiagnostic(
            diagnosticRequest(source = "Sink", eventName = "Second", message = "second live"),
        )
        val events = withTimeout(1.seconds) { collected.await() }

        assertEquals(2, events.size)
        val (first, second) = events
        assertTrue(first.sequence > 0L)
        assertTrue(second.sequence > 0L)
        assertNotEquals(first.sequence, second.sequence)
        assertEquals(101L, first.timestampEpochMillis)
        assertEquals("Capture", first.source)
        assertEquals("First", first.eventName)
        assertEquals("first live", first.message)
        assertSame(cause, first.cause)
        assertEquals(92L, second.timestampEpochMillis)
        assertEquals("Sink", second.source)
        assertEquals("Second", second.eventName)
        assertEquals("second live", second.message)
        assertNull(second.cause)
    }

    @Test
    fun slowDiagnosticCollectorDoesNotBlockTerminalPublication() = runTest {
        val publisher = SessionFlowPublisher { 1L }
        val firstDiagnosticObserved = CompletableDeferred<Unit>()
        val resumeDiagnosticCollector = CompletableDeferred<Unit>()
        val terminalEventObserved = CompletableDeferred<Unit>()
        val observedEvents = mutableListOf<ScreenCaptureDiagnosticEvent>()
        val finalEventName = "Terminal"
        val finalStats = stats(capturedFrameCount = 11, averageReadbackNanos = 11)
        val initialStats = publisher.stats.value
        val initialState = publisher.state.value
        val bufferCapacity = 128
        val burstSize = bufferCapacity + 2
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
                    assertNull(publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = finalEventName) })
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
        // The terminal diagnostic also occupies one of the bounded buffer slots.
        val retainedBurst = (0 until burstSize).map { "Burst-$it" }.takeLast(bufferCapacity - 1)
        assertEquals(listOf("BlockingCollector") + retainedBurst + finalEventName, observedEventNames)
        assertEquals(finalStats, publisher.stats.value)
        assertEquals(terminalState, publisher.state.value)
    }

    @Test
    fun terminalAssignsStatsBeforeDiagnosticAndState() {
        val finalStats = stats(capturedFrameCount = 7, averageReadbackNanos = 7)
        lateinit var publisher: SessionFlowPublisher
        var valuesAtDiagnostic: Pair<ScreenCaptureStats, ScreenCaptureState>? = null
        // The clock runs at diagnostic attempt, so these snapshots show assignment order independently
        // of a diagnostic collector running.
        publisher = SessionFlowPublisher {
            valuesAtDiagnostic = publisher.stats.value to publisher.state.value
            42L
        }
        publisher.publishState(ScreenCaptureState.Starting)

        assertNull(publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = "Terminal") })

        assertEquals(finalStats, publisher.stats.value)
        assertEquals(terminalState, publisher.state.value)
        assertEquals(finalStats to ScreenCaptureState.Starting, valuesAtDiagnostic)
    }

    @Test
    fun diagnosticBuilderOrClockExceptionDoesNotFailTerminalPublication() = runTest {
        val finalStats = stats(capturedFrameCount = 3, averageReadbackNanos = 3)
        val projectionStopped = ScreenCaptureState.Stopped.create(
            reason = ScreenCaptureStopReason.ProjectionStopped,
            requestedParameters = ScreenCaptureParameters(),
            lastOutputInfo = null,
        )
        for (throwFromBuilder in listOf(true, false)) {
            var statsAtFault: ScreenCaptureStats? = null
            lateinit var publisher: SessionFlowPublisher
            publisher = SessionFlowPublisher {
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
                val failure = publisher.publishTerminal(finalStats, projectionStopped) {
                    if (throwFromBuilder) {
                        statsAtFault = publisher.stats.value
                        throw IllegalArgumentException("ordinary diagnostic builder exception")
                    }
                    diagnosticRequest(eventName = "Terminal")
                }
                assertNull(failure)
                testScheduler.runCurrent()
                assertEquals(finalStats, statsAtFault)
                assertEquals(finalStats, publisher.stats.value)
                assertEquals(projectionStopped, publisher.state.value)
                assertTrue(events.isEmpty())
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    @Test
    fun diagnosticErrorEscapesAfterFinalStatsWhileStateStaysPrior() {
        val sentinel = DiagnosticError()
        val publisher = SessionFlowPublisher { throw sentinel }
        val finalStats = stats(capturedFrameCount = 5, averageReadbackNanos = 5)
        val priorState = ScreenCaptureState.Starting
        publisher.publishState(priorState)

        val escaped = assertFailsWith<DiagnosticError> {
            publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = "Terminal") }
        }

        assertSame(sentinel, escaped)
        assertEquals(finalStats, publisher.stats.value)
        assertEquals(priorState, publisher.state.value)
    }

    @Test
    fun finalStatsFaultWinsWhileDiagnosticAndTerminalStateAreStillAttempted() = runTest {
        val publisher = SessionFlowPublisher { 1L }
        val priorState = ScreenCaptureState.Starting
        val finalStats = stats(capturedFrameCount = 7, averageReadbackNanos = 11)
        val failure = IllegalStateException("final Stats collector dispatch failed")
        publisher.publishState(priorState)

        withStateCollectorDispatchFailure(publisher.stats, matchesPublication = { it == finalStats }, failure = failure) {
            val stateFailure = IllegalStateException("terminal State collector dispatch failed")
            withStateCollectorDispatchFailure(publisher.state, matchesPublication = { it == terminalState }, failure = stateFailure) {
                val diagnostic = async(start = CoroutineStart.UNDISPATCHED) { publisher.diagnosticEvents.first() }
                val firstFailure = publisher.publishTerminal(finalStats, terminalState) {
                    assertEquals(finalStats, publisher.stats.value)
                    assertEquals(priorState, publisher.state.value)
                    diagnosticRequest(eventName = "Terminal")
                }
                assertTrue(generateSequence<Throwable>(firstFailure) { it.cause }.any { it === failure })
                assertEquals("Terminal", withTimeout(1.seconds) { diagnostic.await() }.eventName)
                assertEquals(finalStats, publisher.stats.value)
                assertEquals(terminalState, publisher.state.value)
            }
        }
    }

    @Test
    fun rejectedDiagnosticCollectorResumeCannotFailTerminalAssignment() = runTest {
        val publisher = SessionFlowPublisher { 17L }
        val fault = ResumeFault()
        val collector = backgroundScope.launch(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            publisher.diagnosticEvents.collect {}
        }
        withResumeCleanup({ fault.cancelAndJoin(collector) }) {
            val finalStats = stats(capturedFrameCount = 1, averageReadbackNanos = 13)
            val failure = publisher.publishTerminal(finalStats, terminalState) { diagnosticRequest(eventName = "Last") }
            fault.checkReached()
            assertNull(failure)
            assertEquals(terminalState, publisher.state.value)
            assertEquals(finalStats, publisher.stats.value)
        }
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
    ): SessionFlowPublisher.DiagnosticRequest = SessionFlowPublisher.DiagnosticRequest(
        source = source,
        eventName = eventName,
        message = message,
        cause = cause,
    )

    private class DiagnosticError : Error()
}
