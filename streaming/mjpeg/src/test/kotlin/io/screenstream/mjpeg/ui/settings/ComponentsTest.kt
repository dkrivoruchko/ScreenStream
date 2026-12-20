package io.screenstream.mjpeg.ui.settings

import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.capture.ColorMode
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.seedSettings
import io.screenstream.mjpeg.settings.withBlockedSettingsWrite
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import io.screenstream.mjpeg.ui.settings.access.AccessSettingsGroup
import io.screenstream.mjpeg.ui.settings.access.HidePinWhenCaptureStartsSearch
import io.screenstream.mjpeg.ui.settings.access.PinProtectionSearch
import io.screenstream.mjpeg.ui.settings.images.GrayscaleSearch
import io.screenstream.mjpeg.ui.settings.images.ImageSettingsGroup
import io.screenstream.mjpeg.ui.settings.images.JpegBackendSearch
import io.screenstream.mjpeg.ui.settings.images.JpegBackendSettingItem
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
@Config(sdk = [34], qualifiers = "ru-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SettingsValueItemTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun largerTextMovesTheEncoderValueBelowTheSummaryAndReleasesItsWidthCap() {
        val scale = mutableFloatStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.floatValue)) {
                MjpegTestTheme {
                    Box(Modifier.width(296.dp)) { JpegBackendSettingItem(JpegBackendMode.FrameworkOnly, canEditStreamSetup = true) {} }
                }
            }
        }
        val summary = compose.onNodeWithText(compose.activity.getString(JpegBackendSearch.info.summaryRes), useUnmergedTree = true)
        val value = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder_standard), useUnmergedTree = true)
        val cap = with(compose.density) { 128.dp.toPx() }
        val trailing = value.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(trailing.left >= summary.fetchSemanticsNode().boundsInRoot.right)
        assertTrue(trailing.width < cap)

        compose.runOnIdle { scale.floatValue = 2f }
        val stacked = value.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val description = summary.fetchSemanticsNode().boundsInRoot
        assertTrue(stacked.top >= description.bottom)
        assertEquals(description.left, stacked.left)
        assertTrue(stacked.width > cap)
    }

    @Test
    fun narrowingAnRtlRowMovesTheValueAndKeepsTheOpenMenuUsable() {
        val width = mutableStateOf(296.dp)
        val edits = mutableListOf<ImageSettings.() -> ImageSettings>()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MjpegTestTheme {
                    Box(Modifier.width(width.value)) {
                        JpegBackendSettingItem(JpegBackendMode.Auto, canEditStreamSetup = true) { edits += it }
                    }
                }
            }
        }
        val title = compose.activity.getString(JpegBackendSearch.info.titleRes)
        val summaryText = compose.activity.getString(JpegBackendSearch.info.summaryRes)
        val automatic = compose.activity.getString(R.string.mjpeg_pref_value_automatic)
        val summary = compose.onNodeWithText(summaryText, useUnmergedTree = true)
        val value = compose.onNodeWithText(automatic, useUnmergedTree = true)
        assertTrue(value.fetchSemanticsNode().boundsInRoot.right <= summary.fetchSemanticsNode().boundsInRoot.left)
        val row = compose.onNode(hasClickAction())
        row.assert(hasText(title)).performClick()
        val option = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder_standard))
        option.assertIsDisplayed()
        compose.runOnIdle { width.value = 256.dp }
        val stacked = value.fetchSemanticsNode().boundsInRoot
        val description = summary.fetchSemanticsNode().boundsInRoot
        assertTrue(stacked.top >= description.bottom)
        assertEquals(description.right, stacked.right)
        option.assertIsDisplayed().performClick()
        option.assertDoesNotExist()
        row.assert(hasText(title) and hasText(summaryText) and hasText(automatic))
        compose.runOnIdle { assertEquals(JpegBackendMode.FrameworkOnly, edits.single().invoke(ImageSettings()).jpegBackendMode) }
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class QueuedSettingsEditTest {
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
    private val policy = mutableStateOf(MjpegSettings.EditPolicy.All)

    @Test
    fun accessLockRejectsQueuedProtectionAndPolicyButKeepsVisibilityEdit() =
        assertAccessEdits(MjpegSettings.EditPolicy.LiveOnly, enabled = true, pinPolicy = AccessSettings.PinPolicy.NewOnModuleStart)

    @Test
    fun unlockedAccessEditsUseLatestProtectionAndVisibility() =
        assertAccessEdits(MjpegSettings.EditPolicy.All, enabled = false, pinPolicy = AccessSettings.PinPolicy.Permanent)

    private fun assertAccessEdits(policyAtCommit: MjpegSettings.EditPolicy, enabled: Boolean, pinPolicy: AccessSettings.PinPolicy) {
        val initial = readSettings()
        compose.setContent {
            MjpegTestTheme {
                AccessSettingsGroup(
                    accessSettings = initial.access,
                    mjpegSettings = settings,
                    editPolicy = policy.value,
                    hidePinOnCapture = false,
                    visibleSettings = setOf(PinProtectionSearch.info, HidePinWhenCaptureStartsSearch.info),
                    expanded = true,
                    onExpandedChange = {},
                )
            }
        }

        // Both switches must invert the previously queued values, even though the screen still shows the defaults.
        val latest = initial.access.copy(pinEnabled = true, pin = SecretValue("000123"), hidePinOnCaptureStart = false, blockMinutes = 7)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(access = latest) }) {
            val protection = compose.activity.getString(R.string.mjpeg_pref_access_protection)
            compose.onNodeWithContentDescription(protection).performClick()
            compose.onNodeWithText(protection).performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_policy_permanent)).performScrollTo().performClick()
            compose.closeTestModal()
            compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_hide_pin_on_start)).performClick()
            compose.runOnIdle { policy.value = policyAtCommit }
            compose.waitForIdle()
        }
        val expected = latest.copy(pinEnabled = enabled, pinPolicy = pinPolicy, hidePinOnCaptureStart = true)
        assertEquals(initial.copy(access = expected), readSettings())
        compose.runOnIdle { assertEquals(0, ShadowToast.shownToastCount()) }
    }

    @Test
    fun imageLockRejectsQueuedBackendButKeepsGrayscaleEdit() =
        assertImageEdits(MjpegSettings.EditPolicy.LiveOnly, JpegBackendMode.Auto)

    @Test
    fun unlockedImageEditsUseLatestColorModeAndPreserveQuality() =
        assertImageEdits(MjpegSettings.EditPolicy.All, JpegBackendMode.FrameworkOnly)

    private fun assertImageEdits(policyAtCommit: MjpegSettings.EditPolicy, expectedBackend: JpegBackendMode) {
        val initial = readSettings()
        compose.setContent {
            MjpegTestTheme {
                ImageSettingsGroup(
                    imageSettings = initial.image,
                    mjpegSettings = settings,
                    editPolicy = policy.value,
                    visibleSettings = setOf(JpegBackendSearch.info, GrayscaleSearch.info),
                    expanded = true,
                    onExpandedChange = {},
                )
            }
        }
        val latest = initial.image.copy(colorMode = ColorMode.Grayscale, jpegQuality = 43)
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(image = latest) }) {
            compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder)).performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder_standard)).performScrollTo().performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_grayscale)).performClick()
            compose.runOnIdle { policy.value = policyAtCommit }
            compose.waitForIdle()
        }
        val expected = latest.copy(colorMode = ColorMode.Color, jpegBackendMode = expectedBackend)
        assertEquals(initial.copy(image = expected), readSettings())
        compose.runOnIdle { assertEquals(0, ShadowToast.shownToastCount()) }
    }

    private fun readSettings(): MjpegSettings.Data = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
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
