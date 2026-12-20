package io.screenstream.mjpeg.settings

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.shared.logging.Logger
import io.screenstream.shared.settings.JsonPreferencesStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf

/**
 * Saved preferences in `mjpeg.preferences_pb`; saving does not confirm application to the stream.
 * The data flow attempts recovery for supported read/decode failures and may emit defaults.
 * A failed startup update terminates module activation.
 * Before first access, migration checks for a legacy file and preserves an existing destination payload.
 */
@Singleton
internal class MjpegSettings(
    context: Context,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    /**
     * Groups update atomically; URL tokens, viewing cookies, applied state, discovery and statistics are runtime-only.
     * [web] is required so normal writes always include the page settings.
     */
    @Immutable
    @Serializable
    internal data class Data(
        val image: ImageSettings = ImageSettings(),
        val network: NetworkSettings = NetworkSettings(),
        val access: AccessSettings = AccessSettings(),
        val web: WebPageSettings,
        val behavior: StreamBehaviorSettings = StreamBehaviorSettings(),
    )

    /**
     * Runtime edit policy, never saved. [resolveUiEdit] checks the entire edit against the latest stored
     * settings and rejects it as a whole if restricted values change under LiveOnly. [resolveForStream]
     * applies live changes while retaining the active setup under LiveOnly.
     * LiveOnly covers consent through cleanup, including failed cleanup;
     * successful cleanup permits All even without a listening server.
     */
    internal enum class EditPolicy {
        All,

        /** Image processing, address selection, web appearance, behavior and PIN visibility can change. */
        LiveOnly;

        val canEditStreamSetup: Boolean get() = this == All

        /** An unchanged restricted value does not block an edit. */
        fun resolveUiEdit(current: Data, proposed: Data): Data =
            if (resolveForStream(current, proposed) == proposed) proposed else current

        fun resolveForStream(current: Data, proposed: Data): Data = when (this) {
            All -> proposed
            LiveOnly -> proposed.copy(
                image = proposed.image.copy(jpegBackendMode = current.image.jpegBackendMode),
                network = proposed.network.copy(httpPort = current.network.httpPort),
                access = current.access.copy(hidePinOnCaptureStart = proposed.access.hidePinOnCaptureStart),
            )
        }
    }

    private val storage: JsonPreferencesStore<Data> = JsonPreferencesStore(
        serializer = Data.serializer(),
        defaultValue = Data(web = WebPageSettings()),
        produceFile = { context.preferencesDataStoreFile("mjpeg") },
        migrations = listOf(MjpegSettingsMigration(context)),
        failureReporter = { stage, message, cause -> log.e(stage, message, cause) },
    )

    internal val data: Flow<Data> = storage.data

    private val updateMutex = Mutex()

    /**
     * Transform the latest stored snapshot atomically, rather than a potentially stale [data] value.
     * Calls acquire the mutex before dispatching, preserving their admission order.
     * Enabling protection without a PIN generates one in the same update.
     * Once admitted into the non-cancellable write, caller cancellation does not stop it. Transform
     * and storage failures propagate; completing the save does not confirm application to the stream.
     */
    internal suspend fun updateData(transform: Data.() -> Data): Unit = withContext(NonCancellable) {
        updateMutex.withLock {
            withContext(dispatcher) {
                storage.updateData {
                    val updated = transform()
                    if (updated.access.pinEnabled && updated.access.pin == null) {
                        updated.copy(access = updated.access.withGeneratedPin())
                    } else {
                        updated
                    }
                }
            }
        }
    }
}
