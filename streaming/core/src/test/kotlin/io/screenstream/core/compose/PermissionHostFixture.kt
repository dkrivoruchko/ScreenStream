package io.screenstream.core.compose

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import io.screenstream.core.R
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import kotlinx.coroutines.flow.StateFlow
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class PermissionHostFixture {
    val compose = createEmptyComposeRule()
    val application: Application get() = RuntimeEnvironment.getApplication()
    val historySeed = mutableStateOf(emptySet<String>())
    val callbackVersion = mutableStateOf(1)
    val showMicrophoneButton = mutableStateOf(true)
    val historyUpdates = mutableListOf<Triple<Int, String, Boolean>>()
    var historyUpdateFailure: Exception? = null
    val registry = RecordingPermissionRegistry()
    lateinit var permissions: RuntimePermissions
    lateinit var committedHistorySeed: Set<String>
    var scenario: ActivityScenario<RuntimePermissionHostTestActivity>? = null

    fun initialize() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        setNotificationsEnabled(true)
    }

    fun close() {
        try {
            scenario?.close()
        } finally {
            RuntimePermissionHostTestActivity.content = null
            RuntimePermissionHostTestActivity.beforeRestoredContent = null
        }
    }

    fun text(resource: Int): String = application.getString(resource)

    fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(application.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    fun permissionResult(granted: Boolean, name: String = Manifest.permission.RECORD_AUDIO): Intent =
        Intent(RequestMultiplePermissions.ACTION_REQUEST_PERMISSIONS)
            .putExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS, arrayOf(name))
            .putExtra(
                RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS,
                intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED),
            )

    fun openAudioSettings(): StateFlow<PermissionState> {
        historySeed.value = setOf(Manifest.permission.RECORD_AUDIO)
        launchHost()
        val audioState = confirmAudioSettings()
        checkNotNull(scenario).onActivity(::assertSingleAudioSettingsLaunch)
        return audioState
    }

    fun confirmAudioSettings(): StateFlow<PermissionState> {
        val audioState = compose.runOnIdle { permissions.state(RuntimePermission.RecordAudio) }
        request(RuntimePermission.DeviceAudio)
        compose.onNodeWithText(text(R.string.core_permission_open_settings)).performClick()
        assertTrue(registry.launches.isEmpty())
        assertEquals(PermissionState.Requesting, audioState.value)
        return audioState
    }

    fun assertSingleAudioSettingsLaunch(activity: RuntimePermissionHostTestActivity) {
        assertAppDetailsIntent(shadowOf(activity).nextStartedActivity)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    fun assertAppDetailsIntent(intent: Intent?) {
        val launched = checkNotNull(intent)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, launched.action)
        assertEquals("package:${application.packageName}", launched.dataString)
    }

    fun request(permission: RuntimePermission) {
        compose.runOnIdle { assertTrue(permissions.tryRequest(permission)) }
        compose.waitForIdle()
    }

    fun launchHost(useActivityRegistry: Boolean = false) {
        installHostContent(useActivityRegistry)
        shadowOf(application.packageManager).addActivityIfNotPresent(ComponentName(application, RuntimePermissionHostTestActivity::class.java))
        scenario = ActivityScenario.launch(RuntimePermissionHostTestActivity::class.java)
        compose.waitForIdle()
    }

    fun installHostContent(useActivityRegistry: Boolean = false, onHostCommitted: (Activity?) -> Unit = {}) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val content: @Composable () -> Unit = {
            val version = callbackVersion.value
            val seed = historySeed.value
            val activity = LocalActivity.current
            SideEffect {
                committedHistorySeed = seed
                onHostCommitted(activity)
            }
            RuntimePermissionHost(
                initialRationaleHistory = seed,
                onRationaleHistoryUpdate = { permissionName, inHistory ->
                    historyUpdates.add(Triple(version, permissionName, inHistory))
                    historyUpdateFailure?.let { throw it }
                },
            ) {
                val current = LocalRuntimePermissions.current
                SideEffect { permissions = current }
                if (useActivityRegistry && showMicrophoneButton.value) {
                    TextButton(onClick = { check(current.tryRequest(RuntimePermission.Microphone)) }) {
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

internal class RecordingPermissionRegistry : ActivityResultRegistry() {
    data class Launch(val requestCode: Int, val permissions: List<String>)

    val launches = mutableListOf<Launch>()
    var launchFailure: RuntimeException? = null
    var onRequest: () -> Unit = {}

    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
        val permissions = (input as Array<*>).map { it as String }
        launches.add(Launch(requestCode, permissions))
        launchFailure?.let { throw it }
        onRequest()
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
