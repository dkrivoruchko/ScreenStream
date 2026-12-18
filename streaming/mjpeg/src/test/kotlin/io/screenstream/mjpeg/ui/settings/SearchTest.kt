package io.screenstream.mjpeg.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import io.screenstream.mjpeg.ui.settings.connection.HttpPortSearch
import io.screenstream.mjpeg.ui.settings.connection.NetworkFilterSearch
import io.screenstream.mjpeg.ui.settings.images.FrameRateSearch
import io.screenstream.mjpeg.ui.settings.webpage.StreamNameSearch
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
    fun searchRequiresEveryTokenAndDistinguishesBlankQueries() {
        val search = settingsSearch()
        assertEquals(setOf(HttpPortSearch.info), search("  pOrT–1024\t "))
        assertEquals(setOf(FrameRateSearch.info), search("\tFRAMES—SECOND  "))
        assertEquals(emptySet(), search("frames unrelated-missing-term"))
        assertEquals(setOf(HttpPortSearch.info), search("port\u00A01024"))
        assertEquals(emptySet(), search("1024 frames"))
        assertNull(search(" \t–— "))
    }

    @Test
    @Config(qualifiers = "tr")
    fun turkishSearchHandlesDottedIAndIp() {
        val search = settingsSearch()
        val viewers = checkNotNull(search("izleyici"))
        assertTrue(viewers.containsAll(setOf(NetworkFilterSearch.info, HttpPortSearch.info, StreamNameSearch.info)))
        assertEquals(viewers, search("İZLEYİCİ"))
        for (query in listOf("ip sürümü", "IP SÜRÜMÜ", "ip su\u0308rümü")) {
            assertEquals(setOf(NetworkFilterSearch.info), search(query), query)
        }
    }

    private fun settingsSearch(): (String) -> Set<SettingSearchInfo>? {
        val query = mutableStateOf("")
        var matches: Set<SettingSearchInfo>? = null
        compose.setContent {
            val result = rememberMatchingSettings(query.value)
            SideEffect { matches = result }
        }
        return { input ->
            compose.runOnIdle { query.value = input }
            compose.runOnIdle { matches }
        }
    }
}
