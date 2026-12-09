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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Checks exact records and input loans with both callback-first and synchronous-return-first evidence. A foreign
 * request can carry equal values and still fail correlation.
 */
internal class SessionEncodingLinkCorrelationTest {
    // Verification: SES-03
    @Test
    fun reconcileCorrelatesCallbackBeforeSubmissionReturnAndReturnBeforeCallback() {
        val link = LinkFixture().link
        val callbackFirst = link.prepareReconcileLocked(configRevision = 7L, layout = Rgba8888Layout.create(2, 2))

        link.recordReconcileCallbackLocked(callbackFirst, failure = null)
        link.recordReconcileSubmissionLocked(callbackFirst, EncodingReconcileSubmission.Accepted)

        val readyFact = assertNotNull(link.takeReconcileFactLocked())
        assertSame(callbackFirst, readyFact.request)
        assertNull(readyFact.failure)
        assertNull(link.takeReconcileFactLocked())

        val returnFirst = link.prepareReconcileLocked(configRevision = 8L, layout = Rgba8888Layout.create(3, 2))
        val failure = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("Preparation failed"))
        link.recordReconcileSubmissionLocked(returnFirst, EncodingReconcileSubmission.Accepted)
        link.recordReconcileCallbackLocked(returnFirst, failure)

        val failedFact = assertNotNull(link.takeReconcileFactLocked())
        assertSame(returnFirst, failedFact.request)
        val actual = assertNotNull(failedFact.failure)
        assertEquals(failure.problem, actual.problem)
        assertEquals(failure.cause, actual.cause)
        assertNull(link.takeReconcileFactLocked())
    }

    // Verification: SES-03
    @Test
    fun foreignAndDuplicateReportsCannotReplaceTheExactPreparationResult() {
        val fixture = LinkFixture()
        val link = fixture.link
        val exact = link.prepareReconcileLocked(configRevision = 11L, layout = Rgba8888Layout.create(2, 2))
        val foreign = fixture.foreignLink.prepareReconcileLocked(configRevision = exact.configRevision, layout = exact.layout)
        val failure = EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Layout unavailable"))
        val foreignFailure = EncoderInputFailure(ScreenCaptureProblem.InvalidRequest)

        link.recordReconcileSubmissionLocked(foreign, EncodingReconcileSubmission.Accepted)
        link.recordReconcileCallbackLocked(foreign, foreignFailure)
        link.recordReconcileCallbackLocked(exact, failure)
        link.recordReconcileCallbackLocked(foreign, foreignFailure)
        link.recordReconcileCallbackLocked(exact, failure = null)
        link.recordReconcileSubmissionLocked(exact, EncodingReconcileSubmission.Accepted)

        val fact = assertNotNull(link.takeReconcileFactLocked())
        assertSame(exact, fact.request)
        val actual = assertNotNull(fact.failure)
        assertEquals(failure.problem, actual.problem)
        assertEquals(failure.cause, actual.cause)
        assertNull(link.takeReconcileFactLocked())
    }

    // Verification: SES-06
    @Test
    fun productionTracksExactRequestAcrossLoanSettlementAndCallbackOrderings() {
        val fixture = LinkFixture()
        val link = fixture.link
        val firstRecord = fixture.record(configRevision = 21L)
        val firstInput = TestInput()
        val callbackFirst = link.beginSubmission(firstRecord, firstInput)

        link.recordProductionCallbackLocked(callbackFirst, EncodingInputSettlement.Settled)
        assertNull(link.takeProductionFactLocked())

        link.recordSettlementOutcomeLocked(firstRecord, firstInput, EncodingInputSettlement.Transferred)
        val firstFact = assertNotNull(link.takeProductionFactLocked())
        assertSame(callbackFirst, firstFact.request)
        assertSame(EncodingInputSettlement.Settled, firstFact.result)
        assertNull(link.takeProductionFactLocked())

        val secondRecord = fixture.record(configRevision = 22L)
        val secondInput = TestInput()
        val returnFirst = link.beginSubmission(secondRecord, secondInput)

        link.recordSettlementOutcomeLocked(secondRecord, secondInput, EncodingInputSettlement.Transferred)
        assertNull(link.takeProductionFactLocked())

        link.recordProductionCallbackLocked(returnFirst, TransferredInputResult.TargetReadinessInvalidated)
        val secondFact = assertNotNull(link.takeProductionFactLocked())
        assertSame(returnFirst, secondFact.request)
        assertSame(TransferredInputResult.TargetReadinessInvalidated, secondFact.result)
        assertNull(link.takeProductionFactLocked())
    }

    // Verification: SES-06
    @Test
    fun immediateOutcomeDropsTheProvisionalReportAndFencesLaterReportsFromThatRequest() {
        val fixture = LinkFixture()
        val link = fixture.link
        val record = fixture.record(configRevision = 24L)
        val input = TestInput()
        val request = link.beginSubmission(record, input)

        link.recordProductionCallbackLocked(request, TransferredInputResult.TargetReadinessInvalidated)
        link.recordSettlementOutcomeLocked(record, input, EncodingInputSettlement.Settled)
        assertNull(link.takeProductionFactLocked())

        val successorRecord = fixture.record(configRevision = record.configRevision)
        val successorInput = TestInput()
        val successor = link.beginSubmission(successorRecord, successorInput)
        link.recordProductionCallbackLocked(request, TransferredInputResult.TargetReadinessInvalidated)
        link.recordProductionCallbackLocked(successor, EncodingInputSettlement.Settled)
        link.recordSettlementOutcomeLocked(successorRecord, successorInput, EncodingInputSettlement.Transferred)

        val fact = assertNotNull(link.takeProductionFactLocked())
        assertSame(successor, fact.request)
        assertSame(EncodingInputSettlement.Settled, fact.result)
        assertNull(link.takeProductionFactLocked())
    }

    // Verification: SES-06
    @Test
    fun onlyTheFirstProvisionalCompletionBecomesConsumableAfterTransfer() {
        val fixture = LinkFixture()
        val link = fixture.link
        val record = fixture.record(configRevision = 25L)
        val input = TestInput()
        val request = link.beginSubmission(record, input)

        link.recordProductionCallbackLocked(request, EncodingInputSettlement.Settled)
        link.recordProductionCallbackLocked(request, TransferredInputResult.TargetReadinessInvalidated)
        assertNull(link.takeProductionFactLocked())

        link.recordSettlementOutcomeLocked(record, input, EncodingInputSettlement.Transferred)
        val fact = assertNotNull(link.takeProductionFactLocked())
        assertSame(request, fact.request)
        assertSame(EncodingInputSettlement.Settled, fact.result)
        assertNull(link.takeProductionFactLocked())
    }

    private fun SessionEncodingLink.beginSubmission(
        record: SessionProductionRecord,
        input: TestInput,
    ): SessionEncodingLink.ProductionRequest {
        val request = prepareProductionLocked(record)
        recordAcquireReturnedLocked(request, input)
        return checkNotNull(beginSettlementLocked(record, input, isEncodeSettlement = true))
    }

    private class LinkFixture {
        private val coordinator = SessionCoordinator(
            metricsSourceSelection = SessionMetricsSourceSelection.Explicit { AutoCloseable { } },
            encoderSession = ControlledEncoderSession(SerialTaskSlot(FailFastNonInlineDispatcher)),
            workerDispatcher = FailFastNonInlineDispatcher,
            handlerThreadPlatform = FailFastHandlerThreadPlatform,
            handlerTaskPoster = FailFastHandlerTaskPoster,
            delayedEntryScheduler = { _, _ -> throw AssertionError("delayed scheduling was not expected") },
            elapsedRealtimeClock = { 0L },
            currentEpochMillis = { 0L },
            platformSdkInt = Build.VERSION_CODES.CINNAMON_BUN,
        )

        private fun owner() = EncoderSessionOwner(
            ControlledEncoderSession(SerialTaskSlot(FailFastNonInlineDispatcher)),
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
