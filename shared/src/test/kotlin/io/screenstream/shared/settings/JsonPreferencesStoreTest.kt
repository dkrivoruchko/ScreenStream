package io.screenstream.shared.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

class JsonPreferencesStoreTest {
    @get:Rule
    val temporaryFolder: TemporaryFolder = TemporaryFolder.builder().assureDeletion().build()

    private val failureReports = ConcurrentLinkedQueue<FailureReport>()

    @Test
    fun missingPayloadEmitsDefaultAndNoOpUpdateLeavesItAbsent() = runStoreTest {
        val file = newStoreFilePath()
        val initialPreferences = mutablePreferencesOf(stringPreferencesKey("UNRELATED") to "keep")
        seedPreferences(file, initialPreferences)
        val store = createStore(file)
        val emissions = Channel<Settings>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { store.data.collect { emissions.send(it) } }
        try {
            assertEquals(Settings(), emissions.receive())
            store.updateData { this }
            assertEquals(initialPreferences, readPersistedPreferences(file))
            store.updateData { copy(count = 4) }
            assertEquals(Settings(4), emissions.receive())
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun readsMigratedJsonWithUnknownFieldsAndUpdatesOnlyTheCustomKey() = runStoreTest {
        val file = newStoreFilePath()
        val customPayloadKey = stringPreferencesKey("CUSTOM")
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":99}", customPayloadKey to "{\"count\":3}"))
        val store = createStore(file, payloadKeyName = customPayloadKey.name, migrations = listOf(migration { preferences ->
            preferences.toMutablePreferences().apply {
                this[customPayloadKey] = "{\"count\":7,\"futureField\":true}"
            }
        }))

        assertEquals(Settings(7), store.data.first())
        store.updateData { copy(count = count + 1) }
        val savedPreferences = readPersistedPreferences(file)
        assertEquals("{\"count\":99}", savedPreferences[defaultPayloadKey])
        assertEquals(Settings(8), Json.decodeFromString(SettingsSerializer, checkNotNull(savedPreferences[customPayloadKey])))
    }

    @Test
    fun writingDefaultsPersistsAnEmptyJsonObject() = runStoreTest {
        val file = newStoreFilePath()
        val store = createStore(file)
        store.updateData { Settings(5) }
        store.updateData { Settings() }

        assertEquals(JsonObject(emptyMap()), Json.parseToJsonElement(checkNotNull(readPersistedPreferences(file)[defaultPayloadKey])))
        assertEquals(Settings(), store.data.first())
    }

