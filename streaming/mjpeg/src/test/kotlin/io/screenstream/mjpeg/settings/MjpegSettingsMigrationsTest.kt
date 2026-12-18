package io.screenstream.mjpeg.settings

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddress
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.networkaddress.NetworkAddressInventory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegSettingsMigrationsTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val files = TemporaryFolder()

    private val defaults = MjpegSettings.Data(web = WebPageSettings(title = "Acme Tablet"))
    private val port = intPreferencesKey("SERVER_PORT")
    private val interfaceMask = intPreferencesKey("INTERFACE_FILTER")
    private val addressMask = intPreferencesKey("ADDRESS_FILTER")
    private val ipv4 = booleanPreferencesKey("ENABLE_IPV4")
    private val ipv6 = booleanPreferencesKey("ENABLE_IPV6")
    private val wifiOnly = booleanPreferencesKey("USE_WIFI_ONLY")
    private val localhostOnly = booleanPreferencesKey("LOCAL_HOST_ONLY")
    private val enableLocalhost = booleanPreferencesKey("ENABLE_LOCAL_HOST")
    private val allInterfaces = setOf(InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Mobile, InterfaceType.Vpn, InterfaceType.Other)
    private val legacyCategories = setOf(AddressCategory.Private, AddressCategory.NonPrivate, AddressCategory.Loopback)
    private val Context.sourceFile: File get() = preferencesDataStoreFile("MJPEG_settings")
    private val Context.destinationFile: File get() = preferencesDataStoreFile("mjpeg")

    @Before
    fun setDeviceName() {
        ShadowBuild.setManufacturer("Acme")
        ShadowBuild.setModel("Tablet")
    }

    @Test
    fun legacyValuesAreImportedWithoutSyntheticTitle() = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            seedPreferences(
                context.sourceFile,
                preferencesOf(
                    intPreferencesKey("JPEG_QUALITY") to 42,
                    intPreferencesKey("MAX_FPS") to -5,
                    intPreferencesKey("HTML_BACK_COLOR") to 0xAA123456.toInt(),
                    booleanPreferencesKey("IMAGE_CROP") to true,
                    intPreferencesKey("IMAGE_CROP_LEFT") to 12,
                    interfaceMask to 2, addressMask to 4, ipv6 to true, port to 9000,
                    booleanPreferencesKey("ENABLE_PIN") to true,
                    booleanPreferencesKey("NEW_PIN_ON_APP_START") to false,
                    stringPreferencesKey("PIN") to "001234",
                    booleanPreferencesKey("HIDE_PIN_ON_START") to false,
                    booleanPreferencesKey("BLOCK_ADDRESS") to false,
                    booleanPreferencesKey("KEEP_AWAKE") to true,
                    booleanPreferencesKey("STOP_ON_SLEEP") to true,
                    booleanPreferencesKey("NOTIFY_SLOW_CONNECTIONS") to false,
                    booleanPreferencesKey("HTML_SHOW_PRESS_START") to false,
                    booleanPreferencesKey("HTML_KEEP_IMAGE_ON_RECONNECT") to false,
                ),
            )
            val expected = MjpegSettings.Data(
                image = ImageSettings(
                    jpegQuality = 42, frameRate = FrameRate.SamplingInterval(5.seconds), cropEnabled = true, cropInsets = CropInsetsPx(12, 0, 0, 0),
                ),
                network = NetworkSettings(
                    filter = NetworkAddressFilter(
                        setOf(AddressFamily.Ipv4, AddressFamily.Ipv6), setOf(InterfaceType.Mobile), setOf(AddressCategory.NonPrivate),
                    ),
                    httpPort = 9000,
                ),
                access = AccessSettings(
                    pinEnabled = true, pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("001234"),
                    hidePinOnCaptureStart = false, limitWrongPins = false,
                ),
                web = WebPageSettings(title = "Acme Tablet", background = "#123456"),
                behavior = StreamBehaviorSettings(
                    keepScreenAwake = true, stopOnScreenOff = true, addressLossTimeoutSeconds = 60,
                    postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame, notifySlowViewers = false,
                ),
            )
            assertEquals(expected, MjpegSettings(context).data.first())
            assertFalse(context.sourceFile.exists())
            assertEquals(setOf("DATA"), savedPreferences(context).asMap().keys.map { it.name }.toSet())
            val saved = Json.parseToJsonElement(readSavedSettingsJson(context)).jsonObject
            assertEquals(Json.parseToJsonElement("""{"background":"#123456"}"""), saved.getValue("web"))
            assertFalse("scalePercent" in saved.getValue("image").jsonObject)
            assertFalse("blockMinutes" in saved.getValue("access").jsonObject)

            ShadowBuild.setModel("New device")
            val fresh = files.copySettingsFrom(context)
            val settings = MjpegSettings(fresh)
            assertEquals(expected.copy(web = expected.web.copy(title = "Acme New device")), settings.data.first())
            settings.updateData { this }
            assertFalse("title" in Json.parseToJsonElement(readSavedSettingsJson(fresh)).jsonObject.getValue("web").jsonObject)
            settings.updateData { copy(network = network.copy(httpPort = 9100)) }
            assertEquals(
                Json.parseToJsonElement("""{"background":"#123456","title":"Acme New device"}"""),
                Json.parseToJsonElement(readSavedSettingsJson(fresh)).jsonObject.getValue("web"),
            )
        }
    }

    @Test
    fun firstUpdateEditsImportedSettings() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            seedPreferences(context.sourceFile, preferencesOf(port to 9000))
            val settings = MjpegSettings(context)
            settings.updateData {
                assertEquals(9000, network.httpPort)
                copy(image = image.copy(jpegQuality = 42))
            }
            assertFalse(context.sourceFile.exists())
            assertEquals(
                Json.parseToJsonElement("""{"network":{"httpPort":9000},"web":{"title":"Acme Tablet"},"image":{"jpegQuality":42}}"""),
                Json.parseToJsonElement(readSavedSettingsJson(context)),
            )
        }
    }

    @Test
    fun defaultOnlySourcesLeaveDataAbsent() = runBlocking {
        withTimeout(10.seconds) {
            val sources = mapOf(
                "absent" to null,
                "empty" to emptyPreferences(),
                "unsupported" to preferencesOf(booleanPreferencesKey("AUTO_CHANGE_PIN") to true),
                "defaults" to preferencesOf(
                    intPreferencesKey("JPEG_QUALITY") to 80, intPreferencesKey("MAX_FPS") to 0,
                    booleanPreferencesKey("KEEP_AWAKE") to false, booleanPreferencesKey("NOTIFY_SLOW_CONNECTIONS") to true,
                    booleanPreferencesKey("NEW_PIN_ON_APP_START") to true, booleanPreferencesKey("HTML_SHOW_PRESS_START") to true,
                    interfaceMask to 5, addressMask to 1,
                ),
                "invalid" to preferencesOf(
                    stringPreferencesKey("JPEG_QUALITY") to "42", intPreferencesKey("MAX_FPS") to Int.MIN_VALUE,
                    intPreferencesKey("RESIZE_FACTOR") to 0, intPreferencesKey("ROTATION") to 45,
                    intPreferencesKey("FLIP") to 3, port to 80, stringPreferencesKey("PIN") to "１２３４５６",
                ),
            )
            for ((reason, source) in sources) {
                val context = files.newSettingsContext()
                if (source != null) seedPreferences(context.sourceFile, source)
                assertEquals(defaults, MjpegSettings(context).data.first(), reason)
                assertFalse(context.sourceFile.exists(), reason)
                assertNoDestinationValues(context)
            }
        }
    }

    private suspend fun assertNoDestinationValues(context: Context) {
        if (context.destinationFile.exists()) assertEquals(emptyPreferences(), savedPreferences(context))
    }

    // Conversion tables exercise the real legacy file and migration callback, without starting a store per row.
    private suspend fun migrate(vararg entries: Preferences.Pair<*>): Preferences {
        val context = files.newSettingsContext()
        seedPreferences(context.sourceFile, preferencesOf(*entries))
        val result = MjpegSettingsMigration(context).migrate(emptyPreferences())
        assertFalse(context.sourceFile.exists())
        return result
    }

    private suspend fun imported(vararg entries: Preferences.Pair<*>): MjpegSettings.Data {
        val payload = assertNotNull(migrate(*entries)[settingsDataKey], "Expected a non-default import")
        return Json.decodeFromString<MjpegSettings.Data>(payload)
    }

    @Test
    fun invalidCropOrTargetDoesNotDiscardIndependentFields() = runBlocking {
        val width = intPreferencesKey("RESOLUTION_WIDTH")
        val height = intPreferencesKey("RESOLUTION_HEIGHT")
        for ((reason, invalid) in mapOf(
            "negative edge" to (intPreferencesKey("IMAGE_CROP_RIGHT") to -1),
            "invalid edge type" to (stringPreferencesKey("IMAGE_CROP_TOP") to "3"),
            "invalid enabled type" to (intPreferencesKey("IMAGE_CROP") to 1),
        )) {
            val saved = imported(
                booleanPreferencesKey("IMAGE_CROP") to true, intPreferencesKey("IMAGE_CROP_LEFT") to 9,
                intPreferencesKey("JPEG_QUALITY") to 32, invalid,
            )
            assertEquals(ImageSettings(jpegQuality = 32), saved.image, reason)
        }
        for ((reason, invalid) in mapOf(
            "zero width" to (width to 0),
            "invalid height type" to (stringPreferencesKey("RESOLUTION_HEIGHT") to "360"),
            "invalid stretch type" to (intPreferencesKey("RESOLUTION_STRETCH") to 1),
        )) {
            val saved = imported(width to 640, height to 360, intPreferencesKey("RESIZE_FACTOR") to 75, intPreferencesKey("ROTATION") to 90, invalid)
            assertEquals(ImageSettings(scalePercent = 75.0, rotation = Rotation.Degrees90), saved.image, reason)
        }
        assertEquals(emptyPreferences(), migrate(width to 640))
    }

    @Test
    fun rotatedTargetsKeepDormantScaleAndCrop() = runBlocking {
        val width = intPreferencesKey("RESOLUTION_WIDTH") to 640
        val height = intPreferencesKey("RESOLUTION_HEIGHT") to 360
        val landscape = OutputSize.TargetSize(640, 360, OutputSize.ContentMode.AspectFit)
        val portrait = OutputSize.TargetSize(360, 640, OutputSize.ContentMode.AspectFit)
        for ((degrees, rotation, expected) in listOf(
            Triple(0, Rotation.Degrees0, landscape), Triple(90, Rotation.Degrees90, portrait),
            Triple(180, Rotation.Degrees180, landscape), Triple(270, Rotation.Degrees270, portrait),
        )) {
            val saved = imported(
                width, height, intPreferencesKey("ROTATION") to degrees, intPreferencesKey("RESIZE_FACTOR") to 75,
                intPreferencesKey("IMAGE_CROP_RIGHT") to 7,
            )
            assertEquals(
                ImageSettings(
                    rotation = rotation, targetSize = expected, outputSelection = ImageSettings.OutputSelection.TargetSize,
                    scalePercent = 75.0, cropEnabled = false, cropInsets = CropInsetsPx(0, 0, 7, 0),
                ),
                saved.image,
                "$degrees degrees",
            )
        }
        val stretched = imported(width, height, booleanPreferencesKey("RESOLUTION_STRETCH") to true)
        assertEquals(OutputSize.TargetSize(640, 360, OutputSize.ContentMode.Stretch), stretched.image.targetSize)
    }

    @Test
    fun signedRateMapsToFpsOrInterval() = runBlocking {
        val rate = intPreferencesKey("MAX_FPS")
        for ((value, expected) in mapOf(
            1 to FrameRate.MaxFps(1), 30 to FrameRate.MaxFps(30), 120 to FrameRate.MaxFps(120),
            -1 to FrameRate.SamplingInterval(1.seconds), -3600 to FrameRate.SamplingInterval(3600.seconds),
        )) {
            assertEquals(expected, imported(rate to value).image.frameRate, "MAX_FPS $value")
        }
        for (value in listOf(0, 121, -3601, Int.MIN_VALUE)) {
            assertEquals(emptyPreferences(), migrate(rate to value), "MAX_FPS $value")
        }
    }

    @Test
    fun imageScalarsSurviveInvalidPort() = runBlocking {
        for ((entry, expected) in listOf(
            (intPreferencesKey("VR_MODE") to 1) to ImageSettings(sourceRegion = SourceRegion.LeftHalf),
            (intPreferencesKey("VR_MODE") to 2) to ImageSettings(sourceRegion = SourceRegion.RightHalf),
            (intPreferencesKey("RESIZE_FACTOR") to 1) to ImageSettings(scalePercent = 1.0),
            (intPreferencesKey("FLIP") to 1) to ImageSettings(mirror = Mirror.Horizontal),
            (intPreferencesKey("FLIP") to 2) to ImageSettings(mirror = Mirror.Vertical),
            (booleanPreferencesKey("IMAGE_GRAYSCALE") to true) to ImageSettings(colorMode = ColorMode.Grayscale),
            (intPreferencesKey("JPEG_QUALITY") to 0) to ImageSettings(jpegQuality = 0),
            (intPreferencesKey("JPEG_QUALITY") to 100) to ImageSettings(jpegQuality = 100),
        )) {
            assertEquals(defaults.copy(image = expected), imported(stringPreferencesKey("SERVER_PORT") to "wrong", entry))
        }
    }

    @Test
    fun wrongScalarTypesDoNotDiscardValidPorts() = runBlocking {
        val invalid = listOf(
            "VR_MODE", "ROTATION", "FLIP", "RESIZE_FACTOR", "JPEG_QUALITY", "MAX_FPS", "IMAGE_GRAYSCALE",
            "ENABLE_PIN", "NEW_PIN_ON_APP_START", "HIDE_PIN_ON_START", "BLOCK_ADDRESS", "HTML_BACK_COLOR",
            "KEEP_AWAKE", "STOP_ON_SLEEP", "NOTIFY_SLOW_CONNECTIONS", "HTML_SHOW_PRESS_START",
        ).map { stringPreferencesKey(it) to "wrong" }
        for (value in listOf(1024, 65535)) {
            val saved = imported(*invalid.toTypedArray(), booleanPreferencesKey("PIN") to true, port to value)
            assertEquals(defaults.copy(network = NetworkSettings(httpPort = value)), saved)
        }
    }

    @Test
    fun invalidFilterRetainsValidPort() = runBlocking {
        val invalidMembers = mapOf(
            "no family" to arrayOf(ipv4 to false, ipv6 to false),
            "IPv4 type" to arrayOf(stringPreferencesKey("ENABLE_IPV4") to "false"),
            "IPv6 type" to arrayOf(stringPreferencesKey("ENABLE_IPV6") to "true"),
            "negative interface" to arrayOf(interfaceMask to -1),
            "unknown interface" to arrayOf(interfaceMask to 16),
            "negative address" to arrayOf(addressMask to -1),
            "unknown address" to arrayOf(addressMask to 8),
            "interface mask type" to arrayOf(stringPreferencesKey("INTERFACE_FILTER") to "2"),
            "address mask type" to arrayOf(stringPreferencesKey("ADDRESS_FILTER") to "4"),
        )
        for ((reason, invalid) in invalidMembers) {
            val migrated = migrate(interfaceMask to 2, addressMask to 4, ipv6 to true, port to 9000, *invalid)
            assertEquals(
                Json.parseToJsonElement("""{"network":{"httpPort":9000},"web":{}}"""),
                Json.parseToJsonElement(checkNotNull(migrated[settingsDataKey])),
                reason,
            )
        }
    }

    // A distinctive port forces a payload even when a mask translates to the default filter.
    private suspend fun importedFilter(vararg entries: Preferences.Pair<*>): NetworkAddressFilter =
        imported(port to 9000, *entries).network.filter

    @Test
    fun legacyMasksSelectExactSets() = runBlocking {
        val interfaces = listOf(InterfaceType.Wifi, InterfaceType.Mobile, InterfaceType.Ethernet, InterfaceType.Vpn)
        for (mask in 0..15) {
            val expected = if (mask == 0) allInterfaces else interfaces.filterIndexed { index, _ -> (mask and (1 shl index)) != 0 }.toSet()
            assertEquals(expected, importedFilter(interfaceMask to mask).interfaceTypes, "Interface mask $mask")
        }
        val categories = listOf(AddressCategory.Private, AddressCategory.Loopback, AddressCategory.NonPrivate)
        for (mask in 0..7) {
            val expected = if (mask == 0) legacyCategories else categories.filterIndexed { index, _ -> (mask and (1 shl index)) != 0 }.toSet()
            assertEquals(expected, importedFilter(addressMask to mask).categories, "Address mask $mask")
        }
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv6), allInterfaces, legacyCategories),
            importedFilter(interfaceMask to 0, addressMask to 0, ipv4 to false, ipv6 to true),
        )
    }

    @Test
    fun modernMaskOverridesOnlyItsHistoricalKeys() = runBlocking {
        val nonLoopback = setOf(AddressCategory.Private, AddressCategory.NonPrivate)
        for (wifi in listOf(false, true)) {
            for (localOnly in listOf(false, true)) {
                for (includeLocal in listOf(false, true)) {
                    val filter = importedFilter(wifiOnly to wifi, localhostOnly to localOnly, enableLocalhost to includeLocal)
                    val expectedInterfaces = when {
                        !wifi -> allInterfaces
                        localOnly -> setOf(InterfaceType.Wifi, InterfaceType.Other)
                        else -> setOf(InterfaceType.Wifi)
                    }
                    val expectedCategories = when {
                        localOnly -> setOf(AddressCategory.Loopback)
                        includeLocal -> legacyCategories
                        else -> nonLoopback
                    }
                    val reason = "WiFi $wifi, localhost only $localOnly, include localhost $includeLocal"
                    assertEquals(expectedInterfaces, filter.interfaceTypes, reason)
                    assertEquals(expectedCategories, filter.categories, reason)
                }
            }
        }
        val historical = arrayOf(wifiOnly to true, localhostOnly to false)
        val wifiFilter = NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Wifi), nonLoopback)
        assertEquals(wifiFilter, importedFilter(*historical))
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Ethernet), setOf(AddressCategory.Private)),
            importedFilter(*historical, interfaceMask to 4, addressMask to 1),
        )
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Mobile), nonLoopback),
            importedFilter(*historical, interfaceMask to 2),
        )
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Wifi), legacyCategories),
            importedFilter(*historical, addressMask to 0),
        )
        assertEquals(defaults.network.filter, importedFilter(*historical, stringPreferencesKey("INTERFACE_FILTER") to "4"))
        assertEquals(defaults.network.filter, importedFilter(*historical, stringPreferencesKey("ENABLE_LOCAL_HOST") to "true"))
        assertEquals(
            NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Vpn), setOf(AddressCategory.NonPrivate)),
            importedFilter(
                interfaceMask to 8, addressMask to 4, stringPreferencesKey("USE_WIFI_ONLY") to "wrong",
                stringPreferencesKey("LOCAL_HOST_ONLY") to "wrong", stringPreferencesKey("ENABLE_LOCAL_HOST") to "wrong",
            ),
        )
    }

    @Test
    fun onlyLoopbackAddsOther() = runBlocking {
        val loopback = NetworkAddress(1, InetAddress.getByName("127.0.0.1"), "lo", InterfaceType.Other)
        val privateOther = NetworkAddress(2, InetAddress.getByName("192.168.42.1"), "unknown0", InterfaceType.Other)
        val publicOther = NetworkAddress(3, InetAddress.getByName("192.0.2.1"), "unknown0", InterfaceType.Other)
        val privateWifi = NetworkAddress(4, InetAddress.getByName("192.168.42.2"), "wlan0", InterfaceType.Wifi)
        val publicWifi = NetworkAddress(5, InetAddress.getByName("192.0.2.2"), "wlan0", InterfaceType.Wifi)
        val addresses = listOf(loopback, privateOther, publicOther, privateWifi, publicWifi)
        val inventory = NetworkAddressInventory(addresses.associate { it.ipKey to listOf(it) })
        val interfaces = listOf(
            emptyArray<Preferences.Pair<*>>() to setOf(InterfaceType.Wifi, InterfaceType.Ethernet),
            arrayOf(interfaceMask to 0) to allInterfaces,
            arrayOf(interfaceMask to 5) to setOf(InterfaceType.Wifi, InterfaceType.Ethernet),
            arrayOf(wifiOnly to true) to setOf(InterfaceType.Wifi),
        )
        for (local in listOf(addressMask to 2, localhostOnly to true)) {
            for ((selection, expected) in interfaces) {
                val filter = importedFilter(local, *selection)
                assertEquals(expected + InterfaceType.Other, filter.interfaceTypes)
                assertEquals(setOf(AddressCategory.Loopback), filter.categories)
                assertEquals(listOf(loopback), inventory.select(filter))
            }
        }
        for ((mask, expected) in mapOf(
            0 to setOf(privateWifi, publicWifi), 3 to setOf(privateWifi), 6 to setOf(publicWifi), 7 to setOf(privateWifi, publicWifi),
        )) {
            val filter = importedFilter(interfaceMask to 5, addressMask to mask)
            assertEquals(setOf(InterfaceType.Wifi, InterfaceType.Ethernet), filter.interfaceTypes)
            assertEquals(expected, inventory.select(filter).toSet(), "Mixed mask $mask")
        }
    }

    @Test
    fun existingDataPreventsImport() = runBlocking {
        withTimeout(10.seconds) {
            val existing = """{ "web" : { "title" : "Existing" }, "network" : { "httpPort" : 9500 } }"""
            val valid = preferencesOf(settingsDataKey to existing)
            for (destination in listOf(valid, preferencesOf(settingsDataKey to "not json"), preferencesOf(booleanPreferencesKey("DATA") to true))) {
                val legacy = preferencesOf(port to 9000)
                // Observe precedence before the JSON store can repair a malformed destination.
                val direct = files.newSettingsContext()
                seedPreferences(direct.sourceFile, legacy)
                assertEquals(destination, MjpegSettingsMigration(direct).migrate(destination))
                assertFalse(direct.sourceFile.exists())

                val context = files.newSettingsContext()
                seedPreferences(context.sourceFile, legacy)
                seedPreferences(context.destinationFile, destination)
                val observed = MjpegSettings(context).data.first()
                assertFalse(context.sourceFile.exists())
                if (destination == valid) {
                    assertEquals(MjpegSettings.Data(network = NetworkSettings(httpPort = 9500), web = WebPageSettings(title = "Existing")), observed)
                    assertEquals(valid, savedPreferences(context))
                } else {
                    assertEquals(defaults, observed)
                    assertEquals(emptyPreferences(), savedPreferences(context))
                }
            }
        }
    }

    @Test
    fun restoredSourceIsEligibleWhenDestinationLacksData() = runBlocking {
        withTimeout(10.seconds) {
            val original = files.newSettingsContext()
            seedPreferences(original.sourceFile, preferencesOf(port to 9000))
            assertEquals(9000, MjpegSettings(original).data.first().network.httpPort)
            assertFalse(original.sourceFile.exists())
            assertEquals(9000, MjpegSettings(files.copySettingsFrom(original)).data.first().network.httpPort)

            val unrelated = stringPreferencesKey("unrelated")
            for (destination in listOf(emptyPreferences(), preferencesOf(unrelated to "keep"))) {
                val initial = files.newSettingsContext()
                seedPreferences(initial.sourceFile, emptyPreferences())
                seedPreferences(initial.destinationFile, destination)
                assertEquals(defaults, MjpegSettings(initial).data.first())
                assertFalse(initial.sourceFile.exists())
                assertEquals(destination, savedPreferences(initial))

                val restored = files.copySettingsFrom(initial)
                seedPreferences(restored.sourceFile, preferencesOf(port to 9200))
                assertEquals(9200, MjpegSettings(restored).data.first().network.httpPort)
                assertFalse(restored.sourceFile.exists())
                val saved = savedPreferences(restored)
                assertEquals(destination[unrelated], saved[unrelated])
                assertEquals(destination.asMap().keys + settingsDataKey, saved.asMap().keys)
                assertEquals(
                    Json.parseToJsonElement("""{"network":{"httpPort":9200},"web":{}}"""),
                    Json.parseToJsonElement(checkNotNull(saved[settingsDataKey])),
                )
            }
        }
    }

    @Test
    fun corruptSourceIsConsumedWithoutData() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            check(checkNotNull(context.sourceFile.parentFile).mkdirs())
            context.sourceFile.writeBytes(byteArrayOf(0))
            assertEquals(defaults, MjpegSettings(context).data.first())
            assertFalse(context.sourceFile.exists())
            assertNoDestinationValues(context)
        }
    }

    @Test
    fun readFailureConsumesSource() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            check(context.sourceFile.mkdirs())
            val settings = MjpegSettings(context)
            assertFailsWith<IOException> { settings.updateData { this } }
            assertFalse(context.sourceFile.exists())
            assertFalse(context.destinationFile.exists())
            assertRetrySucceedsWithoutImport(settings, context)
        }
    }

    @Test
    fun commitFailureLeavesNothingToReimport() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            seedPreferences(context.sourceFile, preferencesOf(port to 9100))
            lateinit var settings: MjpegSettings
            withBlockedSettingsWrite(context) {
                settings = MjpegSettings(context)
                assertFailsWith<IOException> { settings.updateData { this } }
                assertFalse(context.destinationFile.exists())
                assertFalse(context.sourceFile.exists())
            }
            assertRetrySucceedsWithoutImport(settings, context)
        }
    }

    private suspend fun assertRetrySucceedsWithoutImport(settings: MjpegSettings, context: Context) {
        // Observation alone can return defaults even if storage still fails.
        settings.updateData {
            assertEquals(defaults, this)
            this
        }
        assertEquals(defaults, settings.data.first())
        assertNoDestinationValues(context)
    }

    @Test
    fun readErrorKeepsCleanupErrorSuppressed() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            check(context.sourceFile.mkdirs())
            val child = File(context.sourceFile, "preserve").apply { writeText("Do not remove recursively") }
            val settings = MjpegSettings(context)
            val failure = assertFailsWith<IOException> { settings.updateData { this } }
            assertTrue(child.isFile)
            assertFalse(context.destinationFile.exists())
            // The coroutine boundary may wrap the file read error.
            val cleanupMessage = "Failed to delete legacy MJPEG preferences"
            val primary = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<IOException>().firstOrNull { cause ->
                cause.suppressed.any { it is IOException && it.message == cleanupMessage }
            }
            assertTrue(assertNotNull(primary).message != cleanupMessage)
        }
    }

    @Test
    fun cleanupFailureAloneAllowsRetry() = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            seedSettings(context, """{"web":{"title":"Existing"}}""")
            val before = context.destinationFile.readBytes()
            // Existing DATA bypasses the read, isolating deletion failure even for a privileged test runner.
            check(context.sourceFile.mkdir())
            val obstacle = File(context.sourceFile, "blocker").apply { writeText("Prevent removal") }
            val settings = MjpegSettings(context)
            val failure = assertFailsWith<IOException> { settings.updateData { this } }
            assertEquals("Failed to delete legacy MJPEG preferences", failure.message)
            assertContentEquals(before, context.destinationFile.readBytes())
            assertTrue(obstacle.isFile)
            check(obstacle.delete())
            check(context.sourceFile.delete())
            seedPreferences(context.sourceFile, preferencesOf(port to 9000))
            settings.updateData { this }
            assertEquals(MjpegSettings.Data(web = WebPageSettings(title = "Existing")), settings.data.first())
            assertFalse(context.sourceFile.exists())
            assertContentEquals(before, context.destinationFile.readBytes())
        }
    }

    @Test
    fun convertedSourceCanBeImportedAfterDeletionIsAllowed() = runBlocking {
        val context = files.newSettingsContext()
        seedPreferences(context.sourceFile, preferencesOf(port to 9000))
        val directory = checkNotNull(context.sourceFile.parentFile).toPath()
        assumeTrue("POSIX permissions unavailable", Files.getFileStore(directory).supportsFileAttributeView("posix"))
        val permissions = Files.getPosixFilePermissions(directory)
        val writePermissions = setOf(PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)
        val probe = Files.createFile(directory.resolve("probe")).toFile()
        val migration = MjpegSettingsMigration(context)
        try {
            Files.setPosixFilePermissions(directory, permissions - writePermissions)
            assumeTrue("Runner can still delete files from a read-only directory", !probe.delete())
            val failure = assertFailsWith<IOException> { migration.migrate(emptyPreferences()) }
            assertEquals("Failed to delete legacy MJPEG preferences", failure.message)
            assertTrue(context.sourceFile.isFile)
            assertTrue(migration.shouldMigrate(emptyPreferences()))
        } finally {
            Files.setPosixFilePermissions(directory, permissions)
            Files.deleteIfExists(probe.toPath())
        }
        val imported = migration.migrate(emptyPreferences())
        assertEquals(
            Json.parseToJsonElement("""{"network":{"httpPort":9000},"web":{}}"""),
            Json.parseToJsonElement(checkNotNull(imported[settingsDataKey])),
        )
        assertFalse(context.sourceFile.exists())
    }
}
