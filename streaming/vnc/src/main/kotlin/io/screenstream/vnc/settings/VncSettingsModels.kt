package io.screenstream.vnc.settings

import androidx.compose.runtime.Immutable
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.vnc.networkaddress.AddressCategory
import io.screenstream.vnc.networkaddress.AddressFamily
import io.screenstream.vnc.networkaddress.InterfaceType
import io.screenstream.vnc.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.rfb.security.VncPassword
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Crop and size selections retain their dormant values. The Engine validates capture geometry. */
@Immutable
@Serializable
internal data class ImageSettings(
    val sourceRegion: SourceRegion = DEFAULT_SOURCE_REGION,
    val cropEnabled: Boolean = false,
    @Serializable(with = CropInsetsSerializer::class)
    val cropInsets: CropInsetsPx = CropInsetsPx.ZERO,
    val outputSelection: OutputSelection = DEFAULT_OUTPUT_SELECTION,
    val scalePercent: Double = DEFAULT_SCALE_PERCENT,
    @Serializable(with = TargetSizeSerializer::class)
    val targetSize: OutputSize.TargetSize? = DEFAULT_TARGET_SIZE,
    val rotation: Rotation = DEFAULT_ROTATION,
    val mirror: Mirror = DEFAULT_MIRROR,
    val colorMode: ColorMode = ColorMode.Color,
    @Serializable(with = FrameRateSerializer::class)
    val frameRate: FrameRate = DEFAULT_FRAME_RATE,
) {
    init {
        require(scalePercent.isFinite() && scalePercent / 100.0 > 0) { "Scale must be finite and positive" }
        require(outputSelection != OutputSelection.TargetSize || targetSize != null) { "Target size must be set when selected" }
    }

    @Serializable
    enum class OutputSelection { Scale, TargetSize }

    companion object {
        val DEFAULT_SOURCE_REGION: SourceRegion = SourceRegion.Full
        val DEFAULT_OUTPUT_SELECTION: OutputSelection = OutputSelection.Scale
        const val DEFAULT_SCALE_PERCENT: Double = 50.0
        val DEFAULT_TARGET_SIZE: OutputSize.TargetSize? = null
        val DEFAULT_ROTATION: Rotation = Rotation.Degrees0
        val DEFAULT_MIRROR: Mirror = Mirror.None
        val DEFAULT_FRAME_RATE: FrameRate = FrameRate.Auto

        // Draft values for manual modes when no corresponding value has been saved.
        const val UI_DEFAULT_MANUAL_FPS: Int = 30
        val UI_DEFAULT_SAMPLING_INTERVAL: Duration = 1.seconds
        val UI_DEFAULT_TARGET_CONTENT_MODE: OutputSize.ContentMode = OutputSize.ContentMode.AspectFit

        fun uiDefaultTargetDimension(dimensionPx: Int): Int = dimensionPx / 2 + dimensionPx % 2
    }
}

@Immutable
@Serializable
internal data class ConnectionSettings(
    @Serializable(with = NetworkAddressFilterSerializer::class)
    val filter: NetworkAddressFilter = DEFAULT_FILTER,
    val port: Int = DEFAULT_PORT,
    val streamName: String = DEFAULT_STREAM_NAME,
) {
    init {
        require(filter.families.isNotEmpty() && filter.interfaceTypes.isNotEmpty() && filter.categories.isNotEmpty()) {
            "Saved address filter groups must be nonempty"
        }
        require(port in PORT_RANGE) { "VNC port must be in $PORT_RANGE" }
        require(streamName == normalizeStreamName(streamName)) {
            "VNC stream name must be nonblank and at most $MAX_STREAM_NAME_LENGTH UTF-16 code units"
        }
    }

    companion object {
        val DEFAULT_FILTER: NetworkAddressFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv4),
            interfaceTypes = setOf(InterfaceType.Wifi, InterfaceType.Ethernet),
            categories = setOf(AddressCategory.Private),
        )
        val PORT_RANGE: IntRange = 1..65535
        const val DEFAULT_PORT: Int = 5900
        const val DEFAULT_STREAM_NAME: String = "ScreenStream"
        const val MAX_STREAM_NAME_LENGTH: Int = 64

        fun normalizeStreamName(value: String): String? = when {
            value.length > MAX_STREAM_NAME_LENGTH -> null
            value.isBlank() -> DEFAULT_STREAM_NAME
            else -> value
        }
    }
}

/**
 * Saved listener access preferences. New-on-open passwords belong to the module instance.
 * The controller fills a missing permanent password before opening a listener.
 */
@Immutable
@Serializable
internal data class AccessSettings(
    @SerialName("passwordProtection")
    val passwordEnabled: Boolean = DEFAULT_PASSWORD_ENABLED,
    val passwordPolicy: PasswordPolicy = DEFAULT_PASSWORD_POLICY,
    val permanentPassword: VncPasswordSecret? = null,
    val encryption: Encryption = DEFAULT_ENCRYPTION,
    val hidePasswordOnCaptureStart: Boolean = true,
    val limitWrongPasswords: Boolean = DEFAULT_LIMIT_WRONG_PASSWORDS,
    val blockMinutes: Int = DEFAULT_BLOCK_MINUTES,
) {
    init {
        require(passwordPolicy == PasswordPolicy.Permanent || permanentPassword == null) {
            "Only permanent passwords can be saved"
        }
        require(blockMinutes >= BLOCK_MINUTES_RANGE.first) { "Block duration must be at least one minute" }
    }

    fun withPasswordPolicy(policy: PasswordPolicy): AccessSettings = copy(
        passwordPolicy = policy,
        permanentPassword = if (policy == PasswordPolicy.Permanent) permanentPassword else null,
    )

    @Serializable
    enum class PasswordPolicy { NewOnModuleOpen, Permanent }

    @Serializable
    enum class Encryption { None, Tls }

    companion object {
        const val DEFAULT_PASSWORD_ENABLED: Boolean = false
        val DEFAULT_PASSWORD_POLICY: PasswordPolicy = PasswordPolicy.NewOnModuleOpen
        val DEFAULT_ENCRYPTION: Encryption = Encryption.None
        const val DEFAULT_LIMIT_WRONG_PASSWORDS: Boolean = true
        const val DEFAULT_BLOCK_MINUTES: Int = 3

        /** Values accepted by the duration editor. */
        val BLOCK_MINUTES_RANGE: IntRange = 1..60
    }
}

