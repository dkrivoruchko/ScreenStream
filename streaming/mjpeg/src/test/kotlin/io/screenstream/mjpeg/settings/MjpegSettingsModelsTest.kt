package io.screenstream.mjpeg.settings

import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class MjpegSettingsModelsTest {
    @Test
    fun minimalSavedSnapshotRestoresProductDefaults() {
        val payload = """{"web":{"title":"Saved"}}"""
        val settings = Json.decodeFromString<MjpegSettings.Data>(payload)
        with(settings.image) {
            assertEquals(SourceRegion.Full, sourceRegion)
            assertFalse(cropEnabled)
            assertEquals(CropInsetsPx.ZERO, cropInsets)
            assertEquals(ImageSettings.OutputSelection.Scale, outputSelection)
            assertEquals(50.0, scalePercent)
            assertEquals(null, targetSize)
            assertEquals(Rotation.Degrees0, rotation)
            assertEquals(Mirror.None, mirror)
            assertEquals(ColorMode.Color, colorMode)
            assertEquals(80, jpegQuality)
            assertEquals(FrameRate.Auto, frameRate)
            assertEquals(JpegBackendMode.Auto, jpegBackendMode)
        }
        assertEquals(8080, settings.network.httpPort)
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Wifi, InterfaceType.Ethernet), setOf(AddressCategory.Private)),
            settings.network.filter,
        )
        with(settings.access) {
            assertFalse(pinEnabled)
            assertEquals(AccessSettings.PinPolicy.NewOnModuleStart, pinPolicy)
            assertEquals(null, pin)
            assertTrue(hidePinOnCaptureStart)
            assertTrue(limitWrongPins)
            assertEquals(3, blockMinutes)
        }
        with(settings.web) {
            assertEquals("#101418", background)
            assertTrue(titleEnabled)
            assertEquals(WebPageSettings.BlockLayout(WebPageSettings.Edge.Top, WebPageSettings.Presentation.Overlay, autoHide = true), titleLayout)
            assertEquals(WebPageSettings.BlockLayout(WebPageSettings.Edge.Bottom, WebPageSettings.Presentation.Overlay, autoHide = true), controlsLayout)
        }
        with(settings.behavior) {
            assertFalse(keepScreenAwake)
            assertFalse(stopOnScreenOff)
            assertEquals(60, addressLossTimeoutSeconds)
            assertEquals(StreamBehaviorSettings.PostStopImage.Placeholder, postStopImage)
            assertTrue(notifySlowViewers)
        }
        assertEquals(Json.parseToJsonElement(payload), Json.encodeToJsonElement(MjpegSettings.Data.serializer(), settings))
    }

    @Test
    fun invalidMembersInvalidateWholeSnapshot() {
        val invalid = listOf(
            """"image":{"outputSelection":"TargetSize"}""",
            """"image":{"cropInsets":{"left":-1,"top":0,"right":0,"bottom":0}}""",
            """"image":{"targetSize":{"widthPx":0,"heightPx":360}}""",
            """"image":{"targetSize":{"widthPx":640,"heightPx":-1}}""",
            """"network":{"filter":{"families":[],"interfaceTypes":["Wifi"],"categories":["Private"]}}""",
            """"network":{"filter":{"families":["Ipv4"],"interfaceTypes":[],"categories":["Private"]}}""",
            """"network":{"filter":{"families":["Ipv4"],"interfaceTypes":["Wifi"],"categories":[]}}""",
            """"network":{"filter":{"families":["Ipv7"],"interfaceTypes":["Wifi"],"categories":["Private"]}}""",
            """"access":{"pinPolicy":"Unknown"}""",
            """"access":{"blockMinutes":0}""",
        ) + listOf(-1, 101).map { """"image":{"jpegQuality":$it}""" } +
                listOf(80, 1023, 65536).map { """"network":{"httpPort":$it}""" } +
                listOf(9, 1801).map { """"behavior":{"stopAfterNetworkLossSeconds":$it}""" } +
                listOf("12345", "1234567", "12 456", "１２３４５６", "abcdef").map { """"access":{"pin":{"value":"$it"}}""" }
        for (member in invalid) {
            assertFailsWith<IllegalArgumentException>(member) {
                Json.decodeFromString<MjpegSettings.Data>("""{"web":{"title":"Keep only when valid"},$member}""")
            }
        }
        for (color in listOf("101418", "#123", "#12345678", "#12345g", " #101418")) {
            assertFailsWith<IllegalArgumentException>(color) {
                Json.decodeFromString<MjpegSettings.Data>("""{"web":{"title":"Saved","background":"$color"}}""")
            }
        }
        // Test model validation directly so rejection of non-finite numbers is independent of JSON syntax.
        for (scale in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -1.0, Double.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException>("scale $scale") { ImageSettings(scalePercent = scale) }
        }
    }

    @Test
    fun tinyScaleRoundTripsWhenItsScaleFactorIsStillPositive() {
        val scale = Double.MIN_VALUE * 100.0
        val image = ImageSettings(scalePercent = scale)
        val encoded = Json.encodeToString(ImageSettings.serializer(), image)
        val restored = Json.decodeFromString<ImageSettings>(encoded)
        assertEquals(scale, restored.scalePercent)
        assertEquals(Double.MIN_VALUE, restored.scalePercent / 100.0)
    }

    @Test
    fun savedValuesAcceptBoundaryInputs() {
        val title = "x".repeat(64)
        for ((quality, port, timeout, block, scale) in listOf(
            SavedBounds(0, 1024, 10, 1, 250.0),
            SavedBounds(100, 65535, 1800, Int.MAX_VALUE, Double.MAX_VALUE),
        )) {
            val payload = """
                {
                  "image":{"scalePercent":$scale,"jpegQuality":$quality,"outputSelection":"TargetSize","targetSize":{"widthPx":8193,"heightPx":9000}},
                  "network":{"httpPort":$port},
                  "access":{"pin":{"value":"000007"},"blockMinutes":$block},
                  "web":{"title":"$title","background":"#aAbBcC"},
                  "behavior":{"stopAfterNetworkLossSeconds":$timeout}
                }
            """
            val saved = Json.decodeFromString<MjpegSettings.Data>(payload)
            assertEquals(quality, saved.image.jpegQuality)
            assertEquals(scale, saved.image.scalePercent)
            assertEquals(OutputSize.TargetSize(8193, 9000, OutputSize.ContentMode.AspectFit), saved.image.targetSize)
            assertEquals(ImageSettings.OutputSelection.TargetSize, saved.image.outputSelection)
            assertEquals(port, saved.network.httpPort)
            assertEquals(SecretValue("000007"), saved.access.pin)
            assertEquals(block, saved.access.blockMinutes)
            assertEquals(title, saved.web.title)
            assertEquals("#aAbBcC", saved.web.background)
            assertEquals(timeout, saved.behavior.addressLossTimeoutSeconds)
        }
    }

    private data class SavedBounds(val quality: Int, val port: Int, val timeout: Int, val block: Int, val scale: Double)

    @Test
    fun savedImageRetainsInactiveChoices() {
        val payload = """
            {
              "sourceRegion":"RightHalf","cropInsets":{"left":1,"top":2,"right":3,"bottom":4},
              "scalePercent":75.0,"targetSize":{"widthPx":320,"heightPx":240,"contentMode":"Stretch"},
              "rotation":"Degrees90","mirror":"Horizontal","colorMode":"Grayscale","jpegQuality":91,
              "frameRate":{"type":"SamplingInterval","interval":"PT2S"},"jpegBackendMode":"FrameworkOnly"
            }
        """
        val saved = Json.decodeFromString<ImageSettings>(payload)
        val insets = CropInsetsPx(1, 2, 3, 4)
        assertEquals(
            ImageSettings(
                sourceRegion = SourceRegion.RightHalf, cropEnabled = false, cropInsets = insets,
                outputSelection = ImageSettings.OutputSelection.Scale, scalePercent = 75.0,
                targetSize = OutputSize.TargetSize(320, 240, OutputSize.ContentMode.Stretch),
                rotation = Rotation.Degrees90, mirror = Mirror.Horizontal, colorMode = ColorMode.Grayscale,
                jpegQuality = 91, frameRate = FrameRate.SamplingInterval(2.seconds), jpegBackendMode = JpegBackendMode.FrameworkOnly,
            ),
            saved,
        )
        assertEquals(CropInsetsPx.ZERO, saved.effectiveCropInsets)
        assertEquals(insets, saved.copy(cropEnabled = true).effectiveCropInsets)
        assertEquals(Json.parseToJsonElement(payload), Json.encodeToJsonElement(ImageSettings.serializer(), saved))
    }

    @Test
    fun savedRatesAcceptOnlySupportedValues() {
        val rates = mapOf(
            """{"type":"Auto"}""" to FrameRate.Auto,
            """{"type":"MaxFps","fps":1}""" to FrameRate.MaxFps(1),
            """{"type":"MaxFps","fps":24}""" to FrameRate.MaxFps(24),
            """{"type":"MaxFps","fps":120}""" to FrameRate.MaxFps(120),
            """{"type":"SamplingInterval","interval":"PT1S"}""" to FrameRate.SamplingInterval(1.seconds),
            """{"type":"SamplingInterval","interval":"PT1H"}""" to FrameRate.SamplingInterval(3600.seconds),
        )
        for ((rate, expected) in rates) {
            val payload = """{"frameRate":$rate}"""
            val saved = Json.decodeFromString<ImageSettings>(payload)
            assertEquals(expected, saved.frameRate, rate)
            val encoded = Json.encodeToJsonElement(ImageSettings.serializer(), saved)
            assertEquals(Json.parseToJsonElement(if (expected == FrameRate.Auto) "{}" else payload), encoded)
        }
        for (rate in listOf(
            """{"type":"MaxFps","fps":0}""",
            """{"type":"MaxFps","fps":121}""",
            """{"type":"SamplingInterval","interval":"PT0.999S"}""",
            """{"type":"SamplingInterval","interval":"PT3600.001S"}""",
            """{"type":"SamplingInterval","interval":"not-duration"}""",
        )) {
            assertFailsWith<IllegalArgumentException>(rate) {
                Json.decodeFromString<MjpegSettings.Data>("""{"web":{"title":"Saved"},"image":{"frameRate":$rate}}""")
            }
        }
    }

    @Test
    fun targetHalfRoundsUpWithoutOverflow() {
        for ((pixels, expected) in mapOf(1 to 1, 1080 to 540, 1081 to 541, Int.MAX_VALUE to 1_073_741_824)) {
            assertEquals(expected, ImageSettings.uiDefaultTargetDimensionPx(pixels), "$pixels px")
        }
    }

    @Test
    fun webAndBehaviorKeepIndependentWireFields() {
        val payload = """
            {
              "web":{"background":"#AABBCC","title":"Named stream","titleEnabled":false,
                     "titleLayout":{"position":"Bottom","presentation":"Bar","autoHide":false},
                     "controlsLayout":{"position":"Top","presentation":"Overlay","autoHide":false}},
              "behavior":{"keepScreenAwake":true,"stopOnScreenOff":true,"stopAfterNetworkLossSeconds":10,
                          "postStopImage":"LastAvailableFrame","notifySlowViewers":false}
            }
        """
        val decoded = Json.decodeFromString<MjpegSettings.Data>(payload)
        assertEquals(
            WebPageSettings(
                background = "#AABBCC", title = "Named stream", titleEnabled = false,
                titleLayout = WebPageSettings.BlockLayout(WebPageSettings.Edge.Bottom, WebPageSettings.Presentation.Bar, autoHide = false),
                controlsLayout = WebPageSettings.BlockLayout(WebPageSettings.Edge.Top, WebPageSettings.Presentation.Overlay, autoHide = false),
            ),
            decoded.web,
        )
        assertEquals(
            StreamBehaviorSettings(
                keepScreenAwake = true, stopOnScreenOff = true, addressLossTimeoutSeconds = 10,
                postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame, notifySlowViewers = false,
            ),
            decoded.behavior,
        )
        assertEquals(Json.parseToJsonElement(payload), Json.encodeToJsonElement(MjpegSettings.Data.serializer(), decoded))
    }

    @Test
    fun replacingPinPreservesAccessChoices() {
        for (policy in AccessSettings.PinPolicy.entries) {
            for (previous in listOf(null, SecretValue("000007"))) {
                val original = AccessSettings(
                    pinEnabled = true, pinPolicy = policy, pin = previous, hidePinOnCaptureStart = false, limitWrongPins = false, blockMinutes = 7,
                )
                val updated = original.withGeneratedPin()
                val pin = assertNotNull(updated.pin)
                assertTrue(pin.value.matches(Regex("[0-9]{6}")))
                assertNotEquals(previous, pin)
                assertEquals(original.copy(pin = pin), updated)
            }
        }
    }

    @Test
    fun savedFilterAndAccessPreserveChoices() {
        val payload = """
            {
              "network":{"filter":{"families":["Ipv6","Ipv4"],"interfaceTypes":["Mobile","Vpn"],"categories":["NonPrivate","Loopback"]},"httpPort":9000},
              "access":{"pinEnabled":true,"pinPolicy":"Permanent","pin":{"value":"001234"},"hidePinOnCaptureStart":false,"limitWrongPins":false,"blockMinutes":7},
              "web":{"title":""}
            }
        """
        val settings = Json.decodeFromString<MjpegSettings.Data>(payload)
        assertEquals(
            NetworkSettings(
                NetworkAddressFilter(
                    setOf(AddressFamily.Ipv4, AddressFamily.Ipv6), setOf(InterfaceType.Mobile, InterfaceType.Vpn),
                    setOf(AddressCategory.NonPrivate, AddressCategory.Loopback),
                ),
                httpPort = 9000,
            ),
            settings.network,
        )
        assertEquals(
            AccessSettings(
                pinEnabled = true, pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("001234"),
                hidePinOnCaptureStart = false, limitWrongPins = false, blockMinutes = 7,
            ),
            settings.access,
        )
        val expected = Json.parseToJsonElement(payload).jsonObject
        val saved = Json.encodeToJsonElement(MjpegSettings.Data.serializer(), settings).jsonObject
        assertEquals(expected.getValue("access"), saved.getValue("access"))
        val network = saved.getValue("network").jsonObject
        val expectedNetwork = expected.getValue("network").jsonObject
        assertEquals(expectedNetwork.keys, network.keys)
        assertEquals(expectedNetwork.getValue("httpPort"), network.getValue("httpPort"))
        val filter = network.getValue("filter").jsonObject
        val expectedFilter = expectedNetwork.getValue("filter").jsonObject
        assertEquals(expectedFilter.keys, filter.keys)
        for (group in expectedFilter.keys) {
            // Sorting ignores iteration order while preserving any duplicate entries.
            assertEquals(
                expectedFilter.getValue(group).jsonArray.sortedBy { it.toString() },
                filter.getValue(group).jsonArray.sortedBy { it.toString() },
                group,
            )
        }
    }

    @Test
    fun pinIsRedactedOnlyInText() {
        val pin = SecretValue("001234")
        val settings = MjpegSettings.Data(access = AccessSettings(pin = pin), web = WebPageSettings(title = "Stream"))
        assertNotEquals(SecretValue("001235"), pin)
        for (value in listOf(pin, settings.access, settings)) {
            assertTrue("<redacted>" in value.toString())
            assertFalse("001234" in value.toString())
        }
        assertEquals(Json.parseToJsonElement("""{"value":"001234"}"""), Json.encodeToJsonElement(SecretValue.serializer(), pin))
    }

    @Test
    fun normalizedTitleKeepsOnlyCompletePairsAtLimit() {
        val prefix = "x".repeat(62)
        assertEquals(prefix + "📱", WebPageSettings.normalizeTitle(prefix + "📱z"))
        assertEquals(prefix + "x", WebPageSettings.normalizeTitle(prefix + "x📱"))
        assertEquals(prefix + "xy", WebPageSettings.normalizeTitle(prefix + "xy"))
        assertEquals(prefix + "xy", WebPageSettings.normalizeTitle(prefix + "xyz"))
        assertEquals("", WebPageSettings.normalizeTitle(""))
        assertEquals(" a  b ", WebPageSettings.normalizeTitle(" a\r\nb "))
        for (separator in listOf('\n', '\u000B', '\u000C', '\r', '\u0085', '\u2028', '\u2029')) {
            assertEquals("a b", WebPageSettings.normalizeTitle("a" + separator + "b"), "separator " + separator.code)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class WebPageSettingsDeviceTitleTest {
    @Test
    fun deviceTitleCombinesTrimmedMetadata() {
        for ((manufacturer, model, expected) in listOf(
            Triple(" ACME ", " acme Tablet ", "acme Tablet"),
            Triple(" Acme ", " Model One ", "Acme Model One"),
            Triple("", " Model One ", "Model One"),
            Triple("Acme", "", "Acme"),
            Triple("unknown", "Pixel 8", "Pixel 8"),
            Triple("Acme", " UNKNOWN ", "Acme"),
            Triple(" Unknown ", "unknown", "Android device"),
            Triple("  ", " \t ", "Android device"),
            Triple("Acme", "X\n" + "y".repeat(58), "Acme X " + "y".repeat(57)),
        )) {
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
            assertEquals(expected, WebPageSettings().title, "$manufacturer / $model")
        }
    }
}
