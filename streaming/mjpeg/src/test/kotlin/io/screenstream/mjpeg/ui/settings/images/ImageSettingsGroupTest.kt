package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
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
internal class ImageSettingsGroupTest {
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
    fun imageMenusPreserveUnrelatedChanges() {
        val initial = showMenus()
        val latest = initial.image.copy(jpegQuality = 43, cropEnabled = true)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(image = latest) }) {
            chooseOptions()
        }
        val expected = latest.copy(
            sourceRegion = SourceRegion.LeftHalf,
            rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal,
            jpegBackendMode = JpegBackendMode.FrameworkOnly,
        )
        assertEquals(initial.copy(image = expected), readSettings())
    }

    @Test
    fun explicitReselectionsOverridePendingChanges() {
        val initial = showMenus()
        val latest = initial.image.copy(jpegQuality = 43)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(image = latest) }) {
            chooseOptions()
            chooseOptions(revert = true)
        }
        assertEquals(initial.copy(image = latest), readSettings())
    }

    private fun chooseOptions(revert: Boolean = false) {
        fun choose(title: Int, current: String, other: String) {
            val selected = compose.onNodeWithText(text(R.string.mjpeg_pref_default_option, current))
            compose.onNodeWithText(text(title)).performScrollTo().performClick()
            selected.assertIsSelected()
            val alternative = compose.onNodeWithText(other).assertIsNotSelected()
            (if (revert) selected else alternative).performScrollTo().performClick()
            selected.assertDoesNotExist()
        }

        choose(R.string.mjpeg_pref_image_region, text(R.string.mjpeg_pref_image_region_full), text(R.string.mjpeg_pref_image_region_left))
        choose(R.string.mjpeg_pref_image_rotation, text(R.string.mjpeg_pref_image_rotation_option, 0), text(R.string.mjpeg_pref_image_rotation_option, 90))
        choose(R.string.mjpeg_pref_image_mirror, text(R.string.mjpeg_pref_image_mirror_none), text(R.string.mjpeg_pref_image_mirror_horizontal))
        choose(R.string.mjpeg_pref_image_encoder, text(R.string.mjpeg_pref_value_automatic), text(R.string.mjpeg_pref_image_encoder_standard))
    }

    private fun showMenus(): MjpegSettings.Data {
        val initial = readSettings()
        val visible = setOf(CaptureAreaSearch.info, RotationSearch.info, MirrorSearch.info, JpegBackendSearch.info)
        compose.setContent {
            MjpegTestTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ImageSettingsGroup(
                        imageSettings = initial.image,
                        mjpegSettings = settings,
                        editPolicy = MjpegSettings.EditPolicy.All,
                        visibleSettings = visible,
                        expanded = true,
                        onExpandedChange = {},
                    )
                }
            }
        }
        return initial
    }

    private fun readSettings(): MjpegSettings.Data = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
    private fun text(resource: Int, vararg arguments: Any): String = compose.activity.getString(resource, *arguments)
}
