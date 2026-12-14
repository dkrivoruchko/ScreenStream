package io.screenstream.capture.jpeg.internal

import android.os.SystemClock
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegFrame
import io.screenstream.capture.jpeg.JpegStats
import io.screenstream.capture.jpeg.internal.storage.JpegBlockPool
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A subscription can precede attachment and an encode can finish after cutoff. Hold [gate] for
 * all `Locked` calls so admission, input, quality, delivery and counters change consistently.
 * Allocate buffers, compress pixels, notify the engine and invoke subscribers outside the lock.
 */
internal class JpegEncoderState(initialQuality: Int, internal val backendMode: JpegBackendMode) {
    // Compare generations by identity. Returning to quality 80 must not revive work from an earlier 80.
    internal class QualityGeneration(val value: Int) {
        init {
            require(value in 0..100) { "JPEG quality must be in 0..100" }
        }
    }

    internal var qualityGeneration = QualityGeneration(initialQuality)
        private set

    // The worker and delivery thread wait for different conditions on this monitor.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    internal val gate = Object()
    private var engineAdmissionCheck: (() -> Boolean)? = null
    private var attachedSession: JpegSession? = null
    private var admissionClosed = false
    private var cachedJpeg: EncodedJpeg? = null
    private var borrowedBlocks: JpegBlocks? = null
    private var subscription: JpegSubscription? = null

    private var encodedFrames = 0L
    private var encodingFailures = 0L
    private var staleFrames = 0L
    private var deliveredFrames = 0L
    private var callbackFailures = 0L
    private var publishedFrames = 0L
    private var meanEncodingDurationNs = 0.0
    private var lastJpegByteCount = 0

    private var attachedAtNs = -1L
    private var latestWindowIndex = 0L
    private var latestWindowFrames = 0L
    private var previousWindowFrames = 0L

    internal fun attach(session: JpegSession, isAdmissionOpen: () -> Boolean) {
        synchronized(gate) {
            check(!admissionClosed && engineAdmissionCheck == null) { "A JPEG encoder belongs to one capture run" }
            attachedAtNs = SystemClock.elapsedRealtimeNanos()
            attachedSession = session
            engineAdmissionCheck = isAdmissionOpen
            gate.notifyAll()
        }
    }

    // Before attachment we accept subscriptions and quality updates. The engine can close admission before cutoff.
    internal fun isAdmissionOpenLocked(): Boolean = !admissionClosed && engineAdmissionCheck?.invoke() != false

    internal fun closeAdmissionLocked(): Boolean {
        if (admissionClosed) return false
        admissionClosed = true
        engineAdmissionCheck = null
        attachedSession = null
        cachedJpeg = null
        gate.notifyAll()
        return true
    }

    internal fun tryUpdateQuality(quality: Int): Boolean {
        val newGeneration = QualityGeneration(quality)
        synchronized(gate) {
            if (!isAdmissionOpenLocked()) return false
            if (qualityGeneration.value != quality) {
                qualityGeneration = newGeneration
                invalidateCachedJpegLocked()
                gate.notifyAll()
            }
            return true
        }
    }

    internal fun invalidateCachedJpegLocked() {
        val previousJpeg = cachedJpeg ?: return
        cachedJpeg = null
        if (!previousJpeg.wasClaimedForDelivery) recordStaleFrameLocked()
    }

    internal fun acquireOutputBlocks(pool: JpegBlockPool): JpegBlocks? {
        val cachedBlocks: JpegBlocks?
        val pinnedBlocks: JpegBlocks?
        synchronized(gate) {
            cachedBlocks = cachedJpeg?.blocks
            pinnedBlocks = borrowedBlocks
        }
        // Only the worker publishes. Until it does, a new claim can pin only the cached blocks
        // already excluded here, so the pool can choose and allocate outside the lock.
        return pool.acquireForWrite(cachedBlocks, pinnedBlocks)
    }

