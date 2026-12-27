package io.screenstream.mjpeg.ui.settings.access

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.mjpeg.DeviceCaptureDriver
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
            val seeded = awaitSavedMjpegSettings(settings) { copy(access = seededAccess) }
            assertEquals(seededAccess, seeded.access)

            val sections = compose.onNode(hasScrollToIndexAction())
            val group = context.getString(R.string.mjpeg_pref_access_group)
            sections.performScrollToNode(hasText(group))
            compose.onNodeWithText(group).performClick()
            val item = hasText(context.getString(R.string.mjpeg_pref_access_pin)) and hasClickAction()
            val policy = context.getString(R.string.mjpeg_pref_access_policy_permanent)
            val mask = context.getString(R.string.mjpeg_pin_mask)
            val field = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText) and hasAnyAncestor(isDialog()))
            val reveal = compose.onNode(
                hasContentDescription(context.getString(R.string.mjpeg_pin_show_description)) and hasAnyAncestor(isDialog()),
                useUnmergedTree = true,
            )
            sections.performScrollToNode(item)
            compose.waitUntilExactlyOneExists(item and hasText(policy), timeoutMillis = 5_000)
            compose.onNode(item).performClick()
            field.performScrollTo()
            reveal.performClick()
            field.performTextReplacement(draft.value)
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == draft.value)

            fixture.scenario.recreate()
            awaitStartButton(fixture.host)
            compose.onNode(isDialog()).assertDoesNotExist()
            assertEquals(seededAccess, awaitSavedMjpegSettings(settings).access)
            sections.performScrollToNode(item)
            compose.waitUntilExactlyOneExists(item and hasText(policy), timeoutMillis = 5_000)
            compose.onNode(item).performClick()
            compose.onNode(isDialog()).assertIsDisplayed()
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == mask)
            field.performScrollTo()
            reveal.performClick()
            assertTrue(field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == saved.value)
        }
    }
}
