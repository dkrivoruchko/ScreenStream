package io.screenstream.core.permission

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class RuntimePermissionTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    // Cases: CORE-PERM-01
    @Test
    @Config(sdk = [32, 33])
    fun notificationAvailabilityCombinesRuntimeBoundaryAndAppEnablement() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        assertEquals(Build.VERSION.SDK_INT >= 33, RuntimePermission.Notifications.isRequired(app))
        assertEquals(Build.VERSION.SDK_INT < 33, RuntimePermission.Notifications.isGranted(app))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(RuntimePermission.Notifications.isGranted(app))
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        assertFalse(RuntimePermission.Notifications.isGranted(app))
    }

    // Cases: CORE-PERM-01
    @Test
    @Config(sdk = [36, 37])
    fun localNetworkNeedsBothModernDeviceAndTarget() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        for (target in listOf(36, 37)) {
            app.applicationInfo.targetSdkVersion = target
            val required = Build.VERSION.SDK_INT >= 37 && target >= 37
            assertEquals(required, RuntimePermission.LocalNetwork.isRequired(app))
            assertEquals(!required, RuntimePermission.LocalNetwork.isGranted(app))
        }
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
        assertTrue(RuntimePermission.LocalNetwork.isGranted(app))
    }

    // Cases: CORE-PERM-01
    @Test
    fun audioAliasesUseTheActualSharedGrant() {
        val aliases = listOf(RuntimePermission.RecordAudio, RuntimePermission.Microphone, RuntimePermission.DeviceAudio)
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        aliases.forEach {
            assertTrue(it.isRequired(app))
            assertFalse(it.isGranted(app))
        }
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        aliases.forEach { assertTrue(it.isGranted(app)) }
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        aliases.forEach { assertFalse(it.isGranted(app)) }
    }

    // Cases: CORE-PERM-02
    @Test
    fun audioRationaleAndSettingsHintsUseTheCurrentGrantAndSuppliedHistory() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
            assertFalse(RuntimePermission.Microphone.shouldShowRationale(activity))
            assertFalse(RuntimePermission.Microphone.suggestsSettings(activity, emptyList()))
            activity.permissionsWithRationale.add(Manifest.permission.POST_NOTIFICATIONS)
            assertFalse(RuntimePermission.DeviceAudio.shouldShowRationale(activity))
            activity.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO)
            assertTrue(RuntimePermission.DeviceAudio.shouldShowRationale(activity))
            assertFalse(RuntimePermission.DeviceAudio.suggestsSettings(activity, listOf(Manifest.permission.RECORD_AUDIO)))
            activity.permissionsWithRationale.remove(Manifest.permission.RECORD_AUDIO)
            assertTrue(RuntimePermission.RecordAudio.suggestsSettings(activity, listOf(Manifest.permission.RECORD_AUDIO)))
            assertFalse(RuntimePermission.RecordAudio.suggestsSettings(activity, listOf(Manifest.permission.POST_NOTIFICATIONS)))
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            assertFalse(RuntimePermission.Microphone.suggestsSettings(activity, listOf(Manifest.permission.RECORD_AUDIO)))
            activity.permissionsWithRationale.add(Manifest.permission.RECORD_AUDIO)
            assertFalse(RuntimePermission.Microphone.shouldShowRationale(activity))
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-02
    @Test
    @Config(sdk = [37])
    fun localNetworkRationaleRequiresTheRuntimeGrantForThisTarget() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            val permission = RuntimePermission.LocalNetwork
            val permissionName = permission.androidPermission
            shadowOf(app).denyPermissions(permissionName)
            activity.permissionsWithRationale.add(permissionName)

            for (target in listOf(36, 37)) {
                activity.applicationInfo.targetSdkVersion = target
                assertEquals(
                    PackageManager.PERMISSION_DENIED,
                    activity.checkSelfPermission(permissionName),
                    "Permission grant at target SDK $target",
                )
                assertTrue(
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, permissionName),
                    "AndroidX rationale at target SDK $target",
                )
                assertEquals(target == 37, permission.shouldShowRationale(activity), "Core rationale at target SDK $target")
            }
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-02
    @Test
    @Config(sdk = [36, 37])
    fun localNetworkHistorySuggestsSettingsOnlyWhenTheDeniedGrantIsRequired() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            val permission = RuntimePermission.LocalNetwork
            val history = setOf(permission.androidPermission)
            shadowOf(app).denyPermissions(permission.androidPermission)
            assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(permission.androidPermission))
            for (target in listOf(36, 37)) {
                activity.applicationInfo.targetSdkVersion = target
                assertEquals(Build.VERSION.SDK_INT >= 37 && target >= 37, permission.suggestsSettings(activity, history))
            }
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-02
    @Test
    @Config(sdk = [30, 31, 32])
    fun rationaleAndSettingsUseApplicationPackageManagerOnApi31() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            val permission = RuntimePermission.RecordAudio
            val permissionName = permission.androidPermission
            val rationaleHistory = listOf(permissionName)
            val packageManager = shadowOf(app.packageManager)
            val usesApplicationPackageManager = Build.VERSION.SDK_INT == Build.VERSION_CODES.S
            shadowOf(app).denyPermissions(permissionName)

            packageManager.setShouldShowRequestPermissionRationale(permissionName, true)
            assertEquals(usesApplicationPackageManager, permission.shouldShowRationale(activity))
            assertEquals(!usesApplicationPackageManager, permission.suggestsSettings(activity, rationaleHistory))

            packageManager.setShouldShowRequestPermissionRationale(permissionName, false)
            activity.permissionsWithRationale.add(permissionName)
            assertEquals(!usesApplicationPackageManager, permission.shouldShowRationale(activity))
            assertEquals(usesApplicationPackageManager, permission.suggestsSettings(activity, rationaleHistory))
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-02
    @Test
    @Config(sdk = [32, 33])
    fun deniedNotificationRationaleRequiresARuntimeGrantOnThisSdk() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            activity.permissionsWithRationale.add(Manifest.permission.POST_NOTIFICATIONS)
            assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
            assertEquals(Build.VERSION.SDK_INT >= 33, RuntimePermission.Notifications.shouldShowRationale(activity))
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-02
    @Test
    @Config(sdk = [32, 33])
    fun disabledNotificationsSuggestSettingsOnlyWhenGrantIsHeldOrNotRequired() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertEquals(Build.VERSION.SDK_INT < 33, RuntimePermission.Notifications.suggestsSettings(activity, emptyList()))
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(RuntimePermission.Notifications.suggestsSettings(activity, emptyList()))
        } finally {
            owner.pause().stop().destroy()
        }
    }

    // Cases: CORE-PERM-03
    @Test
    @Config(sdk = [25, 26])
    fun settingsDestinationsCarryTheCallingPackage() {
        val owner = Robolectric.buildActivity(PermissionActivity::class.java).setup()
        try {
            val activity = owner.get()
            RuntimePermission.Notifications.openSettings(activity)
            val notifications = shadowOf(activity).nextStartedActivity
            if (Build.VERSION.SDK_INT >= 26) {
                assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifications.action)
                assertEquals(activity.packageName, notifications.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            } else {
                assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, notifications.action)
                assertEquals("package:${activity.packageName}", notifications.dataString)
            }
            RuntimePermission.Microphone.openSettings(activity)
            val audio = shadowOf(activity).nextStartedActivity
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, audio.action)
            assertEquals("package:${activity.packageName}", audio.dataString)
        } finally {
            owner.pause().stop().destroy()
        }
    }
}

internal class PermissionActivity : Activity() {
    val permissionsWithRationale = mutableSetOf<String>()

    override fun shouldShowRequestPermissionRationale(permission: String): Boolean = permission in permissionsWithRationale
}
