package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** A one-attachment source that keeps the observer reachable to exercise late callback fencing. */
internal class ControllableMetricsSource(
    private val closeAction: () -> Unit = {},
) : CaptureMetricsSource {
    private val observer = AtomicReference<CaptureMetricsSource.Observer?>()
    private val closeEntries = AtomicInteger()
    private val closeReturns = AtomicInteger()

    override fun subscribe(observer: CaptureMetricsSource.Observer): AutoCloseable {
        check(this.observer.compareAndSet(null, observer)) { "Metrics source subscribed more than once" }
        return AutoCloseable {
            closeEntries.incrementAndGet()
            closeAction()
            closeReturns.incrementAndGet()
        }
    }

    internal fun isSubscribed(): Boolean = observer.get() != null

    internal fun emit(metrics: CaptureMetrics?) {
        checkNotNull(observer.get()).onMetricsChanged(metrics)
    }

    internal fun complete() {
        checkNotNull(observer.get()).onComplete()
    }

    internal fun fail(cause: Throwable) {
        checkNotNull(observer.get()).onFailure(cause)
    }

    /** Number of close entries, including an action still held by a test latch. */
    internal fun handleCloseCount(): Int = closeEntries.get()

    internal fun handleCloseReturnCount(): Int = closeReturns.get()
}
