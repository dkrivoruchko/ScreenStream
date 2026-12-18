package io.screenstream.mjpeg.ui.settings.automation

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.settings.SettingSearchInfo
import io.screenstream.mjpeg.ui.settings.withPausedSettingsWrites
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AutomationSettingsGroupTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val scheduler = TestCoroutineScheduler()
    private val settings by lazy {
        MjpegSettings(IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder()), StandardTestDispatcher(scheduler))
    }

    @Test
    fun eachSwitchFlipsOnlyItsLatestSavedValue() {
        val initial = showGroup(KeepScreenAwakeSearch.info, StopWhenScreenTurnsOffSearch.info, NotifySlowViewersSearch.info)
        val switch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onAllNodes(switch).assertCountEquals(3)
        val latest = initial.behavior.copy(
            keepScreenAwake = true,
            stopOnScreenOff = true,
            notifySlowViewers = false,
            addressLossTimeoutSeconds = 135,
            postStopImage = PostStopImage.LastAvailableFrame,
        )

        fun toggle(title: Int, displayed: Boolean, expected: StreamBehaviorSettings) {
            val row = compose.onNodeWithText(compose.activity.getString(title)).performScrollTo().assert(switch)
            if (displayed) row.assertIsOn() else row.assertIsOff()
            compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(behavior = latest) }) {
                row.performClick()
            }
            assertEquals(initial.copy(behavior = expected), readSettings())
            // The same displayed value must also flip the first save back.
            compose.withPausedSettingsWrites(settings, scheduler) { row.performClick() }
            assertEquals(initial.copy(behavior = latest), readSettings())
        }

        toggle(R.string.mjpeg_pref_automation_keep_awake, false, latest.copy(keepScreenAwake = false))
        toggle(R.string.mjpeg_pref_automation_stop_on_screen_off, false, latest.copy(stopOnScreenOff = false))
        toggle(R.string.mjpeg_pref_automation_skipped_frames_warning, true, latest.copy(notifySlowViewers = true))
    }

    @Test
    fun inactiveImageSelectionClosesTheMenuAndPreservesQueuedChanges() {
        val initial = showGroup(ImageAfterStopSearch.info)
        val latest = initial.behavior.copy(keepScreenAwake = true, addressLossTimeoutSeconds = 135)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(behavior = latest) }) {
            selectLastFrame()
        }
        assertEquals(initial.copy(behavior = latest.copy(postStopImage = PostStopImage.LastAvailableFrame)), readSettings())
    }

    @Test
    fun explicitLogoSelectionBeforeTheLastFrameWriteCompletesWins() {
        val initial = showGroup(ImageAfterStopSearch.info)
        val latest = initial.behavior.copy(addressLossTimeoutSeconds = 135)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(behavior = latest) }) {
            selectLastFrame()
            selectLogo()
        }
        assertEquals(initial.copy(behavior = latest), readSettings())
    }

    @Test
    fun reselectingTheCurrentLogoPreservesOtherChanges() {
        val initial = showGroup(ImageAfterStopSearch.info)
        val latest = initial.behavior.copy(stopOnScreenOff = true, notifySlowViewers = false)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(behavior = latest) }) {
            selectLogo()
        }
        assertEquals(initial.copy(behavior = latest), readSettings())
    }

    private fun selectLogo() {
        openImageMenu()
        logo().assertIsSelected().performScrollTo().performClick()
        logo().assertDoesNotExist()
    }

    private fun selectLastFrame() {
        openImageMenu()
        logo().assertIsSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_inactive_image_last_frame_option))
            .assertIsNotSelected().performScrollTo().performClick()
        logo().assertDoesNotExist()
    }

    private fun openImageMenu() {
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_inactive_image)).performClick()
    }

    private fun logo() = compose.onNodeWithText(
        compose.activity.getString(
            R.string.mjpeg_pref_default_option,
            compose.activity.getString(R.string.mjpeg_pref_automation_inactive_image_placeholder_option),
        ),
    )

    private fun showGroup(vararg rows: SettingSearchInfo): MjpegSettings.Data {
        val initial = readSettings()
        // Keep the displayed snapshot behind the queued writes.
        compose.setContent {
            MjpegTestTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AutomationSettingsGroup(
                        behaviorSettings = initial.behavior,
                        mjpegSettings = settings,
                        visibleSettings = rows.toSet(),
                        expanded = true,
                        onExpandedChange = {},
                    )
                }
            }
        }
        return initial
    }

    private fun readSettings(): MjpegSettings.Data = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
}
