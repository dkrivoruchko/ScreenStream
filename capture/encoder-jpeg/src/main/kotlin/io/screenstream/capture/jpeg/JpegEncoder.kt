package io.screenstream.capture.jpeg

import io.screenstream.capture.jpeg.internal.JpegEncoderState
import io.screenstream.capture.jpeg.internal.JpegSession
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSink

/**
 * Encodes RGBA frames as JPEGs for one capture run. Pass a fresh encoder to the engine as its
 * [RgbaSink]. The engine sets the capture pace. Encoding continues without a subscriber.
 *
 * [consumeFrames] delivers complete JPEGs from a cache that holds only the latest publication.
 * A failed encode leaves the previous JPEG available while it remains compatible and the run
 * accepts work. A terminal failure can end the run and clear the cache.
 *
 * You can call [tryUpdateQuality] and [snapshotStats] from any thread, including inside a frame
 * callback. Check the capture session for capture failures. [consumeFrames] can return normally
 * when capture fails. A failed encode can increment [JpegStats.encodingFailureCount] while
 * capture continues.
 *
 * The encoder prepares two full-size direct RGBA buffers. Framework compression also keeps
 * a full-size bitmap and can require a scratch row for a padded bitmap.
 * Failure to allocate the direct buffers, bitmap or scratch row can end capture with
 * [io.screenstream.capture.ScreenCaptureProblem.ResourceExhausted].
 *
 * Each JPEG must fit in [Int.MAX_VALUE] bytes. The managed output pool grows on demand and can
 * retain peak capacity for three JPEGs, one being encoded, one cached and one still in use by
 * a callback. Native compression temporarily holds a complete JPEG in native memory before
 * copying it into the pool. Recovery from JVM memory exhaustion is not guaranteed.
 *
 * @param quality Initial JPEG quality hint in `0..100`. Defaults to 80.
 * @param backendMode Compression policy for the run. Defaults to [JpegBackendMode.Auto].
 * @throws IllegalArgumentException if [quality] is outside `0..100`.
 */
public class JpegEncoder(
    quality: Int = 80,
    backendMode: JpegBackendMode = JpegBackendMode.Auto,
) : RgbaSink {
    private val state = JpegEncoderState(quality, backendMode)

    /**
     * The engine calls this once to obtain an idle session and requests input buffers later.
     * [isAdmissionOpen] reports whether the run still accepts new work, even during a pause.
     *
     * @throws IllegalStateException if already attached, even if the previous run has ended.
     */
    public override fun attach(isAdmissionOpen: () -> Boolean): RgbaSession {
        // A competing attach can lose the race. Keep the session free of resources until preparation.
        val session = JpegSession(state)
        state.attach(session, isAdmissionOpen)
        return session
    }

    /**
     * Sets the JPEG quality hint before attachment or while the run accepts work. Repeating the
     * current value succeeds without requesting another encode. A change clears the cache and
     * requests another encode if compatible pixels remain available.
     *
     * Rapid changes can coalesce. When choosing what to encode next, the encoder prefers fresh,
     * compatible input over retained pixels. Accepting a change does not guarantee delivery.
     *
     * @return `true` if the hint was accepted, `false` if the run has stopped accepting work.
     * @throws IllegalArgumentException if [quality] is outside `0..100`, even after the run ends.
     */
    public fun tryUpdateQuality(quality: Int): Boolean = state.tryUpdateQuality(quality)

    /**
     * Subscribes to JPEGs until the run stops accepting work, the caller cancels or [onFrame]
     * throws. Only one subscription can be active, even before attachment. If the run has stopped
     * accepting work and no subscription is active, this call returns without starting a thread.
     *
     * If setup ends without attaching this encoder, ensure the consuming coroutine is cancelled.
     * Otherwise this call and its delivery thread can wait indefinitely. If session creation fails
     * after attachment, the engine closes the encoder.
     *
     * Each subscription runs [onFrame] on a dedicated thread, one frame at a time. Use
     * [JpegFrame.copyTo] before returning to keep the bytes. A slow callback delays later
     * deliveries and holds its JPEG while encoding continues.
     *
     * Each delivery selects the latest compatible JPEG in the cache. The first callback can
     * replay a cached JPEG. Later callbacks receive only newer publications and may skip frames.
     * A new JPEG can contain the same pixels. A frame rate change alone need not invalidate a
     * cached JPEG. If a pause alone prevents publication of a successful encode, the encoder can
     * re-encode those pixels once at the same quality when compatible capture resumes. Fresh input
     * takes priority. With an empty cache and a static image, the subscription can wait indefinitely.
     * While capture is paused, the encoder cannot select a JPEG for delivery, even for replay.
     *
     * Once selected, a frame can reach [onFrame] during a pause, after cancellation, after a quality
     * change or after the run stops accepting work. A newer JPEG cannot replace that selection.
     * Capture can stop before the callback returns. This call waits for the callback even on cancellation.
     * Keep callback resources alive until this call finishes.
     *
     * Never wait for the consuming coroutine inside [onFrame]. To confirm completion after
     * cancellation, join it from outside the callback. To replace an active subscription,
     * cancel and join the consuming coroutine first.
     *
     * Thread startup and callback failures propagate to the caller without stopping the encoder.
     * Cancellation can take precedence over a callback failure.
     * If a callback failure other than CancellationException escapes a child coroutine, it can
     * cancel the parent running capture.
     *
     * @throws IllegalStateException if a subscription is still active, including a nested call.
     * @throws kotlinx.coroutines.CancellationException if cancelled while waiting for delivery to end.
     */
    public suspend fun consumeFrames(onFrame: (JpegFrame) -> Unit): Unit = state.consumeFrames(onFrame)

    /** Returns a consistent [JpegStats] snapshot. Work already in progress can affect later snapshots. */
    public fun snapshotStats(): JpegStats = state.snapshotStats()
}

/** Controls how [JpegEncoder] selects a compressor for a capture run. */
public enum class JpegBackendMode {
    /**
     * Checks for native compression on the first encode. Encoders share the cached library load
     * result. If the library loads, each run checks for a platform compressor. The platform compressor
     * requires API 30 or later. The encoder uses the Android framework if either is unavailable.
     * Only an exact [UnsatisfiedLinkError] or a [SecurityException] during loading counts as
     * library unavailability. Other load or probe failures prevent fallback and can end the run.
     *
     * If the native compressor reports a recoverable rejection and cleanup succeeds, the rest of the
     * run uses the framework. The encoder retries that frame once if capture is active, the pixels
     * remain usable and no quality change has been accepted since work selection. If a pause prevents
     * this retry, resumption alone does not restart it. A platform compressor allocation error can
     * qualify as a rejection. Failures storing or transferring JPEG output, exceptions propagated
     * through JNI and buffer ownership errors never qualify.
     *
     * Running out of JPEG output storage fails that encode without disabling native compression.
     * Other nonrecoverable native failures can end the run.
     */
    Auto,

    /** Uses the Android framework throughout the run without loading or calling the native library. */
    FrameworkOnly,
}
