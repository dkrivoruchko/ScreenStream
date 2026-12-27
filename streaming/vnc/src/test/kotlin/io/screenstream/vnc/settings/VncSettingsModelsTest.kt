package io.screenstream.vnc.settings

import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class VncSettingsModelsTest {
    @Test
    fun omittedFieldsKeepTheirOriginalDefaults() {
        val restored = Json.decodeFromString<VncSettings.Data>("""{"name":"Tablet"}""")
        val filter = restored.network.filter
        assertEquals(setOf(AddressFamily.Ipv4), filter.families)
        assertEquals(setOf(InterfaceType.Wifi, InterfaceType.Ethernet), filter.interfaceTypes)
        assertEquals(setOf(AddressCategory.Private), filter.categories)
        assertEquals(5900, restored.network.port)
        assertEquals(60, restored.behavior.addressLossTimeoutSeconds)
        assertEquals(50.0, restored.image.scalePercent)
        assertEquals(AccessProfile.VncAuth, restored.access.profile)
        assertTrue(restored.access.hidePasswordOnCaptureStart)
        assertTrue(restored.access.limitFailedLogins)
        assertEquals(3, restored.access.blockMinutes)
    }

    @Test
    fun savedFormatPreservesInactiveChoicesAndBothPasswords() {
        val json = """
            {
              "name":"Tablet",
              "image":{
                "sourceRegion":"RightHalf",
                "rotation":"Degrees90",
                "mirror":"Horizontal",
                "colorMode":"Grayscale",
                "cropInsets":{"left":1,"top":2,"right":3,"bottom":4},
                "targetSize":{"widthPx":8192,"heightPx":1},
                "frameRate":{"type":"SamplingInterval","interval":"PT2S"}
              },
              "network":{
                "filter":{"families":["Ipv6"],"interfaceTypes":["Vpn"],"categories":["NonPrivate"]},
                "port":65535
              },
              "access":{
                "profile":"X509Plain",
                "vncAuth":{"permanent":true,"password":{"value":"Alpha123"}},
                "x509Plain":{"password":{"value":"Beta4567Beta4567"}}
              }
            }
        """
        val expected = VncSettings.Data(
            name = "Tablet",
            image = ImageSettings(
                sourceRegion = SourceRegion.RightHalf,
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                cropInsets = CropInsetsPx(1, 2, 3, 4),
                targetSize = OutputSize.TargetSize(8192, 1, OutputSize.ContentMode.AspectFit),
                frameRate = FrameRate.SamplingInterval(2.seconds),
            ),
            network = NetworkSettings(
                filter = NetworkAddressFilter(setOf(AddressFamily.Ipv6), setOf(InterfaceType.Vpn), setOf(AddressCategory.NonPrivate)),
                port = 65535,
            ),
            access = AccessSettings(
                profile = AccessProfile.X509Plain,
                vncAuth = PasswordSettings(permanent = true, password = SecretValue("Alpha123")),
                x509Plain = PasswordSettings(password = SecretValue("Beta4567Beta4567")),
            ),
        )
        val restored = Json.decodeFromString<VncSettings.Data>(json)
        assertEquals(expected, restored)
        assertEquals(ImageSettings.OutputSelection.Scale, restored.image.outputSelection)
        assertEquals(Json.parseToJsonElement(json), Json.encodeToJsonElement(VncSettings.Data.serializer(), expected))
    }

    @Test
    fun savedFrameRatesKeepTheirTypeAndFractionalPrecision() {
        val auto = Json.decodeFromString<ImageSettings>("""{"frameRate":{"type":"Auto"}}""")
        assertEquals(FrameRate.Auto, auto.frameRate)
        assertEquals(Json.parseToJsonElement("{}"), Json.encodeToJsonElement(ImageSettings.serializer(), auto))

        val capped = """{"frameRate":{"type":"MaxFps","fps":120}}"""
        val image = Json.decodeFromString<ImageSettings>(capped)
        assertEquals(FrameRate.MaxFps(120), image.frameRate)
        assertEquals(Json.parseToJsonElement(capped), Json.encodeToJsonElement(ImageSettings.serializer(), image))

        for (value in listOf(1.5, 1.25, 1.234)) {
            val json = """{"frameRate":{"type":"SamplingInterval","interval":"PT${value}S"}}"""
            val sampled = Json.decodeFromString<ImageSettings>(json)
            assertEquals(FrameRate.SamplingInterval(value.seconds), sampled.frameRate)
            val saved = Json.encodeToString(ImageSettings.serializer(), sampled)
            assertEquals(sampled, Json.decodeFromString<ImageSettings>(saved))
        }
    }

    @Test
    fun invalidImageSettingsRejectTheSnapshotEvenWhenInactive() {
        checkBoundary(""""image":{"scalePercent":0.01}""", "0.01", "0")
        checkBoundary(""""image":{"scalePercent":200}""", "200", "200.01")
        val target = """"image":{"targetSize":{"widthPx":8192,"heightPx":1}}"""
        checkBoundary(target, "8192", "8193")
        checkBoundary(target, ":1}", ":0}")
        checkBoundary(
            """"image":{"outputSelection":"TargetSize","targetSize":{"widthPx":1,"heightPx":1}}""",
            ""","targetSize":{"widthPx":1,"heightPx":1}""", "",
        )
        val interval = """"image":{"frameRate":{"type":"SamplingInterval","interval":"PT1S"}}"""
        checkBoundary(interval, "PT1S", "PT0.99S")
        checkBoundary(interval.replace("PT1S", "PT3600S"), "PT3600S", "PT3600.01S")
    }

    @Test
    fun savedListenerRequiresAValidPortAndEveryFilterGroup() {
        checkBoundary(""""network":{"port":1024}""", "1024", "1023")
        checkBoundary(""""network":{"port":65535}""", "65535", "65536")
        val filter = """"network":{"filter":{"families":["Ipv4"],"interfaceTypes":["Wifi"],"categories":["Private"]}}"""
        for (entry in listOf("Ipv4", "Wifi", "Private")) checkBoundary(filter, "\"$entry\"", "")
    }

    @Test
    fun savedTimeoutsMustBeWithinTheirAllowedRanges() {
        checkBoundary(""""access":{"blockMinutes":1}""", "1", "0")
        checkBoundary(""""access":{"blockMinutes":60}""", "60", "61")
        checkBoundary(""""behavior":{"addressLossTimeoutSeconds":10}""", "10", "9")
        checkBoundary(""""behavior":{"addressLossTimeoutSeconds":1800}""", "1800", "1801")
    }

    @Test
    fun invalidInactivePasswordsRejectTheWholeSnapshot() {
        checkBoundary(""""access":{"x509Plain":{"password":{"value":"Alpha123"}}}""", "Alpha123", "short")
        checkBoundary(
            """"access":{"profile":"X509Plain","vncAuth":{"password":{"value":"Alpha123"}}}""",
            "Alpha123", "Alpha1234",
        )
    }

    @Test
    fun normalizedNamesKeepWholeSurrogatePairsAndReplaceLineBreaks() {
        val pair = "\uD83D\uDCF1"
        val exact = "a".repeat(62) + pair
        val prefix = "a".repeat(63)
        assertEquals(exact, VncSettings.Data.normalizeName(exact + "x"))
        assertEquals(prefix, VncSettings.Data.normalizeName(prefix + pair))
        assertEquals("a  b c d e", VncSettings.Data.normalizeName("a\r\nb\u0085c\u2028d\u2029e"))
        assertEquals("a b", Json.decodeFromString<VncSettings.Data>("""{"name":"a b"}""").name)
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString<VncSettings.Data>("""{"name":"a\nb"}""") }
    }

    private fun checkBoundary(member: String, valid: String, invalid: String) {
        // Decode the same structure first so malformed fixtures cannot pass as validation errors.
        val json = """{"name":"Tablet",$member}"""
        Json.decodeFromString<VncSettings.Data>(json)
        val rejected = json.replace(valid, invalid)
        Json.parseToJsonElement(rejected)
        assertFailsWith<IllegalArgumentException>(rejected) { Json.decodeFromString<VncSettings.Data>(rejected) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class VncDefaultNameTest {
    @Test
    fun deviceNameCombinesAvailableManufacturerAndModel() {
        for ((manufacturer, model, expected) in listOf(
            Triple(" Acme ", " Model One ", "Acme Model One"),
            Triple("Acme", "acme Tablet", "acme Tablet"),
            Triple("unknown", "Tablet", "Tablet"),
            Triple("Acme", " UNKNOWN ", "Acme"),
            Triple(" unknown ", "unknown", "Android device"),
        )) {
            ShadowBuild.setManufacturer(manufacturer)
            ShadowBuild.setModel(model)
            assertEquals(expected, VncSettings.Data().name, "$manufacturer / $model")
        }
    }
}
