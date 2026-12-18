package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.mjpeg.DeviceCaptureDriver
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.settings.webpage.awaitSavedMjpegSettings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
internal class PinDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun recreationClosesPinEditorAndDiscardsDraftAndReveal(): Unit = with(DeviceCaptureDriver(compose)) {
        openHost().use { fixture ->
            val settings = fixture.host.settings
            val saved = SecretValue("000123")
            val draft = SecretValue("000987")
            val seededAccess = AccessSettings(pinEnabled = false, pinPolicy = AccessSettings.PinPolicy.Permanent, pin = saved)
            runBlocking { withTimeout(5.seconds) { settings.updateData { copy(access = seededAccess) } } }

            val sections = compose.onNode(hasScrollToIndexAction())
            val group = context.getString(R.string.mjpeg_pref_access_group)
            sections.performScrollToNode(hasText(group))
            compose.onNodeWithText(group).performClick()
            val item = hasText(context.getString(R.string.mjpeg_pref_access_pin)) and hasClickAction()
            val mask = context.getString(R.string.mjpeg_pin_mask)
            val field = compose.onNodeWithText(context.getString(R.string.mjpeg_pref_access_pin_label))
            val reveal = compose.onNode(
                hasContentDescription(context.getString(R.string.mjpeg_pin_show_description)) and hasAnyAncestor(isDialog()),
                useUnmergedTree = true,
            )
            sections.performScrollToNode(item)
            compose.waitUntilExactlyOneExists(item and hasText(mask), timeoutMillis = 5_000)
            compose.onNode(item).performClick()
            reveal.performClick()
            field.performTextReplacement(draft.value)
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == draft.value)

            fixture.scenario.recreate()
            awaitStartButton(fixture.host)
            compose.onNode(isDialog()).assertDoesNotExist()
            assertEquals(seededAccess, awaitSavedMjpegSettings(settings).access)
            sections.performScrollToNode(item)
            compose.waitUntilExactlyOneExists(item and hasText(mask), timeoutMillis = 5_000)
            compose.onNode(item).performClick()
            compose.onNode(isDialog()).assertIsDisplayed()
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == mask)
            reveal.performClick()
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == saved.value)
        }
    }
}
