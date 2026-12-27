package io.screenstream.mjpeg.settings

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.mjpeg.reportMjpegFailure
import io.screenstream.shared.logging.Logger
import io.screenstream.shared.settings.JsonPreferencesStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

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
     * Runtime edit policy, never saved. [resolveUiEdit] accepts or rejects the whole edit against the latest
     * stored settings. [resolveForStream] applies everything under All. LiveOnly keeps the active setup.
     * LiveOnly applies until settings are accepted, from attempt admission through cleanup, after failed
     * cleanup and during shutdown. All does not require a listening server.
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

    private val failedGroups = Collections.synchronizedSet(mutableSetOf<String>())

    internal fun onUiSaveResult(group: String, message: String, failure: Exception? = null) {
        if (failure == null) {
            failedGroups.remove(group)
        } else if ((failure is IOException || failure is SerializationException) && failedGroups.add(group)) {
            log.reportMjpegFailure(group, message, failure)
        }
    }

    private val warned = AtomicBoolean()
    private val corruptionReported = AtomicBoolean()
    private val repairFailureReported = AtomicBoolean()
    private val defaults = Data(web = WebPageSettings())
    private val storage = JsonPreferencesStore(
        serializer = Data.serializer(),
        defaultValue = defaults,
        produceFile = { context.preferencesDataStoreFile("mjpeg") },
        migrations = listOf(MjpegSettingsMigration(context)),
        failureReporter = { stage, message, cause ->
            val detail = "stage=$stage, type=${cause.javaClass.name}"
            val reported = when {
                cause is CorruptionException || cause is SerializationException -> corruptionReported
                stage == "repair" || message.endsWith("Failed to restore defaults") -> repairFailureReported
                else -> null
            }
            if (reported != null) {
                if (reported.compareAndSet(false, true)) {
                    log.reportMjpegFailure("Settings.recovery", "MJPEG settings recovery", cause, "stage=$stage, ")
                }
            } else if (warned.compareAndSet(false, true)) {
                log.w("Settings.recovery", "MJPEG settings recovery started: $detail")
            }
        },
    )

    private fun resetRecovery() {
        warned.set(false)
        corruptionReported.set(false)
        repairFailureReported.set(false)
    }

    internal val data: Flow<Data> = storage.data.onEach {
        // A failed repair can emit the store's fallback object without a successful read.
        if (it !== defaults) resetRecovery()
    }

    private val updateMutex = Mutex()

    /**
     * Transform the latest stored snapshot atomically, rather than a potentially stale [data] value.
     * Calls acquire the mutex before dispatching, preserving their admission order.
     * Enabling protection without a PIN generates one in the same update.
     * Caller cancellation does not stop a save once it starts, even while it waits for the mutex.
     * Transform and storage failures propagate. Saving does not confirm application to the stream.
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
                resetRecovery()
            }
        }
    }
}