    /** A complete encode counts even if publication fails. The worker must discard unpublished blocks. */
    internal fun recordEncodeAndTryPublishLocked(
        session: JpegSession,
        jpeg: EncodedJpeg,
        startedAtNs: Long,
        completedAtNs: Long,
    ): Boolean {
        val canPublish = qualityGeneration === jpeg.qualityGeneration && session.canUseImageLocked(jpeg.metadata)
        if (canPublish) {
            jpeg.blocks.markReady()
            cachedJpeg = jpeg
            if (publishedFrames < Long.MAX_VALUE) publishedFrames++
            gate.notifyAll()
        } else if (qualityGeneration !== jpeg.qualityGeneration || session.isImageStaleForStatsLocked(jpeg.metadata)) {
            recordStaleFrameLocked()
        }
        recordEncodingSuccessLocked(jpeg.byteCount, startedAtNs, completedAtNs)
        return canPublish
    }

    internal suspend fun consumeFrames(onFrame: (JpegFrame) -> Unit) {
        val newSubscription = JpegSubscription(currentCoroutineContext()[Job], onFrame)
        synchronized(gate) {
            check(subscription == null) { "Only one JPEG subscription may be active" }
            if (!isAdmissionOpenLocked()) return
            subscription = newSubscription
        }
        var deliveryThreadStarted = false
        try {
            Thread({ runDelivery(newSubscription) }, "ScreenCaptureJpegDelivery").start()
            deliveryThreadStarted = true
            newSubscription.completion.await()?.let { throw it }
        } finally {
            if (deliveryThreadStarted && !newSubscription.completion.isCompleted) {
                synchronized(gate) {
                    newSubscription.closeRequested = true
                    gate.notifyAll()
                }
                // Cancellation can win the first await after a claim. Keep the subscription occupied
                // until delivery finishes and releases the blocks.
                withContext(NonCancellable) { newSubscription.completion.await() }
            }
            synchronized(gate) { subscription = null }
        }
    }

    private fun runDelivery(activeSubscription: JpegSubscription) {
        val failure = try {
            deliverFrames(activeSubscription)
            null
        } catch (cause: Throwable) {
            cause
        }
        // Complete outside the lock because the caller can resume on this thread.
        activeSubscription.completion.complete(failure)
    }

    private fun deliverFrames(activeSubscription: JpegSubscription) {
        var lastClaimedJpeg: EncodedJpeg? = null
        while (true) {
            val jpeg = awaitAndClaimJpeg(activeSubscription, lastClaimedJpeg) ?: return
            // Replace the previous reference before a slow callback can keep both JPEGs alive.
            lastClaimedJpeg = jpeg
            var deliveredNormally = false
            try {
                JpegFrame.deliver(jpeg, activeSubscription.onFrame)
                deliveredNormally = true
            } finally {
                synchronized(gate) {
                    borrowedBlocks = null
                    if (deliveredNormally) recordDeliveredFrameLocked() else recordCallbackFailureLocked()
                }
            }
        }
    }

    private fun awaitAndClaimJpeg(activeSubscription: JpegSubscription, lastClaimedJpeg: EncodedJpeg?): EncodedJpeg? {
        synchronized(gate) {
            while (!activeSubscription.closeRequested && isAdmissionOpenLocked()) {
                val jpeg = cachedJpeg
                if (jpeg != null && jpeg !== lastClaimedJpeg && qualityGeneration === jpeg.qualityGeneration &&
                    attachedSession?.canUseImageLocked(jpeg.metadata) == true && activeSubscription.job?.isActive != false
                ) {
                    // Claim and pin together. Cache eviction can race with entry into the callback.
                    jpeg.wasClaimedForDelivery = true
                    borrowedBlocks = jpeg.blocks
                    return jpeg
                }
                try {
                    gate.wait()
                } catch (_: InterruptedException) {
                    // A callback may have interrupted its own thread. Recheck the conditions on wakeup.
                }
            }
            return null
        }
    }

