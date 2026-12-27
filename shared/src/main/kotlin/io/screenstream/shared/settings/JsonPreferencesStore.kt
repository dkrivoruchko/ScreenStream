package io.screenstream.shared.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Stores an immutable [T] as JSON in a Preferences DataStore file. Create one instance per file
 * and reuse it. A missing payload yields [defaultValue]. A raw JSON payload matching the last
 * successfully decoded one reuses its model. Unknown JSON fields are ignored on read; properties
 * equal to their serializer defaults are omitted on write.
 *
 * For example:
 * ```kotlin
 * val store = JsonPreferencesStore(
 *     serializer = Settings.serializer(),
 *     defaultValue = Settings(),
 *     failureReporter = { stage, message, cause -> logger.e(stage, message, cause) },
 *     produceFile = { context.preferencesDataStoreFile("settings") },
 * )
 * store.updateData { copy(enabled = true) }
 * ```
 *
 * @param T immutable model type stored in this file.
 * @param serializer serializer for [T].
 * @param defaultValue value used when the JSON preference is absent.
 * @param failureReporter synchronous diagnostic callback on the reporting operation's thread;
 * calls may be concurrent. Callback exceptions are not isolated and follow the enclosing operation's
 * normal failure handling.
 * @param produceFile returns the same `.preferences_pb` file for this store.
 * @param payloadKeyName name of the JSON string preference, defaulting to `DATA`.
 * @param migrations preferences migrations run before the first read or update.
 */
public class JsonPreferencesStore<T : Any>(
    private val serializer: KSerializer<T>,
    private val defaultValue: T,
    private val failureReporter: (stage: String, message: String, cause: Throwable) -> Unit,
    produceFile: () -> File,
    payloadKeyName: String = "DATA",
    migrations: List<DataMigration<Preferences>> = emptyList(),
) {
    private val payloadKey: Preferences.Key<String> = stringPreferencesKey(payloadKeyName)
    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { cause ->
            reportFailure("read", cause, "Attempting to restore defaults")
            emptyPreferences()
        },
        produceFile = produceFile,
        migrations = migrations,
    )
    private val successfulUpdateCount: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val decodeCacheLock: Any = Any()
    private var cachedPayload: String? = null
    private var cachedValue: T? = null

    /**
     * Emits the first real value after reading the file, then subsequent stored values. A
     * recoverable read or decode failure gets one repair attempt. Successful repair resumes
     * reading the latest file; failed repair emits [defaultValue] until a normally completed
     * [updateData] or a new collection. Equal consecutive values are suppressed. Caller cancellation and
     * unrelated failures propagate.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    public val data: Flow<T> = successfulUpdateCount
        .flatMapLatest { observeDataWithRepair() }
        .map { it.getOrThrow() }
        .distinctUntilChanged()

    /**
     * Applies [transform] to the latest model in one atomic Preferences transaction. A missing or
     * invalid payload supplies [defaultValue] as input; an invalid payload is replaced by the
     * encoded result even when the result equals the default. After the edit returns normally, the
     * result is durable and subscribers waiting after failed repair are notified. Transform,
     * encoding, and storage failures propagate. Caller cancellation propagates but does not prove that a
     * write was not committed.
     */
    public suspend fun updateData(transform: T.() -> T) {
        dataStore.edit { preferences ->
            val currentValue: T? = try {
                decodePayload(preferences)
            } catch (cause: SerializationException) {
                reportFailure("update/decode", cause, "Attempting to restore defaults")
                null
            }
            val updatedValue = (currentValue ?: defaultValue).transform()
            if (updatedValue != currentValue) {
                preferences[payloadKey] = JSON.encodeToString(serializer, updatedValue)
            }
        }
        successfulUpdateCount.update { it + 1 }
    }

    private fun observeDataWithRepair(): Flow<Result<T>> {
        var canAttemptRepair = true
        return dataStore.data
            .map { preferences ->
                val decoded = decodePayload(preferences)
                canAttemptRepair = true
                Result.success(decoded)
            }
            .retryWhen { cause, _ ->
                val stage = if (cause is SerializationException) "decode" else "read"
                when {
                    !isRecoverableFailure(cause) -> false
                    cause is CorruptionException || !canAttemptRepair -> {
                        reportFailure(stage, cause, "Failed to restore defaults")
                        false
                    }

                    else -> {
                        canAttemptRepair = false
                        reportFailure(stage, cause, "Attempting to restore defaults")
                        tryRepairPayload()
                    }
                }
            }
            .catch { cause ->
                when {
                    cause is CancellationException -> {
                        // A migration can throw cancellation while the observer is still active.
                        // Rethrow it outside flatMapLatest or only its child would stop.
                        currentCoroutineContext().ensureActive()
                        emit(Result.failure(cause))
                    }

                    isRecoverableFailure(cause) -> emit(Result.success(defaultValue))
                    else -> throw cause
                }
            }
    }

    private fun decodePayload(preferences: Preferences): T {
        val payload = try {
            preferences[payloadKey]
        } catch (cause: ClassCastException) {
            throw SerializationException("Stored payload has unexpected type", cause)
        }
        if (payload == null) return defaultValue
        return synchronized(decodeCacheLock) {
            val cached = cachedValue
            if (payload == cachedPayload && cached != null) {
                cached
            } else {
                val decoded = try {
                    JSON.decodeFromString(serializer, payload)
                } catch (cause: SerializationException) {
                    throw cause
                } catch (cause: IllegalArgumentException) {
                    throw SerializationException("Stored payload is invalid", cause)
                }
                cachedPayload = payload
                cachedValue = decoded
                decoded
            }
        }
    }

    private suspend fun tryRepairPayload(): Boolean = try {
        dataStore.edit { preferences ->
            try {
                decodePayload(preferences)
            } catch (_: SerializationException) {
                preferences -= payloadKey
            }
        }
        true
    } catch (cause: IOException) {
        reportFailure("repair", cause, "Failed to restore defaults")
        false
    }

    private fun isRecoverableFailure(cause: Throwable): Boolean = cause is IOException || cause is SerializationException

    private fun reportFailure(stage: String, cause: Throwable, recoveryStatus: String) {
        val message = "type=${cause.javaClass.simpleName}. $recoveryStatus"
        failureReporter(stage, message, cause)
    }

    private companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            exceptionsWithDebugInfo = false
        }
    }
}
