package io.screenstream.capture.internal.metrics

import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsSamplingTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun legacyRefreshPublishesOneCompleteRealMetricsSample() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays, useDefaultDisplay = true)
            val observer = RecordingMetricsObserver()
            val applicationDensity = fixture.application.resources.configuration.densityDpi
            val otherDisplay = CaptureMetrics(300, 200, 320)
            val initial = CaptureMetrics(640, 480, applicationDensity)
            setLegacySamples(fixture, listOf(initial), otherDisplay)
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial)

                val samples = listOf(
                    CaptureMetrics(720, 520, applicationDensity + 80),
                    CaptureMetrics(960, 680, applicationDensity + 96),
                )
                setLegacySamples(fixture, samples, otherDisplay)
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                check(applicationDensity == fixture.application.resources.configuration.densityDpi)
                val changed = assertIs<CaptureMetrics>(observer.changes().last())
                assertTrue(changed in samples, "Expected one complete selected-display sample, got $changed")
                observer.assertChanges(initial, changed)
            }
            fixture.platform.assertListenerRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun refreshUsesTheSelectedDisplaysMaximumBoundsAndFreshDensity() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val platform = fixture.platform
            var bounds = Rect(11, 23, 491, 343)
            platform.maximumBoundsForDisplay = { display ->
                if (display === fixture.display) bounds else Rect(0, 0, 300, 200)
            }
            val initial = CaptureMetrics(480, 320, 160)
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial)

                bounds = Rect(-13, 19, 587, 419)
                ShadowDisplayManager.changeDisplay(fixture.displayId, DENSITY_CHANGED_QUALIFIERS)
                platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                observer.assertChanges(initial, CaptureMetrics(600, 400, 240))
            }
            platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun zeroWidthPublishesUnavailableUntilWidthRecovers() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val initial = CaptureMetrics(640, 480, 160)
            val recovered = CaptureMetrics(900, 600, 160)
            var width = initial.widthPx
            var height = initial.heightPx
            fixture.platform.realMetricsOverride = { _, metrics ->
                metrics.widthPixels = width
                metrics.heightPixels = height
                metrics.densityDpi = 160
            }
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, width, height) }

            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial)

                width = 0
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial, null)

                width = recovered.widthPx
                height = recovered.heightPx
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial, null, recovered)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun negativeHeightAndZeroDensityEachInterruptAnOtherwiseValidSample() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val platform = fixture.platform
            val observer = RecordingMetricsObserver()
            var height = 401
            val sampleConfiguration = Configuration().apply { densityDpi = 240 }
            val context = mockk<Context> {
                every { resources.configuration } returns sampleConfiguration
            }
            platform.displayContextOverride = { context }
            platform.maximumBoundsOverride = { Rect(0, 0, 620, height) }
            platform.realMetricsOverride = { _, out ->
                out.widthPixels = 620
                out.heightPixels = height
                out.densityDpi = sampleConfiguration.densityDpi
            }
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                fun refresh() {
                    platform.triggerChanged(fixture.displayId)
                    dispatcher.drainMetricsTasks()
                }

                height = -1
                refresh()
                height = 410
                refresh()
                sampleConfiguration.densityDpi = 0
                refresh()
                sampleConfiguration.densityDpi = 320
                refresh()
                observer.assertChanges(
                    CaptureMetrics(620, 401, 240), null,
                    CaptureMetrics(620, 410, 240), null,
                    CaptureMetrics(620, 410, 320),
                )
            }
        }
    }

    private fun setLegacySamples(fixture: DisplayObservationFixture, samples: List<CaptureMetrics>, otherDisplay: CaptureMetrics) {
        // A refresh may make more than one framework call. The fixture makes mixed-generation tuples distinguishable.
        var sampleIndex = 0
        fixture.platform.realMetricsOverride = { display, metrics ->
            val sample = if (display === fixture.display) samples[sampleIndex++ % samples.size] else otherDisplay
            metrics.setTuple(sample)
        }
    }

    private fun DisplayMetrics.setTuple(metrics: CaptureMetrics) {
        widthPixels = metrics.widthPx
        heightPixels = metrics.heightPx
        densityDpi = metrics.densityDpi
    }
}
