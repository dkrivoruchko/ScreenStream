package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal class MetricsAttachmentTest {
    private val initialMetrics = CaptureMetrics(10, 20, 30)
    private val changedMetrics = CaptureMetrics(40, 50, 60)

    @Test
    fun availabilityTracksTheLatestCallbackUntilCompletionAndFreezesAcrossClose() {
        MetricsAttachmentFixture().use { fixture ->
            fixture.snapshot.assertMetrics(null, ready = false, adopted = false)
            fixture.attachAndDrain()
            fixture.snapshot.assertMetrics(null, ready = false)
            assertFailsWith<IllegalStateException> { fixture.attachment.requestAttachment() }

            for (value in listOf(initialMetrics, null, changedMetrics)) {
                fixture.reports.clear()
                fixture.observer.onMetricsChanged(value)
                fixture.drain()
                fixture.reports.single().assertMetrics(value, ready = value != null)
                fixture.snapshot.assertMetrics(value, ready = value != null)
                // A structurally equal callback carries no new geometry, including a repeated outage.
                fixture.observer.onMetricsChanged(value?.let { CaptureMetrics(it.widthPx, it.heightPx, it.densityDpi) })
                fixture.drain()
                fixture.reports.single().assertMetrics(value, ready = value != null)
                fixture.snapshot.assertMetrics(value, ready = value != null)
            }

            fixture.reports.clear()
            fixture.observer.onComplete()
            fixture.snapshot.assertMetrics(changedMetrics, ready = true)
            fixture.assertLateCallbacksIgnored()
            fixture.drain()
            fixture.reports.single().assertMetrics(changedMetrics, ready = true)
            fixture.handle.assertClosed()
            fixture.assertLateCallbacksIgnored()
            fixture.drain()
            fixture.snapshot.assertMetrics(changedMetrics, ready = true)
            assertEquals(1, fixture.reports.size)
            assertEquals(1, fixture.subscriptionCount.get())
            fixture.handle.assertClosed()
        }
    }

    @Test
    fun inlineCompletionNotifiesControlBeforeCloseAndRejectsCallbacksFromClose() {
        val closeEntriesAtNotification = mutableListOf<Int>()
        MetricsAttachmentFixture(
            subscribe = {
                onMetricsChanged(initialMetrics)
                onComplete()
            },
            onClose = { assertLateCallbacksIgnored() },
            onControlRequest = { closeEntriesAtNotification += handle.closeEntries.get() },
        ).use { fixture ->
            fixture.attachAndDrain()
            assertEquals(listOf(0), closeEntriesAtNotification)
            fixture.reports.single().assertMetrics(initialMetrics, ready = true)
            fixture.snapshot.assertMetrics(initialMetrics, ready = true)
            fixture.handle.assertClosed()
            fixture.attachment.retire()
            fixture.attachment.retire()
            fixture.drain()
            assertFailsWith<IllegalStateException> { fixture.attachment.requestAttachment() }
            assertEquals(1, fixture.subscriptionCount.get())
            fixture.handle.assertClosed()
        }
    }

    @Test
    fun inlineAndConcurrentMetricsStayUnreadyUntilTheHandleReturns() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MetricsAttachmentFixture(subscribe = {
            onMetricsChanged(initialMetrics)
            entered.countDown()
            assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Blocked metrics operation was not released")
        }).use { fixture ->
            fixture.attachment.requestAttachment()
            assertFailsWith<IllegalStateException> { fixture.attachment.requestAttachment() }
            val attaching = fixture.enterNextTask()
            try {
                assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.snapshot.assertMetrics(initialMetrics, ready = false, adopted = false)
                fixture.observer.onMetricsChanged(null)
                fixture.observer.onMetricsChanged(changedMetrics)
                fixture.snapshot.assertMetrics(changedMetrics, ready = false, adopted = false)
                assertTrue(fixture.reports.isEmpty())
                assertEquals(0, fixture.handle.closeEntries.get())
            } finally {
                release.countDown()
                attaching.awaitSuccessfulCompletion()
            }

            fixture.drain()
            fixture.reports.single().assertMetrics(changedMetrics, ready = true)
            fixture.snapshot.assertMetrics(changedMetrics, ready = true)
            assertEquals(1, fixture.subscriptionCount.get())
            assertEquals(0, fixture.handle.closeEntries.get())
            fixture.retire()
            fixture.handle.assertClosed()
        }
    }

    @Test
    fun blockedCloseKeepsCompletedMetricsReadyAndReturningDoesNotNotifyControl() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MetricsAttachmentFixture(onClose = {
            entered.countDown()
            assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Blocked metrics operation was not released")
        }).use { fixture ->
            fixture.attachment.requestAttachment()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            fixture.observer.onMetricsChanged(initialMetrics)
            fixture.observer.onComplete()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            val closeTask = fixture.enterNextTask()
            try {
                assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.reports.single().assertMetrics(initialMetrics, ready = true)
                fixture.assertLateCallbacksIgnored()
                fixture.snapshot.assertMetrics(initialMetrics, ready = true)
                assertEquals(1, fixture.handle.closeEntries.get())
                assertEquals(0, fixture.handle.closeReturns.get())
            } finally {
                release.countDown()
                closeTask.awaitSuccessfulCompletion()
            }
            fixture.drain()
            fixture.snapshot.assertMetrics(initialMetrics, ready = true)
            assertEquals(1, fixture.reports.size)
            fixture.retire()
            fixture.handle.assertClosed()
        }
    }

    @Test
    fun onFailureTreatsErrorAsDataAndRetainsItEvenWhenCloseFails() {
        val failure = AssertionError("source diagnostic")
        for (closeFails in listOf(false, true)) {
            MetricsAttachmentFixture(
                subscribe = { onFailure(failure) },
                onClose = { if (closeFails) error("subsequent close failure") },
            ).use { fixture ->
                fixture.attachment.requestAttachment()
                fixture.enterNextTask().awaitSuccessfulCompletion()
                fixture.snapshot.assertMetrics(null, ready = false, failure = failure)
                fixture.assertLateCallbacksIgnored()
                fixture.drain()
                assertEquals(1, fixture.handle.closeEntries.get())
                assertEquals(if (closeFails) 0 else 1, fixture.handle.closeReturns.get())
                assertTrue(fixture.reports.isNotEmpty())
                fixture.reports.forEach { it.assertMetrics(null, ready = false, failure = failure) }
                fixture.snapshot.assertMetrics(null, ready = false, failure = failure)
                val reportCount = fixture.reports.size
                fixture.retire()
                fixture.snapshot.assertMetrics(null, ready = false)
                assertEquals(reportCount, fixture.reports.size)
                assertEquals(1, fixture.handle.closeEntries.get())
                assertEquals(if (closeFails) 0 else 1, fixture.handle.closeReturns.get())
            }
        }
    }

    @Test
    fun concurrentCompletionAndFailureFenceEachOtherAndCloseOnlyOnce() {
        MetricsAttachmentFixture(subscribe = { onMetricsChanged(initialMetrics) }).use { fixture ->
            fixture.attachAndDrain()
            fixture.reports.clear()
            val cause = IllegalStateException("source")
            val barrier = CyclicBarrier(2)
            val fail = FutureTask {
                barrier.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                fixture.observer.onFailure(cause)
            }
            val contender = Thread(fail, "Metrics failure").apply { isDaemon = true }
            contender.start()
            try {
                barrier.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                fixture.observer.onComplete()
                fail.get(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } finally {
                joinBounded(contender)
            }
            fixture.drain()

            val report = fixture.reports.single()
            val failureWon = report.failure != null
            val winner = if (failureWon) cause else null
            report.assertMetrics(initialMetrics, ready = !failureWon, failure = winner)
            fixture.assertLateCallbacksIgnored()
            fixture.drain()
            fixture.snapshot.assertMetrics(initialMetrics, ready = !failureWon, failure = winner)
            assertEquals(1, fixture.reports.size)
            fixture.handle.assertClosed()
        }
    }

    @Test
    fun retiringBeforeAcceptedEntryPreventsSubscription() {
        MetricsAttachmentFixture().use { fixture ->
            fixture.attachment.requestAttachment()
            fixture.attachment.retire()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            fixture.drain()
            fixture.snapshot.assertMetrics(null, ready = false, adopted = false)
            assertEquals(0, fixture.subscriptionCount.get())
            assertTrue(fixture.reports.isEmpty())
        }
    }

    @Test
    fun retirementAdoptsALateHandleOnlyForCleanup() {
        for (closeFails in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            MetricsAttachmentFixture(
                subscribe = {
                    entered.countDown()
                    assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Blocked metrics operation was not released")
                },
                onClose = { if (closeFails) error("after retirement") },
            ).use { fixture ->
                fixture.attachment.requestAttachment()
                val attaching = fixture.enterNextTask()
                try {
                    assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    fixture.attachment.retire()
                    fixture.assertLateCallbacksIgnored()
                    fixture.snapshot.assertMetrics(null, ready = false, adopted = false)
                    assertEquals(0, fixture.handle.closeEntries.get())
                } finally {
                    release.countDown()
                    attaching.awaitSuccessfulCompletion()
                }
                fixture.drain()
                fixture.snapshot.assertMetrics(null, ready = false)
                fixture.assertLateCallbacksIgnored()
                fixture.retire()
                fixture.snapshot.assertMetrics(null, ready = false)
                assertTrue(fixture.reports.isEmpty())
                assertEquals(1, fixture.handle.closeEntries.get())
                assertEquals(if (closeFails) 0 else 1, fixture.handle.closeReturns.get())
            }
        }
    }

    @Test
    fun retirementDuringEnteredCloseDiscardsItsLaterException() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val throwingLateFailure = AtomicBoolean()
        MetricsAttachmentFixture(subscribe = { onMetricsChanged(initialMetrics) }, onClose = {
            entered.countDown()
            assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Blocked metrics operation was not released")
            throwingLateFailure.set(true)
            error("close after retirement")
        }).use { fixture ->
            fixture.attachAndDrain()
            fixture.observer.onComplete()
            fixture.enterNextTask().awaitSuccessfulCompletion()
            fixture.reports.clear()
            val closeTask = fixture.enterNextTask()
            try {
                assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.attachment.retire()
                assertFalse(throwingLateFailure.get())
                fixture.assertLateCallbacksIgnored()
            } finally {
                release.countDown()
                closeTask.awaitSuccessfulCompletion()
            }
            assertTrue(throwingLateFailure.get())
            fixture.retire()
            fixture.snapshot.assertMetrics(initialMetrics, ready = false)
            assertTrue(fixture.reports.isEmpty())
            assertEquals(1, fixture.handle.closeEntries.get())
            assertEquals(0, fixture.handle.closeReturns.get())
        }
    }

    @Test
    fun subscribeExceptionReachesControlWithoutAdoptingAHandle() {
        val failure = IllegalArgumentException("subscribe")
        MetricsAttachmentFixture(subscribe = { throw failure }).use { fixture ->
            fixture.attachAndDrain()
            fixture.snapshot.assertMetrics(null, ready = false, adopted = false, failure = failure)
            fixture.reports.single().assertMetrics(null, ready = false, adopted = false, failure = failure)
            assertEquals(0, fixture.handle.closeEntries.get())
        }
    }

    @Test
    fun nullJavaHandlePreventsReadinessDespiteInlineMetrics() {
        MetricsAttachmentFixture(source = NullHandleCaptureMetricsSource()).use { fixture ->
            fixture.attachAndDrain()
            val failureFromNull = assertIs<IllegalStateException>(fixture.snapshot.failure)
            fixture.snapshot.assertMetrics(initialMetrics, ready = false, adopted = false, failure = failureFromNull)
            fixture.reports.single().assertMetrics(initialMetrics, ready = false, adopted = false, failure = failureFromNull)
        }
    }

    @Test
    fun closeExceptionRevokesFrozenReadinessAndReachesControlWithoutRetry() {
        val failure = IllegalArgumentException("close")
        MetricsAttachmentFixture(subscribe = {
            onMetricsChanged(initialMetrics)
            onComplete()
        }, onClose = { throw failure }).use { fixture ->
            fixture.attachAndDrain()
            assertEquals(2, fixture.reports.size)
            val (before, after) = fixture.reports
            before.assertMetrics(initialMetrics, ready = true)
            after.assertMetrics(initialMetrics, ready = false, failure = failure)
            fixture.snapshot.assertMetrics(initialMetrics, ready = false, failure = failure)
            fixture.retire()
            assertEquals(1, fixture.handle.closeEntries.get())
            assertEquals(0, fixture.handle.closeReturns.get())
        }
    }

    @Test
    fun controlExceptionFailsAttachmentAndStillClosesTheAdoptedHandle() {
        val failure = IllegalStateException("Control")
        MetricsAttachmentFixture(
            subscribe = { onMetricsChanged(initialMetrics) },
            onControlRequest = { throw failure },
        ).use { fixture ->
            fixture.attachAndDrain()
            fixture.reports.single().assertMetrics(initialMetrics, ready = true)
            fixture.snapshot.assertMetrics(initialMetrics, ready = false, failure = failure)
            fixture.handle.assertClosed()
        }
    }
}