/** Keeps the password out of generated settings strings. The app-private store serializes [value]. */
@Immutable
@Serializable
internal class VncPasswordSecret(val value: String) {
    init {
        require(VncPassword.isValid(value)) { "A VNC password must contain 1 to 8 printable ASCII characters" }
    }

    override fun equals(other: Any?): Boolean = other is VncPasswordSecret && value == other.value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = "<redacted>"
}

@Immutable
@Serializable
internal data class AutomationSettings(
    val keepScreenAwake: Boolean = false,
    val stopOnScreenOff: Boolean = false,
    val stopAfterNetworkLossSeconds: Int = DEFAULT_STOP_AFTER_NETWORK_LOSS_SECONDS,
) {
    init {
        require(stopAfterNetworkLossSeconds in STOP_AFTER_NETWORK_LOSS_SECONDS_RANGE) {
            "Network-loss timeout must be in $STOP_AFTER_NETWORK_LOSS_SECONDS_RANGE seconds"
        }
    }

    companion object {
        const val DEFAULT_STOP_AFTER_NETWORK_LOSS_SECONDS: Int = 60
        val STOP_AFTER_NETWORK_LOSS_SECONDS_RANGE: IntRange = 10..1800
    }
}

private object CropInsetsSerializer : KSerializer<CropInsetsPx> {
    @Serializable
    private data class Saved(val left: Int, val top: Int, val right: Int, val bottom: Int)

    override val descriptor: SerialDescriptor = Saved.serializer().descriptor

    override fun serialize(encoder: Encoder, value: CropInsetsPx): Unit = encoder.encodeSerializableValue(
        Saved.serializer(), Saved(value.left, value.top, value.right, value.bottom),
    )

    override fun deserialize(decoder: Decoder): CropInsetsPx {
        val value = decoder.decodeSerializableValue(Saved.serializer())
        return CropInsetsPx(value.left, value.top, value.right, value.bottom)
    }
}

private object TargetSizeSerializer : KSerializer<OutputSize.TargetSize> {
    @Serializable
    private data class Saved(
        val widthPx: Int,
        val heightPx: Int,
        val contentMode: OutputSize.ContentMode = OutputSize.ContentMode.AspectFit,
    )

    override val descriptor: SerialDescriptor = Saved.serializer().descriptor

    override fun serialize(encoder: Encoder, value: OutputSize.TargetSize): Unit = encoder.encodeSerializableValue(
        Saved.serializer(), Saved(value.widthPx, value.heightPx, value.contentMode),
    )

    override fun deserialize(decoder: Decoder): OutputSize.TargetSize {
        val value = decoder.decodeSerializableValue(Saved.serializer())
        return OutputSize.TargetSize(value.widthPx, value.heightPx, value.contentMode)
    }
}

private object FrameRateSerializer : KSerializer<FrameRate> {
    @Serializable
    private sealed interface Saved {
        @Serializable
        @SerialName("Auto")
        data object Auto : Saved

        @Serializable
        @SerialName("MaxFps")
        data class MaxFps(val fps: Int) : Saved

        @Serializable
        @SerialName("SamplingInterval")
        data class SamplingInterval(val interval: String) : Saved
    }

    override val descriptor: SerialDescriptor = Saved.serializer().descriptor

    override fun serialize(encoder: Encoder, value: FrameRate): Unit = encoder.encodeSerializableValue(
        Saved.serializer(),
        when (value) {
            FrameRate.Auto -> Saved.Auto
            is FrameRate.MaxFps -> Saved.MaxFps(value.fps)
            is FrameRate.SamplingInterval -> Saved.SamplingInterval(value.interval.toIsoString())
        },
    )

    override fun deserialize(decoder: Decoder): FrameRate = when (val value = decoder.decodeSerializableValue(Saved.serializer())) {
        Saved.Auto -> FrameRate.Auto
        is Saved.MaxFps -> FrameRate.MaxFps(value.fps)
        is Saved.SamplingInterval -> FrameRate.SamplingInterval(Duration.parseIsoString(value.interval))
    }
}

private object NetworkAddressFilterSerializer : KSerializer<NetworkAddressFilter> {
    @Serializable
    private data class Saved(
        val families: Set<AddressFamily>,
        val interfaceTypes: Set<InterfaceType>,
        val categories: Set<AddressCategory>,
    )

    override val descriptor: SerialDescriptor = Saved.serializer().descriptor

    override fun serialize(encoder: Encoder, value: NetworkAddressFilter): Unit = encoder.encodeSerializableValue(
        Saved.serializer(), Saved(value.families, value.interfaceTypes, value.categories),
    )

    override fun deserialize(decoder: Decoder): NetworkAddressFilter {
        val value = decoder.decodeSerializableValue(Saved.serializer())
        return NetworkAddressFilter(value.families, value.interfaceTypes, value.categories)
    }
}
