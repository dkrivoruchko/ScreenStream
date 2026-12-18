package io.screenstream.mjpeg.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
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
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.MjpegSettings.EditPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Each store owns a unique path for its entire lifetime. */
internal class IsolatedSettingsContext(base: Context, private val directory: File) : ContextWrapper(base) {
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = directory
}

internal fun TemporaryFolder.newSettingsContext(): IsolatedSettingsContext =
    IsolatedSettingsContext(RuntimeEnvironment.getApplication(), newFolder())

internal fun TemporaryFolder.copySettingsFrom(original: Context): IsolatedSettingsContext = newSettingsContext().also { fresh ->
    original.preferencesDataStoreFile("mjpeg").copyTo(fresh.preferencesDataStoreFile("mjpeg"))
}

internal val settingsDataKey = stringPreferencesKey("DATA")

/** Only seed a file before its DataStore is created. */
internal suspend fun seedPreferences(file: File, preferences: Preferences) {
    val directory = checkNotNull(file.parentFile)
    check(directory.mkdirs() || directory.isDirectory)
    file.outputStream().use { PreferencesFileSerializer.writeTo(preferences, it) }
}

internal suspend fun seedSettings(context: Context, json: String, name: String = "mjpeg") =
    seedPreferences(context.preferencesDataStoreFile(name), preferencesOf(settingsDataKey to json))

/** Read the committed bytes after writes settle, without opening a second DataStore. */
internal suspend fun savedPreferences(context: Context): Preferences =
    context.preferencesDataStoreFile("mjpeg").inputStream().use { PreferencesFileSerializer.readFrom(it) }

internal suspend fun readSavedSettingsJson(context: Context): String = checkNotNull(savedPreferences(context)[settingsDataKey])

// DataStore 1.3.0 FileStorage writes through <path>.tmp. A nonempty directory also survives its cleanup.
internal inline fun withBlockedSettingsWrite(context: Context, block: () -> Unit) {
    val scratch = File(context.preferencesDataStoreFile("mjpeg").absolutePath + ".tmp")
    check(scratch.mkdir())
    // Release both paths even on failure and keep the original exception primary.
    AutoCloseable { check(scratch.delete()) { "Could not delete $scratch" } }.use {
        val obstacle = File(scratch, "blocker")
        AutoCloseable { check(obstacle.delete()) { "Could not delete $obstacle" } }.use {
            obstacle.writeText("Prevent temporary file creation")
            block()
        }
    }
}

internal class MjpegSettingsEditPolicyTest {
    private val current = MjpegSettings.Data(
        image = ImageSettings(jpegBackendMode = JpegBackendMode.FrameworkOnly),
        network = NetworkSettings(httpPort = 9000),
        access = AccessSettings(
            pinEnabled = true, pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("000123"),
            hidePinOnCaptureStart = false, limitWrongPins = false, blockMinutes = 7,
        ),
        web = WebPageSettings(title = "Before"),
    )
    private val newFilter = NetworkAddressFilter(setOf(AddressFamily.Ipv6), setOf(InterfaceType.Vpn), setOf(AddressCategory.NonPrivate))

