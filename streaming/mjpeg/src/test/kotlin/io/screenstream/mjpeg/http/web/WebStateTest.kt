package io.screenstream.mjpeg.http.web

import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.http.media.JpegStore.ImageKind
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.settings.WebPageSettings.BlockLayout
import io.screenstream.mjpeg.settings.WebPageSettings.Edge
import io.screenstream.mjpeg.settings.WebPageSettings.Presentation
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class WebStateTest {
    @Test
    fun admittedSnapshotsSeparateCaptureNoticeFromImageAvailabilityAndOmitInternalState() {
        val notices = mapOf(
            Status.Stopped to "stopped",
            Status.Stopping to "stopped",
            Status.Starting to null,
            Status.Active to null,
            Status.Reconfiguring to null,
            Status.WaitingForPermission to "permission_required",
            Status.Suspended to "paused",
            Status.Failed to "failed",
        )
        val images = listOf(
            Triple(ImageKind.None, "none", false),
            Triple(ImageKind.Logo, "logo", true),
            Triple(ImageKind.Live, "live", true),
            Triple(ImageKind.Retained, "retained", true),
        )
        assertEquals(Status.entries.toSet(), notices.keys)
        assertEquals(ImageKind.entries.toSet(), images.map { it.first }.toSet())
        val page = WebPageSettings(title = "Viewer")
        for ((status, notice) in notices) {
            for ((kind, image, available) in images) {
                for ((open, access) in listOf(true to "open", false to "authorized")) {
                    val state = WebState(984, open, WebState.noticeFor(status), kind, page)
                    val wire = JSONObject(state.encodeJson().toString())
                    val context = "$status / $kind / $access"
                    assertEquals(setOf("access", "notice", "hasImage", "imageKind", "display"), wire.keys().asSequence().toSet(), context)
                    assertEquals(access, wire["access"], context)
                    assertEquals(notice ?: JSONObject.NULL, wire["notice"], context)
                    assertEquals(available, wire["hasImage"], context)
                    assertEquals(image, wire["imageKind"], context)
                    wire.getJSONObject("display")
                }
            }
        }
    }

    @Test
    fun hiddenAndVisibleTitlesPreserveEmptyTextUnicodeAndEscapes() {
        for (title in listOf("", "Quoted \"title\"\n\t\\ snow 雪 emoji 😀")) {
            for (enabled in listOf(false, true)) {
                val display = encodedDisplay(WebPageSettings(background = "#A1b2C3", title = title, titleEnabled = enabled))
                assertEquals(setOf("background", "title", "titleEnabled", "titleLayout", "controlsLayout"), display.keys().asSequence().toSet())
                assertEquals("#A1b2C3", display["background"])
                assertEquals(title, display["title"])
                assertEquals(enabled, display["titleEnabled"])
            }
        }
    }

    @Test
    fun titleAndControlsKeepIndependentLayoutsEvenWhenTheyShareAnEdge() {
        val layouts = buildList {
            for ((edge, position) in listOf(Edge.Top to "top", Edge.Bottom to "bottom")) {
                for ((style, presentation) in listOf(Presentation.Overlay to "overlay", Presentation.Bar to "bar")) {
                    for (hide in listOf(false, true)) add(Layout(BlockLayout(edge, style, hide), position, presentation))
                }
            }
        }
        assertEquals(Edge.entries.toSet(), layouts.map { it.value.position }.toSet())
        assertEquals(Presentation.entries.toSet(), layouts.map { it.value.presentation }.toSet())
        for (title in layouts) {
            for (controls in layouts) {
                val display = encodedDisplay(WebPageSettings(title = "Viewer", titleLayout = title.value, controlsLayout = controls.value))
                title.assertEncoded(display.getJSONObject("titleLayout"))
                controls.assertEncoded(display.getJSONObject("controlsLayout"))
            }
        }
    }

    // Parse independently of the kotlinx.serialization encoder and avoid coercing wrong JSON types.
    private fun encodedDisplay(page: WebPageSettings): JSONObject =
        JSONObject(WebState(984, accessOpen = true, notice = null, imageKind = ImageKind.Logo, display = page).encodeJson().toString()).getJSONObject("display")

    private class Layout(val value: BlockLayout, val position: String, val presentation: String) {
        fun assertEncoded(block: JSONObject) {
            assertEquals(setOf("position", "presentation", "autoHide"), block.keys().asSequence().toSet())
            assertEquals(position, block["position"])
            assertEquals(presentation, block["presentation"])
            assertEquals(value.autoHide, block["autoHide"])
        }
    }
}
