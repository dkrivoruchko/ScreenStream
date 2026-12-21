package io.screenstream.mjpeg

import android.content.res.Configuration
import android.os.SystemClock
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.newSettingsContext
import io.screenstream.mjpeg.settings.withBlockedSettingsWrite
import io.screenstream.mjpeg.ui.UiController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.flow.first
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowToast
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status as CaptureStatus

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerWarningTest : ControllerButtonTest() {
    private val warningWorker = AtomicReference<Thread?>()
    private val beforeMain = HeldCall()

    override fun testMain(eventLoop: CoroutineDispatcher): CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (warningWorker.compareAndSet(Thread.currentThread(), null)) beforeMain.hold()
            eventLoop.dispatch(context, block)
        }
    }

    @Before
    fun resetWarnings() = ShadowToast.reset()

    private suspend fun MjpegServiceTestHost.startWithWarnings(): CaptureAttemptId {
        ready()
        val attempt = startStreaming()
        awaitCapture(CaptureStatus.Active)
        settingsTurn()
        return attempt
    }

    private suspend fun MjpegServiceTestHost.sample(afterMillis: Long, slow: Boolean, clientId: Long = 1L) {
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(afterMillis))
        val info = http.info.value
        val client = info.servers.single().client(id = clientId, slow = slow, bytes = info.completedJpegBytes + 1)
        http.info.value = info.copy(
            clients = listOf(client),
            completedJpegBytes = client.completedJpegBytes,
            sampledAtElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
        )
        // Delivery coalesces changes to counters and slow flags. Trigger an actual controller turn.
        settingsTurn()
        controller.state.awaitValue { it.statistics.clients == listOf(client) }
    }

    @Test
    fun continuousSlownessWarnsOnlyOnceEvenBeyondCooldown() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        sample(0, slow = true)
        assertEquals(0, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
        sample(31_000, slow = true, clientId = 2L)
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(service.getString(R.string.mjpeg_stream_skipped_frames_warning), ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(sdk = [32], qualifiers = "en")
    fun warningUsesTheAppLanguageBeforeAndroid13() {
        val originalLocales = AppCompatDelegate.getApplicationLocales()
        try {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("de"))
            withHost(engine = ControlledMjpegEngineSession()) {
                val id = R.string.mjpeg_stream_skipped_frames_warning
                val german = Configuration(service.resources.configuration).apply { setLocale(Locale.GERMAN) }
                val expected = service.createConfigurationContext(german).getString(id)
                assertNotEquals(service.getString(id), expected)
                startWithWarnings()
                sample(1, slow = true)
                assertEquals(1, ShadowToast.shownToastCount())
                assertEquals(expected, ShadowToast.getTextOfLatestToast())
            }
        } finally {
            AppCompatDelegate.setApplicationLocales(originalLocales)
        }
    }

    @Test
    fun newEpisodeCanWarnAtThirtySecondsWithoutAnotherRecovery() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        sample(1, slow = true)
        sample(1, slow = false)
        sample(29_998, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(2, ShadowToast.shownToastCount())
    }

    @Test
    fun reenabledWarningsRequireFreshSample() = withHost(engine = ControlledMjpegEngineSession()) {
        startWithWarnings()
        settingsTurn { copy(behavior = behavior.copy(notifySlowViewers = false)) }
        sample(1, slow = true)
        settingsTurn { copy(behavior = behavior.copy(notifySlowViewers = true)) }
        sample(0, slow = true)
        assertEquals(0, ShadowToast.shownToastCount())
        sample(1, slow = true)
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    fun cooldownStartsAtDelayedToastAndSurvivesCaptureRestart() {
        val engines = ArrayDeque(listOf(ControlledMjpegEngineSession(), ControlledMjpegEngineSession()))
        withHost(engineFactory = { _, _, _ -> engines.removeFirst() }) {
            val first = startWithWarnings()
            whileWarningPending {
                ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
            }
            controller.state.awaitValue { it.statistics.clients.singleOrNull()?.isSlow == true }
            assertEquals(1, ShadowToast.shownToastCount())
            val attemptedAt = SystemClock.elapsedRealtime()
            stopAndAwaitIdle(first)
            assertNotEquals(first, startStreaming())
            awaitCapture(CaptureStatus.Active)
            settingsTurn()
            // The triggering sample is over 30 seconds old, but the actual display attempt is still in cooldown.
            sample(attemptedAt + 29_999 - SystemClock.elapsedRealtime(), slow = true)
            assertEquals(1, ShadowToast.shownToastCount())
            sample(1, slow = true)
            assertEquals(2, ShadowToast.shownToastCount())
        }
    }

    @Test
    fun suppressionBeforeToastDoesNotConsumeCooldown() = checkDelayedWarning(recoverBeforeToast = false)

    @Test
    fun recoveryBeforeToastRejectsThePreviousGeneration() = checkDelayedWarning(recoverBeforeToast = true)

    private suspend fun MjpegServiceTestHost.whileWarningPending(block: suspend () -> Unit) {
        val server = http.info.value.servers.single()
        // Prime a consumer so changing only its slow flag does not enqueue a second refresh.
        sample(1, slow = false)
        http.onConfiguration = {
            http.onConfiguration = {}
            ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
            http.info.value = http.info.value.copy(
                clients = listOf(server.client(slow = true)),
                sampledAtElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
            )
            // From here the same turn dispatches its final warning check before publishing UI or status.
            warningWorker.set(Thread.currentThread())
        }
        try {
            settingsTurn()
            beforeMain.entered.awaitResult()
            block()
        } finally {
            beforeMain.resume()
        }
    }

    private fun checkDelayedWarning(recoverBeforeToast: Boolean) {
        val engine = ControlledMjpegEngineSession()
        withHost(engine = engine) {
            startWithWarnings()
            whileWarningPending {
                engine.publish(suspendedCapture)
                awaitCapture(CaptureStatus.Suspended)
                if (recoverBeforeToast) {
                    engine.publish(activeCapture)
                    awaitCapture(CaptureStatus.Active)
                }
            }
            if (recoverBeforeToast) {
                // The UI can skip suspension. The second turn waits for the first to set the new watermark.
                settingsTurn()
                settingsTurn()
            } else {
                controller.state.awaitValue { it.suspensionProblem != null }
                engine.publish(activeCapture)
                controller.state.awaitValue { it.suspensionProblem == null }
            }
            assertEquals(0, ShadowToast.shownToastCount())
            sample(1, slow = true)
            assertEquals(1, ShadowToast.shownToastCount())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [InertMjpegProjectionShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class MjpegControllerSettingsTest : ControllerButtonTest() {
    @Test
    fun startFromStillEnabledButtonIsDroppedBehindPinProtectionEdit() = withHost {
        awaitListener()
        showButton(withAccess = true)
        val prepared = assertNotNull(http.initialConfiguration.awaitResult().access.pin)
        duringConfiguration {
            togglePinProtection()
            clickStart()
        }
        http.configuration.awaitValue { it?.access?.pinEnabled == true }
        awaitStart(enabled = true)
        assertEquals(prepared, controller.state.value.appliedPin)
        assertTrue(access.consentRequests.value.isEmpty())
        startAttempt()
    }

    @Test
    fun startStaysDisabledWhileHttpAppliesPinProtection() = withHost {
        awaitListener()
        showButton(withAccess = true)
        val applying = HeldCall()
        http.onConfiguration = applying::hold
        try {
            togglePinProtection()
            applying.entered.awaitResult()
            awaitStart(enabled = false)
            assertTrue(access.consentRequests.value.isEmpty())
        } finally {
            http.onConfiguration = {}
            applying.resume()
        }
        awaitStart(enabled = true)
        assertTrue(access.consentRequests.value.isEmpty())
        startAttempt()
    }

    @Test
    fun directStartDuringFinalAccessUpdateIsNeverQueued() {
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("123456"))
        withHost(data = defaults().copy(access = initial)) {
            ready()
            val beforeSave = HeldCall()
            val applying = HeldCall()
            val replacement = SecretValue("654321")
            http.onConfiguration = beforeSave::hold
            try {
                settings.updateData { copy(web = web.copy(title = "Before PIN")) }
                beforeSave.entered.awaitResult()
                // Queue both boundaries before writing so only the new collection can apply the PIN.
                controller.send(UiController.Command.AccessSaveChanged(true))
                controller.send(UiController.Command.AccessSaveChanged(false))
                settings.updateData { copy(access = access.copy(pin = replacement)) }
                http.onConfiguration = applying::hold
                beforeSave.resume()
                applying.entered.awaitResult()
                assertEquals(UiController.Action.Start(false), controller.state.value.action)
                controller.send(UiController.Command.Start)
            } finally {
                http.onConfiguration = {}
                beforeSave.resume()
                applying.resume()
            }
            settingsTurn()
            assertEquals(replacement, controller.state.value.appliedPin)
            assertEquals(UiController.Action.Start(true), controller.state.value.action)
            assertNull(managerObservation.status.value?.captureAttempt)
            assertTrue(access.consentRequests.value.isEmpty())
            awaitStart(enabled = true)
            startAttempt()
        }
    }

    @Test
    fun failedProtectionSaveReportsErrorAndAllowsManualStartWithPreviousAccess() {
        val context = temporaryFolder.newSettingsContext()
        withHost(settings = MjpegSettings(context)) {
            awaitListener()
            showButton(withAccess = true)
            val previous = http.initialConfiguration.awaitResult().access
            val toasts = ShadowToast.shownToastCount()
            withBlockedSettingsWrite(context) {
                togglePinProtection()
                awaitUi { ShadowToast.shownToastCount() > toasts }
            }
            awaitStart(enabled = true)
            assertEquals(toasts + 1, ShadowToast.shownToastCount())
            assertEquals(compose.activity.getString(R.string.mjpeg_pref_access_save_error), ShadowToast.getTextOfLatestToast())
            assertEquals(previous, settings.data.first().access)
            assertEquals(previous, http.configuration.value?.access)
            assertTrue(access.consentRequests.value.isEmpty())
            startAttempt()
        }
    }

    @Test
    fun changingOnlyTheInactiveImageReconfiguresHttpDuringConsent() = withHost {
        ready()
        val attempt = startAttempt()
        val initial = http.initialConfiguration.awaitResult()
        val fallback = StreamBehaviorSettings.PostStopImage.LastAvailableFrame
        // settingsTurn also edits the page title, which would trigger an update on its own.
        settings.updateData { copy(behavior = behavior.copy(postStopImage = fallback)) }
        assertEquals(initial.copy(postStop = fallback), http.configuration.awaitValue { it?.postStop == fallback })
        assertEquals(1, http.configurationUpdates.get())
        stopAndAwaitIdle(attempt)
    }

    @Test
    fun rejectedDeferredAccessUpdateClosesModuleAfterCaptureCleanup() = withHost {
        ready()
        val attempt = startAttempt()
        val replacement = SecretValue("654321")
        settingsTurn { copy(access = access.copy(pinEnabled = true, pin = replacement)) }
        val beforeStop = checkNotNull(http.configuration.value)
        assertFalse(beforeStop.access.pinEnabled)
        val updates = http.configurationUpdates.get()

        // The marker was accepted during consent. Reject only the deferred update on cleanup.
        http.acceptConfiguration = false
        controller.requestStreamStop(attempt)
        awaitFailure()
        assertEquals(updates + 1, http.configurationUpdates.get())
        assertEquals(beforeStop, http.configuration.value)
        assertNull(controller.state.value.appliedPin)
        assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
        assertEquals(replacement, settings.data.first().access.pin)
    }

    @Test
    fun consentDefersPortAndCredentialsWhileApplyingLiveSettings() {
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("000007"))
        val replacement = SecretValue("001234")
        withHost(data = defaults().copy(access = initial)) {
            ready()
            val attempt = startAttempt()
            assertTrue(controller.state.value.hidePinOnCapture)
            settings.updateData { copy(access = access.copy(hidePinOnCaptureStart = false)) }
            controller.state.awaitValue { !it.hidePinOnCapture }
            assertEquals(0, http.configurationUpdates.get())
            settings.updateData {
                copy(
                    network = network.copy(filter = vpnOnly, httpPort = 9000),
                    access = access.copy(pin = replacement),
                    behavior = behavior.copy(postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame),
                    web = web.copy(title = "Live"),
                )
            }
            val applied = checkNotNull(http.configuration.awaitValue { it?.web?.title == "Live" })
            assertEquals(StreamBehaviorSettings.PostStopImage.LastAvailableFrame, applied.postStop)
            assertTrue(applied.access.pin == initial.pin)
            assertEquals(ControlledHttpDelivery.Plan(emptyList(), 8080), http.currentPlan)
            assertTrue(controller.state.awaitValue { it.addressServers.isEmpty() }.appliedPin == initial.pin)
            stopAndAwaitIdle(attempt)
            assertTrue(controller.state.value.appliedPin == replacement)
            assertTrue(http.configuration.value?.access?.pin == replacement)
            assertEquals(9000, http.currentPlan.port)
        }
    }

    @Test
    fun latestDeferredSetupAppliesOnlyAfterSuccessfulCleanup() {
        val first = ControlledMjpegEngineSession(holdStop = true)
        val second = ControlledMjpegEngineSession()
        val modes = CopyOnWriteArrayList<JpegBackendMode>()
        val engines = ArrayDeque(listOf(first, second))
        withHost(engine = first, engineFactory = { _, _, mode ->
            modes += mode
            engines.removeFirst()
        }) {
            ready()
            val attempt = startStreaming()
            settingsTurn {
                copy(
                    image = image.copy(jpegQuality = 45, jpegBackendMode = JpegBackendMode.FrameworkOnly),
                    network = network.copy(httpPort = 9000),
                    access = access.copy(pinEnabled = true, pin = SecretValue("123456")),
                )
            }
            first.awaitQuality(45)
            assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
            assertEquals(JpegBackendMode.Auto, modes.single())
            assertEquals(8080, http.currentPlan.port)
            assertFalse(checkNotNull(http.configuration.value).access.pinEnabled)
            controller.requestStreamStop(attempt)
            first.stopEntered.awaitResult()
            settingsTurn {
                copy(
                    image = image.copy(jpegQuality = 71),
                    network = network.copy(httpPort = 9100),
                    access = access.copy(pin = SecretValue("654321")),
                )
            }
            assertEquals(MjpegSettings.EditPolicy.LiveOnly, controller.state.value.editPolicy)
            assertEquals(8080, http.currentPlan.port)
            first.allowStopToReturn.complete(Unit)
            awaitIdle()
            assertFalse(71 in first.qualityUpdates)
            assertTrue(first.parameterUpdates.isEmpty())
            assertEquals(9100, http.currentPlan.port)
            assertTrue(http.configuration.value?.access?.pin == SecretValue("654321"))
            http.publishServer(port = 9100)
            startStreaming()
            assertEquals(71, second.qualityUpdates.single())
            assertEquals(JpegBackendMode.FrameworkOnly, modes.last())
        }
    }

    @Test
    fun newPinIsPreparedOnceBeforeFirstHttpConfiguration() {
        val old = SecretValue("000007")
        val initial = AccessSettings(true, AccessSettings.PinPolicy.NewOnModuleStart, old)
        withHost(data = defaults().copy(access = initial)) {
            ready()
            val prepared = assertNotNull(http.initialConfiguration.awaitResult().access.pin)
            assertTrue(prepared != old && settings.data.first().access.pin == prepared)
            stopAndAwaitIdle(startAttempt())
            startAttempt()
            settingsTurn()
            assertTrue(settings.data.first().access.pin == prepared)
            assertTrue(http.configuration.value?.access?.pin == prepared)
        }
    }

    @Test
    fun permanentPinReachesInitialConfigurationUnchanged() {
        val initial = AccessSettings(true, AccessSettings.PinPolicy.Permanent, SecretValue("000007"))
        withHost(data = defaults().copy(access = initial)) {
            assertEquals(initial, http.initialConfiguration.awaitResult().access)
            assertEquals(initial, settings.data.first().access)
        }
    }

    @Test
    fun openingPreparesMissingAutomaticPinWithProtectionOff() = enableProtection(AccessSettings.PinPolicy.NewOnModuleStart, null)

    @Test
    fun enablingProtectionKeepsExistingPin() = enableProtection(AccessSettings.PinPolicy.NewOnModuleStart, SecretValue("000007"))

    @Test
    fun openingPreparesMissingPermanentPinWithProtectionOff() = enableProtection(AccessSettings.PinPolicy.Permanent, null)

    @Test
    fun enablingProtectionKeepsExistingPermanentPin() = enableProtection(AccessSettings.PinPolicy.Permanent, SecretValue("000007"))

    private fun enableProtection(policy: AccessSettings.PinPolicy, saved: SecretValue?) {
        val initial = AccessSettings(false, policy, saved)
        withHost(data = defaults().copy(access = initial)) {
            val prepared = http.initialConfiguration.awaitResult().access
            val pin = assertNotNull(prepared.pin)
            assertTrue(AccessSettings.isValidPin(pin.value))
            if (saved != null) assertEquals(saved, pin)
            assertEquals(initial.copy(pin = pin), prepared)
            assertEquals(prepared, settings.data.first().access)
            assertNull(controller.state.awaitValue { it.editPolicy == MjpegSettings.EditPolicy.All }.appliedPin)

            settings.updateData { copy(access = access.copy(pinEnabled = true)) }
            val appliedAccess = checkNotNull(http.configuration.awaitValue { it?.access?.pinEnabled == true }).access
            assertEquals(prepared.copy(pinEnabled = true), appliedAccess)
            assertEquals(appliedAccess, settings.data.first().access)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
internal class MjpegControllerStatisticsTest : ControllerHostTest() {
    @Test
    fun ratesRequireDistinctPositiveSamplesAndMatchingClients() = withHost {
        awaitListener()
        suspend fun sample(time: Long, total: Long, bytes: Long, expected: Double?, rates: Map<Long, Double>, extra: Long? = null) {
            val result = publishSample(time, total, bytes, extra)
            assertEquals(expected, result.outgoingBytesPerSecond)
            assertEquals(rates, result.clientBytesPerSecond)
        }

        sample(0, 100, 50, null, emptyMap())
        sample(1000, 300, 100, null, emptyMap())
        sample(1000, 900, 700, null, emptyMap())
        sample(2000, 500, 240, 200.0, mapOf(1L to 140.0))
        sample(2000, 999, 999, 200.0, mapOf(1L to 140.0))
        sample(0, 880, 880, 200.0, mapOf(1L to 140.0))
        sample(2500, 750, 300, 500.0, mapOf(1L to 120.0), extra = 50)
        sample(3500, 950, 350, 200.0, mapOf(1L to 50.0, 2L to 60.0), extra = 110)
        sample(4500, 1050, 400, 100.0, mapOf(1L to 50.0))
        sample(5500, 1250, 500, 200.0, mapOf(1L to 100.0), extra = 150)

        // Defensive inputs. Each distinct positive timestamp becomes the next baseline, even after regression.
        sample(5000, 1400, 550, null, emptyMap())
        sample(6000, 1550, 590, 150.0, mapOf(1L to 40.0))
        sample(7000, 1200, 620, null, mapOf(1L to 30.0))
        sample(8000, 1250, 10, 50.0, emptyMap())
        sample(9000, 1250, 10, 0.0, mapOf(1L to 0.0))
    }

    @Test
    fun historyReplacesSameSecondSkipsGapsAndExpiresAtSixtySeconds() = withHost {
        awaitListener()
        advance(1500L - SystemClock.elapsedRealtime() % 1000L)
        publishSample(1000, 100, 10)
        val first = publishSample(2000, 300, 20).history.last()
        assertEquals(200.0, first.outgoingBytesPerSecond)
        val changed = publishSample(3000, 700, 30).history
        val point = changed.single { it.atElapsedRealtimeMillis / 1000L == first.atElapsedRealtimeMillis / 1000L }
        assertEquals(400.0, point.outgoingBytesPerSecond)
        assertNull(point.fps)
        advance(5000)
        val gap = publishSample(4000, 1200, 40).history
        assertEquals(changed.size + 1, gap.size)
        assertEquals(5000L, gap.last().atElapsedRealtimeMillis - point.atElapsedRealtimeMillis)
        advance(54_999)
        assertTrue(point in publishSample(5000, 1800, 50).history)
        advance(1)
        val expired = publishSample(6000, 2500, 60).history
        assertFalse(point in expired)
        assertTrue(gap.last() in expired)
    }

    @Test
    fun historyKeepsOnlySixtyPointsEvenWithinOneMinute() = withHost {
        awaitListener()
        advance(1500L - SystemClock.elapsedRealtime() % 1000L)
        val first = publishSample(1000, 100, 10).history.last()
        val points = (1L..60L).map { index ->
            advance(if (index == 1L) 500L else 1000L)
            publishSample(1000 + index * 1000, 100 + index * 100, 10 + index * 10).history.last()
        }
        assertEquals(59_500L, points.last().atElapsedRealtimeMillis - first.atElapsedRealtimeMillis)
        assertEquals(points, controller.state.value.statistics.history)
    }

    private fun advance(millis: Long) = ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(millis))
}
