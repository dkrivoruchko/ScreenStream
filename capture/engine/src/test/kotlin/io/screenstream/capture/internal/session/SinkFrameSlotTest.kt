package io.screenstream.capture.internal.session

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.session.SinkFrameSlot.CompletionAdmission
import io.screenstream.capture.internal.session.SinkFrameSlot.HandbackAdmission
import io.screenstream.capture.internal.session.frame.FrameProduction
import io.screenstream.capture.internal.session.frame.FrameRecord
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.TestRgbaLoan
import io.screenstream.capture.sink.activeTestRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The slot retains the exact loan until normal handback. The binding checks that obligation before requesting close. */
internal class SinkFrameSlotTest {
    private val sink = RecordingRgbaSession()
    private val fixture = SinkBindingFixture(sink)
    private val preparation = PreparationId(1L, Rgba8888Layout.create(2, 2))
    private val revision = activeTestRevision()
    private val production = FrameProduction(0L)

    private fun newRecord() = production.allocateRecord(1L, revision)
    private fun <T> slot(action: SinkFrameSlot.() -> T) = fixture.locked { frameSlot.action() }

    private fun beginSubmission(record: FrameRecord, loan: RgbaLoan) = slot {
        val request = reserveBorrowLocked(record, preparation, readGrantTimeNs = 71L)
        check(recordBorrowResultLocked(request, loan))
        checkNotNull(tryBeginHandbackLocked(record, loan, submit = true))
    }

