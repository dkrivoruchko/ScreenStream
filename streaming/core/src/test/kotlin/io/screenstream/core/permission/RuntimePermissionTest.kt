package io.screenstream.core.permission

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class RuntimePermissionTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    @Config(sdk = [32, 33])
    fun notificationsRequireAppEnablementAndAnyRequiredGrant() = withActivity { activity ->
        val permission = RuntimePermission.Notifications
        val name = Manifest.permission.POST_NOTIFICATIONS
        val required = Build.VERSION.SDK_INT >= 33
        assertEquals(name, permission.androidPermission)
        assertEquals(required, permission.isRequired(app))
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        for (enabled in listOf(true, false)) {
            manager.setNotificationsEnabled(enabled)
            for (held in listOf(false, true)) {
                val case = "enabled=$enabled, grant=$held"
                setGrant(activity, name, held)
                val needsGrant = required && !held
                val needsSettings = !enabled && !needsGrant
                assertEquals(enabled && !needsGrant, permission.isGranted(app), case)
                assertEquals(enabled && !needsGrant, permission.isGranted(activity), case)
                activity.rationaleFor = name
                assertEquals(needsGrant, permission.shouldShowRationale(activity), case)
                assertEquals(needsSettings, permission.suggestsSettings(activity, setOf(name)), case)
                activity.rationaleFor = null
                assertFalse(permission.shouldShowRationale(activity), case)
                assertEquals(needsSettings, permission.suggestsSettings(activity, emptySet()), case)
                assertEquals(needsSettings || needsGrant, permission.suggestsSettings(activity, setOf(name)), case)
            }
        }
    }

    @Test
    @Config(sdk = [36, 37])
    fun localNetworkChecksBothDeviceAndTargetForGrantAndRationale() = withActivity { activity ->
        val permission = RuntimePermission.LocalNetwork
        val name = Manifest.permission.ACCESS_LOCAL_NETWORK
        val appTarget = app.applicationInfo.targetSdkVersion
        val activityTarget = activity.applicationInfo.targetSdkVersion
        assertEquals(name, permission.androidPermission)
        try {
            for (target in listOf(36, 37)) {
                app.applicationInfo.targetSdkVersion = target
                activity.applicationInfo.targetSdkVersion = target
                val required = Build.VERSION.SDK_INT >= 37 && target >= 37
                assertEquals(required, permission.isRequired(app), "target=$target")
                for (held in listOf(false, true)) {
                    val case = "target=$target, grant=$held"
                    setGrant(activity, name, held)
                    val denied = required && !held
                    assertEquals(!denied, permission.isGranted(app), case)
                    assertEquals(!denied, permission.isGranted(activity), case)
                    activity.rationaleFor = name
                    assertTrue(ActivityCompat.shouldShowRequestPermissionRationale(activity, name), case)
                    assertEquals(denied, permission.shouldShowRationale(activity), case)
                    assertFalse(permission.suggestsSettings(activity, setOf(name)), case)
                    activity.rationaleFor = null
                    assertFalse(permission.shouldShowRationale(activity), case)
                    assertEquals(denied, permission.suggestsSettings(activity, setOf(name)), case)
                }
            }
        } finally {
            app.applicationInfo.targetSdkVersion = appTarget
            activity.applicationInfo.targetSdkVersion = activityTarget
        }
    }

    @Test
    fun audioExplanationsShareOneGrantAndOneHistoryName() = withActivity { activity ->
        val aliases = listOf(RuntimePermission.RecordAudio, RuntimePermission.Microphone, RuntimePermission.DeviceAudio)
        val name = Manifest.permission.RECORD_AUDIO
        for (held in listOf(false, true, false)) {
            setGrant(activity, name, held)
            for (permission in aliases) {
                val case = "$permission, grant=$held"
                assertEquals(name, permission.androidPermission, case)
                assertTrue(permission.isRequired(app), case)
                assertEquals(held, permission.isGranted(app), case)
                activity.rationaleFor = Manifest.permission.POST_NOTIFICATIONS
                assertFalse(permission.shouldShowRationale(activity), case)
                assertFalse(permission.suggestsSettings(activity, emptySet()), case)
                assertFalse(permission.suggestsSettings(activity, setOf(Manifest.permission.POST_NOTIFICATIONS)), case)
                activity.rationaleFor = name
                assertEquals(!held, permission.shouldShowRationale(activity), case)
                assertFalse(permission.suggestsSettings(activity, setOf(name)), case)
                activity.rationaleFor = null
                assertEquals(!held, permission.suggestsSettings(activity, setOf(name)), case)
            }
        }
    }

    @Test
    @Config(sdk = [30, 31, 32])
    fun conflictingRationaleSignalsFollowActivityCompat() = withActivity { activity ->
        val permission = RuntimePermission.RecordAudio
        val name = Manifest.permission.RECORD_AUDIO
        val manager = shadowOf(app.packageManager)
        setGrant(activity, name, held = false)
        for (packageManagerRecommends in listOf(true, false)) {
            manager.setShouldShowRequestPermissionRationale(name, packageManagerRecommends)
            activity.rationaleFor = if (packageManagerRecommends) null else name
            val recommended = if (Build.VERSION.SDK_INT == 31) packageManagerRecommends else !packageManagerRecommends
            assertEquals(recommended, ActivityCompat.shouldShowRequestPermissionRationale(activity, name))
            assertEquals(recommended, permission.shouldShowRationale(activity))
            assertEquals(!recommended, permission.suggestsSettings(activity, setOf(name)))
        }
    }

    @Test
    @Config(sdk = [25, 26])
    fun settingsDestinationsCarryTheCallingPackage() = withActivity { activity ->
        RuntimePermission.Notifications.openSettings(activity)
        val notifications = checkNotNull(shadowOf(activity).nextStartedActivity)
        if (Build.VERSION.SDK_INT >= 26) {
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifications.action)
            assertEquals(activity.packageName, notifications.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        } else {
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, notifications.action)
            assertEquals("package:${activity.packageName}", notifications.dataString)
        }
        RuntimePermission.Microphone.openSettings(activity)
        val audio = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, audio.action)
        assertEquals("package:${activity.packageName}", audio.dataString)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun settingsRefusalsReachTheCaller() = withActivity { activity ->
        val missing = ActivityNotFoundException("missing")
        activity.launchFailure = missing
        assertSame(missing, assertFailsWith<ActivityNotFoundException> { RuntimePermission.Notifications.openSettings(activity) })
        val denied = SecurityException("denied")
        activity.launchFailure = denied
        assertSame(denied, assertFailsWith<SecurityException> { RuntimePermission.Microphone.openSettings(activity) })
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    private fun withActivity(block: (PermissionActivity) -> Unit) {
        Robolectric.buildActivity(PermissionActivity::class.java).use { owner ->
            block(owner.setup().get())
        }
    }

    private fun setGrant(activity: Activity, name: String, held: Boolean) {
        if (held) shadowOf(app).grantPermissions(name) else shadowOf(app).denyPermissions(name)
        assertEquals(
            if (held) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED,
            activity.checkSelfPermission(name),
            name,
        )
    }
}

internal class PermissionActivity : Activity() {
    var rationaleFor: String? = null
    var launchFailure: RuntimeException? = null

    override fun shouldShowRequestPermissionRationale(permission: String): Boolean = permission == rationaleFor

    override fun startActivity(intent: Intent) {
        launchFailure?.let { throw it }
        super.startActivity(intent)
    }
}
