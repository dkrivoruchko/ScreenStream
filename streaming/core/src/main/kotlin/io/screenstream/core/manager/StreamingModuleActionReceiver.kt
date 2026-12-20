package io.screenstream.core.manager

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import org.koin.mp.KoinPlatform
import kotlin.uuid.Uuid

/**
 * This non-exported receiver routes notification actions to [StreamingModuleManager]. Exit applies to the
 * app at delivery and is ignored if it carries a data URI.
 *
 * Stop targets one capture attempt. Recovery targets one error episode of a module instance. Their data URIs
 * keep [PendingIntent] identities distinct across targets. The receiver ignores either action unless its
 * target URI is canonical.
 */
public class StreamingModuleActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            ACTION_EXIT -> if (intent.data == null) manager().exit()

            ACTION_STOP_STREAM -> {
                val (instanceId, attemptUuid) = intent.decodeTarget(STOP_AUTHORITY) ?: return
                val attempt = StreamingModule.CaptureAttemptId(instanceId, attemptUuid)
                manager().requestStreamStop(attempt, fromNotification = true)
            }

            ACTION_RECOVER -> {
                val (instanceId, errorToken) = intent.decodeTarget(RECOVERY_AUTHORITY) ?: return
                manager().requestRecovery(instanceId, errorToken)
            }
        }
    }

    private fun manager(): StreamingModuleManager = KoinPlatform.getKoin().get()

    public companion object {
        private const val ACTION_STOP_STREAM: String = "io.screenstream.action.STOP_CAPTURE"
        private const val ACTION_EXIT: String = "io.screenstream.action.EXIT"
        private const val ACTION_RECOVER: String = "io.screenstream.action.RECOVER_MODULE"
        private const val SCHEME: String = "screenstream"
        private const val STOP_AUTHORITY: String = "capture-stop"
        private const val RECOVERY_AUTHORITY: String = "module-recovery"

        /**
         * Creates an immutable app-wide Exit without a data URI. A delayed delivery can close a replacement module.
         */
        public fun exitAction(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, StreamingModuleActionReceiver::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_IMMUTABLE,
        )

        /**
         * Creates an immutable Stop request for [attempt]. The manager forwards it with
         * `fromNotification = true` when eligible. The controller validates the attempt.
         */
        public fun stopAction(context: Context, attempt: StreamingModule.CaptureAttemptId): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, StreamingModuleActionReceiver::class.java)
                .setAction(ACTION_STOP_STREAM)
                .setData(attempt.instanceId.targetUri(STOP_AUTHORITY, attempt.uuid)),
            PendingIntent.FLAG_IMMUTABLE,
        )

        /**
         * Creates an immutable request for in-place recovery of [instanceId]'s error episode identified by
         * [errorToken]. A controller that supports recovery validates the token.
         */
        public fun recoveryAction(context: Context, instanceId: StreamingModule.InstanceId, errorToken: Uuid): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, StreamingModuleActionReceiver::class.java)
                .setAction(ACTION_RECOVER)
                .setData(instanceId.targetUri(RECOVERY_AUTHORITY, errorToken)),
            PendingIntent.FLAG_IMMUTABLE,
        )

        private fun Intent.decodeTarget(expectedAuthority: String): Pair<StreamingModule.InstanceId, Uuid>? {
            val uri = data ?: return null
            if (uri.scheme != SCHEME || uri.authority != expectedAuthority || uri.pathSegments.size != 3 ||
                uri.query != null || uri.fragment != null
            ) return null
            val (moduleId, instanceUuidText, tokenText) = uri.pathSegments
            if (moduleId.isBlank()) return null
            val instanceUuid = Uuid.parseOrNull(instanceUuidText) ?: return null
            val token = Uuid.parseOrNull(tokenText) ?: return null
            val instanceId = StreamingModule.InstanceId(StreamingModule.Id(moduleId), instanceUuid)
            if (instanceId.targetUri(expectedAuthority, token) != uri) return null
            return instanceId to token
        }

        private fun StreamingModule.InstanceId.targetUri(authority: String, token: Uuid): Uri = Uri.Builder()
            .scheme(SCHEME)
            .authority(authority)
            .appendPath(moduleId.value)
            .appendPath(uuid.toString())
            .appendPath(token.toString())
            .build()
    }
}