    @Test
    fun busyAndFailureAllowAnotherBorrowButStaleReturnsCannotClaimIt() {
        val first = slot { reserveBorrowLocked(newRecord(), preparation, 71L) }
        assertTrue(slot { recordBorrowResultLocked(first, BorrowResult.Busy) })
        val second = slot { reserveBorrowLocked(newRecord(), preparation, 71L) }
        assertFalse(slot { recordBorrowResultLocked(first, TestRgbaLoan()) })
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted)
        assertTrue(slot { recordBorrowResultLocked(second, failure) })
        val record = newRecord()
        val loan = TestRgbaLoan()
        val exact = slot { reserveBorrowLocked(record, preparation, 71L) }
        assertFalse(slot { recordBorrowResultLocked(second, BorrowResult.Busy) })
        assertTrue(slot { recordBorrowResultLocked(exact, loan) })
        assertFalse(slot { recordBorrowResultLocked(exact, TestRgbaLoan()) })
        assertNull(slot { tryBeginHandbackLocked(record, TestRgbaLoan(), submit = false) })
        assertSame(exact, slot { tryBeginHandbackLocked(record, loan, submit = false) })
        val returned = loan.discard()
        assertSame(HandbackAdmission.Recorded, slot { recordHandbackReturnLocked(record, loan, returned) })
        assertSame(HandbackAdmission.Mismatch, slot { recordHandbackReturnLocked(record, loan, returned) })
    }

    @Test
    fun earlyCompletionBecomesConsumableOnlyAfterDeferredHandback() {
        assertDeferredCompletion(early = true)
    }

    @Test
    fun deferredHandbackWaitsForReadinessInvalidationBeforeNextBorrow() {
        assertDeferredCompletion(early = false)
    }

    private fun assertDeferredCompletion(early: Boolean) {
        val record = newRecord()
        val loan = TestRgbaLoan()
        val request = beginSubmission(record, loan)
        assertSame(revision, request.revision)
        assertEquals(71L, request.readGrantTimeNs)
        if (early) request.complete()
        assertNull(slot { takeCompletionFactLocked() })
        assertTrue(slot { mayHoldLoanLocked })
        assertSame(HandbackAdmission.Recorded, slot { recordHandbackReturnLocked(record, loan, Handback.Deferred) })
        assertFalse(slot { mayHoldLoanLocked })
        if (!early) {
            assertNull(slot { takeCompletionFactLocked() })
            assertFailsWith<IllegalStateException> { slot { reserveBorrowLocked(newRecord(), preparation, 71L) } }
            request.completeAndInvalidateReadiness()
        }
        assertFailsWith<IllegalStateException> { slot { reserveBorrowLocked(newRecord(), preparation, 71L) } }

        val completion = assertNotNull(slot { takeCompletionFactLocked() })
        assertSame(record, completion.record)
        assertSame(preparation, completion.preparationId)
        if (early) assertSame(Handback.Done, completion.result) else assertNull(completion.result)
        assertNull(slot { takeCompletionFactLocked() })
    }

    @Test
    fun immediateHandbackCannotConsumeAProvisionalReportOrCompleteTheNextFrame() {
        val original = newRecord()
        val loan = TestRgbaLoan()
        val first = beginSubmission(original, loan)
        first.completeAndInvalidateReadiness()
        assertSame(HandbackAdmission.CallbackWithoutDeferral, slot { recordHandbackReturnLocked(original, loan, Handback.Done) })
        assertNull(slot { takeCompletionFactLocked() })
        assertFalse(slot { mayHoldLoanLocked })

        // Reusing even the exact same storage, revision and grant does not reuse the submission.
        val next = newRecord()
        val second = beginSubmission(next, loan)
        assertSame(HandbackAdmission.Mismatch, slot { recordHandbackReturnLocked(original, loan, Handback.Deferred) })
        assertSame(HandbackAdmission.Recorded, slot { recordHandbackReturnLocked(next, loan, Handback.Deferred) })
        first.completeAndInvalidateReadiness()
        assertSame(ScreenCaptureProblem.InternalFailure, fixture.failureOffers.single())
        assertNull(slot { takeCompletionFactLocked() })
        second.complete()
        val exact = assertNotNull(slot { takeCompletionFactLocked() })
        assertSame(next, exact.record)
        assertSame(Handback.Done, exact.result)
        assertNull(slot { takeCompletionFactLocked() })
    }

    @Test
    fun secondReportBeforeDeferredReturnFlagsDuplicateAndPreservesFirstFailure() {
        assertFirstFailureRetained(duplicateBeforeReturn = true)
    }

    @Test
    fun duplicateAfterDeferredReturnCannotReplaceTheEarlyFailure() {
        assertFirstFailureRetained(duplicateBeforeReturn = false)
    }

    private fun assertFirstFailureRetained(duplicateBeforeReturn: Boolean) {
        val record = newRecord()
        val loan = TestRgbaLoan()
        val request = beginSubmission(record, loan)
        val failure = InputFailure(ScreenCaptureProblem.ResourceExhausted)
        request.complete(failure)
        if (duplicateBeforeReturn) request.completeAndInvalidateReadiness()
        assertNull(slot { takeCompletionFactLocked() })
        val admission = slot { recordHandbackReturnLocked(record, loan, Handback.Deferred) }
        assertSame(if (duplicateBeforeReturn) HandbackAdmission.DuplicateCallback else HandbackAdmission.Recorded, admission)
        assertSame(CompletionAdmission.MismatchOrDuplicate, slot { recordCompletionLocked(request, null) })

        val fact = assertNotNull(slot { takeCompletionFactLocked() })
        assertSame(record, fact.record)
        assertSame(failure, fact.result)
        assertSame(CompletionAdmission.MismatchOrDuplicate, slot { recordCompletionLocked(request, Handback.Done) })
        assertNull(slot { takeCompletionFactLocked() })
    }

    @Test
    fun unresolvedSubmitIgnoresEarlyAndLateReportsAndPreventsClose() {
        val request = beginSubmission(newRecord(), TestRgbaLoan())
        request.complete()
        slot { markHandbackUnresolvedLocked(request) }
        request.completeAndInvalidateReadiness()
        assertTrue(fixture.failureOffers.isEmpty())
        assertNull(slot { takeCompletionFactLocked() })

        fixture.retire()
        fixture.drainClose()
        assertTrue(slot { mayHoldLoanLocked })
        assertEquals(0, sink.closeRequestCount)
    }

    @Test
    fun deferredHandbackPermitsCloseBeforeTheReport() {
        val record = newRecord()
        val loan = TestRgbaLoan()
        val request = beginSubmission(record, loan)
        assertSame(HandbackAdmission.Recorded, slot { recordHandbackReturnLocked(record, loan, Handback.Deferred) })
        fixture.retire()
        fixture.drainClose()
        assertEquals(1, sink.closeRequestCount)

        request.completeAndInvalidateReadiness()
        fixture.binding.dispatchCloseIfReady()
        fixture.drainClose()
        assertEquals(1, sink.closeRequestCount)
        assertNull(slot { takeCompletionFactLocked() })
    }

    @Test
    fun detachedLoanAllowsCloseOnlyAfterItsExactDiscardReturns() {
        val record = newRecord()
        val foreign = newRecord()
        val loan = TestRgbaLoan()
        val request = slot { reserveBorrowLocked(record, preparation, 71L) }
        check(slot { recordBorrowResultLocked(request, loan) })
        assertFalse(slot { canFreezeTerminalLocked(foreign, loan) })
        assertFalse(slot { canFreezeTerminalLocked(record, TestRgbaLoan()) })
        assertTrue(slot { canFreezeTerminalLocked(record, loan) })
        fixture.retire()
        fixture.drainClose()
        assertEquals(0, sink.closeRequestCount)

        assertNull(slot { tryBeginHandbackLocked(foreign, loan, submit = false) })
        assertSame(request, slot { tryBeginHandbackLocked(record, loan, submit = false) })
        assertSame(CompletionAdmission.MismatchOrDuplicate, slot { recordCompletionLocked(request, Handback.Done) })
        assertSame(HandbackAdmission.Mismatch, slot { recordHandbackReturnLocked(record, loan, Handback.Deferred) })
        val failure = InputFailure(ScreenCaptureProblem.InternalFailure)
        assertSame(HandbackAdmission.Mismatch, slot { recordHandbackReturnLocked(record, TestRgbaLoan(), failure) })
        fixture.binding.dispatchCloseIfReady()
        fixture.drainClose()
        assertEquals(0, sink.closeRequestCount)

        assertSame(HandbackAdmission.Recorded, slot { recordHandbackReturnLocked(record, loan, failure) })
        fixture.binding.dispatchCloseIfReady()
        fixture.drainClose()
        assertEquals(1, sink.closeRequestCount)
    }

    @Test
    fun closeWaitsForDiscardToReturnNormally() {
        assertCloseAfterDiscard(throws = false)
    }

    @Test
    fun throwingDiscardKeepsTheLoanUnresolvedAndPreventsClose() {
        assertCloseAfterDiscard(throws = true)
    }

    private fun assertCloseAfterDiscard(throws: Boolean) {
        lateinit var owner: SinkBindingFixture
        val failure = IllegalStateException("discard did not return")
        val recorder = RecordingRgbaSession(
            discardInput = {
                owner.binding.dispatchCloseIfReady()
                owner.drainClose()
                if (throws) throw failure
                Handback.Done
            },
        )
        owner = SinkBindingFixture(recorder)
        owner.prepare(preparation)
        val lender = owner.locked { lenderLocked(preparation) }
        val record = newRecord()
        val request = owner.locked { frameSlot.reserveBorrowLocked(record, preparation, 71L) }
        val loan = lender() as RgbaLoan
        check(owner.locked { frameSlot.recordBorrowResultLocked(request, loan) })
        assertSame(recorder.borrowed.single(), loan)
        owner.retire()
        owner.drainClose()
        assertEquals(0, recorder.closeRequestCount)

        checkNotNull(owner.locked { frameSlot.tryBeginHandbackLocked(record, loan, submit = false) })
        if (throws) {
            assertSame(failure, assertFailsWith<IllegalStateException> { loan.discard() })
            owner.locked { frameSlot.markHandbackUnresolvedLocked(request) }
        } else {
            val result = loan.discard()
            assertSame(HandbackAdmission.Recorded, owner.locked { frameSlot.recordHandbackReturnLocked(record, loan, result) })
        }
        assertSame(loan, recorder.discarded.single())
        assertEquals(0, recorder.closeRequestCount, "Close entered during discard")
        owner.binding.dispatchCloseIfReady()
        owner.drainClose()
        assertEquals(throws, owner.locked { frameSlot.mayHoldLoanLocked })
        assertEquals(if (throws) 0 else 1, recorder.closeRequestCount)
    }

    @Test
    fun quarantinedReadPreventsHandbackAndClose() {
        val record = newRecord()
        val loan = TestRgbaLoan()
        val request = slot { reserveBorrowLocked(record, preparation, 71L) }
        check(slot { recordBorrowResultLocked(request, loan) })
        val quarantine = slot { quarantineProductionLocked() }
        val foreign = SinkFrameSlot.QuarantinedProduction(request, record, loan, null)
        assertFalse(slot { canFreezeTerminalLocked(null, null) })
        assertFalse(slot { canFreezeTerminalLocked(null, null, foreign) })
        assertFalse(slot { canFreezeTerminalLocked(record, loan, quarantine) })
        assertTrue(slot { canFreezeTerminalLocked(null, null, quarantine) })
        assertSame(loan, quarantine.loan)
        fixture.retire()

        assertNull(slot { tryBeginHandbackLocked(record, loan, submit = false) })
        assertSame(CompletionAdmission.Inert, slot { recordCompletionLocked(request, Handback.Done) })
        assertNull(slot { takeCompletionFactLocked() })
        assertFailsWith<IllegalStateException> { slot { reserveBorrowLocked(newRecord(), preparation, 71L) } }
        fixture.binding.dispatchCloseIfReady()
        fixture.drainClose()
        assertEquals(0, sink.closeRequestCount)
    }
}
