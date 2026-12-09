package io.screenstream.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal class ScreenCaptureObservationValuesTest {
    @Test
    fun runningSnapshotsIncludeVisibilityRequestAndAppliedOrHistoricalOutput() {
        val changed = nonDefaultParameters(rotation = Rotation.Degrees180)
        val changedOutput = sampleOutput(changed)
        val differentDensity = sampleOutput(geometry = CaptureGeometry.create(1280, 720, 321))
        assertEquals(nonDefaultParameters(), ScreenCaptureState.Active.create(sampleOutput(), true).requestedParameters)
        assertStructuralEquality(
            { ScreenCaptureState.Active.create(sampleOutput(), true) },
            ScreenCaptureState.Active.create(changedOutput, true),
            ScreenCaptureState.Active.create(differentDensity, true),
            ScreenCaptureState.Active.create(sampleOutput(), false),
            ScreenCaptureState.Active.create(sampleOutput(), null),
        )
        assertStructuralEquality(
            { ScreenCaptureState.Reconfiguring.create(nonDefaultParameters(), sampleOutput(), false) },
            ScreenCaptureState.Reconfiguring.create(changed, sampleOutput(), false),
            ScreenCaptureState.Reconfiguring.create(nonDefaultParameters(), changedOutput, false),
            ScreenCaptureState.Reconfiguring.create(nonDefaultParameters(), differentDensity, false),
            ScreenCaptureState.Reconfiguring.create(nonDefaultParameters(), sampleOutput(), true),
            ScreenCaptureState.Reconfiguring.create(nonDefaultParameters(), sampleOutput(), null),
        )
        val denied = ScreenCaptureProblem.ResourceExhausted
        assertStructuralEquality(
            { ScreenCaptureState.Suspended.create(nonDefaultParameters(), denied, sampleOutput(), null) },
            ScreenCaptureState.Suspended.create(changed, denied, sampleOutput(), null),
            ScreenCaptureState.Suspended.create(nonDefaultParameters(), ScreenCaptureProblem.InvalidRequest, sampleOutput(), null),
            ScreenCaptureState.Suspended.create(nonDefaultParameters(), denied, changedOutput, null),
            ScreenCaptureState.Suspended.create(nonDefaultParameters(), denied, differentDensity, null),
            ScreenCaptureState.Suspended.create(nonDefaultParameters(), denied, sampleOutput(), true),
            ScreenCaptureState.Suspended.create(nonDefaultParameters(), denied, sampleOutput(), false),
        )
    }

    @Test
    fun terminalSnapshotsIncludeOutcomeLatestRequestAndOptionalHistory() {
        val changed = nonDefaultParameters(rotation = Rotation.Degrees180)
        val differentDensity = sampleOutput(geometry = CaptureGeometry.create(1280, 720, 321))
        val stopped = ScreenCaptureStopReason.ProjectionStopped
        assertStructuralEquality(
            { ScreenCaptureState.Stopped.create(stopped, nonDefaultParameters(), sampleOutput()) },
            ScreenCaptureState.Stopped.create(ScreenCaptureStopReason.Requested, nonDefaultParameters(), sampleOutput()),
            ScreenCaptureState.Stopped.create(stopped, changed, sampleOutput()),
            ScreenCaptureState.Stopped.create(stopped, nonDefaultParameters(), null),
            ScreenCaptureState.Stopped.create(stopped, nonDefaultParameters(), sampleOutput(changed)),
            ScreenCaptureState.Stopped.create(stopped, nonDefaultParameters(), differentDensity),
        )
        val failure = ScreenCaptureProblem.InternalFailure
        assertStructuralEquality(
            { ScreenCaptureState.Failed.create(failure, nonDefaultParameters(), sampleOutput()) },
            ScreenCaptureState.Failed.create(ScreenCaptureProblem.InvalidRequest, nonDefaultParameters(), sampleOutput()),
            ScreenCaptureState.Failed.create(failure, changed, sampleOutput()),
            ScreenCaptureState.Failed.create(failure, nonDefaultParameters(), null),
            ScreenCaptureState.Failed.create(failure, nonDefaultParameters(), sampleOutput(changed)),
            ScreenCaptureState.Failed.create(failure, nonDefaultParameters(), differentDensity),
        )
    }

    @Test
    fun statsEqualityIncludesEachCountAndTheMeasuredDuration() {
        assertStructuralEquality(
            { ScreenCaptureStats.create(5, 4.milliseconds, 2, 1) },
            ScreenCaptureStats.create(5, 5.milliseconds, 2, 1),
            ScreenCaptureStats.create(6, 4.milliseconds, 2, 1), ScreenCaptureStats.create(5, null, 2, 1),
            ScreenCaptureStats.create(5, 4.milliseconds, 3, 1), ScreenCaptureStats.create(5, 4.milliseconds, 2, 3),
        )
    }

    @Test
    fun missingReadbackSampleDiffersFromMeasuredZero() {
        val unmeasured = ScreenCaptureStats.create(0, null, 0, 0)
        val measured = ScreenCaptureStats.create(0, Duration.ZERO, 0, 0)
        assertNull(unmeasured.averageReadbackDuration)
        assertEquals(Duration.ZERO, measured.averageReadbackDuration)
        assertNotEquals(unmeasured, measured)
    }

    @Test
    fun statsRejectNegativeCountsAndNegativeOrInfiniteDurations() {
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(-1, null, 0, 0) }
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(0, null, -1, 0) }
        assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(0, null, 0, -1) }
        for (invalid in listOf((-1).milliseconds, Duration.INFINITE)) {
            assertFailsWith<IllegalArgumentException> { ScreenCaptureStats.create(1, invalid, 0, 0) }
        }
    }

    @Test
    fun dropReasonTotalsSaturateWithoutChangingTheIndividualCounts() {
        fun assertTotal(stale: Long, failed: Long, expected: Long) {
            val stats = ScreenCaptureStats.create(0, null, stale, failed)
            assertEquals(stale, stats.staleInputDropCount)
            assertEquals(failed, stats.failedInputDropCount)
            assertEquals(expected, stats.inputDropReasonCount)
        }

        assertTotal(1, 2, 3)
        assertTotal(Long.MAX_VALUE - 1, 1, Long.MAX_VALUE)
        assertTotal(Long.MAX_VALUE, 1, Long.MAX_VALUE)
        assertTotal(1, Long.MAX_VALUE, Long.MAX_VALUE)
    }

    @Test
    fun diagnosticsWithIdenticalFieldsRemainDistinctEvents() {
        val cause = IllegalStateException("diagnostic")
        fun event(sequence: Long = 1, error: Throwable? = cause) =
            ScreenCaptureDiagnosticEvent.create(sequence, 2L, "source", "event", "message", error)

        val first = event()
        val second = event()
        assertNotSame(first, second)
        assertNotEquals(first, second)
        assertEquals(1L, first.sequence)
        assertEquals(2L, first.timestampEpochMillis)
        assertEquals("source", first.source)
        assertEquals("event", first.eventName)
        assertEquals("message", first.message)
        assertSame(cause, first.cause)
        assertNull(event(error = null).cause)
        assertFailsWith<IllegalArgumentException> { event(0) }
        assertFailsWith<IllegalArgumentException> { event(-1) }
    }

    @Test
    fun diagnosticSummaryIdentifiesTheEventWithoutExposingTheCauseMessage() {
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
        assertTrue(event.eventName in summary)
        assertFalse(checkNotNull(cause.message) in summary)
    }
}
