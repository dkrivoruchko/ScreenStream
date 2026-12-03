package io.screenstream.core.compose

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.R
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.coroutines.EmptyCoroutineContext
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

    @get:Rule
    val compose = createEmptyComposeRule()

    private val application: Application get() = RuntimeEnvironment.getApplication()
    private val history = mutableStateOf(emptySet<String>())
    private val callbackVersion = mutableStateOf(1)
    private val showOrigin = mutableStateOf(true)
    private val observations = mutableListOf<Triple<Int, String, Boolean>>()
    private var observationFailure: Exception? = null
    private val registry = RecordingPermissionRegistry()
    private lateinit var permissions: RuntimePermissions
    private lateinit var committedHistorySeed: Set<String>
    private var scenario: ActivityScenario<RuntimePermissionHostTestActivity>? = null

    @Before
    fun setUp() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        setNotificationsEnabled(true)
    }

    @After
    fun tearDown() {
        scenario?.close()
        RuntimePermissionHostTestActivity.content = null
        RuntimePermissionHostTestActivity.beforeRestoredContent = null
    }

    // Cases: CORE-PERM-04, CORE-PERM-05
    @Test
    fun initialNotificationOfferIsNotRepeatedAfterDismissalAndRecreation() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()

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

    // Cases: CORE-PERM-04, CORE-PERM-07
    @Test
    fun admissionHonorsActivityStateAndTheSharedSlot() {
        launchHost()
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.runOnIdle {
            assertFalse(permissions.tryRequest(RuntimePermission.Microphone))
            assertTrue(permissions.isGranted(RuntimePermission.Notifications))
            assertFalse(permissions.tryRequest(RuntimePermission.Notifications))
            assertTrue(observations.isEmpty())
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
            assertTrue(permissions.tryRequest(RuntimePermission.Notifications))
            assertEquals(PermissionState.Requesting, audioState.value)
            assertEquals(listOf(Triple(1, Manifest.permission.POST_NOTIFICATIONS, false)), observations)
        }
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()
        assertTrue(registry.launches.isEmpty())
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
    }

    // Cases: CORE-PERM-04, CORE-PERM-06, CORE-PERM-07
    @Test
    fun successfulRequestsRefreshPreviouslyObservedState() {
        history.value = setOf(Manifest.permission.RECORD_AUDIO)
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
            assertTrue(observations.isEmpty())

            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertTrue(permissions.tryRequest(RuntimePermission.Microphone))
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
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

    // Cases: CORE-PERM-05, CORE-PERM-06, CORE-PERM-07
    @Test
    fun submittedRequestOutlivesOriginAndRecreationAndUpdatesAllAudioAliases() {
        launchHost(useActivityRegistry = true)
        compose.onNodeWithText("Request microphone").performClick()
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val activityScenario = checkNotNull(scenario)
        lateinit var originalRegistry: ActivityResultRegistry
        var requestCode = 0
        activityScenario.onActivity {
            originalRegistry = it.activityResultRegistry
            val launched = checkNotNull(shadowOf(it).lastRequestedPermission)
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), launched.requestedPermissions.toList())
            requestCode = launched.requestCode
        }
        compose.runOnIdle { showOrigin.value = false }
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
            assertFalse(permissions.tryRequest(RuntimePermission.Notifications))
        }

        activityScenario.onActivity {
            assertNotSame(originalRegistry, it.activityResultRegistry)
            assertNull(shadowOf(it).lastRequestedPermission)
            shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(it.activityResultRegistry.dispatchResult(requestCode, mapOf(Manifest.permission.RECORD_AUDIO to true)))
        }
        compose.waitForIdle()

        assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
        compose.runOnIdle {
            assertEquals(PermissionState.Granted, notificationState.value)
            listOf(RuntimePermission.Microphone, RuntimePermission.DeviceAudio, RuntimePermission.RecordAudio).forEach {
                assertEquals(PermissionState.Granted, permissions.state(it).value)
                assertTrue(permissions.isGranted(it))
            }
        }
    }

    // Cases: CORE-PERM-05, CORE-PERM-06, CORE-PERM-07
    @Test
    fun rawPermissionResultDeliveredBeforeRegistrationIsParsedAfterRecreation() {
        launchHost(useActivityRegistry = true)
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity { original ->
            val launched = checkNotNull(shadowOf(original).lastRequestedPermission)
            assertEquals(listOf(Manifest.permission.RECORD_AUDIO), launched.requestedPermissions.toList())
            RuntimePermissionHostTestActivity.beforeRestoredContent = { recreated ->
                assertNotSame(original, recreated)
                shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
                assertTrue(
                    recreated.activityResultRegistry.dispatchResult(
                        launched.requestCode,
                        Activity.RESULT_OK,
                        recordAudioPermissionResult(granted = true),
                    ),
                )
                assertTrue(observations.isEmpty())
            }
        }

        activityScenario.recreate()
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
            assertEquals(PermissionState.Granted, permissions.state(RuntimePermission.DeviceAudio).value)
        }
        activityScenario.onActivity { assertNull(shadowOf(it).lastRequestedPermission) }
    }

    // Cases: CORE-PERM-06, CORE-PERM-07
    @Test
    fun successfulResultDoesNotClearHistoryWhenTheLiveGrantIsDenied() {
        history.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        val launchObservations = listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true))
        compose.runOnIdle {
            assertEquals(launchObservations, observations)
            assertEquals(PermissionState.Requesting, audioState.value)
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        compose.runOnIdle { registry.reply(Activity.RESULT_OK, recordAudioPermissionResult(granted = true)) }
        compose.runOnIdle {
            assertFalse(permissions.isGranted(RuntimePermission.Microphone))
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertEquals(launchObservations, observations)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    // Cases: CORE-PERM-07
    @Test
    fun cancelledOrEmptyResultSettlesWithoutRecordingRationale() {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        val results = listOf(
            Activity.RESULT_CANCELED to recordAudioPermissionResult(granted = false),
            Activity.RESULT_OK to Intent(),
        )
        val activityScenario = checkNotNull(scenario)
        for ((resultCode, data) in results) {
            request(RuntimePermission.Microphone)
            compose.onNodeWithText(text(R.string.core_continue)).performClick()
            compose.runOnIdle {
                assertTrue(observations.isEmpty())
                assertEquals(PermissionState.Requesting, audioState.value)
            }

            activityScenario.onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
            compose.runOnIdle { registry.reply(resultCode, data) }
            compose.runOnIdle {
                assertEquals(PermissionState.Requestable, audioState.value)
                assertTrue(observations.isEmpty())
            }
            activityScenario.onActivity { it.permissionsWithRationale.clear() }
        }
        assertEquals(2, registry.launches.size)
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    // Cases: CORE-PERM-06
    @Test
    fun loadedHistoryRemainsASaveableSnapshotAfterTheSeedRecomposes() {
        val initialSeed = setOf(Manifest.permission.RECORD_AUDIO)
        history.value = initialSeed
        launchHost()
        val activityScenario = checkNotNull(scenario)
        lateinit var original: RuntimePermissionHostTestActivity
        activityScenario.onActivity { original = it }
        request(RuntimePermission.DeviceAudio)
        compose.runOnIdle {
            assertEquals(initialSeed, committedHistorySeed)
            history.value = emptySet()
        }

        compose.runOnIdle { assertEquals(emptySet(), committedHistorySeed) }
        activityScenario.onActivity { assertSame(original, it) }
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()

        activityScenario.recreate()
        compose.runOnIdle { assertEquals(emptySet(), committedHistorySeed) }
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    // Cases: CORE-PERM-06, CORE-PERM-07
    @Test
    fun returningFromSettingsWithAGrantClearsHistoryAndSettlesTheSlot() {
        val audioState = openAudioSettings()

        val activityScenario = checkNotNull(scenario)
        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
            assertEquals(PermissionState.Granted, audioState.value)
            shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    // Cases: CORE-PERM-07
    @Test
    fun returningFromSettingsWithoutAGrantSettlesWithoutOpeningSettingsAgain() {
        val audioState = openAudioSettings()
        val activityScenario = checkNotNull(scenario)

        activityScenario.moveToState(Lifecycle.State.STARTED)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertFalse(permissions.isGranted(RuntimePermission.Microphone))
            assertTrue(observations.isEmpty())
        }
        activityScenario.onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertDoesNotExist()
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
    }

    // Cases: CORE-PERM-06, CORE-PERM-07
    @Test
    fun recreatingAfterOpeningSettingsSettlesTheRestoredRequestWithoutRelaunching() {
        withRestoredAudioSettings(grantAudio = true) { audioState ->
            compose.runOnIdle {
                assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
                assertEquals(PermissionState.Granted, audioState.value)
                shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
            }
            request(RuntimePermission.Microphone)
            compose.onNodeWithText(text(R.string.core_continue)).assertExists()
        }
    }

    // Cases: CORE-PERM-07
    @Test
    fun recreatingAfterOpeningSettingsWithoutAGrantDoesNotShowAnotherExplanation() {
        withRestoredAudioSettings(grantAudio = false) { audioState ->
            compose.runOnIdle {
                assertEquals(PermissionState.SettingsSuggested, audioState.value)
                assertTrue(observations.isEmpty())
            }
            request(RuntimePermission.Microphone)
            compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        }
    }

    // Cases: CORE-PERM-07
    @Test
    fun settingsLaunchFailureSettlesAndReleasesTheSlot() {
        history.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        val activityScenario = checkNotNull(scenario)
        activityScenario.onActivity {
            it.settingsLaunchFailure = ActivityNotFoundException("Fixture settings launch failure")
        }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()

        activityScenario.onActivity {
            assertAudioSettingsIntent(it.rejectedSettingsIntent)
            assertNull(shadowOf(it).nextStartedActivity)
        }
        compose.runOnIdle {
            assertEquals(PermissionState.SettingsSuggested, audioState.value)
            assertTrue(observations.isEmpty())
        }
        assertTrue(registry.launches.isEmpty())
        compose.onNodeWithText(text(R.string.core_permission_microphone_title)).assertDoesNotExist()
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_device_audio_title)).assertExists()
    }

    // Cases: CORE-PERM-04, CORE-PERM-07
    @Test
    @Config(sdk = [32, 34])
    fun disabledNotificationsOfferAppSettingsWhenTheRuntimeGrantIsHeldOrUnnecessary() {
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
            if (Build.VERSION.SDK_INT < 33) assertTrue(observations.isEmpty())
        }
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertDoesNotExist()
    }

    // Cases: CORE-PERM-04
    @Test
    fun disabledNotificationsWithADeniedRuntimeGrantOfferTheSystemRequest() {
        setNotificationsEnabled(false)
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
        compose.onNodeWithText(text(R.string.core_continue)).performClick()

        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), registry.launches.single().permissions)
        checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivity) }
    }

    // Cases: CORE-PERM-07
    @Test
    fun deniedNotificationsWithRationaleHistoryOpenAppSettingsAndSettleOnResume() {
        history.value = setOf(Manifest.permission.POST_NOTIFICATIONS)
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

    // Cases: CORE-PERM-06, CORE-PERM-07
    @Test
    fun observedRationaleUpdatesLocalHistoryBeforeAnyPersistenceAndRefreshesCallback() {
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        compose.runOnIdle {
            assertTrue(observations.isEmpty())
            callbackVersion.value = 2
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        compose.runOnIdle { registry.reply(Activity.RESULT_OK, recordAudioPermissionResult(granted = false)) }
        compose.runOnIdle {
            assertEquals(listOf(Triple(2, Manifest.permission.RECORD_AUDIO, true)), observations)
            assertEquals(PermissionState.Requestable, audioState.value)
        }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).assertExists()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        compose.runOnIdle { assertEquals(PermissionState.SettingsSuggested, audioState.value) }
    }

    // Cases: CORE-PERM-06
    @Test
    fun idleResumeClearsHistoryForConfirmedRuntimeGrantsOncePerAndroidPermission() {
        history.value = setOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_LOCAL_NETWORK,
        )
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launchHost()
        compose.onNodeWithText(text(R.string.core_permission_not_now)).performClick()
        val audioState = compose.runOnIdle {
            assertTrue(observations.isEmpty())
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
            assertEquals(expectedObservationCounts, observations.groupingBy { it }.eachCount())
            assertEquals(PermissionState.Granted, audioState.value)
            assertEquals(PermissionState.SettingsSuggested, permissions.state(RuntimePermission.Notifications).value)
        }

        activityScenario.moveToState(Lifecycle.State.STARTED)
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        activityScenario.moveToState(Lifecycle.State.RESUMED)
        compose.runOnIdle {
            assertEquals(expectedObservationCounts, observations.groupingBy { it }.eachCount())
            assertEquals(PermissionState.Requestable, audioState.value)
        }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
        assertTrue(registry.launches.isEmpty())
    }

    // Cases: CORE-PERM-06, CORE-PERM-07
    @Test
    fun throwingRationaleObserverDoesNotInterruptLaunchOrSettlement() {
        observationFailure = IllegalStateException("Fixture rationale observation failure")
        launchHost()
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        checkNotNull(scenario).onActivity { it.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO) }
        request(RuntimePermission.Microphone)
        compose.onNodeWithText(text(R.string.core_continue)).performClick()
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), registry.launches.single().permissions)
        compose.runOnIdle {
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true)), observations)
            assertEquals(PermissionState.Requesting, audioState.value)
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
            registry.reply(Activity.RESULT_OK, recordAudioPermissionResult(granted = true))
            assertEquals(
                listOf(Triple(1, Manifest.permission.RECORD_AUDIO, true), Triple(1, Manifest.permission.RECORD_AUDIO, false)),
                observations,
            )
            assertEquals(PermissionState.Granted, audioState.value)
        }

        checkNotNull(scenario).onActivity { it.permissionsWithRationale.clear() }
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_continue)).assertExists()
    }

    // Cases: CORE-PERM-07
    @Test
    fun confirmationIsDisabledUntilTheActivityResumes() {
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

    // Cases: CORE-PERM-07
    @Test
    fun confirmingAfterALiveGrantSettlesWithoutLaunchingPermissionUi() {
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
            assertEquals(listOf(Triple(1, Manifest.permission.RECORD_AUDIO, false)), observations)
            shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        assertTrue(registry.launches.isEmpty())
        checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        request(RuntimePermission.Notifications)
        compose.onNodeWithText(text(R.string.core_permission_notifications_title)).assertExists()
    }

    // Cases: CORE-PERM-07
    @Test
    fun resumingWithNewGrantDismissesTheExplanationAndFreesTheSlot() {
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

    // Cases: CORE-PERM-07
    @Test
    fun launcherFailureClearsTheSlotAndLaterRequestCanProceed() {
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
    }

    // Cases: CORE-PERM-08
    @Test
    fun readingRuntimePermissionsOutsideAProviderFails() {
        val recomposer = Recomposer(EmptyCoroutineContext)
        val composition = Composition(object : AbstractApplier<Unit>(Unit) {
            override fun insertTopDown(index: Int, instance: Unit) = Unit
            override fun insertBottomUp(index: Int, instance: Unit) = Unit
            override fun remove(index: Int, count: Int) = Unit
            override fun move(from: Int, to: Int, count: Int) = Unit
            override fun onClear() = Unit
        }, recomposer)
        try {
            assertFailsWith<IllegalStateException> {
                composition.setContent { LocalRuntimePermissions.current }
            }
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
    }

    private fun text(resource: Int): String = application.getString(resource)

    private fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(application.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    private fun recordAudioPermissionResult(granted: Boolean): Intent =
        Intent(RequestMultiplePermissions.ACTION_REQUEST_PERMISSIONS)
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(Manifest.permission.RECORD_AUDIO))
            .putExtra(
                RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS,
                intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED),
            )

    private fun openAudioSettings(): StateFlow<PermissionState> {
        history.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = confirmAudioSettings()
        checkNotNull(scenario).onActivity(::assertSingleAudioSettingsLaunch)
        return audioState
    }

    private fun withRestoredAudioSettings(grantAudio: Boolean, checkAfterResume: (StateFlow<PermissionState>) -> Unit) {
        history.value = setOf(Manifest.permission.RECORD_AUDIO)
        var committedActivity: Activity? = null
        installHostContent(onHostCommitted = { committedActivity = it })
        val savedState = Bundle()
        val originalActivity = Robolectric.buildActivity(RuntimePermissionHostTestActivity::class.java).use { original ->
            original.setup()
            val activity = original.get()
            confirmAudioSettings()
            assertSingleAudioSettingsLaunch(activity)
            original.topActivityResumed(false).pause().stop().saveInstanceState(savedState)
            activity
        }
        if (grantAudio) {
            shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        }

        Robolectric.buildActivity(RuntimePermissionHostTestActivity::class.java).use { restored ->
            // ActivityScenario.recreate() resumes both instances before returning to the previous state.
            restored.create(savedState).start().restoreInstanceState(savedState).postCreate(savedState).visible()
            val activity = restored.get()
            assertNotSame(originalActivity, activity)
            compose.waitUntil("the recreated host commits its composition", 5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                committedActivity === activity
            }
            val audioState = compose.runOnUiThread {
                assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
                assertEquals(grantAudio, permissions.isGranted(RuntimePermission.RecordAudio))
                val state = permissions.state(RuntimePermission.RecordAudio)
                assertEquals(PermissionState.Requesting, state.value)
                assertTrue(observations.isEmpty())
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

    private fun confirmAudioSettings(): StateFlow<PermissionState> {
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()
        assertTrue(registry.launches.isEmpty())
        assertEquals(PermissionState.Requesting, audioState.value)
        return audioState
    }

    private fun assertSingleAudioSettingsLaunch(activity: RuntimePermissionHostTestActivity) {
        assertAudioSettingsIntent(shadowOf(activity).nextStartedActivity)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun assertAudioSettingsIntent(intent: Intent?) {
        val launched = checkNotNull(intent)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched.action)
        assertEquals("package:${application.packageName}", launched.dataString)
    }

    private fun request(permission: RuntimePermission) {
        compose.runOnIdle { assertTrue(permissions.tryRequest(permission)) }
        compose.waitForIdle()
    }

    private fun launchHost(useActivityRegistry: Boolean = false) {
        installHostContent(useActivityRegistry)
        shadowOf(application.packageManager).addActivityIfNotPresent(ComponentName(application, RuntimePermissionHostTestActivity::class.java))
        scenario = ActivityScenario.launch(RuntimePermissionHostTestActivity::class.java)
        compose.waitForIdle()
    }

    private fun installHostContent(useActivityRegistry: Boolean = false, onHostCommitted: (Activity?) -> Unit = {}) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val content: @Composable () -> Unit = {
            val version = callbackVersion.value
            val seed = history.value
            val activity = LocalActivity.current
            SideEffect {
                committedHistorySeed = seed
                onHostCommitted(activity)
            }
            RuntimePermissionHost(
                initialRationaleHistory = seed,
                onRationaleObserved = { permission, observed ->
                    observations.add(Triple(version, permission, observed))
                    observationFailure?.let { throw it }
                },
            ) {
                permissions = LocalRuntimePermissions.current
                if (useActivityRegistry && showOrigin.value) {
                    TextButton(onClick = { check(permissions.tryRequest(RuntimePermission.Microphone)) }) {
                        Text("Request microphone")
                    }
                }
            }
        }
        RuntimePermissionHostTestActivity.content = {
            if (useActivityRegistry) content()
            else CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, content = content)
        }
    }
}

private class RecordingPermissionRegistry : ActivityResultRegistry() {
    data class Launch(val requestCode: Int, val permissions: List<String>)

    val launches = mutableListOf<Launch>()
    var launchFailure: RuntimeException? = null

    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
        val permissions = (input as Array<*>).map { it as String }
        launches.add(Launch(requestCode, permissions))
        launchFailure?.let { throw it }
    }

    fun reply(resultCode: Int, data: Intent?) {
        assertTrue(dispatchResult(launches.last().requestCode, resultCode, data))
    }
}

internal class RuntimePermissionHostTestActivity : ComponentActivity() {
    val permissionsWithRationale = mutableSetOf<String>()
    var settingsLaunchFailure: RuntimeException? = null
    var rejectedSettingsIntent: Intent? = null

    override fun shouldShowRequestPermissionRationale(permission: String): Boolean = permission in permissionsWithRationale

    override fun startActivity(intent: Intent) {
        settingsLaunchFailure?.let {
            rejectedSettingsIntent = intent
            throw it
        }
        super.startActivity(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) beforeRestoredContent?.invoke(this)
        setContent { MaterialTheme { checkNotNull(content).invoke() } }
    }

    internal companion object {
        var content: (@Composable () -> Unit)? = null
        var beforeRestoredContent: ((RuntimePermissionHostTestActivity) -> Unit)? = null
    }
}
