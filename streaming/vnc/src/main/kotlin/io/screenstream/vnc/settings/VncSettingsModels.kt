package io.screenstream.vnc.settings

import androidx.compose.runtime.Immutable
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.SourceRegion
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.security.SecureRandom
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Dormant crop and size choices stay saved. Only the Engine can validate crop against live geometry. */
@Immutable
@Serializable
internal data class ImageSettings(
    val sourceRegion: SourceRegion = DEFAULT_SOURCE_REGION,
    val cropEnabled: Boolean = DEFAULT_CROP_ENABLED,
    @Serializable(with = CropInsetsSerializer::class)
    val cropInsets: CropInsetsPx = DEFAULT_CROP_INSETS,
    val outputSelection: OutputSelection = DEFAULT_OUTPUT_SELECTION,
    val scalePercent: Double = DEFAULT_SCALE_PERCENT,
    @Serializable(with = TargetSizeSerializer::class)
    val targetSize: OutputSize.TargetSize? = DEFAULT_TARGET_SIZE,
    val rotation: Rotation = DEFAULT_ROTATION,
    val mirror: Mirror = DEFAULT_MIRROR,
    val colorMode: ColorMode = DEFAULT_COLOR_MODE,
    @Serializable(with = FrameRateSerializer::class)
    val frameRate: FrameRate = DEFAULT_FRAME_RATE,
) {
    init {
        require(scalePercent in 0.01..200.0)
        require(targetSize == null || targetSize.widthPx in 1..8192 && targetSize.heightPx in 1..8192)
        require(outputSelection != OutputSelection.TargetSize || targetSize != null) { "Target size must be set when selected" }
    }

    val effectiveCropInsets: CropInsetsPx get() = if (cropEnabled) cropInsets else CropInsetsPx.ZERO

    @Serializable
    enum class OutputSelection {
        Scale,

        TargetSize,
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
            data class SamplingInterval(val interval: Duration) : Saved
        }

        override val descriptor: SerialDescriptor = Saved.serializer().descriptor

        override fun serialize(encoder: Encoder, value: FrameRate): Unit = encoder.encodeSerializableValue(
            Saved.serializer(),
            when (value) {
                FrameRate.Auto -> Saved.Auto
                is FrameRate.MaxFps -> Saved.MaxFps(value.fps)
                is FrameRate.SamplingInterval -> Saved.SamplingInterval(value.interval)
            },
        )

        override fun deserialize(decoder: Decoder): FrameRate = when (val value = decoder.decodeSerializableValue(Saved.serializer())) {
            Saved.Auto -> FrameRate.Auto
            is Saved.MaxFps -> FrameRate.MaxFps(value.fps)
            is Saved.SamplingInterval -> FrameRate.SamplingInterval(value.interval)
        }
    }

    companion object {
        val DEFAULT_SOURCE_REGION: SourceRegion = SourceRegion.Full
        const val DEFAULT_CROP_ENABLED: Boolean = false
        val DEFAULT_CROP_INSETS: CropInsetsPx = CropInsetsPx.ZERO
        val DEFAULT_OUTPUT_SELECTION: OutputSelection = OutputSelection.Scale
        const val DEFAULT_SCALE_PERCENT: Double = 50.0
        val DEFAULT_TARGET_SIZE: OutputSize.TargetSize? = null
        val DEFAULT_ROTATION: Rotation = Rotation.Degrees0
        val DEFAULT_MIRROR: Mirror = Mirror.None
        val DEFAULT_COLOR_MODE: ColorMode = ColorMode.Color
        val DEFAULT_FRAME_RATE: FrameRate = FrameRate.Auto

        // Draft values for manual modes when no corresponding value has been saved.
        const val UI_DEFAULT_MANUAL_FPS: Int = 30
        val UI_DEFAULT_SAMPLING_INTERVAL: Duration = 1.seconds
        val UI_DEFAULT_TARGET_CONTENT_MODE: OutputSize.ContentMode = OutputSize.ContentMode.AspectFit

        fun uiDefaultTargetDimensionPx(dimensionPx: Int): Int = dimensionPx / 2 + dimensionPx % 2
    }
}

/**
 * Address filters remain live-editable and the port stays fixed from Start admission through cleanup.
 * Each saved filter group must be nonempty. Selection does not guarantee a bind or viewer reachability.
 */
@Immutable
@Serializable
internal data class NetworkSettings(
    @Serializable(with = FilterSerializer::class)
    val filter: NetworkAddressFilter = DEFAULT_FILTER,
    val port: Int = DEFAULT_PORT,
) {
    init {
        require(filter.families.isNotEmpty() && filter.interfaceTypes.isNotEmpty() && filter.categories.isNotEmpty()) {
            "Saved address filter groups must be nonempty"
        }
        require(port in PORT_RANGE) { "port must be in 1024..65535" }
    }

    private object FilterSerializer : KSerializer<NetworkAddressFilter> {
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

    companion object {
        val DEFAULT_FILTER: NetworkAddressFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv4),
            interfaceTypes = setOf(InterfaceType.Wifi, InterfaceType.Ethernet),
            categories = setOf(AddressCategory.Private),
        )
        const val DEFAULT_PORT: Int = 5900
        val PORT_RANGE: IntRange = 1024..65535
    }
}

