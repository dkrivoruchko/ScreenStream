package io.screenstream.vnc

import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.networkaddress.NetworkAddress
import io.screenstream.vnc.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.rfb.RfbServer
import io.screenstream.vnc.rfb.security.RfbSecurityMode
import io.screenstream.vnc.rfb.security.RfbTlsIdentity
import io.screenstream.vnc.rfb.security.VncPassword
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.ConnectionSettings
import io.screenstream.vnc.settings.VncPasswordSecret
import io.screenstream.vnc.settings.VncSettings
import java.net.InetSocketAddress

internal data class VncProfile(
    val port: Int = ConnectionSettings.DEFAULT_PORT,
    val filter: NetworkAddressFilter = ConnectionSettings.DEFAULT_FILTER,
    val access: AccessSettings = AccessSettings(),
    val password: String = "",
) {
    val mode: RfbSecurityMode
        get() = when (access.encryption) {
            AccessSettings.Encryption.None -> if (access.passwordEnabled) RfbSecurityMode.VncAuth else RfbSecurityMode.None
            AccessSettings.Encryption.Tls -> if (access.passwordEnabled) RfbSecurityMode.X509Vnc else RfbSecurityMode.X509None
        }

    val passwordValid: Boolean get() = !mode.requiresPassword || VncPassword.isValid(password)

    fun withPassword(password: String): VncProfile {
        val permanentPassword = if (access.passwordPolicy == AccessSettings.PasswordPolicy.Permanent) {
            VncPasswordSecret(password)
        } else {
            null
        }
        return copy(access = access.copy(permanentPassword = permanentPassword), password = password)
    }

    override fun toString(): String = "VncProfile(port=$port, mode=$mode)"
}

internal enum class VncListenerPhase { Closed, Opening, Listening, Closing }

internal enum class VncCapturePhase { Idle, Consent, Starting, Streaming, Stopping }

internal data class VncState(
    val profile: VncProfile = VncProfile(),
    val accessReady: Boolean = false,
    val accessWriting: Boolean = false,
    val accessSettingsFailed: Boolean = false,
    val passwordMaskRevision: Long = 0,
    val addresses: List<NetworkAddress> = emptyList(),
    val eligibleAddresses: List<NetworkAddress> = emptyList(),
    val localNetworkPermissionGranted: Boolean = false,
    val listenerPhase: VncListenerPhase = VncListenerPhase.Closed,
    val bindings: RfbServer.Bindings = RfbServer.Bindings(),
    val listenerFailed: Boolean = false,
    val appliedPassword: VncPasswordSecret? = null,
    val tlsIdentity: RfbTlsIdentity? = null,
    val viewers: Int = 0,
    val capturePhase: VncCapturePhase = VncCapturePhase.Idle,
    val captureAttempt: StreamingModule.CaptureAttemptId? = null,
    val captureError: Int? = null,
) {
    val endpoints: List<InetSocketAddress> get() = bindings.endpoints

    val canStartCapture: Boolean
        get() = !accessWriting && listenerPhase == VncListenerPhase.Listening &&
                capturePhase == VncCapturePhase.Idle && endpoints.isNotEmpty()

    val editPolicy: VncSettings.EditPolicy
        get() = if (accessReady && capturePhase == VncCapturePhase.Idle) {
            VncSettings.EditPolicy.All
        } else {
            VncSettings.EditPolicy.LiveOnly
        }
}
