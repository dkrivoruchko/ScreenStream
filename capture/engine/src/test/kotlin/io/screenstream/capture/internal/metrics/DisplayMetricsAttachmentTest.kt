package io.screenstream.capture.internal.metrics

import android.app.Application
import android.graphics.Rect
import android.os.Build
import android.view.Display
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DispatchOutcome
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsAttachmentTest {
    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun retiringOneDefaultDisplayAttachmentKeepsTheOtherReady() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val platform = ScriptedDisplayPlatform()
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

        ControlledNonInlineDispatcher(DispatchOutcome.Reject).use { publicDispatcher ->
            val source = DisplayMetricsSource.forDefaultDisplay(
                context = application,
                workerDispatcher = publicDispatcher,
                platform = platform,
            )
            val selection = SessionMetricsSourceSelection.DefaultDisplay(source)

            ControlledNonInlineDispatcher().use { firstDispatcher ->
                ControlledNonInlineDispatcher().use { secondDispatcher ->
                    lateinit var firstAttachment: MetricsAttachment
                    lateinit var secondAttachment: MetricsAttachment
                    val firstReports = ArrayList<CaptureMetrics?>()
                    val secondReports = ArrayList<CaptureMetrics?>()
                    firstAttachment = MetricsAttachment(
                        firstDispatcher,
                        selection,
                        requestControlTurn = { firstReports += firstAttachment.readSnapshot().metrics },
                    )
                    secondAttachment = MetricsAttachment(
                        secondDispatcher,
                        selection,
                        requestControlTurn = { secondReports += secondAttachment.readSnapshot().metrics },
                    )
                    val initialMetrics = CaptureMetrics(640, 480, 160)
                    val changedMetrics = CaptureMetrics(900, 600, 160)

                    try {
                        firstAttachment.requestAttachment()
                        firstDispatcher.drainMetricsTasks()
                        val firstReady = firstAttachment.readSnapshot()
                        assertEquals(initialMetrics, firstReady.metrics)
                        assertTrue(firstReady.isReady())
                        assertNull(firstReady.failure)
                        val firstListener = checkNotNull(platform.lastRegisteredListener)

                        secondAttachment.requestAttachment()
                        secondDispatcher.drainMetricsTasks()
                        val secondReady = secondAttachment.readSnapshot()
                        assertEquals(initialMetrics, secondReady.metrics)
                        assertTrue(secondReady.isReady())
                        assertNull(secondReady.failure)
                        val secondListener = checkNotNull(platform.lastRegisteredListener)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), firstReports)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), secondReports)

                        firstAttachment.retire()
                        assertFalse(firstAttachment.readSnapshot().isReady())
                        firstDispatcher.drainMetricsTasks()
                        assertEquals(listOf(firstListener), platform.listenerUnregisterCallbacks())

                        val settledMetrics = firstAttachment.readSnapshot().metrics
                        firstAttachment.retire()
                        platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                        firstListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                        secondListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                        firstDispatcher.drainMetricsTasks()
                        secondDispatcher.drainMetricsTasks()
                        val retired = firstAttachment.readSnapshot()
                        assertEquals(settledMetrics, retired.metrics)
                        assertFalse(retired.isReady())
                        assertNull(retired.failure)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), firstReports)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics, changedMetrics), secondReports)
                        val survivor = secondAttachment.readSnapshot()
                        assertEquals(changedMetrics, survivor.metrics)
                        assertTrue(survivor.isReady())
                        assertNull(survivor.failure)

                        secondAttachment.retire()
                        secondDispatcher.drainMetricsTasks()
                        assertEquals(listOf(firstListener, secondListener), platform.listenerUnregisterCallbacks())
                        assertEquals(2, platform.listenerRegistrations.size)
                        assertEquals(2, platform.windowRegistrations.size)
                        assertEquals(2, platform.listenerUnregisterAttempts.size)
                        assertEquals(2, platform.windowUnregisterAttempts.size)
                        assertEquals(2, platform.removedListeners.size)
                        assertEquals(2, platform.removedWindows.size)
                        for (index in 0..1) {
                            assertSame(platform.listenerRegistrations[index].callback, platform.removedListeners[index].callback)
                            assertSame(platform.listenerRegistrations[index].manager, platform.removedListeners[index].manager)
                            assertSame(platform.windowRegistrations[index].callback, platform.removedWindows[index].callback)
                            assertSame(platform.windowRegistrations[index].context, platform.removedWindows[index].context)
                        }
                    } finally {
                        firstAttachment.retire()
                        secondAttachment.retire()
                        firstDispatcher.drainMetricsTasks()
                        secondDispatcher.drainMetricsTasks()
                    }
                }
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun defaultDisplayRefreshFailureRevokesReadinessAndReachesControl() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val platform = ScriptedDisplayPlatform()
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = DisplayMetricsSource.forDefaultDisplay(application, dispatcher, platform)
            val reports = mutableListOf<MetricsSnapshot>()
            lateinit var attachment: MetricsAttachment
            attachment = MetricsAttachment(
                workerDispatcher = dispatcher,
                sourceSelection = SessionMetricsSourceSelection.DefaultDisplay(source),
                requestControlTurn = { reports += attachment.readSnapshot() },
            )
            try {
                attachment.requestAttachment()
                dispatcher.drainMetricsTasks()
                val initial = reports.single()
                assertTrue(initial.isReady())
                assertEquals(CaptureMetrics(640, 480, 160), initial.metrics)
                reports.clear()

                val failure = IllegalStateException("Default display bounds failed")
                platform.maximumBoundsFailure = failure
                platform.triggerChanged(Display.DEFAULT_DISPLAY)
                dispatcher.drainMetricsTasks()

                val reported = reports.single()
                assertSame(failure, reported.failure)
                assertFalse(reported.isReady())
                val current = attachment.readSnapshot()
                assertSame(failure, current.failure)
                assertFalse(current.isReady())
                platform.assertBothRegistrationsRemovedOnce()
            } finally {
                attachment.retire()
                dispatcher.drainMetricsTasks()
            }
            platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun rejectedDefaultDisplayRefreshReportsFailureImmediatelyAndDefersCleanupUntilRetirement() {
        val application: Application = RuntimeEnvironment.getApplication()
        val platform = ScriptedDisplayPlatform()
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = DisplayMetricsSource.forDefaultDisplay(application, dispatcher, platform)
            val reports = mutableListOf<MetricsSnapshot>()
            lateinit var attachment: MetricsAttachment
            attachment = MetricsAttachment(
                workerDispatcher = dispatcher,
                sourceSelection = SessionMetricsSourceSelection.DefaultDisplay(source),
                requestControlTurn = { reports += attachment.readSnapshot() },
            )
            try {
                attachment.requestAttachment()
                dispatcher.drainMetricsTasks()
                assertTrue(reports.single().isReady())
                reports.clear()

                dispatcher.enqueueReject()
                platform.triggerChanged(Display.DEFAULT_DISPLAY)

                val reported = reports.single()
                val failure = assertIs<IllegalStateException>(reported.failure)
                assertFalse(reported.isReady())
                assertFalse(attachment.readSnapshot().isReady())

                platform.triggerChanged(Display.DEFAULT_DISPLAY)
                dispatcher.drainMetricsTasks()
                assertSame(failure, attachment.readSnapshot().failure)
                assertEquals(1, reports.size)
                assertTrue(platform.listenerUnregisterAttempts.isEmpty())
                assertTrue(platform.windowUnregisterAttempts.isEmpty())
            } finally {
                attachment.retire()
                dispatcher.drainMetricsTasks()
            }
            platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun defaultObservationRetiringDuringRegistrationClosesWithoutPublishing() {
        val application: Application = RuntimeEnvironment.getApplication()
        val platform = ScriptedDisplayPlatform()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
        platform.onWindowCallbackRegistration = {
            entered.countDown()
            assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Window callback registration was not released")
        }

        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = DisplayMetricsSource.forDefaultDisplay(application, dispatcher, platform)
            val reports = mutableListOf<MetricsSnapshot>()
            lateinit var attachment: MetricsAttachment
            attachment = MetricsAttachment(
                workerDispatcher = dispatcher,
                sourceSelection = SessionMetricsSourceSelection.DefaultDisplay(source),
                requestControlTurn = { reports += attachment.readSnapshot() },
            )
            attachment.requestAttachment()
            val attaching = checkNotNull(dispatcher.enterNext())
            try {
                assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                platform.triggerChanged(Display.DEFAULT_DISPLAY)
                attachment.retire()
            } finally {
                release.countDown()
                attaching.awaitSuccessfulCompletion()
                attachment.retire()
                dispatcher.drainMetricsTasks()
            }
            platform.triggerChanged(Display.DEFAULT_DISPLAY)
            platform.triggerContextConfigurationChanged()
            dispatcher.drainMetricsTasks()
            assertTrue(reports.isEmpty())
            assertFalse(attachment.readSnapshot().isReady())
            assertNull(attachment.readSnapshot().failure)
            platform.assertBothRegistrationsRemovedOnce()
        }
    }
}
