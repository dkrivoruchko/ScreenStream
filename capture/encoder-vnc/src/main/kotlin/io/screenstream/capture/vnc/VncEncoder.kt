package io.screenstream.capture.vnc

import io.screenstream.capture.vnc.internal.CaptureSession
import io.screenstream.capture.vnc.internal.OutputBlockPool
import io.screenstream.capture.vnc.internal.ScreenFrame
import io.screenstream.capture.vnc.internal.UpdateEncoder
import io.screenstream.capture.vnc.internal.ViewerSession
import java.util.BitSet

/**
 * Encodes framebuffer updates for authenticated viewers across successive capture runs.
 * Construction starts [maxParallelism] encoding workers. The caller owns network delivery
 * and closes the encoder when the server shuts down.
 *
 * @throws IllegalArgumentException if [maxParallelism] is not positive.
 * @throws ArithmeticException if adding two input slots to [maxParallelism] overflows an `Int`.
 */
public class VncEncoder(maxParallelism: Int, private val logo: VncLogo) : AutoCloseable {
    // One gate orders input publication, viewer reservations, update commits and Stop.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    internal val gate = Object()
    internal val blocks = OutputBlockPool()
    private val viewers = mutableSetOf<ViewerSession>()
    private val scheduledViewers = linkedSetOf<ViewerSession>()
    private val inputCapacity = Math.addExact(maxParallelism, 2)
    private var closed = false
    private var lastPublishedSize: FramebufferSize? = null
    internal var run: CaptureSession? = null
        private set
    internal var screen: ScreenFrame? = null
        private set

    init {
        require(maxParallelism > 0)
        try {
            repeat(maxParallelism) { index ->
                Thread({ encodeUpdates() }, "VncEncoder-${index + 1}").start()
            }
        } catch (cause: Throwable) {
            close()
            throw cause
        }
    }

    /**
     * Creates a single-use sink. Call [CaptureRun.stop] even if the attempt ends before attachment.
     *
     * @throws IllegalStateException if the encoder is closed or the previous run has not been stopped.
     */
    public fun newRun(): CaptureRun = synchronized(gate) {
        check(!closed && run == null)
        CaptureSession(this, inputCapacity).also { run = it }
    }

    /**
     * Opens one authenticated connection. ServerInit uses the last screen size published
     * in the current run. Between runs and before a run's first image, it uses [fallbackSize].
     *
     * Set up the writer's wakeup signal before opening the viewer. When [onReady] receives
     * `null`, wake the writer to poll. Retain a wakeup that races with [Viewer.poll] or
     * delivery can stall.
     *
     * A [CloseReason] means permanent closure. Abort the connection's I/O even if this
     * function has not returned. Closure can overtake a wakeup or arrive during a write.
     * A wakeup can arrive after closure or after the writer has already polled.
     *
     * The callback can run on any thread, including inline during calls to this API.
     * Callbacks can overlap each other and any viewer call. Return promptly. An [Exception] from the
     * callback closes an open viewer with [CloseReason.DeliveryFailed].
     *
     * @throws IllegalStateException if the encoder is closed.
     * @throws IllegalArgumentException if the fallback is needed but fails
     * [FramebufferSize.isSupported].
     */
    public fun openViewer(fallbackSize: FramebufferSize, onReady: (CloseReason?) -> Unit): Viewer = synchronized(gate) {
        check(!closed)
        val size = lastPublishedSize ?: fallbackSize
        require(size.isSupported)
        ViewerSession(this, size, onReady).also {
            viewers.add(it)
            if (viewers.size == 1) blocks.setCaching(enabled = true)
        }
    }

    internal fun stopLocked(session: CaptureSession): List<PendingWrite> {
        if (run !== session) return emptyList()
        run = null
        // The next run can have another size. Until its first image, new viewers use the caller's estimate.
        lastPublishedSize = null
        return viewers.mapNotNull { it.pendingWriteLocked() }
    }

    internal fun hasViewersLocked(): Boolean = viewers.isNotEmpty()

    internal fun publishLocked(frame: ScreenFrame?, changes: BitSet?) {
        val old = screen
        if (old == null && frame == null) return
        screen = frame
        if (frame != null) lastPublishedSize = frame.size
        old?.releaseLocked()
        for (viewer in viewers) viewer.imageChangedLocked(changes)
    }

    internal fun resumeLocked() {
        for (viewer in viewers) viewer.scheduleLocked()
    }

    internal fun enqueueLocked(viewer: ViewerSession) {
        if (!closed && scheduledViewers.add(viewer)) gate.notifyAll()
    }

    internal fun removeLocked(viewer: ViewerSession) {
        scheduledViewers.remove(viewer)
        viewers.remove(viewer)
        if (viewers.isEmpty()) {
            run?.trimIdleLocked()
            blocks.setCaching(enabled = false)
        }
    }

    private fun encodeUpdates() {
        val worker = UpdateEncoder(logo)
        while (true) {
            val viewer = synchronized(gate) {
                while (!closed && scheduledViewers.isEmpty()) gate.wait()
                if (closed) return
                val next = scheduledViewers.first()
                scheduledViewers.remove(next)
                next
            }
            viewer.prepare(worker)
            // A viewer callback can leave this worker interrupted. Isolate the next viewer and gate wait.
            Thread.interrupted()
        }
    }

    /**
     * Stops the active run without returning its pending writes and closes all viewers.
     * Does not wait for workers or claimed writes, stop the Engine session or abort network I/O.
     *
     * If an Engine session exists, call its `requestStop()` first. To let committed updates
     * finish, call [CaptureRun.stop] and wait for the pending writes to finish or expire
     * before closing the encoder.
     */
    public override fun close() {
        val (activeRun, openViewers) = synchronized(gate) {
            if (closed) return
            closed = true
            scheduledViewers.clear()
            gate.notifyAll()
            run to viewers.toList()
        }
        activeRun?.stop()
        openViewers.forEach { it.close() }
    }

    internal fun isOpenLocked(): Boolean = !closed
}
