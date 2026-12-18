package io.screenstream.core.compose

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.R
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RuntimePermissionHostTest {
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
    @Config(qualifiers = "+w640dp-h320dp-land")
    fun longPermissionMessageScrollsWithoutMovingTheActions(): Unit = with(fixture) {
        withLargeDialogFont {
            launchHost()
            request(RuntimePermission.DeviceAudio)
            compose.checkDialogScroll(
                message = text(R.string.core_permission_device_audio_message),
                title = text(R.string.core_permission_device_audio_title),
                confirm = text(R.string.core_continue),
                dismiss = text(R.string.core_permission_not_now),
            )
            compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
            request(RuntimePermission.RecordAudio)
            compose.checkDialogScroll(
                message = text(R.string.core_permission_audio_message),
                title = text(R.string.core_permission_audio_title),
                confirm = text(R.string.core_continue),
                dismiss = text(R.string.core_permission_not_now),
            )
            compose.onNodeWithText(text(R.string.core_continue)).performClick()
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        }
    }

    @Test
    fun admissionHonorsActivityStateAndTheSharedSlot(): Unit = with(fixture) {
        launchHost()
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.runOnIdle {
            assertFalse(permissions.tryRequest(RuntimePermission.Microphone))
            assertTrue(permissions.isGranted(RuntimePermission.Notifications))
            assertFalse(permissions.tryRequest(RuntimePermission.Notifications))
            assertTrue(historyUpdates.isEmpty())
        }

        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        assertEquals(PermissionState.Requestable, audioState.value)
        request(RuntimePermission.Microphone)
        compose.runOnIdle {
            assertSame(audioState, permissions.state(RuntimePermission.Microphone))
            assertSame(audioState, permissions.state(RuntimePermission.DeviceAudio))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertFalse(permissions.tryRequest(RuntimePermission.DeviceAudio))
            assertFalse(permissions.tryRequest(RuntimePermission.Microphone))
            assertNotSame(audioState, permissions.state(RuntimePermission.Notifications))
            assertTrue(permissions.tryRequest(RuntimePermission.Notifications))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertEquals(listOf(Triple(1, Manifest.permission.POST_NOTIFICATIONS, false)), historyUpdates)
        }
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()
        assertTrue(registry.launches.isEmpty())
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
    }

    @Test
    fun acceptedRequestsRefreshObservedPermissionStates(): Unit = with(fixture) {
        historySeed.value = setOf(Manifest.permission.RECORD_AUDIO)
        shadowOf(application).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        val notificationState = compose.runOnIdle { permissions.state(RuntimePermission.Notifications) }
        assertEquals(PermissionState.SettingsSuggested, audioState.value)
        assertEquals(PermissionState.Granted, notificationState.value)

        compose.runOnIdle {
            assertFalse(RuntimePermission.LocalNetwork.isRequired(application))
            assertEquals(PackageManager.PERMISSION_GRANTED, application.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK))
            assertTrue(permissions.tryRequest(RuntimePermission.LocalNetwork))
            assertTrue(historyUpdates.isEmpty())

            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertTrue(permissions.tryRequest(RuntimePermission.Microphone))
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
        }
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertDoesNotExist()
        checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        assertTrue(registry.launches.isEmpty())

        compose.runOnIdle {
            shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(PermissionState.Granted, notificationState.value)
            assertTrue(permissions.tryRequest(RuntimePermission.DeviceAudio))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertEquals(PermissionState.Requestable, notificationState.value)
        }
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    @Test
    fun successfulResultDoesNotClearHistoryWhenTheLiveGrantIsDenied(): Unit = with(fixture) {
        historySeed.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val launchObservations = listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true))
        compose.runOnIdle {
            assertEquals(launchObservations, historyUpdates)
            assertEquals(PermissionState.Requesting, audioState.value)
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        compose.runOnIdle { registry.reply(Activity.RESULT_OK, permissionResult(granted = true)) }
        compose.runOnIdle {
            assertFalse(permissions.isGranted(RuntimePermission.Microphone))
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertEquals(launchObservations, historyUpdates)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    @Test
    fun cancelledPermissionResultSettlesWithoutRecordingRationale() {
        fixture.checkMissingAudioResult(Activity.RESULT_CANCELED, fixture.permissionResult(granted = false))
    }

    @Test
    fun emptyPermissionResultSettlesWithoutRecordingRationale() {
        fixture.checkMissingAudioResult(Activity.RESULT_OK, Intent())
    }

    @Test
    fun unrelatedPermissionResultSettlesWithoutRecordingRationale() {
        val notifications = fixture.permissionResult(granted = false, name = Manifest.permission.POST_NOTIFICATIONS)
        fixture.checkMissingAudioResult(Activity.RESULT_OK, notifications)
    }

    private fun PermissionHostFixture.checkMissingAudioResult(resultCode: Int, data: Intent) {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        val activityScenario = checkNotNull(scenario)
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        compose.runOnIdle {
            assertTrue(historyUpdates.isEmpty())
            assertEquals(PermissionState.Requesting, audioState.value)
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        }

        activityScenario.onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        compose.runOnIdle { registry.reply(resultCode, data) }
        compose.runOnIdle {
            assertEquals(PermissionState.Requestable, audioState.value)
            assertTrue(historyUpdates.isEmpty())
        }
        activityScenario.onActivity { it.permissionsWithRationale.clear() }
        assertEquals(1, registry.launches.size)
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    @Test
    fun returningFromSettingsWithAGrantClearsHistoryAndSettlesTheSlot(): Unit = with(fixture) {
        val audioState = openAudioSettings()

        val activityScenario = checkNotNull(scenario)
        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
            assertEquals(PermissionState.Granted, audioState.value)
            shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    @Test
    fun returningFromSettingsWithoutAGrantSettlesWithoutOpeningSettingsAgain(): Unit = with(fixture) {
        val audioState = openAudioSettings()
        val activityScenario = checkNotNull(scenario)

        activityScenario.moveToState(Lifecycle.State.STARTED)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertFalse(permissions.isGranted(RuntimePermission.Microphone))
            assertTrue(historyUpdates.isEmpty())
        }
        activityScenario.onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    @Test
    fun missingSettingsActivityReleasesTheSlot() {
        fixture.assertSettingsLaunchFailure(ActivityNotFoundException("settings unavailable"))
    }

    @Test
    fun deniedSettingsLaunchReleasesTheSlot() {
        fixture.assertSettingsLaunchFailure(SecurityException("settings denied"))
    }

    private fun PermissionHostFixture.assertSettingsLaunchFailure(failure: RuntimeException) {
        historySeed.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity {
            it.settingsLaunchFailure = failure
        }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()

        activityScenario.onActivity {
            assertAppDetailsIntent(it.rejectedSettingsIntent)
            assertNull(shadowOf(it).nextStartedActivity)
        }
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertTrue(historyUpdates.isEmpty())
        }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertDoesNotExist()
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
    }

    @Test
    @Config(sdk = [32, 34])
    fun disabledNotificationsOfferNotificationSettingsWhenGrantIsHeldOrUnneeded(): Unit = with(fixture) {
        // On API 34, a held runtime grant with app-wide notifications disabled is a defensive input.
        setNotificationsEnabled(false)
        if (Build.VERSION.SDK_INT < 33) shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        val notificationState = compose.runOnIdle { permissions.state(RuntimePermission.Notifications) }
        assertEquals(PermissionState.Requesting, notificationState.value)
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()
        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity {
            val launched = checkNotNull(shadowOf(it).nextStartedActivity)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, launched.action)
            assertEquals(it.packageName, launched.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            assertNull(shadowOf(it).nextStartedActivity)
        }
        assertTrue(registry.launches.isEmpty())

        activityScenario.moveToState(Lifecycle.State.STARTED)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, notificationState.value)
            assertFalse(permissions.isGranted(RuntimePermission.Notifications))
            if (Build.VERSION.SDK_INT < 33) assertTrue(historyUpdates.isEmpty())
        }
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
    }

    @Test
    fun disabledNotificationsWithADeniedRuntimeGrantOfferTheSystemRequest(): Unit = with(fixture) {
        setNotificationsEnabled(false)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_continue)).performClick()

        val name = Manifest.permission.POST_NOTIFICATIONS
        assertEquals(listOf(name), registry.launches.single().permissions)
        checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        compose.runOnIdle {
            val state = permissions.state(RuntimePermission.Notifications)
            assertEquals(PermissionState.Requesting, state.value)
            // Defensive input: the runtime grant is held while app-wide notifications remain disabled.
            shadowOf(application).grantPermissions(name)
            registry.reply(Activity.RESULT_OK, permissionResult(granted = true, name = name))
            assertEquals(listOf(Triple(1, name, false)), historyUpdates)
            assertEquals(PermissionState.SettingsSuggested, state.value)
            assertFalse(permissions.isGranted(RuntimePermission.Notifications))
        }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertExists()
    }

    @Test
    fun deniedNotificationsWithHistoryOpenNotificationSettingsAndSettleOnResume(): Unit = with(fixture) {
        historySeed.value = setOf(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        setNotificationsEnabled(false)
        launchHost()
        val notificationState = compose.runOnIdle { permissions.state(RuntimePermission.Notifications) }
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()

        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity {
            val launched = checkNotNull(shadowOf(it).nextStartedActivity)
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, launched.action)
            assertEquals(it.packageName, launched.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            assertNull(shadowOf(it).nextStartedActivity)
        }
        compose.runOnIdle {
            assertEquals(PermissionState.Requesting, notificationState.value)
            assertFalse(permissions.tryRequest(RuntimePermission.Microphone))
        }

        activityScenario.moveToState(Lifecycle.State.STARTED)
        assertEquals(PermissionState.Requesting, notificationState.value)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, notificationState.value)
            assertFalse(permissions.isGranted(RuntimePermission.Notifications))
        }
        activityScenario.onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertExists()
    }

    @Test
    fun observedDenialUsesLatestCallbackAndRetainsHistoryAcrossRecreation(): Unit = with(fixture) {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        compose.runOnIdle {
            assertTrue(historyUpdates.isEmpty())
            callbackVersion.value = 2
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        compose.runOnIdle { registry.reply(Activity.RESULT_OK, permissionResult(granted = false)) }
        compose.runOnIdle {
            assertEquals(listOf(Triple(2, Manifest.permission.RECORD_AUDIO, true)), historyUpdates)
            assertEquals(PermissionState.Requestable, audioState.value)
        }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        compose.runOnIdle { assertEquals(PermissionState.SettingsSuggested, audioState.value) }

        checkNotNull(scenario).recreate()
        compose.runOnIdle {
            assertTrue(committedHistorySeed.isEmpty())
            assertEquals(PermissionState.SettingsSuggested, permissions.state(RuntimePermission.RecordAudio).value)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    @Test
    fun idleResumeClearsHistoryForConfirmedRuntimeGrantsOncePerAndroidPermission(): Unit = with(fixture) {
        historySeed.value = setOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
            "unknown.permission",
        )
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        val audioState = compose.runOnIdle {
            assertTrue(historyUpdates.isEmpty())
            permissions.state(RuntimePermission.Microphone)
        }
        val activityScenario = checkNotNull(scenario)
        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
        )
        setNotificationsEnabled(false)
        activityScenario.moveToState(Lifecycle.State.RESUMED)

        val expectedObservationCounts = mapOf(
            Triple(1, Manifest.permission.POST_NOTIFICATIONS, false) to 1,
            Triple(1, Manifest.permission.RECORD_AUDIO, false) to 1,
        )
        compose.runOnIdle {
            assertEquals(expectedObservationCounts, historyUpdates.groupingBy { it }.eachCount())
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(PermissionState.SettingsSuggested, permissions.state(RuntimePermission.Notifications).value)
        }

        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(expectedObservationCounts, historyUpdates.groupingBy { it }.eachCount())
            assertEquals(PermissionState.Requestable, audioState.value)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
        assertTrue(registry.launches.isEmpty())
    }

    @Test
    fun throwingRationaleObserverDoesNotInterruptLaunchOrSettlement(): Unit = with(fixture) {
        historyUpdateFailure = IllegalStateException("Fixture rationale observation failure")
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true)), historyUpdates)
            assertEquals(PermissionState.Requesting, audioState.value)
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            registry.reply(Activity.RESULT_OK, permissionResult(granted = true))
            assertEquals(
                listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true), Triple(1, Manifest.permission.RECORD_AUDIO, false)),
                historyUpdates,
            )
            assertEquals(PermissionState.Granted, audioState.value)
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    @Test
    fun confirmationIsDisabledUntilTheActivityResumes(): Unit = with(fixture) {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.Microphone)
        val confirmMatcher = hasText(text(R.string.core_continue))
        val confirm = compose.onNode(confirmMatcher)
        confirm.assertIsEnabled()
        val dialogSemantics = checkNotNull(confirm.fetchSemanticsNode().root).semanticsOwner
        val activityScenario = checkNotNull(scenario)

        activityScenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnIdle {
            // Inspect the same dialog while the test rule cannot look it up globally.
            val pausedConfirm = dialogSemantics.getAllSemanticsNodes(mergingEnabled = true).single(confirmMatcher::matches)
            assertTrue(isNotEnabled().matches(pausedConfirm))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertTrue(registry.launches.isEmpty())
        }

        activityScenario.moveToState(Lifecycle.State.RESUMED)
        confirm.assertIsEnabled().performClick()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
    }

    @Test
    fun confirmingAfterALiveGrantSettlesWithoutLaunchingPermissionUi(): Unit = with(fixture) {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.Microphone)
        compose.runOnIdle {
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            assertTrue(permissions.isGranted(RuntimePermission.Microphone))
            assertEquals(PermissionState.Requesting, audioState.value)
        }

        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
            shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        assertTrue(registry.launches.isEmpty())
        checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        request(RuntimePermission.Notifications)
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
    }

    @Test
    fun resumingWithNewGrantDismissesTheExplanationAndFreesTheSlot(): Unit = with(fixture) {
        launchHost()
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertExists()
        compose.runOnIdle { assertEquals(PermissionState.Requesting, permissions.state(RuntimePermission.DeviceAudio).value) }
        val activityScenario = checkNotNull(scenario)
        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        activityScenario.moveToState(Lifecycle.State.RESUMED)

        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(PermissionState.Granted, permissions.state(RuntimePermission.DeviceAudio).value) }
        assertTrue(registry.launches.isEmpty())
        val notificationState = compose.runOnIdle { permissions.state(RuntimePermission.Notifications) }
        assertEquals(PermissionState.Granted, notificationState.value)
        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle { assertEquals(PermissionState.Requestable, notificationState.value) }
        request(RuntimePermission.Notifications)
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
    }

    @Test
    fun launcherFailureClearsTheSlotAndLaterRequestCanProceed(): Unit = with(fixture) {
        launchHost()
        registry.launchFailure = IllegalStateException("Fixture launch failure")
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(PermissionState.Requestable, permissions.state(RuntimePermission.Microphone).value)
            assertFalse(permissions.isGranted(RuntimePermission.Microphone))
        }
        registry.launchFailure = null
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(2, registry.launches.size)
        compose.runOnIdle {
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            registry.reply(Activity.RESULT_OK, permissionResult(granted = true))
            assertEquals(PermissionState.Granted, permissions.state(RuntimePermission.RecordAudio).value)
        }
    }

    @Test
    fun readingRuntimePermissionsOutsideAProviderFails() {
        withTestComposition { composition ->
            assertFailsWith<IllegalStateException> {
                composition.setContent { LocalRuntimePermissions.current }
            }
        }
    }

    @Test
    fun mountingWithoutAnActivityFails() {
        withTestComposition { composition ->
            assertFailsWith<IllegalStateException> {
                composition.setContent {
                    CompositionLocalProvider(LocalActivity provides null) {
                        RuntimePermissionHost(emptySet(), { _, _ -> }) {}
                    }
                }
            }
        }
    }

    @Test
    fun audioRequestsExplainTheSelectedSourceAndBackFreesTheSlot(): Unit = with(fixture) {
        launchHost()
        val explanations = listOf(
            Triple(RuntimePermission.RecordAudio, R.string.core_permission_audio_title, R.string.core_permission_audio_message),
            Triple(RuntimePermission.Microphone, R.string.core_permission_microphone_title, R.string.core_permission_microphone_message),
            Triple(RuntimePermission.DeviceAudio, R.string.core_permission_device_audio_title, R.string.core_permission_device_audio_message),
        )
        for ((permission, title, message) in explanations) {
            request(permission)
            compose.onNodeWithText(text(title)).assertExists()
            compose.onNodeWithText(text(message)).assertExists()
            Espresso.pressBack()
            compose.onNodeWithText(text(title)).assertDoesNotExist()
            compose.runOnIdle { assertEquals(PermissionState.Requestable, permissions.state(permission).value) }
        }
        assertTrue(registry.launches.isEmpty())
        assertTrue(historyUpdates.isEmpty())
    }

    @Test
    @Config(sdk = [37], qualifiers = "en")
    fun localNetworkExplanationFollowsTheObservedRationale(): Unit = with(fixture) {
        val name = Manifest.permission.ACCESS_LOCAL_NETWORK
        val info = application.applicationInfo
        val originalTarget = info.targetSdkVersion
        try {
            info.targetSdkVersion = 37
            shadowOf(application).denyPermissions(name)
            launchHost()
            val owner = checkNotNull(scenario)
            owner.onActivity { assertEquals(37, it.applicationInfo.targetSdkVersion) }
            val state = compose.runOnIdle { permissions.state(RuntimePermission.LocalNetwork) }
            assertEquals(PermissionState.Requestable, state.value)
            request(RuntimePermission.LocalNetwork)
            compose.onNodeWithText(text(R.string.core_permission_local_network_title)).assertExists()
            compose.onNodeWithText(text(R.string.core_permission_local_network_message)).assertExists()
            compose.onNodeWithText(text(R.string.core_continue)).performClick()
            assertEquals(listOf(name), registry.launches.single().permissions)
            assertEquals(PermissionState.Requesting, state.value)
            owner.onActivity { it.permissionsWithRationale.add(name) }
            compose.runOnIdle { registry.reply(Activity.RESULT_OK, permissionResult(granted = false, name = name)) }
            assertEquals(listOf(Triple(1, name, true)), historyUpdates)
            assertEquals(PermissionState.Requestable, state.value)
            owner.onActivity { it.permissionsWithRationale.clear() }
            request(RuntimePermission.LocalNetwork)
            compose.onNodeWithText(text(R.string.core_permission_local_network_off_title)).assertExists()
            compose.onNodeWithText(text(R.string.core_permission_local_network_settings_message)).assertExists()
            compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()
            owner.onActivity {
                assertAppDetailsIntent(shadowOf(it).nextStartedActivity)
                assertNull(shadowOf(it).nextStartedActivity)
            }
            assertEquals(PermissionState.Requesting, state.value)
            owner.moveToState(Lifecycle.State.STARTED)
            owner.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { assertEquals(PermissionState.SettingsSuggested, state.value) }
            assertEquals(1, registry.launches.size)
            request(RuntimePermission.Microphone)
        } finally {
            info.targetSdkVersion = originalTarget
        }
    }

    @Test
    fun synchronousResultDuringLaunchSettlesTheRequestOnce(): Unit = with(fixture) {
        launchHost()
        val state = compose.runOnIdle { permissions.state(RuntimePermission.Microphone) }
        registry.onRequest = {
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            registry.reply(Activity.RESULT_OK, permissionResult(granted = true))
        }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        compose.runOnIdle {
            assertEquals(PermissionState.Granted, state.value)
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), historyUpdates)
            shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        }
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        request(RuntimePermission.DeviceAudio)
    }

    @Test
    fun throwingHistoryUpdateStillRecordsTheRecommendationLocally(): Unit = with(fixture) {
        launchHost()
        historyUpdateFailure = IllegalStateException("history unavailable")
        val owner = checkNotNull(scenario)
        owner.onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true)), historyUpdates)
        owner.onActivity { it.permissionsWithRationale.clear() }
        compose.runOnIdle { registry.reply(Activity.RESULT_OK, permissionResult(granted = false)) }
        request(RuntimePermission.RecordAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        assertEquals(1, registry.launches.size)
    }
}
