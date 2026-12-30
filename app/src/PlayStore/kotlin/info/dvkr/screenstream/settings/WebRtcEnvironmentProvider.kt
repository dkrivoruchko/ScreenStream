package info.dvkr.screenstream.settings

import android.content.Context
import info.dvkr.screenstream.R
import info.dvkr.screenstream.webrtc.WebRtcEnvironment
import org.koin.core.annotation.Singleton

@Singleton
internal fun webRtcEnvironment(context: Context): WebRtcEnvironment {
    val projectNumber = requireNotNull(context.getString(R.string.cloud_project_number).toLongOrNull()?.takeIf { it > 0 }) {
        "Invalid Play Integrity project number"
    }
    return WebRtcEnvironment(context, context.getString(R.string.signaling_server), projectNumber)
}
