package io.screenstream.capture.vnc

import io.screenstream.capture.encoder.CaptureEncoder
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.vnc.internal.capture.CaptureInputOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/**
 * Provides input storage and frame availability for one Capture Engine run. Use a fresh instance for every run.
 *
 * @param executor Runs preparation and frame publication off the submitting call stack. It must throw
 * [java.util.concurrent.RejectedExecutionException] if it cannot accept a task.
 * @param allocate Returns a fresh, writable direct buffer of exactly the requested capacity. The encoder takes
 * exclusive ownership of the backing storage.
 */
public class VncCaptureEncoder(
    executor: Executor = Dispatchers.Default.asExecutor(),
    allocate: (Int) -> ByteBuffer = ByteBuffer::allocateDirect,
) : CaptureEncoder {
    private val inputOwner = CaptureInputOwner(executor, allocate)

    /**
     * Attaches this encoder to a Capture Engine session. A second attachment throws [IllegalStateException],
     * including after the first run has ended.
     */
    public override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession = inputOwner.attach(isAdmissionOpen)

    /**
     * Conflated frame information, initially null. Publication can lag a capture change or cutoff.
     * Pass the exact instance and this encoder to [VncEncodingSession.encode] to read its pixels while current.
     */
    public val latestFrameInfo: StateFlow<VncFrameInfo?> get() = inputOwner.latestFrameInfo

    @JvmSynthetic
    internal fun <T> withCurrentFramePixels(expectedFrame: VncFrameInfo, readPixels: (ByteBuffer) -> T): T? =
        inputOwner.withCurrentFramePixels(expectedFrame, readPixels)
}
