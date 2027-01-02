package info.dvkr.screenstream.review

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.play.core.ktx.launchReview
import com.google.android.play.core.ktx.requestReview
import com.google.android.play.core.review.ReviewManagerFactory
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.module.StreamingModule
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.get
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import kotlin.coroutines.cancellation.CancellationException

/** Presentation belongs to the current resumed Activity, independently of process accounting. */
internal fun attachAppReview(activity: ComponentActivity) {
    val eligibility = activity.get<ReviewEligibility>()
    val log: Logger = activity.get { parametersOf(activity) }
    activity.lifecycleScope.launch {
        activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            eligibility.hasPendingReviewWhileIdle.collect { pending ->
                if (pending) eligibility.requestMutex.withLock { requestReview(activity, eligibility, log) }
            }
        }
    }
}

private suspend fun requestReview(activity: ComponentActivity, eligibility: ReviewEligibility, log: Logger) {
    fun canLaunch(): Boolean = !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && eligibility.canLaunchReview()

    // A resumed presenter may have waited for another Activity's request to finish.
    if (!canLaunch()) return

    try {
        val reviewManager = ReviewManagerFactory.create(activity)
        val reviewInfo = reviewManager.requestReview()
        // The Activity or capture state can change while Play prepares the review flow.
        if (!canLaunch()) return

        eligibility.recordReviewRequested()
        reviewManager.launchReview(activity, reviewInfo)
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        eligibility.markReviewRequestPending()
        log.d("AppReview.requestReview", "Error: $failure")
    }
}

/** Process-owned accounting and preferences. Never retains an Activity, launcher, or UI callback. */
@Singleton(createdAtStart = true)
internal class ReviewEligibility(context: Context, private val streamingModuleManager: StreamingModuleManager) : KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    private companion object {
        private const val PREFERENCES_NAME = "play_review_v2.xml"
        private const val LAST_REVIEW_REQUEST_TIME = "LAST_REVIEW_REQUEST_TIME"
        private const val SUCCESSFUL_SESSIONS_COUNT = "SUCCESSFUL_SESSIONS_COUNT"
        private const val TOTAL_USEFUL_STREAMING_MS = "TOTAL_USEFUL_STREAMING_MS"
        private const val PENDING_REVIEW_REQUEST = "PENDING_REVIEW_REQUEST"
    }

    private class Accounting(val preferences: SharedPreferences, var history: ReviewHistory)

    private var accounting: Accounting? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutablePendingReviewWhileIdle = MutableStateFlow(false)
    val hasPendingReviewWhileIdle: StateFlow<Boolean> = mutablePendingReviewWhileIdle.asStateFlow()

    // Other resumed presenters wait cancellably, without requiring a new pending-state emission.
    val requestMutex: Mutex = Mutex()

    init {
        // Track capture immediately. Only finished sessions need to wait for the stored history.
        val tracker = SessionTracker()
        val early = mutableListOf<SuccessfulSession>()
        val observer = streamingModuleManager.state.onEach { state ->
            val session = tracker.observe(state, SystemClock.uptimeMillis(), System.currentTimeMillis())
            if (accounting == null) {
                if (session != null) early.add(session)
            } else {
                // Capture can become idle without completing a successful session.
                updateHistory { if (session == null) it else it.record(session) }
            }
        }.catch { failure ->
            log.e("observe", "Review eligibility observation failed", failure)
        }.launchIn(scope)

        scope.launch {
            try {
                accounting = withContext(Dispatchers.IO) {
                    val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                    val history = ReviewHistory(
                        lastReviewRequestMillis = preferences.getLong(LAST_REVIEW_REQUEST_TIME, 0),
                        successfulSessions = preferences.getInt(SUCCESSFUL_SESSIONS_COUNT, 0),
                        totalUsefulStreamingMs = preferences.getLong(TOTAL_USEFUL_STREAMING_MS, 0),
                        pendingReviewRequest = preferences.getBoolean(PENDING_REVIEW_REQUEST, false),
                    )
                    Accounting(preferences, history)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                observer.cancel()
                log.e("loadHistory", "Review history unavailable", failure)
                return@launch
            }
            // Publish eligibility only after applying all early sessions in order.
            updateHistory {
                val history = early.fold(it, ReviewHistory::record)
                early.clear()
                history
            }
        }
    }

    // These methods and the observer are confined to Main, including across Activity recreation.
    fun canLaunchReview(): Boolean = isCaptureKnownIdle() && accounting?.history?.isRequestDue(System.currentTimeMillis()) == true

    fun recordReviewRequested() {
        updateHistory { it.copy(lastReviewRequestMillis = System.currentTimeMillis(), pendingReviewRequest = false) }
    }

    fun markReviewRequestPending() {
        updateHistory { it.copy(pendingReviewRequest = true) }
    }

    private fun isCaptureKnownIdle(): Boolean {
        val status = (streamingModuleManager.state.value as? StreamingModuleManager.State.Running)?.status ?: return false
        return !status.isStreaming && status.captureAttempt == null && status.error == null
    }

    private inline fun updateHistory(update: (ReviewHistory) -> ReviewHistory) {
        val loaded = accounting ?: return
        val history = update(loaded.history)
        if (history != loaded.history) {
            loaded.history = history
            loaded.preferences.edit {
                putLong(LAST_REVIEW_REQUEST_TIME, history.lastReviewRequestMillis)
                putInt(SUCCESSFUL_SESSIONS_COUNT, history.successfulSessions)
                putLong(TOTAL_USEFUL_STREAMING_MS, history.totalUsefulStreamingMs)
                putBoolean(PENDING_REVIEW_REQUEST, history.pendingReviewRequest)
            }
        }
        mutablePendingReviewWhileIdle.value = history.pendingReviewRequest && isCaptureKnownIdle()
    }
}

