package io.screenstream.mjpeg.ui.settings.webpage

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamNameTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val initial = WebPageSettings(title = "Stream", titleEnabled = true)
    private val edits = mutableListOf<WebPageSettings.() -> WebPageSettings>()

    @Test
    fun clearingNamePreservesNewVisibility() {
        openNameField().performTextReplacement("")
        compose.closeTestModal()

        val latest = initial.copy(titleEnabled = false, background = "#006633")
        compose.runOnIdle { assertEquals(latest.copy(title = ""), edits.single().invoke(latest)) }
    }

    @Test
    fun pastedNameIsSingleLineAndNeverSplitsASurrogatePair() {
        val field = openNameField()
        field.assert(SemanticsMatcher.expectValue(SemanticsProperties.MaxTextLength, 64))
        field.performTextReplacement("a\u2028" + "b".repeat(60) + "📱z")
        field.assertTextContains("a " + "b".repeat(60) + "📱")

        val expected = "A " + "x".repeat(61)
        field.performTextReplacement("A\u2028" + "x".repeat(61) + "📱tail")
        field.assertTextContains(expected)
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(initial.copy(title = expected), edits.single().invoke(initial)) }
    }

    private fun openNameField(): SemanticsNodeInteraction {
        compose.setContent {
            MjpegTestTheme {
                StreamNameSettingItem(initial.title, initial.titleEnabled) { edits += it }
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_stream_name)).performClick()
        return compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_stream_name_label))
    }
}
