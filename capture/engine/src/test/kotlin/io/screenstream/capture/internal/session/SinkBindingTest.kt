package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SinkBindingTest {
    private val first = PreparationId(1L, Rgba8888Layout.create(2, 2))
    private val replacement = PreparationId(2L, Rgba8888Layout.create(3, 2))

    @Test
    fun readyInsidePrepareInstallsItsLenderOnlyOnReturn() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val borrowFailure = InputFailure(ScreenCaptureProblem.ResourceExhausted)
        sink.onPrepare = { input ->
            input.ready { borrowFailure }
            assertNull(fixture.locked { takePreparationFactLocked() })
            assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(first) } }
        }
        fixture.prepare(first)

        val fact = assertNotNull(fixture.locked { takePreparationFactLocked() })
        assertSame(first, fact.preparationId)
        assertNull(fact.failure)
        assertNull(fixture.locked { takePreparationFactLocked() })
        assertSame(borrowFailure, fixture.locked { lenderLocked(first) }.invoke())
    }

    @Test
    fun foreignReportIsIgnoredAndInlineDuplicateFailsOnlyAfterPrepareReturns() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val other = SinkBindingFixture(LayoutTrackingSession())
        val foreign = other.prepare(PreparationId(first.configRevision, first.layout)) as SinkCallbacks.Preparation
        val cause = IllegalStateException("layout unavailable")
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted, cause)
        sink.onPrepare = { input ->
            fixture.binding.reportPreparation(foreign, null, InputFailure(ScreenCaptureProblem.InvalidRequest))
            input.reject(failure)
            input.ready { BorrowResult.Busy }
            assertTrue(fixture.failureOffers.isEmpty())
            assertNull(fixture.locked { takePreparationFactLocked() })
        }
        fixture.prepare(first)
        foreign.reject(InputFailure(ScreenCaptureProblem.InvalidRequest))
        assertSame(ScreenCaptureProblem.InternalFailure, fixture.failureOffers.single())

        val fact = assertNotNull(fixture.locked { takePreparationFactLocked() })
        assertSame(first, fact.preparationId)
        val actual = assertNotNull(fact.failure)
        assertEquals(failure.problem, actual.problem)
        assertSame(cause, actual.cause)
        assertNull(fixture.locked { takePreparationFactLocked() })
        assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(first) } }
    }

    @Test
    fun sameLayoutAndRevisionStillRequireTheReplacementLender() {
        val fixture = SinkBindingFixture(LayoutTrackingSession())
        val old = fixture.prepare(first)
        old.ready { BorrowResult.Busy }
        assertSame(first, fixture.locked { takePreparationFactLocked() }?.preparationId)
        val reserved = fixture.locked { lenderLocked(first) }
        val replacementId = PreparationId(first.configRevision, first.layout)
        val pending = fixture.prepare(replacementId)
        assertFalse(fixture.locked { isPreparationLiveLocked(first) })
        assertTrue(fixture.locked { isPreparationLiveLocked(replacementId) })
        assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(first) } }
        old.ready { error("displaced lender") }
        old.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
        assertNull(fixture.locked { takePreparationFactLocked() })

        val borrowFailure = InputFailure(ScreenCaptureProblem.CaptureUnavailable)
        pending.ready { borrowFailure }
        assertSame(replacementId, fixture.locked { takePreparationFactLocked() }?.preparationId)
        fixture.locked { invalidateReadinessLocked(first) }
        assertTrue(fixture.locked { isPreparationLiveLocked(replacementId) })
        assertSame(borrowFailure, fixture.locked { lenderLocked(replacementId) }.invoke())
        assertSame(BorrowResult.Busy, reserved())
        assertTrue(fixture.failureOffers.isEmpty())
        fixture.locked { invalidateReadinessLocked(replacementId) }
        assertFalse(fixture.locked { isPreparationLiveLocked(replacementId) })
        assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(replacementId) } }
    }

    @Test
    fun rejectedReplacementKeepsThePreviousLayoutUntilClose() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        sink.install(fixture.prepare(first))
        assertNull(assertNotNull(fixture.locked { takePreparationFactLocked() }).failure)
        val second = fixture.prepare(replacement)
        assertNull(fixture.locked { takePreparationFactLocked() })
        val cause = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure)
        second.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted, cause))

        val fact = assertNotNull(fixture.locked { takePreparationFactLocked() })
        assertSame(replacement, fact.preparationId)
        val actual = assertNotNull(fact.failure)
        assertSame(ScreenCaptureProblem.ResourceExhausted, actual.problem)
        assertSame(cause, actual.cause)
        assertNull(fixture.locked { takePreparationFactLocked() })
        fixture.retire()
        fixture.drainClose()
        assertSame(first.layout, sink.closeAttempts.single())
        assertNull(sink.ownedLayout)
    }

    @Test
    fun throwingPrepareOverridesInlineReportsAndFencesFutureOnes() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val thrown = ScreenCaptureException.create(ScreenCaptureProblem.ResourceExhausted)
        sink.onPrepare = { input ->
            sink.install(input)
            input.reject(InputFailure(ScreenCaptureProblem.InvalidRequest))
            assertNull(fixture.locked { takePreparationFactLocked() })
            throw thrown
        }
        val input = fixture.prepare(first)
        input.ready { error("throwing preparation") }
        input.reject(InputFailure(ScreenCaptureProblem.CaptureUnavailable))
        input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))
        assertTrue(fixture.failureOffers.isEmpty())
        val fact = assertNotNull(fixture.locked { takePreparationFactLocked() })
        val actual = assertNotNull(fact.failure)
        assertSame(ScreenCaptureProblem.InternalFailure, actual.problem)
        assertSame(thrown, actual.cause)
        assertNull(fixture.locked { takePreparationFactLocked() })
        assertFailsWith<IllegalStateException> { fixture.locked { lenderLocked(first) } }
        fixture.retire()
        fixture.drainClose()
        assertSame(first.layout, sink.closeAttempts.single())
        assertNull(sink.ownedLayout)
    }

    @Test
    fun fatalPrepareEscapesAndItsReportsCannotProveSettlement() {
        val sink = LayoutTrackingSession()
        val fixture = SinkBindingFixture(sink)
        val failure = AssertionError("prepare did not return")
        sink.onPrepare = { input ->
            sink.install(input)
            throw failure
        }
        val input = fixture.locked { reservePreparationLocked(first) }
        assertSame(failure, assertFailsWith<AssertionError> { fixture.binding.invokePrepare(input) })
        input.reject(InputFailure(ScreenCaptureProblem.InvalidRequest))
        input.ready { error("abandoned setup") }
        input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))
        assertTrue(fixture.failureOffers.isEmpty())
        assertNull(fixture.locked { takePreparationFactLocked() })
        assertFalse(fixture.locked { isPreparationLiveLocked(first) })
        fixture.retire()
        fixture.drainClose()
        assertSame(first.layout, sink.ownedLayout)
        assertTrue(sink.closeAttempts.isEmpty())
    }
}
