package io.screenstream.capture.internal.session

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.internal.encoding.EncoderSessionOwner
import io.screenstream.capture.internal.encoding.EncodingReconcileSubmission
import io.screenstream.capture.internal.metrics.SessionMetricsSourceSelection
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import io.screenstream.capture.internal.session.production.SessionProduction
import io.screenstream.capture.internal.session.production.SessionProductionRecord
import io.screenstream.capture.testutil.ControlledEncoderSession
import io.screenstream.capture.testutil.TestInput
import io.screenstream.capture.testutil.testRevision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Checks exact records and input loans with both callback-first and synchronous-return-first evidence. A foreign
 * request can carry equal values and still fail correlation.
 */
internal class SessionEncodingLinkCorrelationTest {
    // Verification: SES-03
    @Test
    fun reconcileCorrelatesCallbackBeforeSubmissionReturnAndReturnBeforeCallback() {
        val fixture = LinkFixture()
        val link = fixture.link
        val firstLayout = Rgba8888Layout.create(2, 2)
        val callbackFirst = link.prepareReconcileLocked(configRevision = 7L, layout = firstLayout)

        assertSame(
            SessionEncodingLink.FactAdmission.Recorded,
            link.recordReconcileCallbackLocked(callbackFirst, failure = null),
        )
        val earlyFact = assertNotNull(link.takeReconcileFactLocked(), "early reconcile callback was not retained")
        assertSame(callbackFirst, earlyFact.request)
        assertNull(earlyFact.failure)
        assertTrue(link.recordReconcileSubmissionLocked(callbackFirst, EncodingReconcileSubmission.Accepted))

        val returnFirst = link.prepareReconcileLocked(configRevision = 8L, layout = Rgba8888Layout.create(3, 2))
        val failed = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        assertTrue(link.recordReconcileSubmissionLocked(returnFirst, EncodingReconcileSubmission.Accepted))
        assertNull(link.takeReconcileFactLocked())
        assertSame(
            SessionEncodingLink.FactAdmission.Recorded,
            link.recordReconcileCallbackLocked(returnFirst, failed),
        )
        val lateFact = assertNotNull(link.takeReconcileFactLocked(), "late reconcile callback was not retained")
        assertSame(returnFirst, lateFact.request)
        assertSame(failed, lateFact.failure)

        val successor = link.prepareReconcileLocked(configRevision = 9L, layout = firstLayout)
        assertEquals(9L, successor.configRevision)
    }

    // Verification: SES-03
    @Test
    fun reconcileRequiresExactRequestAndRejectsDuplicateFactsAndReturns() {
        val fixture = LinkFixture()
        val link = fixture.link
        val exact = link.prepareReconcileLocked(configRevision = 11L, layout = Rgba8888Layout.create(2, 2))
        val foreign = fixture.foreignLink.prepareReconcileLocked(
            configRevision = exact.configRevision,
            layout = exact.layout,
        )

        assertFalse(link.recordReconcileSubmissionLocked(foreign, EncodingReconcileSubmission.Accepted))
        assertSame(
            SessionEncodingLink.FactAdmission.MismatchOrDuplicate,
            link.recordReconcileCallbackLocked(foreign, failure = null),
        )
        assertSame(
            SessionEncodingLink.FactAdmission.Recorded,
            link.recordReconcileCallbackLocked(exact, failure = null),
        )
        val duplicate = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        assertSame(
            SessionEncodingLink.FactAdmission.MismatchOrDuplicate,
            link.recordReconcileCallbackLocked(exact, duplicate),
        )
        assertTrue(link.recordReconcileSubmissionLocked(exact, EncodingReconcileSubmission.Accepted))
        assertFalse(link.recordReconcileSubmissionLocked(exact, EncodingReconcileSubmission.Accepted))

        val fact = assertNotNull(link.takeReconcileFactLocked(), "exact reconcile fact was not retained")
        assertSame(exact, fact.request)
        assertNull(fact.failure)
    }

    // Verification: SES-06
    @Test
    fun productionTracksExactRequestAcrossLoanSettlementAndCallbackOrderings() {
        val fixture = LinkFixture()
        val link = fixture.link
        val firstRecord = fixture.record(configRevision = 21L)
        val callbackFirst = link.prepareProductionLocked(firstRecord)
        val firstInput = TestInput()

        assertSame(
            SessionEncodingLink.FactAdmission.MismatchOrDuplicate,
            link.recordProductionCallbackLocked(callbackFirst, EncodingInputSettlement.Settled),
        )
        assertTrue(link.recordAcquireReturnedLocked(callbackFirst, firstInput))
        assertNull(link.beginSettlementLocked(fixture.record(configRevision = 22L), firstInput, isEncodeSettlement = true))
        assertSame(callbackFirst, link.beginSettlementLocked(firstRecord, firstInput, isEncodeSettlement = true))
        assertSame(
            SessionEncodingLink.FactAdmission.Recorded,
            link.recordProductionCallbackLocked(callbackFirst, EncodingInputSettlement.Settled),
        )
        assertSame(
            SessionEncodingLink.FactAdmission.MismatchOrDuplicate,
            link.recordProductionCallbackLocked(callbackFirst, TransferredInputResult.TargetReadinessInvalidated),
        )
        assertTrue(
            link.recordSettlementReturnedLocked(
                firstRecord,
                firstInput,
                EncodingInputSettlement.Transferred,
            ),
        )
        assertFalse(link.isProductionSlotFree)
        val firstFact = assertNotNull(link.takeProductionFactLocked(), "callback-first production fact was not retained")
        assertSame(callbackFirst, firstFact.request)
        assertSame(EncodingInputSettlement.Settled, firstFact.result)
        assertTrue(link.isProductionSlotFree)

        val secondRecord = fixture.record(configRevision = 23L)
        val returnFirst = link.prepareProductionLocked(secondRecord)
        val secondInput = TestInput()
        assertTrue(link.recordAcquireReturnedLocked(returnFirst, secondInput))
        assertSame(returnFirst, link.beginSettlementLocked(secondRecord, secondInput, isEncodeSettlement = true))
        assertTrue(
            link.recordSettlementReturnedLocked(
                secondRecord,
                secondInput,
                EncodingInputSettlement.Transferred,
            ),
        )
        assertSame(
            SessionEncodingLink.FactAdmission.Recorded,
            link.recordProductionCallbackLocked(returnFirst, TransferredInputResult.TargetReadinessInvalidated),
        )
        assertSame(returnFirst, link.takeProductionFactLocked()?.request)
        assertTrue(link.isProductionSlotFree)
    }

