package info.dvkr.screenstream.webrtc

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Supply the HTTPS signaling server URL without a trailing slash and the positive Play Integrity
 * project number for the same environment. The app provides this environment when WebRTC starts.
 *
 * @throws IllegalArgumentException if the signaling URL is invalid, is not HTTPS or yields an invalid nonce URL.
 */
public class WebRtcEnvironment(
    context: Context,
    internal val signalingServerUrl: String,
    internal val cloudProjectNumber: Long,
) {
    internal val packageName: String = context.applicationContext.packageName
    internal val noncePath: String = "/app/nonce"
    internal val socketPath: String = "/app/socket"
    internal val signalingServerHost: String = requireNotNull(signalingServerUrl.toHttpUrlOrNull()?.takeIf { it.isHttps }) {
        "Invalid HTTPS signaling server URL"
    }.host
    internal val signalingServerNonceUrl: HttpUrl = requireNotNull((signalingServerUrl + noncePath).toHttpUrlOrNull())
}
