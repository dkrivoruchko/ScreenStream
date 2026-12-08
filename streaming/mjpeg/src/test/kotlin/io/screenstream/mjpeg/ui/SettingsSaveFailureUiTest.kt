package io.screenstream.mjpeg.ui

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.mjpeg.IsolatedSettingsContext
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.seedSettings
import io.screenstream.mjpeg.settings.MjpegSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SettingsSaveFailureUiTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // Cases: MJPEG-SET-08
    @Test
    fun failedEditorSaveShowsAShortToastAndPreservesSavedBytesAndData() {
        val context = IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder())
        runBlocking {
            withTimeout(5.seconds) { seedSettings(context, """{"web":{"title":"Before failure"}}""") }
        }
        val preferencesFile = context.preferencesDataStoreFile("mjpeg")
        val savedBytes = preferencesFile.readBytes()
        // Existing persistence tests exercise this real DataStore temporary-file fault.
        val blockedTemporaryFile = File(preferencesFile.absolutePath + ".tmp")
        check(blockedTemporaryFile.mkdir())
        File(blockedTemporaryFile, "blocker").writeText("Fixture storage fault")
        val settings = MjpegSettings(context)
        val initial = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        val controller = RecordingUiController()
        controller.state.value = controller.state.value.copy(editPolicy = MjpegSettings.EditPolicy.All)
        compose.setContent {
            MjpegTestTheme { MjpegContent(controller, settings, layout = ::MjpegTestLayout) }
        }

        val searchDescription = text(R.string.mjpeg_pref_search_placeholder)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(searchDescription))
        compose.onNodeWithContentDescription(searchDescription).performTextReplacement(text(R.string.mjpeg_pref_web_stream_name))
        val nameItem = hasText(text(R.string.mjpeg_pref_web_stream_name)) and !hasSetTextAction()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(nameItem)
        compose.onNode(nameItem).performClick()
        compose.onNodeWithText(text(R.string.mjpeg_pref_web_stream_name_label)).performTextReplacement("Must not be saved")
        compose.onNodeWithContentDescription(text(R.string.mjpeg_action_close)).performClick()

        val saveErrorText = text(R.string.mjpeg_pref_web_save_error)
        compose.waitUntil(5_000) { ShadowToast.shownToastCount() > 0 }
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(saveErrorText, ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        val savedSettings = compose.awaitSavedMjpegSettings(settings)
        assertEquals(initial, savedSettings)
        assertContentEquals(savedBytes, preferencesFile.readBytes())
    }

    private fun text(resource: Int): String = compose.activity.getString(resource)
}
