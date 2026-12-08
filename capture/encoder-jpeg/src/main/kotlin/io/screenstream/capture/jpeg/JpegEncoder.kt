package io.screenstream.capture.jpeg

import android.os.SystemClock
import io.screenstream.capture.encoder.CaptureEncoder
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.JpegWorkers
import io.screenstream.capture.jpeg.internal.encoding.EncodingOwner
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import kotlinx.coroutines.flow.StateFlow

/**
 * JPEG encoder for one capture session. Retain this instance after passing it to the capture engine to register
 * a consumer, update JPEG options, or observe JPEG statistics. The encoder prepares its input and codec resources
 * when capture starts.
 *
 * @param backendMode Backend mode used for the lifetime of the session. Defaults to [JpegBackendMode.Auto].
 * @param initialOptions Initial JPEG settings used until the first accepted change.
 */
public class JpegEncoder(
    private val backendMode: JpegBackendMode = JpegBackendMode.Auto,
    initialOptions: JpegOptions = JpegOptions(),
) : CaptureEncoder {
    private val output = JpegOutput(initialOptions)
    private val attachmentGate = Any()
    private var attached = false

    /**
     * Latest published cumulative JPEG statistics, independent of capture statistics. Updates are conflated.
     *
     * While capture is active, activity can sample changed measurements once at least one second has elapsed
     * since attachment or the previous sample. There is no sampling timer. A successful encode followed by
     * inactivity may first appear in a later activity sample or in the final snapshot. Logical cutoff freezes
     * the measurements and queues that snapshot for publication, which can happen after capture stops.
     */
    public val stats: StateFlow<JpegEncoderStats> get() = output.stats

    /**
     * Registers one consumer, including before capture starts. A compatible cached frame may be the first delivery.
     *
     * Callbacks run one at a time on JPEG workers and may start before this call returns. Successive callbacks
     * can run on different threads. Keep the returned handle to await [JpegFrameRegistration.unregister] before
     * releasing resources the consumer uses.
     *
     * @throws IllegalStateException if a prior registration is still attached or registration admission has closed.
     */
    public fun registerFrameConsumer(consumer: (EncodedJpegFrame) -> Unit): JpegFrameRegistration = output.register(consumer)

    /**
     * Updates the JPEG options selected when a filled input is submitted. You can update the options before
     * attaching to capture. Equal values and changes after admission closes are ignored.
     *
     * A change clears the cached frame and prevents older encodes from committing. Already offered frames keep
     * their original options.
     */
    public fun updateOptions(options: JpegOptions): Unit = output.updateOptions(options)

    public override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession = synchronized(attachmentGate) {
        check(!attached) { "A JPEG encoder belongs to one capture run" }
        val clock = ElapsedRealtimeClock { SystemClock.elapsedRealtimeNanos() }
        val encodingOwner = EncodingOwner(JpegWorkers, clock, output, backendMode = backendMode)
        output.attach(clock, isAdmissionOpen)
        attached = true

        object : EncoderSession {
            override fun onCaptureInputChanged(change: CaptureInputChange) =
                output.captureInputChanged(change)

            override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) =
                encodingOwner.prepare(layout, events::prepared)

            override fun tryBorrow(): EncoderInputResult =
                encodingOwner.tryBorrow()

            override fun requestCutoff() {
                output.cutoff()
                encodingOwner.requestRetirement()
            }

            // Engine can request close without a prior cutoff after a construction failure.
            override fun requestClose() = requestCutoff()
        }
    }
}

/**
 * Immutable settings for JPEG compression.
 *
 * @property quality Hint in `0..100` inclusive as defined by [JpegOptions.Defaults.QUALITY_RANGE]. Defaults to 80.
 * Encoded bytes can vary across devices and backends for the same quality.
 * @throws IllegalArgumentException if [quality] is outside [JpegOptions.Defaults.QUALITY_RANGE].
 */
public class JpegOptions(public val quality: Int = 80) {
    init {
        require(quality in QUALITY_RANGE) { "JPEG quality must be in $QUALITY_RANGE" }
    }

    public override fun equals(other: Any?): Boolean = (other is JpegOptions) && (quality == other.quality)

    public override fun hashCode(): Int = quality.hashCode()

    public override fun toString(): String = "JpegOptions(quality=$quality)"

    public companion object Defaults {
        /** Inclusive range of accepted JPEG quality hints. */
        public val QUALITY_RANGE: IntRange = 0..100
    }
}

/** Controls which JPEG implementations a session may use. */
public enum class JpegBackendMode {
    /**
     * Uses the optional native backend when it is available and supported. The framework backend is selected when
     * `System.loadLibrary` throws exactly `UnsatisfiedLinkError` or a `SecurityException` for the native library, or
     * when the platform lacks native JPEG compression. Sessions sharing the defining class loader share the first
     * classified library-load outcome. After a successful load, a session checks compressor support when it
     * establishes backend health.
     *
     * A safely settled native compressor rejection drops that frame and disables native encoding for the rest of
     * the session. While admission stays open, the engine requests input preparation again before subsequent frames
     * can use the framework backend. That rejection is the sole fallback signal after native encoding is selected.
     * Other native load and capability-probe failures retain their ordinary failure semantics.
     */
    Auto,

    /** Uses the framework JPEG backend and makes no calls to the optional native backend. */
    FrameworkOnly,
}
