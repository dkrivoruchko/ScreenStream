package info.dvkr.screenstream.ui.home

import android.app.ActivityManager
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ScreenStreamTestApplication
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild
import kotlin.test.assertEquals
import io.screenstream.core.R as CoreR

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BackgroundHintTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun resumingAfterRestrictionIsLiftedRevealsOnlyAnUndismissedTip() {
        val instance = StreamingModule.InstanceId(StreamingModule.Id("test"))
        val idle = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)
        val state = mutableStateOf(State.Running(instance, idle))
        val dismissed = mutableStateOf(false)
        val dismiss = { dismissed.value = true }
        val activity = compose.activity
        val scenario = compose.activityRule.scenario
        // Robolectric stores the restriction on the ActivityManager being queried.
        val manager = checkNotNull(activity.getSystemService(ActivityManager::class.java))
        val wasRestricted = manager.isBackgroundRestricted
        val originalBrand = Build.BRAND
        try {
            ShadowBuild.setBrand("OnePlus")
            shadowOf(manager).setBackgroundRestricted(true)
            compose.setContent {
                BackgroundHintCard(
                    state = state.value,
                    description = StreamingModule.Description(0, 0, 0, 0, 0, 0, 0),
                    onRestart = { error("Unexpected restart") },
                    onDismissVendorTip = if (dismissed.value) null else dismiss,
                )
            }
            val warning = compose.onNodeWithText(activity.getString(R.string.app_background_restricted_title))
            val tip = compose.onNodeWithText(activity.getString(R.string.app_background_tip))
            val close = compose.onNodeWithText(activity.getString(R.string.app_action_close))
            val settings = compose.onNodeWithText(activity.getString(CoreR.string.core_permission_open_settings))
            warning.assertIsDisplayed()
            tip.assertDoesNotExist()
            close.assertDoesNotExist()

            scenario.moveToState(Lifecycle.State.STARTED)
            shadowOf(manager).setBackgroundRestricted(false)
            scenario.moveToState(Lifecycle.State.RESUMED)
            warning.assertDoesNotExist()
            tip.assertIsDisplayed()
            close.assertIsDisplayed()
            settings.performClick()
            val intent = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals("package:${activity.packageName}", intent.dataString)
            tip.assertIsDisplayed()

            compose.runOnIdle {
                state.value = State.Running(instance, idle.copy(captureAttempt = StreamingModule.CaptureAttemptId(instance)))
            }
            tip.assertDoesNotExist()
            compose.runOnIdle { state.value = State.Running(instance, idle.copy(error = StreamingModule.Status.Error.Hidden)) }
            tip.assertDoesNotExist()

            fun showIdle(brand: String) {
                compose.runOnIdle {
                    ShadowBuild.setBrand(brand)
                    state.value = State.Running(StreamingModule.InstanceId(instance.moduleId), idle)
                }
            }

            showIdle("TCL")
            close.assertDoesNotExist()
            settings.assertDoesNotExist()

            showIdle("Samsung")
            compose.onNodeWithText(activity.getString(R.string.app_background_tip_samsung)).assertIsDisplayed()
            close.assertIsDisplayed()
            settings.assertIsDisplayed()
            val manualTips = mapOf(
                "HUAWEI" to R.string.app_background_tip_huawei,
                "BOOX" to R.string.app_background_tip_boox,
                "Unihertz" to R.string.app_background_tip_unihertz,
            )
            for ((brand, message) in manualTips) {
                showIdle(brand)
                compose.onNodeWithText(activity.getString(message)).assertIsDisplayed()
                close.assertIsDisplayed()
                settings.assertDoesNotExist()
            }
            close.performClick()
            close.assertDoesNotExist()
            showIdle("OnePlus")
            tip.assertDoesNotExist()

            scenario.moveToState(Lifecycle.State.STARTED)
            shadowOf(manager).setBackgroundRestricted(true)
            scenario.moveToState(Lifecycle.State.RESUMED)
            warning.assertIsDisplayed()
            close.assertDoesNotExist()
        } finally {
            shadowOf(manager).setBackgroundRestricted(wasRestricted)
            ShadowBuild.setBrand(originalBrand)
        }
    }
}