private data class ReviewHistory(
    val lastReviewRequestMillis: Long,
    val successfulSessions: Int,
    val totalUsefulStreamingMs: Long,
    val pendingReviewRequest: Boolean,
) {
    private companion object {
        private const val REVIEW_REQUEST_COOLDOWN_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MIN_SUCCESSFUL_SESSIONS_COUNT = 3
        private const val MIN_TOTAL_USEFUL_STREAMING_MS = 20L * 60L * 1000L
    }

    fun record(session: SuccessfulSession): ReviewHistory {
        val count = successfulSessions + 1
        val total = totalUsefulStreamingMs + session.usefulMs
        val eligible = count >= MIN_SUCCESSFUL_SESSIONS_COUNT && total >= MIN_TOTAL_USEFUL_STREAMING_MS &&
                cooldownElapsed(session.finishedAtMillis)
        return copy(
            successfulSessions = count,
            totalUsefulStreamingMs = total,
            pendingReviewRequest = pendingReviewRequest || eligible,
        )
    }

    fun isRequestDue(nowMillis: Long): Boolean = pendingReviewRequest && cooldownElapsed(nowMillis)

    private fun cooldownElapsed(nowMillis: Long): Boolean =
        lastReviewRequestMillis <= 0 || nowMillis - lastReviewRequestMillis >= REVIEW_REQUEST_COOLDOWN_MS
}

private class SuccessfulSession(val usefulMs: Long, val finishedAtMillis: Long)

/**
 * Best-effort accounting from manager snapshots, not a lossless session ledger.
 * Unknown health discards the open useful segment but retains capture identity; recovery therefore
 * cannot split one capture into two successful sessions. Closed useful segments remain credited.
 */
private class SessionTracker {
    private companion object {
        private const val MIN_SUCCESSFUL_SESSION_USEFUL_MS = 60L * 1000L
    }

    private var captureAttempt: StreamingModule.CaptureAttemptId? = null
    private var usefulMs: Long = 0
    private var usefulSegmentStartUptimeMs: Long? = null

    fun observe(state: StreamingModuleManager.State, nowUptimeMs: Long, nowMillis: Long): SuccessfulSession? {
        val finishedUsefulMs = when (state) {
            is StreamingModuleManager.State.Running -> observeRunning(state, nowUptimeMs)
            is StreamingModuleManager.State.Unresponsive -> {
                // lastStatus is not evidence that capture or a consumer is still active.
                usefulSegmentStartUptimeMs = null
                if (captureAttempt?.instanceId != state.instanceId) finishSession() else null
            }

            StreamingModuleManager.State.Opening,
            StreamingModuleManager.State.Closing,
            StreamingModuleManager.State.Closed,
                -> {
                closeUsefulSegment(nowUptimeMs)
                finishSession()
            }

            StreamingModuleManager.State.NoModule,
            is StreamingModuleManager.State.Failed,
                -> {
                // An uncertain closure is not evidence that the open useful interval continued.
                finishSession()
            }
        }
        if (finishedUsefulMs == null || finishedUsefulMs < MIN_SUCCESSFUL_SESSION_USEFUL_MS) return null
        return SuccessfulSession(finishedUsefulMs, nowMillis)
    }

    private fun observeRunning(state: StreamingModuleManager.State.Running, nowUptimeMs: Long): Long? {
        val status = state.status
        val nextAttempt = status.captureAttempt
        if (status.isStreaming && (nextAttempt == null || nextAttempt.instanceId != state.instanceId)) {
            usefulSegmentStartUptimeMs = null
            return null
        }

        val previousAttempt = captureAttempt
        val finishedUsefulMs = if (previousAttempt != null && (!status.isStreaming || nextAttempt != previousAttempt)) {
            val observedStop = !status.isStreaming && state.instanceId == previousAttempt.instanceId &&
                    (nextAttempt == null || nextAttempt == previousAttempt)
            if (observedStop) closeUsefulSegment(nowUptimeMs)
            finishSession()
        } else {
            null
        }

        if (status.isStreaming) {
            captureAttempt = nextAttempt
            if (status.hasConsumer) {
                if (usefulSegmentStartUptimeMs == null) usefulSegmentStartUptimeMs = nowUptimeMs
            } else {
                closeUsefulSegment(nowUptimeMs)
            }
        }
        return finishedUsefulMs
    }

    private fun closeUsefulSegment(nowUptimeMs: Long) {
        val startedAt = usefulSegmentStartUptimeMs ?: return
        usefulMs += (nowUptimeMs - startedAt).coerceAtLeast(0)
        usefulSegmentStartUptimeMs = null
    }

    private fun finishSession(): Long? {
        val finishedUsefulMs = if (captureAttempt != null) usefulMs else null
        captureAttempt = null
        usefulMs = 0
        usefulSegmentStartUptimeMs = null
        return finishedUsefulMs
    }
}