    // Verification: SES-06
    @Test
    fun terminalFreezeRequiresExactProductionLoan() {
        val fixture = LinkFixture()
        val link = fixture.link
        val record = fixture.record(configRevision = 31L)
        val exact = link.prepareProductionLocked(record)
        val exactInput = TestInput()
        val foreignRecord = fixture.record(configRevision = 31L)
        val foreignRequest = fixture.foreignLink.prepareProductionLocked(foreignRecord)

        assertFalse(link.recordAcquireReturnedLocked(foreignRequest, exactInput))
        assertTrue(link.recordAcquireReturnedLocked(exact, exactInput))
        assertFalse(link.canFreezeTerminalLocked(preservedRecord = null, preservedInput = null))
        assertFalse(link.canFreezeTerminalLocked(record, preservedInput = null))
        assertFalse(link.canFreezeTerminalLocked(record, TestInput()))
        assertFalse(link.canFreezeTerminalLocked(foreignRecord, exactInput))
        assertTrue(link.canFreezeTerminalLocked(record, exactInput))

        link.freezeTerminalLocked(record, exactInput)

        assertFalse(link.isProductionSlotFree)
        assertSame(exact, link.beginSettlementLocked(record, exactInput, isEncodeSettlement = false))
        assertTrue(
            link.recordSettlementReturnedLocked(
                record,
                exactInput,
                EncodingInputSettlement.Settled,
            ),
        )
        assertTrue(link.isProductionSlotFree)
        assertSame(
            SessionEncodingLink.FactAdmission.MismatchOrDuplicate,
            link.recordProductionCallbackLocked(exact, EncodingInputSettlement.Settled),
        )
    }

    private class LinkFixture {
        private val coordinator = SessionCoordinator(
            metricsSourceSelection = SessionMetricsSourceSelection.Explicit { AutoCloseable { } },
            encoderSession = ControlledEncoderSession(SerialTaskSlot(FailFastNonInlineDispatcher), ZeroClock),
            workerDispatcher = FailFastNonInlineDispatcher,
            handlerThreadPlatform = FailFastHandlerThreadPlatform,
            handlerTaskPoster = FailFastHandlerTaskPoster,
            delayedEntryScheduler = { _, _ -> throw AssertionError("delayed scheduling was not expected") },
            elapsedRealtimeClock = { 0L },
            currentEpochMillis = { 0L },
            platformSdkInt = Build.VERSION_CODES.CINNAMON_BUN,
        )

        private fun owner() = EncoderSessionOwner(
            ControlledEncoderSession(SerialTaskSlot(FailFastNonInlineDispatcher), ZeroClock),
            FailFastNonInlineDispatcher,
            {},
        ) { _, _ -> }

        val link = SessionEncodingLink(coordinator, owner())
        val foreignLink = SessionEncodingLink(coordinator, owner())

        fun record(configRevision: Long): SessionProductionRecord =
            SessionProduction(creationElapsedRealtimeNanos = 0L).allocateRecord(configRevision, testRevision())
    }

    private object FailFastNonInlineDispatcher : NonInlineDispatcher {
        override fun tryDispatch(task: Runnable): Boolean = throw AssertionError("worker dispatch was not expected")
    }

    private object ZeroClock : ElapsedRealtimeClock {
        override fun nowNanos(): Long = 0L
    }

    private object FailFastHandlerThreadPlatform : HandlerThreadPlatform {
        override fun newThread(name: String): HandlerThread = throw AssertionError("HandlerThread creation was not expected")

        override fun start(thread: HandlerThread) = throw AssertionError("HandlerThread start was not expected")

        @Suppress("RedundantNullableReturnType")
        override fun looper(thread: HandlerThread): Looper? = throw AssertionError("Looper access was not expected")

        override fun handler(looper: Looper): Handler = throw AssertionError("Handler creation was not expected")
    }

    private object FailFastHandlerTaskPoster : HandlerTaskPoster {
        override fun post(handler: Handler, task: Runnable): Boolean = throw AssertionError("Handler post was not expected")

        override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean =
            throw AssertionError("Handler delayed post was not expected")

        override fun removeCallbacks(handler: Handler, task: Runnable) =
            throw AssertionError("Handler callback removal was not expected")
    }
}
