package io.screenstream.vnc.settings

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.shared.settings.JsonPreferencesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.core.annotation.Singleton

/**
 * Process-wide VNC preferences. `vnc.preferences_pb` holds one JSON string under `DATA`.
 * The controller owns discovered addresses, the module-generated password, and effective listener and capture state.
 */
@Singleton
internal class VncSettings(context: Context) {
    @Immutable
    @Serializable
    internal data class Data(
        val image: ImageSettings = ImageSettings(),
        val connection: ConnectionSettings = ConnectionSettings(),
        val automation: AutomationSettings = AutomationSettings(),
        val access: AccessSettings = AccessSettings(),
    )

    /**
     * The port and listener access setup can change while capture is idle. Address filters and
     * password visibility remain live-editable from capture consent through cleanup.
     */
    internal enum class EditPolicy {
        All,
        LiveOnly;

        val canEditStreamSetup: Boolean get() = this == All

        /** Admit the entire edit only when every proposed change can take effect. */
        fun allows(current: Data, proposed: Data): Boolean = effective(current, proposed) == proposed

        private fun effective(current: Data, proposed: Data): Data = when (this) {
            All -> proposed
            LiveOnly -> proposed.copy(
                connection = proposed.connection.copy(port = effectivePort(current.connection.port, proposed.connection.port)),
                access = current.access.copy(hidePasswordOnCaptureStart = proposed.access.hidePasswordOnCaptureStart),
            )
        }

        fun effectivePort(current: Int, proposed: Int): Int = if (canEditStreamSetup) proposed else current
    }

    private val storage: JsonPreferencesStore<Data> = JsonPreferencesStore(
        serializer = Data.serializer(),
        defaultValue = Data(),
        failureReporter = { _, _, _ -> },
        produceFile = { context.preferencesDataStoreFile("vnc") },
    )

    private val updateMutex = Mutex()
    private val committed = MutableStateFlow<Data?>(null)

    /** Null until a successful startup transaction has read or initialized the file. */
    internal val saved: StateFlow<Data?> = committed.asStateFlow()

    /** Read the saved snapshot after transactions already admitted to the store have settled. */
    internal suspend fun awaitSaved(): Data = updateMutex.withLock { checkNotNull(committed.value) }

    /**
     * Runs a field transform against the latest snapshot in one transaction. Saves enter the mutex
     * before switching to IO. An admitted save continues if its caller leaves. A normal return
     * confirms persistence. Publish the exact committed result before releasing the mutex, so
     * readers cannot observe an older write after a newer one. Only this owner writes the store.
     */
    internal suspend fun updateData(canUpdate: () -> Boolean, transform: Data.() -> Data): Data = withContext(NonCancellable) {
        updateMutex.withLock {
            val saved = withContext(Dispatchers.IO) {
                var result: Data? = null
                storage.updateData {
                    if (!canUpdate()) throw CancellationException("VNC settings owner retired")
                    transform().also { result = it }
                }
                checkNotNull(result)
            }
            committed.value = saved
            saved
        }
    }
}