    @Test
    fun mixedEditIsRejectedByUiButLiveFieldsReachStream() {
        val proposed = MjpegSettings.Data(
            image = ImageSettings(jpegQuality = 42),
            network = NetworkSettings(filter = newFilter, httpPort = 9090),
            access = AccessSettings(hidePinOnCaptureStart = true),
            web = WebPageSettings(title = "After"),
            behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10),
        )
        val expectedStream = current.copy(
            image = current.image.copy(jpegQuality = 42),
            network = current.network.copy(filter = newFilter),
            access = current.access.copy(hidePinOnCaptureStart = true),
            web = WebPageSettings(title = "After"),
            behavior = StreamBehaviorSettings(addressLossTimeoutSeconds = 10),
        )
        assertEquals(current, EditPolicy.LiveOnly.resolveUiEdit(current, proposed))
        assertEquals(expectedStream, EditPolicy.LiveOnly.resolveForStream(current, proposed))
        assertEquals(proposed, EditPolicy.All.resolveUiEdit(current, proposed))
        assertEquals(proposed, EditPolicy.All.resolveForStream(current, proposed))
    }

    @Test
    fun setupChangesAreRestrictedIndividually() {
        val changes = mapOf(
            "backend" to current.copy(image = current.image.copy(jpegBackendMode = JpegBackendMode.Auto)),
            "port" to current.copy(network = current.network.copy(httpPort = 9090)),
            "protection" to current.copy(access = current.access.copy(pinEnabled = false)),
            "policy" to current.copy(access = current.access.copy(pinPolicy = AccessSettings.PinPolicy.NewOnModuleStart)),
            "PIN" to current.copy(access = current.access.copy(pin = SecretValue("001234"))),
            "limit" to current.copy(access = current.access.copy(limitWrongPins = true)),
            "duration" to current.copy(access = current.access.copy(blockMinutes = 4)),
        )
        for ((field, proposed) in changes) {
            assertEquals(current, EditPolicy.LiveOnly.resolveUiEdit(current, proposed), field)
            assertEquals(current, EditPolicy.LiveOnly.resolveForStream(current, proposed), field)
            assertEquals(proposed, EditPolicy.All.resolveUiEdit(current, proposed), field)
            assertEquals(proposed, EditPolicy.All.resolveForStream(current, proposed), field)
        }
    }

    @Test
    fun unchangedSetupPermitsLiveEdits() {
        val image = current.image.copy(
            sourceRegion = SourceRegion.LeftHalf, cropEnabled = true, cropInsets = CropInsetsPx(1, 2, 3, 4),
            scalePercent = 75.0, targetSize = OutputSize.TargetSize(640, 360), rotation = Rotation.Degrees90,
            mirror = Mirror.Horizontal, colorMode = ColorMode.Grayscale, jpegQuality = 42, frameRate = FrameRate.MaxFps(24),
        )
        val changes = mapOf(
            "scale with saved target" to current.copy(image = image),
            "target" to current.copy(image = image.copy(outputSelection = ImageSettings.OutputSelection.TargetSize)),
            "filter" to current.copy(network = current.network.copy(filter = newFilter)),
            "PIN visibility" to current.copy(access = current.access.copy(hidePinOnCaptureStart = true)),
            "page" to current.copy(
                web = current.web.copy(
                    title = "After", titleEnabled = false, background = "#AABBCC",
                    titleLayout = current.web.titleLayout.copy(position = WebPageSettings.Edge.Bottom),
                    controlsLayout = current.web.controlsLayout.copy(presentation = WebPageSettings.Presentation.Bar),
                ),
            ),
            "behavior" to current.copy(
                behavior = StreamBehaviorSettings(
                    keepScreenAwake = true, stopOnScreenOff = true, addressLossTimeoutSeconds = 10,
                    postStopImage = StreamBehaviorSettings.PostStopImage.LastAvailableFrame, notifySlowViewers = false,
                ),
            ),
        )
        for ((group, proposed) in changes) {
            for (policy in EditPolicy.entries) {
                assertEquals(proposed, policy.resolveUiEdit(current, proposed), "$policy $group")
                assertEquals(proposed, policy.resolveForStream(current, proposed), "$policy $group")
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegSettingsPersistenceTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val files = TemporaryFolder()

    private val defaults = MjpegSettings.Data(web = WebPageSettings(title = "Acme Tablet"))
    private val neighbor = stringPreferencesKey("unrelated")

    @Before
    fun setDeviceName() {
        ShadowBuild.setManufacturer("Acme")
        ShadowBuild.setModel("Tablet")
    }

    @Test
    fun badDataIsRemovedOnRead() = runBlocking {
        withTimeout(10.seconds) {
            for ((reason, preferences) in invalidPayloads()) {
                val context = files.newSettingsContext()
                seedPreferences(context.preferencesDataStoreFile("mjpeg"), preferences)
                assertEquals(defaults, MjpegSettings(context).data.first(), reason)
                assertEquals(preferencesOf(neighbor to "keep"), savedPreferences(context), reason)
            }
        }
    }

    @Test
    fun identityUpdateReplacesBadData() = runBlocking {
        withTimeout(10.seconds) {
            for ((reason, preferences) in invalidPayloads()) {
                val context = files.newSettingsContext()
                seedPreferences(context.preferencesDataStoreFile("mjpeg"), preferences)
                val settings = MjpegSettings(context)
                settings.updateData {
                    assertEquals(defaults, this, reason)
                    this
                }
                val saved = savedPreferences(context)
                assertEquals("keep", saved[neighbor], reason)
                assertEquals(
                    Json.parseToJsonElement("""{"web":{"title":"Acme Tablet"}}"""),
                    Json.parseToJsonElement(checkNotNull(saved[settingsDataKey])),
                    reason,
                )
                assertEquals(defaults, settings.data.first(), reason)
            }
        }
    }

    private fun invalidPayloads(): Map<String, Preferences> {
        fun data(json: String) = preferencesOf(neighbor to "keep", settingsDataKey to json)
        return mapOf(
            "invalid syntax" to data("not json"),
            "missing web" to data("{}"),
            "port" to data("""{"web":{"title":"Saved"},"network":{"httpPort":80}}"""),
            "empty families" to data(
                """{"web":{"title":"Saved"},"network":{"filter":{"families":[],"interfaceTypes":["Wifi"],"categories":["Private"]}}}"""
            ),
            "short PIN" to data("""{"web":{"title":"Saved"},"access":{"pin":{"value":"123"}}}"""),
            "unknown PIN policy" to data("""{"web":{"title":"Saved"},"access":{"pinPolicy":"Unknown"}}"""),
            "invalid FPS" to data("""{"web":{"title":"Saved"},"image":{"frameRate":{"type":"MaxFps","fps":121}}}"""),
            "malformed interval" to data(
                """{"web":{"title":"Saved"},"image":{"frameRate":{"type":"SamplingInterval","interval":"bad"}}}"""
            ),
            "wrong type" to preferencesOf(neighbor to "keep", booleanPreferencesKey("DATA") to true),
        )
    }

    @Test
    fun failedRepairResumesSameCollectorAfterWrite() = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            val file = context.preferencesDataStoreFile("mjpeg")
            check(file.mkdirs())
            val settings = MjpegSettings(context)
            val values = Channel<MjpegSettings.Data>(Channel.UNLIMITED)
            val observer = launch { settings.data.collect { values.send(it) } }
            try {
                assertEquals(defaults, values.receive())
                assertTrue(file.isDirectory)
                check(file.delete())
                settings.updateData { copy(web = web.copy(title = "Recovered")) }
                assertEquals("Recovered", values.receive().web.title)
                assertEquals("Recovered", savedTitle(context))
            } finally {
                observer.cancelAndJoin()
                values.close()
            }
        }
    }

    @Test
    fun blockedRepairLeavesBadDataUntilSaveResumesBothCollectors() = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            val file = context.preferencesDataStoreFile("mjpeg")
            seedPreferences(file, preferencesOf(neighbor to "keep", settingsDataKey to "not json"))
            val original = file.readBytes()
            lateinit var settings: MjpegSettings
            val values = List(2) { Channel<MjpegSettings.Data>(Channel.UNLIMITED) }
            val observers = values.map { channel ->
                launch(start = CoroutineStart.LAZY) { settings.data.collect { channel.send(it) } }
            }
            try {
                withBlockedSettingsWrite(context) {
                    settings = MjpegSettings(context)
                    observers.forEach { it.start() }
                    for (channel in values) assertEquals(defaults, channel.receive())
                    assertContentEquals(original, file.readBytes())
                }
                val recovered = defaults.copy(web = WebPageSettings(title = "Recovered"))
                settings.updateData {
                    assertEquals(defaults, this)
                    copy(web = web.copy(title = "Recovered"))
                }
                for (channel in values) assertEquals(recovered, channel.receive())
                val saved = savedPreferences(context)
                assertEquals("keep", saved[neighbor])
                assertEquals(
                    Json.parseToJsonElement("""{"web":{"title":"Recovered"}}"""),
                    Json.parseToJsonElement(checkNotNull(saved[settingsDataKey])),
                )
            } finally {
                observers.forEach { it.cancelAndJoin() }
                values.forEach { it.close() }
            }
        }
    }

    @Test
    fun corruptPreferencesAreReplacedBeforeNextSave() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            val file = context.preferencesDataStoreFile("mjpeg")
            check(checkNotNull(file.parentFile).mkdirs())
            file.writeBytes(byteArrayOf(0)) // Invalid protobuf tag, unlike an empty valid file.
            val settings = MjpegSettings(context)
            assertEquals(defaults, settings.data.first())
            assertTrue(savedPreferences(context).asMap().isEmpty())
            settings.updateData { copy(web = web.copy(title = "After recovery")) }
            assertEquals("After recovery", savedTitle(context))
            assertEquals("After recovery", settings.data.first().web.title)
        }
    }

    @Test
    fun blockedWriteCleanupPreservesOriginalFailure() {
        val context = files.newSettingsContext()
        val scratch = File(context.preferencesDataStoreFile("mjpeg").absolutePath + ".tmp")
        check(checkNotNull(scratch.parentFile).mkdirs())
        val failure = IllegalStateException("Original failure")
        val thrown = assertFailsWith<IllegalStateException> {
            withBlockedSettingsWrite(context) {
                check(File(scratch, "blocker").delete())
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertTrue(thrown.suppressed.single() is IllegalStateException)
        assertFalse(scratch.exists())
    }

    @Test
    fun failedWriteKeepsOriginalAndNextWriteSucceeds() = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            seedSettings(context, """{"network":{"httpPort":9000},"web":{"title":"Before failure"}}""")
            val file = context.preferencesDataStoreFile("mjpeg")
            val original = file.readBytes()
            val baseline = MjpegSettings.Data(network = NetworkSettings(httpPort = 9000), web = WebPageSettings(title = "Before failure"))
            lateinit var settings: MjpegSettings
            withBlockedSettingsWrite(context) {
                settings = MjpegSettings(context)
                var entered = false
                assertFailsWith<IOException> {
                    settings.updateData {
                        entered = true
                        assertEquals(baseline, this)
                        copy(web = web.copy(title = "Discarded"))
                    }
                }
                assertTrue(entered)
                assertContentEquals(original, file.readBytes())
                assertEquals(baseline, settings.data.first())
            }
            settings.updateData { copy(web = web.copy(title = "Saved after repair")) }
            assertEquals(baseline.copy(web = WebPageSettings(title = "Saved after repair")), settings.data.first())
            assertEquals("Saved after repair", savedTitle(context))
        }
    }

    @Test
    fun failedTransformDoesNotCommit() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            seedSettings(context, """{"web":{"title":"Before failure"}}""")
            val settings = MjpegSettings(context)
            val failure = IllegalStateException("Rejected edit")
            val thrown = assertFailsWith<IllegalStateException> { settings.updateData { throw failure } }
            // Coroutine stack recovery can wrap the original exception.
            assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
            assertEquals("Before failure", settings.data.first().web.title)
            assertEquals("Before failure", savedTitle(context))
            settings.updateData { copy(web = web.copy(title = web.title + " restored")) }
            assertEquals("Before failure restored", savedTitle(context))
        }
    }

    @Test
    fun unchangedDataKeepsUnknownFieldsAndOriginalJson() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            val payload = """
                {
                  "futureGroup" : { "version" : 2 },
                  "web" : { "title" : "", "retainImageOnReconnect" : false, "futurePage" : true },
                  "access" : { "pinPolicy" : "Permanent", "pin" : { "value" : "000007" } }
                }
            """.trimIndent()
            seedSettings(context, payload)
            val settings = MjpegSettings(context)
            val expected = MjpegSettings.Data(
                access = AccessSettings(pinPolicy = AccessSettings.PinPolicy.Permanent, pin = SecretValue("000007")),
                web = WebPageSettings(title = ""),
            )
            assertEquals(expected, settings.data.first())
            settings.updateData { this }
            assertEquals(payload, readSavedSettingsJson(context))
        }
    }

    @Test
    fun changedSaveRetainsDeviceTitleAndBehavior() = runBlocking {
        withTimeout(5.seconds) {
            val original = files.newSettingsContext()
            val settings = MjpegSettings(original)
            settings.updateData {
                copy(
                    access = access.copy(hidePinOnCaptureStart = false),
                    behavior = behavior.copy(keepScreenAwake = true, stopOnScreenOff = true, notifySlowViewers = false, addressLossTimeoutSeconds = 10),
                )
            }
            val expected = """
                {"web":{"title":"Acme Tablet"},"access":{"hidePinOnCaptureStart":false},
                 "behavior":{"keepScreenAwake":true,"stopOnScreenOff":true,"notifySlowViewers":false,"stopAfterNetworkLossSeconds":10}}
            """
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(readSavedSettingsJson(original)))
            val saved = settings.data.first()
            ShadowBuild.setManufacturer("Later")
            ShadowBuild.setModel("Device")
            assertEquals(saved, MjpegSettings(files.copySettingsFrom(original)).data.first())
        }
    }

    @Test
    fun unrelatedSavePreservesDormantImageChoicesFrameRateAndFilterOnDisk() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            val settings = MjpegSettings(context)
            val imageChoices = ImageSettings(
                cropEnabled = false,
                cropInsets = CropInsetsPx(1, 2, 3, 4),
                outputSelection = ImageSettings.OutputSelection.Scale,
                targetSize = OutputSize.TargetSize(640, 360, OutputSize.ContentMode.Stretch),
                frameRate = FrameRate.SamplingInterval(2.seconds),
            )
            val filter = NetworkAddressFilter(
                setOf(AddressFamily.Ipv4, AddressFamily.Ipv6),
                setOf(InterfaceType.Mobile, InterfaceType.Vpn),
                setOf(AddressCategory.NonPrivate, AddressCategory.Loopback),
            )
            settings.updateData { copy(image = imageChoices, network = network.copy(filter = filter)) }
            settings.updateData { copy(web = web.copy(title = "Edited")) }

            val saved = Json.parseToJsonElement(readSavedSettingsJson(context)).jsonObject
            val expectedImage = """
                {"cropInsets":{"left":1,"top":2,"right":3,"bottom":4},
                 "targetSize":{"widthPx":640,"heightPx":360,"contentMode":"Stretch"},
                 "frameRate":{"type":"SamplingInterval","interval":"PT2S"}}
            """
            assertEquals(Json.parseToJsonElement(expectedImage), saved.getValue("image"))
            val savedFilter = saved.getValue("network").jsonObject.getValue("filter").jsonObject
            assertEquals(
                mapOf(
                    "families" to listOf("Ipv4", "Ipv6"),
                    "interfaceTypes" to listOf("Mobile", "Vpn"),
                    "categories" to listOf("Loopback", "NonPrivate"),
                ),
                savedFilter.mapValues { (_, group) -> group.jsonArray.map { it.jsonPrimitive.content }.sorted() },
            )
            val expected = defaults.copy(image = imageChoices, network = NetworkSettings(filter), web = WebPageSettings(title = "Edited"))
            assertEquals(expected, MjpegSettings(files.copySettingsFrom(context)).data.first())
        }
    }

    @Test
    fun unrelatedSaveKeepsExplicitlyEmptyTitle() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            seedSettings(context, """{"web":{"title":""}}""")
            val settings = MjpegSettings(context)
            settings.updateData { copy(network = network.copy(httpPort = 9090)) }
            assertEquals("", savedTitle(context))
            assertEquals(9090, settings.data.first().network.httpPort)
        }
    }

    @Test
    fun missingDataRemainsUnwrittenUntilChange() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            val settings = MjpegSettings(context)
            val file = context.preferencesDataStoreFile("mjpeg")
            assertEquals("Acme Tablet", settings.data.first().web.title)
            assertFalse(file.exists())
            settings.updateData { this }
            assertFalse(file.exists())
            ShadowBuild.setManufacturer("Later")
            ShadowBuild.setModel("Device")
            assertEquals("Later Device", MjpegSettings(files.newSettingsContext()).data.first().web.title)
            settings.updateData { copy(network = network.copy(httpPort = 9000)) }
            assertEquals(
                Json.parseToJsonElement("""{"network":{"httpPort":9000},"web":{"title":"Acme Tablet"}}"""),
                Json.parseToJsonElement(readSavedSettingsJson(context)),
            )
        }
    }

    private suspend fun savedTitle(context: Context): String =
        Json.parseToJsonElement(readSavedSettingsJson(context)).jsonObject.getValue("web").jsonObject.getValue("title").jsonPrimitive.content

    @Test
    fun enablingProtectionPersistsPinOnce() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            val settings = MjpegSettings(context)
            settings.updateData { copy(access = access.copy(pinEnabled = true)) }
            val pin = assertNotNull(settings.data.first().access.pin)
            assertTrue(pin.value.matches(Regex("[0-9]{6}")))
            assertStoredPin(context, pin, enabled = true)
            settings.updateData { copy(web = web.copy(title = "Edited")) }
            assertStoredPin(context, pin, enabled = true)
            settings.updateData { copy(access = access.copy(pinEnabled = false)) }
            assertStoredPin(context, pin, enabled = false)
            settings.updateData { copy(access = access.copy(pinEnabled = true)) }
            assertStoredPin(context, pin, enabled = true)
        }
    }

    @Test
    fun protectedSnapshotWithoutPinGetsOneOnNextUpdate() = runBlocking {
        withTimeout(5.seconds) {
            val context = files.newSettingsContext()
            seedSettings(context, """{"access":{"pinEnabled":true},"web":{"title":"Stored"}}""")
            val settings = MjpegSettings(context)
            settings.updateData { this }
            val pin = assertNotNull(settings.data.first().access.pin)
            assertStoredPin(context, pin, enabled = true)
            settings.updateData { copy(web = web.copy(title = "Later")) }
            assertStoredPin(context, pin, enabled = true)
        }
    }

    private suspend fun assertStoredPin(context: Context, pin: SecretValue, enabled: Boolean) {
        val access = Json.parseToJsonElement(readSavedSettingsJson(context)).jsonObject.getValue("access").jsonObject
        assertEquals(enabled, access["pinEnabled"]?.jsonPrimitive?.content == "true")
        assertTrue(access.getValue("pin").jsonObject.getValue("value").jsonPrimitive.content == pin.value)
    }

    @Test
    fun queuedEditsUseTheLatestCommittedFields() = checkQueuedEdits(cancelCallers = false)

    @Test
    fun cancelledAdmittedWritesCommitInOrder() = checkQueuedEdits(cancelCallers = true)

    private fun checkQueuedEdits(cancelCallers: Boolean) = runBlocking {
        withTimeout(10.seconds) {
            val context = files.newSettingsContext()
            val dispatches = AtomicInteger()
            val allowDispatch = CompletableDeferred<Unit>()
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    dispatches.incrementAndGet()
                    allowDispatch.invokeOnCompletion { Dispatchers.IO.dispatch(context, block) }
                }
            }
            val settings = MjpegSettings(context, dispatcher)
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val inputs = mutableListOf<MjpegSettings.Data>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                settings.updateData {
                    inputs += this
                    entered.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS)) { "First transform was not released" }
                    copy(network = network.copy(httpPort = 9000))
                }
            }
            val callers = mutableListOf(first)
            try {
                // No dispatch can run yet, so observing just one proves the other edits queued before dispatch.
                callers += launch(start = CoroutineStart.UNDISPATCHED) {
                    settings.updateData {
                        inputs += this
                        copy(web = web.copy(title = "Queued save"))
                    }
                }
                callers += launch(start = CoroutineStart.UNDISPATCHED) {
                    settings.updateData {
                        inputs += this
                        copy(image = image.copy(jpegQuality = 42))
                    }
                }
                assertEquals(1, dispatches.get(), "Only the mutex owner should reach the dispatcher")
                allowDispatch.complete(Unit)
                checkNotNull(withTimeoutOrNull(5.seconds) { entered.await() }) { "First transform did not enter" }
                if (cancelCallers) callers.forEach { it.cancel() }
            } finally {
                allowDispatch.complete(Unit)
                release.countDown()
            }
            callers.joinAll()
            val afterPort = defaults.copy(network = NetworkSettings(httpPort = 9000))
            val afterTitle = afterPort.copy(web = WebPageSettings(title = "Queued save"))
            assertEquals(listOf(defaults, afterPort, afterTitle), inputs)
            assertEquals(afterTitle.copy(image = ImageSettings(jpegQuality = 42)), settings.data.first())
            assertEquals(
                Json.parseToJsonElement("""{"network":{"httpPort":9000},"web":{"title":"Queued save"},"image":{"jpegQuality":42}}"""),
                Json.parseToJsonElement(readSavedSettingsJson(context)),
            )
        }
    }
}
