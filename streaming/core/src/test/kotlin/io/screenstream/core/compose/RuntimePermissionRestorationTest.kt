package io.screenstream.core.compose

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.activity.result.ActivityResultRegistry
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.R
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.ref.WeakReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuntimePermissionRestorationTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    private val fixture = PermissionHostFixture()

    @get:Rule
    val compose = fixture.compose

    @Before
    fun setUp() = fixture.initialize()

    @After
    fun tearDown() = fixture.close()

    @Test
    fun initialNotificationOfferIsNotRepeatedAfterNotNowAndRecreation() {
        fixture.checkInitialOfferDismissal { compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick() }
    }

    @Test
    fun initialNotificationOfferIsNotRepeatedAfterBackAndRecreation() {
        fixture.checkInitialOfferDismissal { Espresso.pressBack() }
    }

    private fun PermissionHostFixture.checkInitialOfferDismissal(dismiss: PermissionHostFixture.() -> Unit) {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        dismiss()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(PermissionState.Requestable, permissions.state(RuntimePermission.Notifications).value)
            assertTrue(registry.launches.isEmpty())
        }

        checkNotNull(scenario).recreate()
        compose.waitForIdle()

        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
        assertTrue(registry.launches.isEmpty())
        compose.runOnIdle {
            assertEquals(PermissionState.Requestable, permissions.state(RuntimePermission.Notifications).value)
            assertTrue(permissions.tryRequest(RuntimePermission.Notifications))
        }
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
    }

    @Test
    fun submittedRequestOutlivesOriginAndRecreationAndUpdatesAllAudioAliases(): Unit = with(fixture) {
        launchHost(useActivityRegistry = true)
        compose.onNodeWithText("Request microphone").performClick()
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val activityScenario = checkNotNull(scenario)
        lateinit var originalRegistry: WeakReference<ActivityResultRegistry>
        var requestCode = 0
        activityScenario.onActivity {
            originalRegistry = WeakReference(it.activityResultRegistry)
            val launched = checkNotNull(shadowOf(it).lastRequestedPermission)
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), launched.requestedPermissions.toList())
            requestCode = launched.requestCode
        }
        compose.runOnIdle { showMicrophoneButton.value = false }
        compose.onNodeWithText("Request microphone").assertDoesNotExist()

        activityScenario.recreate()
        compose.waitForIdle()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.DeviceAudio) }
        val notificationState = compose.runOnIdle { permissions.state(RuntimePermission.Notifications) }
        assertEquals(PermissionState.Requesting, audioState.value)
        assertEquals(PermissionState.Granted, notificationState.value)

        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertTrue(permissions.isGranted(RuntimePermission.RecordAudio))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertEquals(PermissionState.Requestable, notificationState.value)
            assertTrue(permissions.tryRequest(RuntimePermission.DeviceAudio))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertFalse(permissions.tryRequest(RuntimePermission.Notifications))
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
            historyUpdates.clear()
        }
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()

        activityScenario.onActivity {
            assertFalse(originalRegistry.refersTo(it.activityResultRegistry))
            assertNull(shadowOf(it).lastRequestedPermission)
            shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(it.activityResultRegistry.dispatchResult(requestCode, mapOf(Manifest.permission.RECORD_AUDIO to true)))
        }
        compose.waitForIdle()

        assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
        compose.runOnIdle {
            assertEquals(PermissionState.Granted, notificationState.value)
            listOf(RuntimePermission.Microphone, RuntimePermission.DeviceAudio, RuntimePermission.RecordAudio).forEach {
                assertEquals(PermissionState.Granted, permissions.state(it).value)
                assertTrue(permissions.isGranted(it))
            }
        }
    }

    @Test
    fun rawPermissionResultDeliveredBeforeRegistrationIsParsedAfterRecreation(): Unit = with(fixture) {
        launchHost(useActivityRegistry = true)
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity { activity ->
            val original = WeakReference(activity)
            val launched = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), launched.requestedPermissions.toList())
            val requestCode = launched.requestCode
            RuntimePermissionHostTestActivity.beforeRestoredContent = { recreated ->
                assertFalse(original.refersTo(recreated))
                shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
                assertTrue(
                    recreated.activityResultRegistry.dispatchResult(
                        requestCode,
                        Activity.RESULT_OK,
                        permissionResult(granted = true),
                    ),
                )
                assertTrue(historyUpdates.isEmpty())
            }
        }

        activityScenario.recreate()
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
            assertEquals(PermissionState.Granted, permissions.state(RuntimePermission.DeviceAudio).value)
        }
        activityScenario.onActivity { assertNull(shadowOf(it).lastRequestedPermission) }
    }

    @Test
    fun staleMicrophoneDenialDoesNotSettleTheRestoredDeviceAudioExplanation(): Unit = with(fixture) {
        launchHost(useActivityRegistry = true)
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val activityScenario = checkNotNull(scenario)
        val audio = Manifest.permission.RECORD_AUDIO
        var staleDenialParsed = false
        activityScenario.onActivity { activity ->
            val launched = checkNotNull(shadowOf(activity).lastRequestedPermission)
            assertEquals(listOf(audio), launched.requestedPermissions.toList())
            val requestCode = launched.requestCode
            assertTrue(activity.activityResultRegistry.dispatchResult(requestCode, mapOf(audio to false)))
            activity.permissionsWithRationale.add(audio)

            RuntimePermissionHostTestActivity.beforeRestoredContent = { recreated ->
                recreated.permissionsWithRationale.add(audio)
                // Defensive duplicate. A successful dispatch alone only proves the registry accepted it.
                val staleDenial = object : Intent(permissionResult(granted = false)) {
                    override fun getIntArrayExtra(name: String): IntArray? {
                        staleDenialParsed = true
                        return super.getIntArrayExtra(name)
                    }
                }
                assertTrue(recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, staleDenial))
                assertFalse(staleDenialParsed)
            }
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()

        activityScenario.recreate()
        compose.runOnIdle {
            assertTrue(staleDenialParsed)
            assertEquals(PermissionState.Requesting, permissions.state(RuntimePermission.DeviceAudio).value)
            assertTrue(historyUpdates.isEmpty())
        }
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
        activityScenario.onActivity { assertNull(shadowOf(it).lastRequestedPermission) }
    }

    @Test
    fun rationaleHistorySurvivesSeedChangesAndActivityRecreation(): Unit = with(fixture) {
        val initialSeed = setOf(Manifest.permission.RECORD_AUDIO)
        historySeed.value = initialSeed
        launchHost()
        val activityScenario = checkNotNull(scenario)
        lateinit var original: WeakReference<Activity>
        activityScenario.onActivity { original = WeakReference(it) }
        request(RuntimePermission.DeviceAudio)
        compose.runOnIdle {
            assertEquals(initialSeed, committedHistorySeed)
            historySeed.value = emptySet()
        }

        compose.runOnIdle { assertEquals(emptySet(), committedHistorySeed) }
        activityScenario.onActivity { assertTrue(original.refersTo(it)) }
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()

        activityScenario.recreate()
        val audioState = compose.runOnIdle {
            assertEquals(emptySet(), committedHistorySeed)
            permissions.state(RuntimePermission.Microphone)
        }
        assertEquals(PermissionState.Requesting, audioState.value)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_audio_settings_message)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        activityScenario.onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        compose.runOnIdle { assertEquals(PermissionState.SettingsSuggested, audioState.value) }
    }

    @Test
    fun restoredSettingsRequestWithAGrantSettlesOnResumeWithoutRelaunching(): Unit = with(fixture) {
        withRestoredAudioSettings(grantAudio = true) { audioState ->
            compose.runOnIdle {
                assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
                assertEquals(PermissionState.Granted, audioState.value)
                shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
            }
            request(RuntimePermission.Microphone)
            compose.onNodeWithText(text(R.string.core_continue)).assertExists()
        }
    }

    @Test
    fun recreatingAfterOpeningSettingsWithoutAGrantDoesNotShowAnotherExplanation(): Unit = with(fixture) {
        withRestoredAudioSettings(grantAudio = false) { audioState ->
            compose.runOnIdle {
                assertEquals(PermissionState.SettingsSuggested, audioState.value)
                assertTrue(historyUpdates.isEmpty())
            }
            request(RuntimePermission.Microphone)
            compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        }
    }

    private fun PermissionHostFixture.withRestoredAudioSettings(grantAudio: Boolean, checkAfterResume: (StateFlow<PermissionState>) -> Unit) {
        historySeed.value = setOf(Manifest.permission.RECORD_AUDIO)
        var committedActivity: WeakReference<Activity>? = null
        installHostContent(onHostCommitted = { committedActivity = it?.let { activity -> WeakReference(activity) } })
        val savedState = Bundle()
        val originalActivity = Robolectric.buildActivity(RuntimePermissionHostTestActivity::class.java).use { original ->
            original.setup()
            val activity = original.get()
            confirmAudioSettings()
            assertSingleAudioSettingsLaunch(activity)
            original.topActivityResumed(false).pause().stop().saveInstanceState(savedState)
            WeakReference(activity)
        }
        if (grantAudio) {
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        }

        Robolectric.buildActivity(RuntimePermissionHostTestActivity::class.java).use { restored ->
            // ActivityScenario.recreate() resumes both instances before returning to the previous state.
            restored.create(savedState).start().restoreInstanceState(savedState).postCreate(savedState).visible()
            val activity = restored.get()
            assertFalse(originalActivity.refersTo(activity))
            compose.waitUntil("the recreated host commits its composition", 5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                committedActivity?.refersTo(activity) == true
            }
            val audioState = compose.runOnUiThread {
                assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
                assertEquals(grantAudio, permissions.isGranted(RuntimePermission.RecordAudio))
                val state = permissions.state(RuntimePermission.RecordAudio)
                assertEquals(PermissionState.Requesting, state.value)
                assertTrue(historyUpdates.isEmpty())
                assertNull(shadowOf(activity).nextStartedActivity)
                assertTrue(registry.launches.isEmpty())
                state
            }

            restored.resume().postResume().windowFocusChanged(true).topActivityResumed(true)
            compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()
            compose.runOnIdle {
                assertNull(shadowOf(activity).nextStartedActivity)
                assertTrue(registry.launches.isEmpty())
            }
            checkAfterResume(audioState)
        }
    }
}
