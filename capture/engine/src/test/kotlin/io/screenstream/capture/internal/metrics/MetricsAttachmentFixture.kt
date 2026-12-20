package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import java.lang.AutoCloseable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertSame

internal fun MetricsSnapshot.assertMetrics(
    value: CaptureMetrics?,
    ready: Boolean,
    adopted: Boolean = true,
    failure: Throwable? = null,
) {
    assertEquals(value, metrics)
    assertEquals(adopted, hasAdoptedHandle)
    assertEquals(ready, isReady())
    assertSame(failure, this.failure)
}

internal class MetricsAttachmentFixture(
    source: CaptureMetricsSource? = null,
    worker: NonInlineDispatcher? = null,
    subscribe: CaptureMetricsSource.Observer.() -> Unit = {},
    onClose: MetricsAttachmentFixture.() -> Unit = {},
    onControlRequest: MetricsAttachmentFixture.() -> Unit = {},
) : AutoCloseable {
    val dispatcher = ControlledNonInlineDispatcher()
    val reports = CopyOnWriteArrayList<MetricsSnapshot>()
    val subscriptionCount = AtomicInteger()
    lateinit var observer: CaptureMetricsSource.Observer
    val handle = RecordingSubscription { onClose() }
    private val sourceUnderTest = source ?: CaptureMetricsSource { attached ->
        subscriptionCount.incrementAndGet()
        observer = attached
        attached.subscribe()
        handle
    }
    val attachment: MetricsAttachment = MetricsAttachment(
        workerDispatcher = worker ?: dispatcher,
        sourceSelection = SessionMetricsSourceSelection.Explicit(sourceUnderTest),
        requestControlTurn = {
            reports += snapshot
            onControlRequest()
        },
    )
    val snapshot get() = attachment.readSnapshot()

    fun attachAndDrain() {
        attachment.requestAttachment()
        drain()
    }

    fun enterNextTask() = checkNotNull(dispatcher.enterNext()) { "Expected accepted metrics work" }

    fun drain() = dispatcher.drainMetricsTasks()

    fun assertLateCallbacksIgnored() {
        val frozen = snapshot
        fun assertFrozen() {
            val current = snapshot
            assertEquals(frozen.metrics, current.metrics)
            assertEquals(frozen.isReady(), current.isReady())
            assertEquals(frozen.hasAdoptedHandle, current.hasAdoptedHandle)
            assertSame(frozen.failure, current.failure)
        }

        // A second callback could otherwise mask the first by restoring null.
        observer.onMetricsChanged(CaptureMetrics(70, 80, 90))
        assertFrozen()
        observer.onMetricsChanged(null)
        assertFrozen()
        observer.onFailure(IllegalStateException("late failure"))
        assertFrozen()
        observer.onComplete()
        assertFrozen()
    }

    fun retire() {
        attachment.retire()
        drain()
    }

    override fun close() {
        dispatcher.use { retire() }
    }
}

internal class RecordingSubscription(val action: () -> Unit = {}) : AutoCloseable {
    val closeEntries = AtomicInteger()
    val closeReturns = AtomicInteger()

    override fun close() {
        closeEntries.incrementAndGet()
        action()
        closeReturns.incrementAndGet()
    }

    fun assertClosed() {
        assertEquals(1, closeEntries.get())
        assertEquals(1, closeReturns.get())
    }
}
