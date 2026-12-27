package io.screenstream.mjpeg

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
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.util.concurrent.atomic.AtomicBoolean

/** One capture's observations; never owns admission, media, or cleanup. */
internal class MjpegSessionAnalytics(
    private val factory: StreamingSessionAnalyticsFactory,
    private val attemptId: StreamingModule.CaptureAttemptId,
) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    private class StopSnapshot(val reason: MjpegCaptureSession.StopReason, val activeConsumers: Int)

    private val gate = Any()
    private val warned = AtomicBoolean()
    private var handle: StreamingSessionAnalytics? = null
    private var stopSnapshot: StopSnapshot? = null

    /** Called at most once per attempt. Returns the original consent result or rethrows the original failure. */
    suspend fun requestConsent(
        access: ScreenCaptureAccess,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        observe {
            val key = SessionKey(attemptId.instanceId.moduleId.value, attemptId.instanceId.uuid, attemptId.uuid)
            handle = factory.beginConsent(key, StreamMode.MJPEG, EntryPoint.BUTTON)
        }
        try {
            val result = access.requestConsent(attemptId, attemptJob) { observeForeground(prepareForeground) }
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
        } catch (cause: Throwable) {
            observe {
                if (cause is CancellationException) {
                    handle?.startAborted()
                } else {
                    handle?.startFailed(StartFailGroup.UNKNOWN)
                }
            }
            throw cause
        } finally {
            observe { handle?.consentCallFinished() }
        }
    }

    private fun observeForeground(call: () -> Boolean): Boolean {
        return try {
            val accepted = call()
            if (!accepted) observe { handle?.startAborted() }
            accepted
        } catch (cause: Throwable) {
            observe {
                if (cause is CancellationException) {
                    handle?.startAborted()
                } else {
                    handle?.foregroundFailed(foregroundFailureGroup(cause))
                }
            }
            throw cause
        }
    }

    fun finishStartupIfPending(failure: MjpegCaptureSession.State.Failure?) = observe {
        if (failure == null) {
            handle?.startAborted()
        } else {
            val group = when {
                failure.cause is ConsentLaunchException -> StartFailGroup.UNKNOWN
                failure.stage == "Startup.foreground" -> foregroundFailureGroup(failure.cause)
                failure.stage == "Startup.projection" && failure.cause is SecurityException -> StartFailGroup.BLOCKED
                failure.stage == "Startup.projection" || failure.stage.startsWith("Engine.") -> StartFailGroup.FATAL
                else -> StartFailGroup.UNKNOWN
            }
            handle?.startFailed(group)
        }
    }

    /** Called under the session gate, before HTTP sees its first terminal capture transition. */
    fun stopAccepted(reason: MjpegCaptureSession.StopReason, atElapsedRealtimeMs: Long, activeConsumers: () -> Int) = observe {
        if (stopSnapshot != null) return@observe
        val snapshot = StopSnapshot(reason, activeConsumers())
        stopSnapshot = snapshot
        handle?.consumersChanged(snapshot.activeConsumers, atElapsedRealtimeMs)
    }

    fun started(activeConsumers: () -> Int, atElapsedRealtimeMs: Long) = observe {
        handle?.started(activeConsumers(), atElapsedRealtimeMs)
    }

    fun observeConsumers(infoProvider: () -> StateFlow<HttpDelivery.Info>, scope: CoroutineScope) {
        flow { emitAll(infoProvider()) }
            .map { it.countActiveConsumers() }
            .distinctUntilChanged()
            .onEach { count -> consumersChanged(count, SystemClock.elapsedRealtime()) }
            .catch { cause -> warnOnce(cause) }
            .launchIn(scope)
    }

    private fun consumersChanged(activeConsumers: Int, atElapsedRealtimeMs: Long) = observe {
        if (stopSnapshot == null) handle?.consumersChanged(activeConsumers, atElapsedRealtimeMs)
    }

    /**
     * Reports the end of the media stop attempt, even on failure, using the consumer count recorded
     * at the first Stop. Subscription and foreground cleanup can still be pending.
     */
    fun mediaStopAttemptFinished(atElapsedRealtimeMs: Long) = observe {
        val snapshot = stopSnapshot
        val rawReason = when (snapshot?.reason) {
            MjpegCaptureSession.StopReason.User -> "user"
            MjpegCaptureSession.StopReason.System, MjpegCaptureSession.StopReason.Shutdown -> "system"
            MjpegCaptureSession.StopReason.Error -> "error"
            null -> null
        }
        handle?.ended(rawReason, snapshot?.activeConsumers ?: 0, atElapsedRealtimeMs)
    }

    private fun foregroundFailureGroup(cause: Throwable): StartFailGroup = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && cause is ForegroundServiceTypeException -> StartFailGroup.FATAL
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cause is ServiceStartNotAllowedException -> StartFailGroup.BLOCKED
        else -> StartFailGroup.FATAL
    }

    private inline fun observe(action: () -> Unit) {
        try {
            synchronized(gate, action)
        } catch (cause: Throwable) {
            warnOnce(cause)
        }
    }

    private fun warnOnce(cause: Throwable) {
        if (cause !is CancellationException && cause !is OutOfMemoryError && warned.compareAndSet(false, true)) {
            log.w("MjpegSessionAnalytics", "MJPEG analytics observation failed: type=${cause.javaClass.name}")
        }
    }
}

internal fun HttpDelivery.Info.countActiveConsumers(): Int = clients.count { it.state == HttpDelivery.ClientInfo.State.Active }
