package io.screenstream.vnc.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SearchTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun searchRequiresAllTokensWithinOneRowIncludingExtraTerms() {
        val search = search()
        assertNull(search(" — \t– "))
        assertEquals(setOf(Setting.Port), search(" 1024\u00A0TCP–pOrt "))
        assertEquals(setOf(Setting.NetworkFilter), search("WiFi"))
        assertEquals(emptySet(), search("1024 grayscale"))
        assertEquals(setOf(Setting.Certificate), search("SHA–256 PEM"))
    }

    @Test
    @Config(qualifiers = "fr")
    fun decomposedAccentsAndStraightApostropheFindTheFrenchFrameRate() {
        val search = search()
        val matches = checkNotNull(search("fréquence d’images"))
        assertTrue(Setting.FrameRate in matches)
        assertEquals(matches, search("fre\u0301quence d'images"))
    }

    @Test
    @Config(qualifiers = "tr")
    fun turkishDottedAndDotlessLettersMatchTheIpVersion() {
        val search = search()
        for (input in listOf("İP SÜRÜMÜ", "ıp sürümü", "IP sürümü")) {
            assertEquals(setOf(Setting.NetworkFilter), search(input), input)
        }
    }

    @Test
    @Config(qualifiers = "ar")
    fun arabicDiacriticsAreOptionalForGrayscale() {
        val search = search()
        assertEquals(setOf(Setting.Grayscale), search("تدرج رمادي"))
        assertEquals(search("تدرج رمادي"), search("تدرّج رَمَادِي"))
    }

    @Test
    @Config(qualifiers = "ru")
    fun russianYoAndYeIdentifyTheSameFilter() {
        val search = search()
        assertEquals(setOf(Setting.NetworkFilter), search("СЁТЕВОЙ фильтр"))
        assertEquals(search("сетевой фильтр"), search("сётеВой фильтр"))
    }

    private fun search(): (String) -> Set<Setting>? {
        val input = mutableStateOf("")
        var result: Set<Setting>? = null
        compose.setContent {
            val matches = rememberMatchingSettings(input.value)
            SideEffect { result = matches }
        }
        return { query ->
            compose.runOnIdle { input.value = query }
            compose.runOnIdle { result }
        }
    }
}
