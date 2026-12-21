package io.screenstream.capture.vnc.internal

import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.vnc.FramebufferSize
import java.nio.ByteBuffer
import java.util.BitSet

/** Publication transfers the candidate's reference to the current screen. Comparison takes its own baseline reference. */
internal class ScreenFrame(
    val owner: CaptureSession,
    val pixels: ByteBuffer,
    val size: FramebufferSize,
    val revision: CaptureRevision,
    val readGrantTimeNs: Long,
    val continuity: Any,
) {
    private var references = 1
    private var changes: BitSet? = null
    var compared = false
        private set

    // Only the input worker compares. A compatible pause can park the result before publication.
    fun compareOnce(baseline: ScreenFrame?) {
        if (compared) return
        changes = baseline?.let { PixelRegion.compare(size, it.pixels, pixels) }
        compared = true
    }

    fun takeChangesLocked(): BitSet? = changes.also { changes = null }

    fun retainLocked(): ScreenFrame {
        references++
        return this
    }

    fun releaseLocked() {
        if (--references == 0) owner.recycleLocked(pixels)
    }

    fun usableLocked(): Boolean = owner.usableLocked(this)
}
