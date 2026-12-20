package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import java.lang.AutoCloseable
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class MetricsAttachmentDispatchTest {
    private val initialMetrics = CaptureMetrics(10, 20, 30)
    private val changedMetrics = CaptureMetrics(40, 50, 60)

    @Test
    fun rejectedOrThrowingSubmissionOffersOneDirectFailureWithoutSubscribing() {
        val failure = IllegalArgumentException("dispatch")
        for (outcome in listOf(DispatchOutcome.Reject, DispatchOutcome.Throw(failure))) {
            MetricsAttachmentFixture().use { fixture ->
                fixture.dispatcher.enqueue(outcome)
                fixture.attachment.requestAttachment()
                val expected = if (outcome is DispatchOutcome.Throw) failure else assertIs<IllegalStateException>(fixture.snapshot.failure)
                fixture.snapshot.assertMetrics(null, ready = false, adopted = false, failure = expected)
                fixture.reports.single().assertMetrics(null, ready = false, adopted = false, failure = expected)
                assertFailsWith<IllegalStateException> { fixture.attachment.requestAttachment() }
                fixture.drain()
                fixture.retire()
                assertEquals(0, fixture.subscriptionCount.get())
                assertEquals(1, fixture.reports.size)
            }
        }
    }

    @Test
    fun rejectedNotificationLeavesTheAdoptedHandleForRetirement() {
        MetricsAttachmentFixture().use { fixture ->
            fixture.attachment.requestAttachment()
            fixture.dispatcher.enqueueReject()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            val failure = assertIs<IllegalStateException>(fixture.snapshot.failure)
            fixture.snapshot.assertMetrics(null, ready = false, failure = failure)
            fixture.reports.single().assertMetrics(null, ready = false, failure = failure)
            assertEquals(0, fixture.handle.closeEntries.get())
            fixture.retire()
            fixture.handle.assertClosed()
            assertEquals(1, fixture.reports.size)
        }
    }

    @Test
    fun inlineDispatchViolationEscapesWithoutEnteringSubscription() {
        val inline = NonInlineDispatcher { task ->
            task.run()
            true
        }
        MetricsAttachmentFixture(worker = inline).use { fixture ->
            val failure = assertFailsWith<IllegalStateException> { fixture.attachment.requestAttachment() }
            fixture.snapshot.assertMetrics(null, ready = false, adopted = false, failure = failure)
            fixture.reports.single().assertMetrics(null, ready = false, adopted = false, failure = failure)
            assertEquals(0, fixture.subscriptionCount.get())
        }
    }

    @Test
    fun submissionErrorEscapesAndDistinctLaterMetricsStillReachControl() {
        val failure = AssertionError("submission")
        MetricsAttachmentFixture().use { fixture ->
            fixture.attachAndDrain()
            fixture.reports.clear()
            fixture.dispatcher.enqueueThrow(failure)
            assertSame(failure, assertFailsWith<AssertionError> { fixture.observer.onMetricsChanged(initialMetrics) })
            fixture.drain()
            fixture.snapshot.assertMetrics(initialMetrics, ready = true)
            assertTrue(fixture.reports.isEmpty())
            assertEquals(0, fixture.handle.closeEntries.get())

            fixture.observer.onMetricsChanged(changedMetrics)
            fixture.drain()
            fixture.reports.single().assertMetrics(changedMetrics, ready = true)
            assertEquals(1, fixture.subscriptionCount.get())
            fixture.retire()
            fixture.handle.assertClosed()
            assertEquals(1, fixture.reports.size)
        }
    }

    @Test
    fun enteredSubscriptionErrorStopsNotificationsWithoutReportingTypedFailure() {
        val failure = AssertionError("subscription")
        MetricsAttachmentFixture(subscribe = {
            onMetricsChanged(initialMetrics)
            throw failure
        }).use { fixture ->
            fixture.attachment.requestAttachment()
            assertSame(failure, fixture.enterNextTask().awaitCompletion())
            fixture.drain()
            fixture.snapshot.assertMetrics(initialMetrics, ready = false, adopted = false)
            assertTrue(fixture.reports.isEmpty())
            fixture.observer.onMetricsChanged(changedMetrics)
            fixture.drain()
            assertNull(fixture.snapshot.failure)
            assertFalse(fixture.snapshot.isReady())
            assertTrue(fixture.reports.isEmpty())
        }
    }

    @Test
    fun thrownCloseErrorEscapesWithoutATypedFailureOrSecondAttempt() {
        val failure = AssertionError("close")
        MetricsAttachmentFixture(subscribe = { onMetricsChanged(initialMetrics) }, onClose = { throw failure }).use { fixture ->
            fixture.attachAndDrain()
            fixture.reports.clear()
            fixture.observer.onComplete()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            assertSame(failure, fixture.enterNextTask().awaitCompletion())
            fixture.assertLateCallbacksIgnored()
            fixture.drain()
            assertNull(fixture.snapshot.failure)
            fixture.reports.single().assertMetrics(initialMetrics, ready = true)
            fixture.retire()
            assertEquals(1, fixture.handle.closeEntries.get())
            assertEquals(0, fixture.handle.closeReturns.get())
        }
    }

    // The submitter waits for a real slot to release before returning to the attachment.
    // Each Control notification supplies the next value during this interval.
    @Test
    fun releaseBeforeSubmitReturnsPreservesSuccessiveControlNotifications() {
        EarlyReleaseSubmitter().use { submitter ->
            val unusedDispatcher = NonInlineDispatcher { error("submitTurn override must bypass the worker dispatcher") }
            val metrics = listOf(CaptureMetrics(12, 34, 56), CaptureMetrics(24, 34, 56), CaptureMetrics(48, 34, 56))
            val handle = RecordingSubscription()
            val offered = ArrayList<MetricsSnapshot>()
            lateinit var observer: CaptureMetricsSource.Observer
            lateinit var attachment: MetricsAttachment
            attachment = MetricsAttachment(
                workerDispatcher = unusedDispatcher,
                sourceSelection = SessionMetricsSourceSelection.Explicit { attachedObserver ->
                    observer = attachedObserver
                    observer.onMetricsChanged(metrics.first())
                    handle
                },
                requestControlTurn = {
                    offered += attachment.readSnapshot()
                    metrics.getOrNull(offered.size)?.let(observer::onMetricsChanged)
                },
                submitTurn = submitter::trySubmit,
            )

            try {
                attachment.requestAttachment()
                assertEquals(metrics, offered.map { it.metrics })
                val finalSnapshot = attachment.readSnapshot()
                assertEquals(metrics.last(), finalSnapshot.metrics)
                assertTrue(finalSnapshot.isReady())
                assertNull(finalSnapshot.failure)
                assertTrue(offered.all { it.isReady() && it.failure == null })
            } finally {
                attachment.retire()
            }
            handle.assertClosed()
        }
    }

    private class EarlyReleaseSubmitter : AutoCloseable {
        private val dispatcher = ControlledNonInlineDispatcher(threadName = "Metrics-Settlement")
        private val slot = SerialTaskSlot(dispatcher)

        fun trySubmit(
            task: () -> Unit,
            afterTaskReleased: () -> Unit,
        ): SerialTaskSlot.Submission {
            val releaseCompleted = AtomicBoolean(false)
            val submission = slot.trySubmit(task) {
                afterTaskReleased()
                releaseCompleted.set(true)
            }
            check(submission === SerialTaskSlot.Submission.Accepted) { "Metrics turn was not accepted by the real slot" }

            val retainedTask = dispatcher.enterNext() ?: error("accepted Metrics turn was not retained")
            retainedTask.awaitSuccessfulCompletion()
            check(releaseCompleted.get()) { "Metrics turn release did not complete before submit returned" }
            return submission
        }

        override fun close() {
            dispatcher.close()
        }
    }
}
