package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class RecordingMetricsObserver : CaptureMetricsSource.Observer {
    private sealed interface Event {
        class Change(val value: CaptureMetrics?) : Event
        class Failure(val cause: Throwable) : Event
        data object Completed : Event
    }

    private val events = CopyOnWriteArrayList<Event>()

    @Volatile
    var onValue: ((CaptureMetrics?) -> Unit)? = null

    override fun onMetricsChanged(metrics: CaptureMetrics?) {
        onValue?.invoke(metrics)
        events += Event.Change(metrics)
    }

    override fun onComplete() {
        events += Event.Completed
    }

    var onReportedFailure: ((Throwable) -> Unit)? = null

    override fun onFailure(cause: Throwable) {
        events += Event.Failure(cause)
        onReportedFailure?.invoke(cause)
    }

    fun changes(): List<CaptureMetrics?> = events.filterIsInstance<Event.Change>().map { it.value }

    fun failures(): List<Throwable> = events.filterIsInstance<Event.Failure>().map { it.cause }

    fun completionCount(): Int = events.count { it === Event.Completed }

    fun assertFailure(expected: Throwable, vararg previous: CaptureMetrics?) {
        assertEquals(previous.toList(), changes())
        assertSame(expected, failures().single())
        assertEquals(0, completionCount())
        assertTrue(events.last() is Event.Failure, "A value followed the failure")
    }

    fun assertChanges(vararg expected: CaptureMetrics?) {
        assertEquals(expected.toList(), changes())
        assertTrue(failures().isEmpty(), "Unexpected display failures: " + failures())
        assertEquals(0, completionCount())
    }
}
