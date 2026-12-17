package io.screenstream.core.settings

import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class StreamingSettingsStoreTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun missingSettingsDefaultToNoSelectionAndIncompleteEducation(): Unit = runBlocking {
        val settings = StreamingSettingsStore(context())
        assertEquals(
            StreamingSettingsStore.Data(selectedModuleId = null, screenCaptureEducationCompleted = false),
            withTimeout(5.seconds) { settings.read() },
        )
    }

    @Test
    fun persistentDirectoryIoFailureYieldsDefaultsAndAFreshReadCanRecover(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, """{"selectedModuleId":{"value":"saved"}}""")
            val accesses = AtomicInteger()
            context.filesDirFailure = {
                accesses.incrementAndGet()
                IOException("Directory unavailable")
            }
            val settings = StreamingSettingsStore(context)
            assertEquals(StreamingSettingsStore.Data(), settings.read())
            assertTrue(accesses.get() > 0)
            context.filesDirFailure = null
            assertEquals(StreamingSettingsStore.Data(StreamingModule.Id("saved")), settings.read())
        }
    }

    @Test
    fun invalidJsonIsRepairedInsideValidPreferences() = checkJsonRepair(blockFirstRepair = false)

    @Test
    fun blockedJsonRepairReturnsDefaultsAndRetriesOnNextRead() = checkJsonRepair(blockFirstRepair = true)

    private fun checkJsonRepair(blockFirstRepair: Boolean): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, "{")
            val file = context.preferencesDataStoreFile("streaming_settings")
            val original = file.readBytes()
            val settings = StreamingSettingsStore(context)
            if (blockFirstRepair) {
                withBlockedWrite(file) {
                    assertEquals(StreamingSettingsStore.Data(), settings.read())
                    assertContentEquals(original, file.readBytes())
                }
            }
            assertEquals(StreamingSettingsStore.Data(), settings.read())
            assertTrue(file.inputStream().use { PreferencesFileSerializer.readFrom(it) }.asMap().isEmpty())
            settings.markScreenCaptureEducationCompleted()
            assertEquals(StreamingSettingsStore.Data(null, true), readCoreSettings(context))
        }
    }

    @Test
    fun cancellingOneReadLeavesAnotherReadIndependent() = runTest(timeout = 5.seconds) {
        val context = context()
        seedCoreSettings(context, """{"selectedModuleId":{"value":"saved"},"screenCaptureEducationCompleted":true}""")
        val settings = StreamingSettingsStore(context, StandardTestDispatcher(testScheduler))
        var cancellationObserved = false
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                settings.read()
            } catch (failure: CancellationException) {
                cancellationObserved = true
                throw failure
            }
        }
        val survivor = async(start = CoroutineStart.UNDISPATCHED) { settings.read() }
        assertFalse(cancelled.isCompleted)
        assertFalse(survivor.isCompleted)
        cancelled.cancelAndJoin()
        assertEquals(StreamingSettingsStore.Data(StreamingModule.Id("saved"), true), survivor.await())
        assertTrue(cancellationObserved)
        assertTrue(cancelled.isCancelled)
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    @Test
    fun unrecoveredReadFailureReachesTheCallerAndLaterReadSucceeds(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, """{"screenCaptureEducationCompleted":true}""")
            val failure = IllegalStateException("supplied settings read failure")
            context.filesDirFailure = { failure }
            val settings = StreamingSettingsStore(context)

            val observed = assertFailsWith<IllegalStateException> { settings.read() }
            assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
            context.filesDirFailure = null
            assertEquals(StreamingSettingsStore.Data(screenCaptureEducationCompleted = true), settings.read())
        }
    }

    @Test
    fun selectionAndEducationEditsPreserveEachOtherAndReloadFromDurableBytes(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, """{"selectedModuleId":{"value":"before"}}""")
            val settings = StreamingSettingsStore(context)
            val initialModuleId = StreamingModule.Id("before")
            assertEquals(StreamingSettingsStore.Data(initialModuleId, false), settings.read())
            repeat(2) {
                settings.markScreenCaptureEducationCompleted()
                assertEquals(StreamingSettingsStore.Data(initialModuleId, true), readCoreSettings(context))
            }
            settings.updateData { copy(selectedModuleId = StreamingModule.Id("after")) }
            val expected = StreamingSettingsStore.Data(StreamingModule.Id("after"), true)
            assertEquals(expected, settings.read())
            assertEquals(expected, readCoreSettings(context))
            val copiedContext = context()
            val copiedFile = copiedContext.preferencesDataStoreFile("streaming_settings")
            check(checkNotNull(copiedFile.parentFile).mkdirs())
            context.preferencesDataStoreFile("streaming_settings").copyTo(copiedFile)
            val reloaded = StreamingSettingsStore(copiedContext)
            assertEquals(expected, reloaded.read())
            reloaded.updateData { copy(selectedModuleId = null) }
            assertEquals(StreamingSettingsStore.Data(null, true), readCoreSettings(copiedContext))
        }
    }

    @Test
    fun cancelledCallersKeepAdmittedEditsAndEachTransformUsesTheLatestValue() = runTest(timeout = 5.seconds) {
        val context = context()
        val settings = StreamingSettingsStore(context, StandardTestDispatcher(testScheduler))
        val inputs = mutableListOf<Pair<String, StreamingSettingsStore.Data>>()
        // UNDISPATCHED reaches withContext(NonCancellable + dispatcher) before cancellation.
        val selectionEdit = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            settings.updateData {
                inputs.add("selection" to this)
                copy(selectedModuleId = StreamingModule.Id("selected"))
            }
        }
        val educationEdit = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            settings.updateData {
                inputs.add("education" to this)
                copy(screenCaptureEducationCompleted = true)
            }
        }
        assertFalse(selectionEdit.isCompleted)
        assertFalse(educationEdit.isCompleted)
        assertTrue(inputs.isEmpty())
        selectionEdit.cancel()
        educationEdit.cancel()
        joinAll(selectionEdit, educationEdit)
        val expected = StreamingSettingsStore.Data(StreamingModule.Id("selected"), true)
        assertFailsWith<CancellationException> { selectionEdit.await() }
        assertFailsWith<CancellationException> { educationEdit.await() }
        val empty = StreamingSettingsStore.Data()
        val selectionFirst = listOf("selection" to empty, "education" to empty.copy(selectedModuleId = expected.selectedModuleId))
        val educationFirst = listOf("education" to empty, "selection" to empty.copy(screenCaptureEducationCompleted = true))
        assertTrue(inputs == selectionFirst || inputs == educationFirst, "Non-serial transforms: $inputs")
        assertEquals(expected, readCoreSettings(context))
    }

    @Test
    fun transformFailurePreservesDurableStateAndTheNextEditSucceeds(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, """{"selectedModuleId":{"value":"before"}}""")
            val settings = StreamingSettingsStore(context)
            val before = context.preferencesDataStoreFile("streaming_settings").readBytes()
            val failure = IllegalStateException("transform")
            val observed = assertFailsWith<IllegalStateException> { settings.updateData { throw failure } }
            assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
            assertContentEquals(before, context.preferencesDataStoreFile("streaming_settings").readBytes())
            assertEquals(StreamingSettingsStore.Data(StreamingModule.Id("before")), settings.read())
            settings.markScreenCaptureEducationCompleted()
            assertEquals(StreamingSettingsStore.Data(StreamingModule.Id("before"), true), readCoreSettings(context))
        }
    }

    @Test
    fun storageFailurePropagatesWithoutReplacingTheSnapshotAndLaterEditSucceeds(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            seedCoreSettings(context, """{"selectedModuleId":{"value":"before"}}""")
            val file = context.preferencesDataStoreFile("streaming_settings")
            val before = file.readBytes()
            val settings = StreamingSettingsStore(context)
            withBlockedWrite(file) {
                assertFailsWith<IOException> { settings.markScreenCaptureEducationCompleted() }
                assertContentEquals(before, file.readBytes())
                assertEquals(StreamingSettingsStore.Data(StreamingModule.Id("before")), settings.read())
            }
            settings.markScreenCaptureEducationCompleted()
            val expected = StreamingSettingsStore.Data(StreamingModule.Id("before"), true)
            assertEquals(expected, readCoreSettings(context))
            assertEquals(expected, settings.read())
        }
    }

    @Test
    fun corruptPreferencesAreRepairedOnReadAndLaterEditSucceeds(): Unit = runBlocking {
        withTimeout(5.seconds) {
            val context = context()
            val file = context.preferencesDataStoreFile("streaming_settings")
            check(checkNotNull(file.parentFile).mkdirs())
            file.writeBytes(byteArrayOf(0x0A, 0x01)) // Truncated length-delimited protobuf field.

            val settings = StreamingSettingsStore(context)
            assertEquals(StreamingSettingsStore.Data(), settings.read())
            val repaired = file.inputStream().use { PreferencesFileSerializer.readFrom(it) }
            assertTrue(repaired.asMap().isEmpty())

            settings.markScreenCaptureEducationCompleted()
            val expected = StreamingSettingsStore.Data(screenCaptureEducationCompleted = true)
            assertEquals(expected, readCoreSettings(context))
            assertEquals(expected, settings.read())
        }
    }

    // FileStorage writes to a sibling .tmp path. A non-empty directory prevents both writing and unlinking it.
    private inline fun withBlockedWrite(file: File, block: () -> Unit) {
        val scratch = File(file.path + ".tmp").apply { check(mkdir()) }
        val blocker = File(scratch, "blocker").apply { writeText("fault") }
        try {
            block()
        } finally {
            check(blocker.delete())
            check(scratch.delete())
        }
    }

    private fun context(): CoreSettingsTestContext = CoreSettingsTestContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
}