    private fun recordEncodingSuccessLocked(byteCount: Int, startedAtNs: Long, completedAtNs: Long) {
        lastJpegByteCount = byteCount
        if (encodedFrames < Long.MAX_VALUE) {
            encodedFrames++
            // Updating the mean directly avoids overflow in a running total of nanoseconds.
            val durationNs = completedAtNs - startedAtNs
            meanEncodingDurationNs += (durationNs - meanEncodingDurationNs) / encodedFrames
        }

        // A snapshot can cross a window boundary before the worker acquires the lock. Use the
        // completion timestamp here and let snapshots read the windows without advancing them.
        val windowIndex = (completedAtNs - attachedAtNs) / NANOS_PER_SECOND
        if (windowIndex != latestWindowIndex) {
            previousWindowFrames = if (windowIndex - latestWindowIndex == 1L) latestWindowFrames else 0L
            latestWindowIndex = windowIndex
            latestWindowFrames = 0L
        }
        if (latestWindowFrames < Long.MAX_VALUE) latestWindowFrames++
    }

    private fun lastFullWindowFrameCountLocked(): Long {
        if (attachedAtNs < 0L) return -1L
        val elapsedNs = SystemClock.elapsedRealtimeNanos() - attachedAtNs
        val lastFullWindowIndex = elapsedNs / NANOS_PER_SECOND - 1L
        return when {
            lastFullWindowIndex < 0L -> -1L
            lastFullWindowIndex == latestWindowIndex -> latestWindowFrames
            lastFullWindowIndex == latestWindowIndex - 1L -> previousWindowFrames
            else -> 0L
        }
    }

    internal fun recordEncodingFailureLocked() {
        if (encodingFailures < Long.MAX_VALUE) encodingFailures++
    }

    private fun recordStaleFrameLocked() {
        if (staleFrames < Long.MAX_VALUE) staleFrames++
    }

    private fun recordDeliveredFrameLocked() {
        if (deliveredFrames < Long.MAX_VALUE) deliveredFrames++
    }

    private fun recordCallbackFailureLocked() {
        if (callbackFailures < Long.MAX_VALUE) callbackFailures++
    }

    internal fun snapshotStats(): JpegStats {
        val encodedFrameCount: Long
        val encodingFailureCount: Long
        val staleFrameCount: Long
        val deliveredFrameCount: Long
        val callbackFailureCount: Long
        val publishedFrameCount: Long
        val lastFullWindowFrameCount: Long
        val averageDurationNs: Double
        val lastEncodedByteCount: Int
        synchronized(gate) {
            encodedFrameCount = encodedFrames
            encodingFailureCount = encodingFailures
            staleFrameCount = staleFrames
            deliveredFrameCount = deliveredFrames
            callbackFailureCount = callbackFailures
            publishedFrameCount = publishedFrames
            lastFullWindowFrameCount = lastFullWindowFrameCountLocked()
            averageDurationNs = meanEncodingDurationNs
            lastEncodedByteCount = lastJpegByteCount
        }
        return JpegStats(
            encodedFrameCount = encodedFrameCount,
            encodingFailureCount = encodingFailureCount,
            staleFrameCount = staleFrameCount,
            deliveredFrameCount = deliveredFrameCount,
            callbackFailureCount = callbackFailureCount,
            publishedFrameCount = publishedFrameCount,
            encodedFps = if (lastFullWindowFrameCount < 0L) null else lastFullWindowFrameCount.toDouble(),
            averageEncodingDuration = if (encodedFrameCount == 0L) null else averageDurationNs.nanoseconds,
            lastEncodedByteCount = if (encodedFrameCount == 0L) null else lastEncodedByteCount,
        )
    }

    private companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L
    }
}

private class JpegSubscription(val job: Job?, val onFrame: (JpegFrame) -> Unit) {
    val completion = CompletableDeferred<Throwable?>()
    var closeRequested = false
}