    @Test
    fun unchangedPayloadReusesDecodedModelAcrossReadsAndNoOpUpdate() = runStoreTest {
        val file = newStoreFilePath()
        val payload = "{ \"count\": 7 }"
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to payload))
        val decodeCount = AtomicInteger()
        val countingSerializer = object : KSerializer<Settings> by SettingsSerializer {
            override fun deserialize(decoder: Decoder): Settings {
                decodeCount.incrementAndGet()
                return SettingsSerializer.deserialize(decoder)
            }
        }
        val store = createStore(file, serializer = countingSerializer)
        val firstModel = store.data.first()
        assertEquals(Settings(7), firstModel)
        assertSame(firstModel, store.data.first())
        store.updateData { this }

        assertSame(firstModel, store.data.first())
        assertEquals(1, decodeCount.get())
        assertEquals(payload, readPersistedPreferences(file)[defaultPayloadKey])
    }

    @Test
    fun concurrentIncrementsAreAllAppliedAndPersisted() = runStoreTest {
        val file = newStoreFilePath()
        val store = createStore(file)
        val startUpdates = CompletableDeferred<Unit>()
        val updates = List(32) {
            async(Dispatchers.Default) {
                startUpdates.await()
                store.updateData { copy(count = count + 1) }
            }
        }
        startUpdates.complete(Unit)
        updates.awaitAll()

        assertEquals(Settings(32), store.data.first())
        assertEquals(Settings(32), readPersistedSettings(file))
    }

    @Test
    fun transformFailuresIncludingCancellationPropagateWithoutChangingStoredValue() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val store = createStore(file)
        val failures = listOf(IOException("transform"), IllegalArgumentException("transform"), CancellationException("transform"))
        for (failure in failures) {
            assertFailureTypeAndMessage(failure, failureFrom { store.updateData { throw failure } })
            assertEquals(Settings(7), store.data.first())
            assertEquals(Settings(7), readPersistedSettings(file))
        }
    }

    @Test
    fun encodingFailurePropagatesWithoutCommittingAndTheNextUpdateSucceeds() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val failure = SerializationException("cannot encode")
        val failingSerializer = object : KSerializer<Settings> by SettingsSerializer {
            override fun serialize(encoder: Encoder, value: Settings) {
                if (value.count == 8) throw failure
                SettingsSerializer.serialize(encoder, value)
            }
        }
        val store = createStore(file, serializer = failingSerializer)

        assertFailureTypeAndMessage(failure, failureFrom { store.updateData { Settings(8) } })
        assertEquals(Settings(7), store.data.first())
        assertEquals(Settings(7), readPersistedSettings(file))
        store.updateData { copy(count = count + 2) }
        assertEquals(Settings(9), readPersistedSettings(file))
    }

    @Test
    fun readRemovesOnlyTheInvalidPayloadAndOmitsPrivateJsonFromTheReport() = runStoreTest {
        val unrelatedKey = stringPreferencesKey("UNRELATED")
        val invalidPreferences = listOf(
            mutablePreferencesOf(defaultPayloadKey to """{"future":"PRIVATE_MARKER","count":}""", unrelatedKey to "keep"),
            mutablePreferencesOf(intPreferencesKey(defaultPayloadKey.name) to 42, unrelatedKey to "keep"),
        )
        for (preferences in invalidPreferences) {
            val file = newStoreFilePath()
            seedPreferences(file, preferences)
            assertEquals(Settings(), createStore(file).data.first())
            val cause = expectSingleDecodeFailure("decode")
            assertFalse(cause.stackTraceToString().contains("PRIVATE_MARKER"))
            val repairedPreferences = readPersistedPreferences(file)
            assertFalse(repairedPreferences.asMap().containsKey(defaultPayloadKey))
            assertEquals("keep", repairedPreferences[unrelatedKey])
        }
    }

    @Test
    fun decoderIllegalArgumentExceptionTriggersRepairButIllegalStateExceptionPropagates() = runStoreTest {
        for (failure in listOf(IllegalArgumentException("invalid count"), IllegalStateException("decoder bug"))) {
            val file = newStoreFilePath()
            seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
            val failingSerializer = object : KSerializer<Settings> by SettingsSerializer {
                override fun deserialize(decoder: Decoder): Settings = throw failure
            }
            val store = createStore(file, serializer = failingSerializer)

            if (failure is IllegalArgumentException) {
                assertEquals(Settings(), store.data.first())
                assertSame(failure, expectSingleDecodeFailure("decode").cause)
                assertFalse(readPersistedPreferences(file).asMap().containsKey(defaultPayloadKey))
            } else {
                assertFailureTypeAndMessage(failure, failureFrom { store.data.first() })
                assertTrue(failureReports.isEmpty())
                assertEquals(Settings(7), readPersistedSettings(file))
            }
        }
    }

    @Test
    fun identityTransformReplacesInvalidPayloadWithEncodedDefaults() = runStoreTest {
        for (preferences in listOf(
            mutablePreferencesOf(defaultPayloadKey to "{broken"),
            mutablePreferencesOf(intPreferencesKey(defaultPayloadKey.name) to 42),
        )) {
            val file = newStoreFilePath()
            seedPreferences(file, preferences)
            val store = createStore(file)
            store.updateData {
                assertEquals(Settings(), this)
                this
            }

            expectSingleDecodeFailure("update/decode")
            assertEquals(JsonObject(emptyMap()), Json.parseToJsonElement(checkNotNull(readPersistedPreferences(file)[defaultPayloadKey])))
            assertEquals(Settings(), store.data.first())
        }
    }

    @Test
    fun corruptFileIsReportedAndReplacedWithEmptyPreferences() = runStoreTest {
        val file = newStoreFilePath()
        file.writeBytes(byteArrayOf(0)) // Invalid protobuf tag, rather than malformed JSON inside valid preferences.

        assertEquals(Settings(), createStore(file).data.first())
        val report = failureReports.single()
        assertEquals("read", report.stage)
        assertEquals("type=CorruptionException. Attempting to restore defaults", report.message)
        assertTrue(report.cause is CorruptionException)
        assertTrue(readPersistedPreferences(file).asMap().isEmpty())
    }

    @Test
    fun migrationCorruptionSkipsRepairAndAllowsTheNextCollectionToRetry() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationAttempts = AtomicInteger()
        val failure = CorruptionException("migration")
        val store = createStore(file, migrations = listOf(migration { preferences ->
            if (migrationAttempts.incrementAndGet() == 1) throw failure
            preferences
        }))

        assertEquals(Settings(), store.data.first())
        assertEquals(1, migrationAttempts.get())
        val report = failureReports.single()
        assertEquals("read", report.stage)
        assertEquals("type=CorruptionException. Failed to restore defaults", report.message)
        assertFailureTypeAndMessage(failure, report.cause)
        assertEquals(Settings(7), readPersistedSettings(file))
        assertEquals(Settings(7), store.data.first())
        assertEquals(2, migrationAttempts.get())
    }

    @Test
    fun successfulRepairAfterReadFailureEmitsTheStoredValueFirst() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationAttempts = AtomicInteger()
        val store = createStore(file, migrations = listOf(migration { preferences ->
            if (migrationAttempts.incrementAndGet() == 1) throw IOException("temporarily unavailable")
            preferences
        }))

        assertEquals(Settings(7), store.data.first())
        assertEquals(Settings(7), readPersistedSettings(file))
    }

    @Test
    fun failedReadAndRepairEmitDefaultThenNoOpUpdateResumesTheSameSubscriber() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationAttempts = AtomicInteger()
        val store = createStore(file, migrations = listOf(migration { preferences ->
            when (migrationAttempts.incrementAndGet()) {
                1 -> throw IOException("read unavailable")
                2 -> throw IOException("repair unavailable")
            }
            preferences
        }))
        val emissions = Channel<Settings>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { store.data.collect { emissions.send(it) } }
        try {
            assertEquals(Settings(), emissions.receive())
            assertEquals(2, migrationAttempts.get())
            assertEquals(listOf("read", "repair"), failureReports.map { it.stage })
            assertEquals(listOf("read unavailable", "repair unavailable"), failureReports.map { it.cause.message })
            assertEquals("type=IOException. Failed to restore defaults", failureReports.last().message)
            store.updateData { this }
            assertEquals(Settings(7), emissions.receive())
            store.updateData { copy(count = count + 1) }
            assertEquals(Settings(8), emissions.receive())
            assertEquals(Settings(8), readPersistedSettings(file))
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun newCollectionRetriesAfterFailedRepair() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationAttempts = AtomicInteger()
        val store = createStore(file, migrations = listOf(migration { preferences ->
            if (migrationAttempts.incrementAndGet() <= 2) throw IOException("migration unavailable")
            preferences
        }))

        assertEquals(Settings(), store.data.first())
        assertEquals(2, migrationAttempts.get())
        assertEquals(Settings(7), store.data.first())
    }

    @Test
    fun unexpectedMigrationFailurePropagatesWithoutRepairOrReporting() = runStoreTest {
        val failure = IllegalStateException("migration")
        val migrationAttempts = AtomicInteger()
        val store = createStore(newStoreFilePath(), migrations = listOf(migration {
            migrationAttempts.incrementAndGet()
            throw failure
        }))

        assertFailureTypeAndMessage(failure, failureFrom { store.data.first() })
        assertEquals(1, migrationAttempts.get())
        assertTrue(failureReports.isEmpty())
    }

    @Test
    fun directoryAtFilePathCausesUpdateToFailWithIOExceptionUntilRemoved() = runStoreTest {
        val file = newStoreFilePath()
        assertTrue(file.mkdir())
        val store = createStore(file)

        assertTrue(failureFrom { store.updateData { Settings(3) } } is IOException)
        assertTrue(file.delete())
        store.updateData {
            assertEquals(Settings(), this)
            Settings(4)
        }
        assertEquals(Settings(4), readPersistedSettings(file))
    }

    @Test
    fun cancellingCollectorDuringMigrationPreventsEmissionAndAllowsLaterReadsAndWrites() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationStarted = CompletableDeferred<Unit>()
        val resumeMigration = CompletableDeferred<Unit>()
        val store = createStore(file, migrations = listOf(migration { preferences ->
            migrationStarted.complete(Unit)
            resumeMigration.await()
            preferences
        }))
        val emissions = Channel<Settings>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            store.data.collect { emissions.send(it) }
        }
        try {
            migrationStarted.await()
            collector.cancel()
            resumeMigration.complete(Unit)
            collector.join()
            assertTrue(collector.isCancelled)
            assertTrue(emissions.tryReceive().isFailure)
            assertEquals(Settings(7), store.data.first())
            store.updateData { Settings(6) }
            assertEquals(Settings(6), store.data.first())
        } finally {
            resumeMigration.complete(Unit)
            collector.cancelAndJoin()
        }
    }

    @Test
    fun incrementUsesCommittedValueAfterCancellationDuringMigration() = runStoreTest {
        val file = newStoreFilePath()
        seedPreferences(file, mutablePreferencesOf(defaultPayloadKey to "{\"count\":7}"))
        val migrationStarted = CompletableDeferred<Unit>()
        val resumeMigration = CompletableDeferred<Unit>()
        val store = createStore(file, migrations = listOf(migration { preferences ->
            migrationStarted.complete(Unit)
            resumeMigration.await()
            preferences
        }))
        val updateJob = launch { store.updateData { Settings(9) } }
        try {
            migrationStarted.await()
            updateJob.cancel()
        } finally {
            resumeMigration.complete(Unit)
            updateJob.join()
        }
        assertTrue(updateJob.isCancelled)

        // Cancellation alone cannot establish whether the write committed. Wait behind it in the edit queue.
        store.updateData { this }
        val committed = readPersistedSettings(file)
        assertTrue(committed == Settings(7) || committed == Settings(9))
        assertEquals(committed, store.data.first())
        store.updateData { copy(count = count + 1) }
        assertEquals(Settings(committed.count + 1), readPersistedSettings(file))
    }

    private fun createStore(
        file: File,
        serializer: KSerializer<Settings> = SettingsSerializer,
        payloadKeyName: String = defaultPayloadKey.name,
        migrations: List<DataMigration<Preferences>> = emptyList(),
    ): JsonPreferencesStore<Settings> = JsonPreferencesStore(
        serializer = serializer,
        defaultValue = Settings(),
        produceFile = { file },
        failureReporter = { stage, message, cause -> failureReports.add(FailureReport(stage, message, cause)) },
        payloadKeyName = payloadKeyName,
        migrations = migrations,
    )

    private fun expectSingleDecodeFailure(expectedStage: String): Throwable {
        val report = failureReports.remove()
        assertTrue(failureReports.isEmpty())
        assertEquals(expectedStage, report.stage)
        assertTrue(report.cause is SerializationException)
        assertEquals("type=${report.cause.javaClass.simpleName}. Attempting to restore defaults", report.message)
        return report.cause
    }

    private fun newStoreFilePath(): File = File(temporaryFolder.newFolder(), "settings.preferences_pb")

    private suspend fun seedPreferences(file: File, preferences: Preferences) {
        withPreferencesStore(file) { it.updateData { preferences } }
    }

    private suspend fun readPersistedPreferences(file: File): Preferences {
        // The wrapper owns its DataStore for life. Inspect a completed write through a different file.
        val fileCopy = newStoreFilePath()
        file.copyTo(fileCopy)
        return withPreferencesStore(fileCopy) { it.data.first() }
    }

    private suspend fun readPersistedSettings(file: File): Settings =
        Json.decodeFromString(SettingsSerializer, checkNotNull(readPersistedPreferences(file)[defaultPayloadKey]))

    private suspend fun <T> withPreferencesStore(file: File, block: suspend (DataStore<Preferences>) -> T): T {
        val dataStoreJob = Job()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + dataStoreJob),
            produceFile = { file },
        )
        try {
            return block(dataStore)
        } finally {
            // Release the seeded file before the wrapper opens it; never overlap DataStore instances.
            withContext(NonCancellable) { withTimeout(5.seconds) { dataStoreJob.cancelAndJoin() } }
        }
    }

    private fun migration(transform: suspend (Preferences) -> Preferences): DataMigration<Preferences> =
        object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences): Boolean = true
            override suspend fun migrate(currentData: Preferences): Preferences = transform(currentData)
            override suspend fun cleanUp() = Unit
        }

    private fun runStoreTest(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
        withTimeout(10.seconds, block)
    }

    private suspend fun failureFrom(block: suspend () -> Unit): Throwable {
        try {
            block()
        } catch (failure: Throwable) {
            return failure
        }
        throw AssertionError("Expected operation to fail")
    }

    private fun assertFailureTypeAndMessage(expected: Throwable, actual: Throwable) {
        assertEquals(expected.javaClass, actual.javaClass)
        assertEquals(expected.message, actual.message)
    }

    private data class Settings(val count: Int = 0)
    private data class FailureReport(val stage: String, val message: String, val cause: Throwable)

    // A default-aware schema fixture, without a serialization compiler plugin just for this test.
    private object SettingsSerializer : KSerializer<Settings> {
        override val descriptor = buildClassSerialDescriptor("JsonPreferencesStoreTest.Settings") {
            element<Int>("count", isOptional = true)
        }

        @OptIn(ExperimentalSerializationApi::class)
        override fun serialize(encoder: Encoder, value: Settings) = encoder.encodeStructure(descriptor) {
            if (value.count != 0 || shouldEncodeElementDefault(descriptor, 0)) {
                encodeIntElement(descriptor, 0, value.count)
            }
        }

        override fun deserialize(decoder: Decoder): Settings = decoder.decodeStructure(descriptor) {
            var count = 0
            while (true) {
                when (val index = decodeElementIndex(descriptor)) {
                    0 -> count = decodeIntElement(descriptor, 0)
                    CompositeDecoder.DECODE_DONE -> break
                    else -> throw SerializationException("Unexpected field index: $index")
                }
            }
            Settings(count)
        }
    }

    private companion object {
        private val defaultPayloadKey = stringPreferencesKey("DATA")
    }
}
