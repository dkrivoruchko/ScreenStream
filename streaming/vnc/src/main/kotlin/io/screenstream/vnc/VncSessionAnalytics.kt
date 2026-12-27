package io.screenstream.vnc

import android.app.ForegroundServiceTypeException
import android.app.ServiceStartNotAllowedException
import android.os.Build
import android.os.SystemClock
import io.screenstream.analytics.EntryPoint
import io.screenstream.analytics.SessionKey
import io.screenstream.analytics.StartFailGroup
import io.screenstream.analytics.StreamMode
import io.screenstream.analytics.StreamingSessionAnalytics
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.server.VncServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/** A viewer can stay connected across attempts. Only observe membership during this capture. */
internal class VncSessionAnalytics(
    private val id: StreamingModule.CaptureAttemptId,
    private val server: VncServer,
) : KoinComponent {
    private class Stop(val reason: String, val viewers: Int)

    private val gate = Any()
    private var handle: StreamingSessionAnalytics? = null
    private var stop: Stop? = null

    suspend fun requestConsent(
        access: ScreenCaptureAccess,
        owner: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        observe {
            val key = SessionKey(id.instanceId.moduleId.value, id.instanceId.uuid, id.uuid)
            handle = get<StreamingSessionAnalyticsFactory>().beginConsent(key, StreamMode.VNC, EntryPoint.BUTTON)
        }
        try {
            val result = access.requestConsent(id, owner) { observeForeground(prepareForeground) }
            if (result is ScreenCaptureAccess.ConsentResult.NotGranted) {
                observe {
                    when (result.reason) {
                        ScreenCaptureAccess.NoGrantReason.Declined -> handle?.startFailed(StartFailGroup.PERMISSION_DENIED)
                        ScreenCaptureAccess.NoGrantReason.Busy -> handle?.startFailed(StartFailGroup.BUSY)
                        ScreenCaptureAccess.NoGrantReason.ForegroundRejected,
                        ScreenCaptureAccess.NoGrantReason.EducationDeclined,
                        ScreenCaptureAccess.NoGrantReason.HostUnavailable,
                            -> handle?.startAborted()
                    }
                }
            }
            return result
        } catch (error: Throwable) {
            observe {
                if (error is CancellationException) handle?.startAborted() else handle?.startFailed(StartFailGroup.UNKNOWN)
            }
            throw error
        } finally {
            observe { handle?.consentCallFinished() }
        }
    }

    private fun observeForeground(prepare: () -> Boolean): Boolean = try {
        prepare().also { accepted -> if (!accepted) observe { handle?.startAborted() } }
    } catch (error: Throwable) {
        observe {
            when {
                error is CancellationException -> handle?.startAborted()
                Build.VERSION.SDK_INT >= 34 && error is ForegroundServiceTypeException -> handle?.foregroundFailed(StartFailGroup.FATAL)
                Build.VERSION.SDK_INT >= 31 && error is ServiceStartNotAllowedException -> handle?.foregroundFailed(StartFailGroup.BLOCKED)
                else -> handle?.foregroundFailed(StartFailGroup.FATAL)
            }
        }
        throw error
    }

    fun projectionBlocked() = observe { handle?.startFailed(StartFailGroup.BLOCKED) }

    fun started(scope: CoroutineScope) = observe {
        val session = handle ?: return@observe
        session.started(server.snapshot.value.viewers.size, SystemClock.elapsedRealtime())
        server.snapshot.map { it.viewers.size }.distinctUntilChanged()
            .onEach { count ->
                observe {
                    if (stop == null) session.consumersChanged(count, SystemClock.elapsedRealtime())
                }
            }
            .catch { /* Losing the observer must not cancel the capture. */ }
            .launchIn(scope)
    }

    // Called under the attempt gate before the encoder returns to standby.
    fun stopAccepted(byUser: Boolean, failed: Boolean, atElapsedRealtimeMs: Long) = observe {
        if (handle == null || stop != null) return@observe
        val reason = when {
            byUser -> "user"
            failed -> "error"
            else -> "system"
        }
        val viewers = server.snapshot.value.viewers.size
        stop = Stop(reason, viewers)
        handle?.consumersChanged(viewers, atElapsedRealtimeMs)
    }

    fun mediaStopAttemptFinished(failed: Boolean) = observe {
        val snapshot = stop
        when {
            snapshot != null -> handle?.ended(snapshot.reason, snapshot.viewers, SystemClock.elapsedRealtime())
            failed -> handle?.startFailed(StartFailGroup.FATAL)
            else -> handle?.startAborted()
        }
    }

    private inline fun observe(action: () -> Unit) {
        try {
            synchronized(gate, action)
        } catch (_: Throwable) {
            // Only analytics calls are isolated. Consent and foreground failures propagate unchanged.
        }
    }
}