@Serializable
internal enum class AccessProfile(val passwordLength: IntRange) {
    VncAuth(8..8),
    X509Plain(8..16);

    fun isValidPassword(password: String): Boolean =
        password.length in passwordLength && password.all { it in ALPHABET }

    fun generatePassword(previous: SecretValue?): SecretValue {
        val random = SecureRandom()
        val generatedLength = passwordLength.last
        var generated: String
        do {
            generated = buildString(generatedLength) {
                repeat(generatedLength) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
            }
        } while (generated == previous?.value)
        return SecretValue(generated)
    }

    private companion object {
        const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    }
}

/** Generated toString methods redact the password. Its serialized value remains plaintext. */
@Immutable
@Serializable
internal data class SecretValue(val value: String) {
    override fun toString(): String = "<redacted>"
}

@Immutable
@Serializable
internal data class PasswordSettings(val permanent: Boolean = false, val password: SecretValue? = null) {
    fun withGeneratedPassword(profile: AccessProfile): PasswordSettings = copy(password = profile.generatePassword(password))

    fun rotateIfAutomatic(profile: AccessProfile): PasswordSettings = if (permanent) this else withGeneratedPassword(profile)
}

/** Each profile keeps its own password and rotation policy. A missing active password prevents admission. */
@Immutable
@Serializable
internal data class AccessSettings(
    val profile: AccessProfile = AccessProfile.VncAuth,
    val vncAuth: PasswordSettings = PasswordSettings(),
    val x509Plain: PasswordSettings = PasswordSettings(),
    val hidePasswordOnCaptureStart: Boolean = true,
    val limitFailedLogins: Boolean = true,
    val blockMinutes: Int = DEFAULT_BLOCK_MINUTES,
) {
    init {
        require(blockMinutes in BLOCK_MINUTES_RANGE)
        require(vncAuth.password == null || AccessProfile.VncAuth.isValidPassword(vncAuth.password.value))
        require(x509Plain.password == null || AccessProfile.X509Plain.isValidPassword(x509Plain.password.value))
    }

    val active: PasswordSettings
        get() = when (profile) {
            AccessProfile.VncAuth -> vncAuth
            AccessProfile.X509Plain -> x509Plain
        }

    /** Reject the edit unless the active profile and password settings still match the editor's snapshot. */
    fun replaceActivePassword(
        expectedProfile: AccessProfile,
        expectedActive: PasswordSettings,
        replacement: PasswordSettings,
    ): AccessSettings {
        check(profile == expectedProfile && active == expectedActive)
        return withActive(replacement)
    }

    fun withGeneratedPassword(): AccessSettings = withActive(active.withGeneratedPassword(profile))

    /** Activation rotates each automatic password, even for the inactive profile. */
    fun withRotatedAutomaticPasswords(): AccessSettings = copy(
        vncAuth = vncAuth.rotateIfAutomatic(AccessProfile.VncAuth),
        x509Plain = x509Plain.rotateIfAutomatic(AccessProfile.X509Plain),
    )

    private fun withActive(settings: PasswordSettings): AccessSettings = when (profile) {
        AccessProfile.VncAuth -> copy(vncAuth = settings)
        AccessProfile.X509Plain -> copy(x509Plain = settings)
    }

    companion object {
        const val USERNAME: String = "screenstream"
        const val DEFAULT_BLOCK_MINUTES: Int = 3
        val BLOCK_MINUTES_RANGE: IntRange = 1..60
    }
}

@Immutable
@Serializable
internal data class StreamBehaviorSettings(
    val keepScreenAwake: Boolean = DEFAULT_KEEP_SCREEN_AWAKE,
    val stopOnScreenOff: Boolean = DEFAULT_STOP_ON_SCREEN_OFF,
    val addressLossTimeoutSeconds: Int = DEFAULT_ADDRESS_LOSS_TIMEOUT_SECONDS,
    val warnOnViewerDisconnect: Boolean = DEFAULT_WARN_ON_VIEWER_DISCONNECT,
) {
    init {
        require(addressLossTimeoutSeconds in ADDRESS_LOSS_TIMEOUT_SECONDS_RANGE)
    }

    companion object {
        const val DEFAULT_KEEP_SCREEN_AWAKE: Boolean = false
        const val DEFAULT_STOP_ON_SCREEN_OFF: Boolean = false
        const val DEFAULT_ADDRESS_LOSS_TIMEOUT_SECONDS: Int = 60
        val ADDRESS_LOSS_TIMEOUT_SECONDS_RANGE: IntRange = 10..1800
        const val DEFAULT_WARN_ON_VIEWER_DISCONNECT: Boolean = true
    }
}
