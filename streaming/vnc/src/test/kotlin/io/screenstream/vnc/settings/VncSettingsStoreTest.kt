package io.screenstream.vnc.settings

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import io.mockk.mockk
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.settings.VncSettings.EditPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class VncSettingsStoreTest {
    @get:Rule
    val files = TemporaryFolder()

    private val dataKey = stringPreferencesKey("DATA")
    private val neighbor = stringPreferencesKey("neighbor")

    @Test
    fun invalidSavedPasswordRestoresDefaultsWithoutAuthorizingViewers() = runBlocking {
        withTimeout(10.seconds) {
            val context = newContext()
            val file = context.preferencesDataStoreFile("vnc")
            val invalid = """
                {"name":"Discard","access":{
                  "vncAuth":{"password":{"value":"Alpha123"}},
                  "x509Plain":{"password":{"value":"short"}}
                }}
            """
            val directory = checkNotNull(file.parentFile)
            check(directory.mkdirs() || directory.isDirectory)
            file.outputStream().use {
                PreferencesFileSerializer.writeTo(preferencesOf(dataKey to invalid, neighbor to "keep"), it)
            }

            val settings = VncSettings(context)
            startKoin { modules(module { factory<Logger> { mockk<Logger>(relaxUnitFun = true) } }) }
            try {
                assertEquals(VncSettings.Data(), settings.data.first())
            } finally {
                stopKoin()
            }
            assertEquals(preferencesOf(neighbor to "keep"), file.inputStream().use { PreferencesFileSerializer.readFrom(it) })

            settings.updateData({ EditPolicy.LiveOnly }) { copy(name = "Live") }
            val live = VncSettings.Data(name = "Live")
            assertEquals(live, settings.data.first())
            val saved = file.inputStream().use { PreferencesFileSerializer.readFrom(it) }
            assertEquals("keep", saved[neighbor])
            assertEquals(live, Json.decodeFromString<VncSettings.Data>(assertNotNull(saved[dataKey])))
        }
    }

    @Test
    fun selectingAProfileWithoutAPasswordSavesAGeneratedOne() = runBlocking {
        withTimeout(10.seconds) {
            val context = newContext()
            val file = context.preferencesDataStoreFile("vnc")
            val settings = VncSettings(context)
            settings.updateData({ EditPolicy.All }) { copy(access = access.copy(profile = AccessProfile.X509Plain)) }
            val activated = settings.data.first()
            assertEquals(AccessProfile.X509Plain, activated.access.profile)
            assertNull(activated.access.vncAuth.password)
            assertEquals(16, assertNotNull(activated.access.x509Plain.password).value.length)
            settings.updateData({ EditPolicy.All }) { copy(name = "Tablet") }
            val expected = activated.copy(name = "Tablet")
            assertEquals(expected, settings.data.first())
            val saved = file.inputStream().use { PreferencesFileSerializer.readFrom(it) }
            assertEquals(expected, Json.decodeFromString<VncSettings.Data>(assertNotNull(saved[dataKey])))
        }
    }

    @Test
    fun lockedSetupEditLeavesSavedSettingsUnchanged() = runBlocking {
        withTimeout(10.seconds) {
            val context = newContext()
            val file = context.preferencesDataStoreFile("vnc")
            val settings = VncSettings(context)
            settings.updateData({ EditPolicy.All }) { copy(network = network.copy(port = 6100)) }
            val before = settings.data.first()
            val committed = file.readBytes()
            assertFailsWith<IllegalStateException> {
                settings.updateData({ EditPolicy.LiveOnly }) { copy(name = "Rejected", network = network.copy(port = 6200)) }
            }
            assertContentEquals(committed, file.readBytes())
            assertEquals(before, settings.data.first())
        }
    }

    @Test
    fun liveEditKeepsTheSavedNameAfterDeviceMetadataChanges() = runBlocking {
        withTimeout(10.seconds) {
            ShadowBuild.setManufacturer("Acme")
            ShadowBuild.setModel("One")
            val context = newContext()
            val file = context.preferencesDataStoreFile("vnc")
            val settings = VncSettings(context)
            settings.updateData({ EditPolicy.All }) { copy(network = network.copy(port = 6100)) }
            val before = settings.data.first()
            val firstSave = file.inputStream().use { PreferencesFileSerializer.readFrom(it) }
            val firstJson = assertNotNull(firstSave[dataKey])
            assertEquals("Acme One", Json.parseToJsonElement(firstJson).jsonObject.getValue("name").jsonPrimitive.content)

            ShadowBuild.setModel("Two")
            settings.updateData({ EditPolicy.LiveOnly }) { copy(access = access.copy(hidePasswordOnCaptureStart = false)) }
            val saved = file.inputStream().use { PreferencesFileSerializer.readFrom(it) }
            val json = assertNotNull(saved[dataKey])
            val expected = before.copy(access = before.access.copy(hidePasswordOnCaptureStart = false))
            assertEquals(expected, Json.decodeFromString<VncSettings.Data>(json))
            assertEquals(expected, settings.data.first())
        }
    }

    @Test
    fun queuedEditsUseTheLatestSettingsAndPolicy() = runBlocking {
        withTimeout(15.seconds) {
            val settings = VncSettings(newContext())
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val policy = AtomicReference(EditPolicy.All)

            coroutineScope {
                launch {
                    settings.updateData({ EditPolicy.LiveOnly }) {
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        copy(name = "Committed")
                    }
                }
                try {
                    entered.await()
                    // Each undispatched child reaches the store mutex before the next edit is submitted.
                    val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                        settings.updateData({ EditPolicy.LiveOnly }) {
                            fail("Cancelled edit reached the store")
                        }
                    }
                    cancelled.cancelAndJoin()
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        assertFailsWith<IllegalStateException> {
                            settings.updateData(policy = policy::get) {
                                assertEquals("Committed", name)
                                copy(name = "Rejected", network = network.copy(port = 6200))
                            }
                        }
                    }
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        settings.updateData({ EditPolicy.LiveOnly }) {
                            copy(name = "$name live")
                        }
                    }
                    policy.set(EditPolicy.LiveOnly)
                } finally {
                    release.countDown()
                }
            }
            assertEquals(VncSettings.Data(name = "Committed live"), settings.data.first())
        }
    }

    private fun newContext(): Context {
        val directory = files.newFolder()
        return object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
    }
}
