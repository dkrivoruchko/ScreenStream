package io.screenstream.core.settings

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.core.module.StreamingModule
import io.screenstream.shared.logging.Logger
import io.screenstream.shared.settings.JsonPreferencesStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf

/**
 * Process-wide streaming settings in `streaming_settings.preferences_pb`, created when Koin starts.
 * Storage is accessed on demand by [read] and [updateData].
 */
@Singleton(createdAtStart = true)
internal class StreamingSettingsStore(
    context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    @Immutable
    @Serializable
    internal data class Data(
        val selectedModuleId: StreamingModule.Id? = null,
        val screenCaptureEducationCompleted: Boolean = false,
    )

    private val storage: JsonPreferencesStore<Data> = JsonPreferencesStore(
        serializer = Data.serializer(),
        defaultValue = Data(),
        produceFile = { context.preferencesDataStoreFile("streaming_settings") },
        failureReporter = { stage, message, cause -> log.e(stage, message, cause) },
    )

    /**
     * Reads one settings snapshot. Missing settings yield defaults. Recoverable I/O or decoding failures
     * can also yield defaults, including when repair fails. Other failures and caller cancellation
     * propagate. A later call starts a fresh read.
     */
    internal suspend fun read(): Data = withContext(dispatcher) { storage.data.first() }

    /**
     * Runs the admitted edit as an atomic read-modify-write independently of caller cancellation. A normal return
     * means the edit is durable. A cancelled caller may receive cancellation after a successful commit. Transform
     * and storage failures propagate to an active caller.
     */
    internal suspend fun updateData(transform: Data.() -> Data): Unit = withContext(NonCancellable + dispatcher) {
        storage.updateData(transform)
    }

    internal suspend fun markEducationCompleted(): Unit = updateData {
        copy(screenCaptureEducationCompleted = true)
    }
}
