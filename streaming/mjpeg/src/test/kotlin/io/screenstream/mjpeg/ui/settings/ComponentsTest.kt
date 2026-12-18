package io.screenstream.mjpeg.ui.settings

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.seedSettings
import io.screenstream.mjpeg.settings.withBlockedSettingsWrite
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import io.screenstream.mjpeg.ui.settings.webpage.StreamNameSearch
import io.screenstream.mjpeg.ui.settings.webpage.WebPageSettingsGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
import org.robolectric.shadows.ShadowToast
import java.io.IOException
import java.text.NumberFormat
import java.util.Locale
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class SettingNumberParserTest {
    @Test
    fun integerParsingRejectsOverflowAndPartialInput() {
        val format = editorNumberFormat(Locale.US)
        assertEquals(Int.MAX_VALUE, parseSettingInteger("2147483647", format))
        for (input in listOf("2147483648", "1.5", "12suffix", "")) {
            assertNull(parseSettingInteger(input, format), "Integer input: $input")
        }
    }

    @Test
    fun localizedDecimalsRequireDigitsAndRespectFieldLimits() {
        val format = editorNumberFormat(Locale.GERMANY)
        for (input in listOf("1,25", "1.25", "1\u066B25")) {
            assertEquals(1.25, parseSettingDecimal(input, format, maxDigitsBeforeSeparator = 4), "Decimal input: $input")
        }
        for (input in listOf("", ",", "1,,25", "12suffix", "1,251")) {
            assertNull(parseSettingDecimal(input, format, maxDigitsBeforeSeparator = 4), "Decimal input: $input")
        }
        assertEquals(3600.0, parseSettingDecimal("3600", format, maxDigitsBeforeSeparator = 4))
        assertNull(parseSettingDecimal("3600", format, maxDigitsBeforeSeparator = 3))
    }

    private fun editorNumberFormat(locale: Locale): NumberFormat = NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        maximumFractionDigits = 2
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SettingsSaveFailureTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failedWebSaveShowsOneShortMessageAndKeepsSavedData() {
        val context = IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder())
        runBlocking {
            withTimeout(5.seconds) { seedSettings(context, """{"web":{"title":"Before failure"}}""") }
        }
        val preferences = context.preferencesDataStoreFile("mjpeg")
        val originalBytes = preferences.readBytes()
        val settings = MjpegSettings(context)
        val original = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        assertEquals("Before failure", original.web.title)
        compose.setContent {
            MjpegTestTheme {
                WebPageSettingsGroup(
                    webPageSettings = original.web,
                    mjpegSettings = settings,
                    visibleSettings = setOf(StreamNameSearch.info),
                    expanded = true,
                    onExpandedChange = {},
                )
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_stream_name)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_stream_name_label))
            .performTextReplacement("Must not be saved")
        val toastCount = ShadowToast.shownToastCount()
        withBlockedSettingsWrite(context) {
            compose.closeTestModal()
            compose.waitUntil(5_000) { ShadowToast.shownToastCount() > toastCount }
        }
        assertEquals(toastCount + 1, ShadowToast.shownToastCount())
        assertEquals(compose.activity.getString(R.string.mjpeg_pref_web_save_error), ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        assertEquals(original, runBlocking { withTimeout(5.seconds) { settings.data.first() } })
        assertContentEquals(originalBytes, preferences.readBytes())
    }

    @Test
    fun failedAdmittedSaveShowsNoToastAfterGroupRemoval() {
        val scheduler = TestCoroutineScheduler()
        val settings = MjpegSettings(
            IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder()),
            StandardTestDispatcher(scheduler),
        )
        val original = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        val visible = mutableStateOf(true)
        lateinit var save: (MjpegSettings.Data.() -> MjpegSettings.Data) -> Unit
        compose.setContent {
            if (visible.value) {
                val submit = rememberMjpegSettingsSave(settings, "Test.save", "Injected save failure", R.string.mjpeg_pref_web_save_error)
                SideEffect { save = submit }
            }
        }

        var entered = false
        val toastCount = ShadowToast.shownToastCount()
        compose.withPausedSettingsWrites(settings, scheduler) {
            compose.runOnIdle {
                save {
                    entered = true
                    throw IOException("Injected save failure")
                }
                visible.value = false
            }
            compose.waitForIdle()
            assertFalse(entered)
        }
        assertTrue(entered)
        assertEquals(original, runBlocking { withTimeout(5.seconds) { settings.data.first() } })
        compose.runOnIdle { assertEquals(toastCount, ShadowToast.shownToastCount()) }
    }
}

/** Delay dispatch until the UI changes, then drain admitted writes even if an assertion failed. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun AndroidComposeTestRule<*, *>.withPausedSettingsWrites(
    settings: MjpegSettings,
    scheduler: TestCoroutineScheduler,
    priorWrite: (MjpegSettings.Data.() -> MjpegSettings.Data)? = null,
    block: () -> Unit,
) {
    val scope = CoroutineScope(Dispatchers.Default)
    try {
        val firstSave = priorWrite?.let { transform ->
            scope.async(start = CoroutineStart.UNDISPATCHED) { settings.updateData(transform) }
        }
        val result = runCatching(block)
        try {
            val saveBarrier = scope.async(start = CoroutineStart.UNDISPATCHED) { settings.updateData { this } }
            waitUntil(5_000) {
                scheduler.runCurrent()
                (firstSave?.isCompleted != false) && saveBarrier.isCompleted
            }
            firstSave?.getCompleted()
            saveBarrier.getCompleted()
        } catch (failure: Throwable) {
            val primary = result.exceptionOrNull() ?: throw failure
            if (primary !== failure) primary.addSuppressed(failure)
        }
        result.getOrThrow()
    } finally {
        scope.cancel()
    }
}
