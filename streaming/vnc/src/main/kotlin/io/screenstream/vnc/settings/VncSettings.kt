package io.screenstream.vnc.settings

import android.content.Context
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.preferencesDataStoreFile
import io.screenstream.shared.logging.Logger
import io.screenstream.shared.settings.JsonPreferencesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.util.concurrent.atomic.AtomicBoolean

/** Process-wide owner of the single VNC Preferences DataStore. The controller owns activation. */
@Singleton
internal class VncSettings(context: Context) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    @Immutable
    @Serializable
    data class Data(
        val image: ImageSettings = ImageSettings(),
        val network: NetworkSettings = NetworkSettings(),
        val access: AccessSettings = AccessSettings(),
        val behavior: StreamBehaviorSettings = StreamBehaviorSettings(),
        // Persist the chosen name even when it matches the device name, which may change between reads.
        @EncodeDefault(EncodeDefault.Mode.ALWAYS)
        val name: String = defaultName(),
    ) {
        init {
            require(name == normalizeName(name))
        }

        companion object {
            const val MAX_NAME_LENGTH: Int = 64
            private val lineBreakPattern = Regex("[\n-\r\u0085\u2028\u2029]")

            fun normalizeName(text: String): String =
                text.take(MAX_NAME_LENGTH).dropLastWhile { it.isHighSurrogate() }.replace(lineBreakPattern, " ")

            private fun defaultName(): String {
                fun knownDevicePart(value: String): String =
                    value.trim().takeUnless { it.equals(Build.UNKNOWN, ignoreCase = true) }.orEmpty()

                val manufacturer = knownDevicePart(Build.MANUFACTURER)
                val model = knownDevicePart(Build.MODEL)
                val name = if (model.startsWith(manufacturer, ignoreCase = true)) model else "$manufacturer $model".trim()
                return normalizeName(name.ifBlank { "Android device" })
            }
        }
    }

    /**
     * The same mapping validates a proposed transaction and freezes effective setup through cleanup.
     * [LiveOnly] locks the port and every access field except password hiding.
     */
    enum class EditPolicy {
        All,
        LiveOnly;

        val canEditStreamSetup: Boolean get() = this == All

        fun resolveForStream(current: Data, proposed: Data): Data = when (this) {
            All -> proposed
            LiveOnly -> proposed.copy(
                network = proposed.network.copy(port = current.network.port),
                access = current.access.copy(hidePasswordOnCaptureStart = proposed.access.hidePasswordOnCaptureStart),
            )
        }
    }

    private val warned = AtomicBoolean()
    private val corruptionReported = AtomicBoolean()
    private val repairFailureReported = AtomicBoolean()
    private val defaults = Data()
    private val storage = JsonPreferencesStore(
        serializer = Data.serializer(),
        defaultValue = defaults,
        produceFile = { context.preferencesDataStoreFile("vnc") },
        failureReporter = { stage, message, cause ->
            val detail = "stage=$stage, type=${cause.javaClass.name}"
            val reported = when {
                cause is CorruptionException || cause is SerializationException -> corruptionReported
                stage == "repair" || message.endsWith("Failed to restore defaults") -> repairFailureReported
                else -> null
            }
            if (reported != null) {
                if (reported.compareAndSet(false, true)) {
                    val sanitized = Exception("VNC settings recovery").apply { stackTrace = cause.stackTrace }
                    log.e("Settings.recovery", "VNC settings recovery: $detail", sanitized)
                }
            } else if (warned.compareAndSet(false, true)) {
                log.w("Settings.recovery", "VNC settings recovery started: $detail")
            }
        },
    )

    private fun resetRecovery() {
        warned.set(false)
        corruptionReported.set(false)
        repairFailureReported.set(false)
    }

    private val updateMutex = Mutex()

    /** Defaults emitted during read recovery have no password and cannot authorize a viewer. */
    val data: Flow<Data> = storage.data.onEach {
        // A failed repair can emit the store's fallback object without a successful read.
        if (it !== defaults) resetRecovery()
    }

    /**
     * Apply the transform to the latest snapshot, then recheck policy.
     * A change to any locked field rejects the entire edit.
     * If setup is editable, a missing active password is generated.
     * Cancellation may follow a committed write. The controller must reconcile before unlocking Start.
     */
    suspend fun updateData(policy: () -> EditPolicy, transform: Data.() -> Data): Unit = updateMutex.withLock {
        withContext(Dispatchers.IO) {
            storage.updateData {
                val proposed = transform()
                val editPolicy = policy()
                check(editPolicy.resolveForStream(this, proposed) == proposed) { "VNC setup is locked" }
                if (editPolicy.canEditStreamSetup && proposed.access.active.password == null) {
                    proposed.copy(access = proposed.access.withGeneratedPassword())
                } else {
                    proposed
                }
            }
            resetRecovery()
        }
    }
}
