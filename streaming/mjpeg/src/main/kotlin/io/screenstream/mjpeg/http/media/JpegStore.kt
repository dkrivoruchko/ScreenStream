package io.screenstream.mjpeg.http.media

import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Image selection and pooled JPEG storage for one serialized producer and multiple readers.
 * Lock order is HTTP control monitor → store monitor. The store never calls HTTP delivery.
 * Copies and reader wakeups run outside the store monitor. Leases keep bytes valid across
 * reselection and disposal.
 */
internal class JpegStore {
    private val monitor = Any()
    private val changeRevision = MutableStateFlow(0L)
    private var closed = false
    private var captureId: CaptureAttemptId? = null
    private var captureStatus = Status.Stopped
    private var logoFrame: Frame? = null
    private var fallbackPolicy = StreamBehaviorSettings.DEFAULT_POST_STOP_IMAGE

    private var latestRealFrame: PooledFrame? = null
    private var spareBuffer: ByteArray? = null
    private var captureGeneration: Any? = null

    // Logo is installed before capture; subsequent increments count only accepted publications.
    private var lastPublicationVersion = 0L

    fun snapshot(): Snapshot = synchronized(monitor) { Snapshot(captureStatus, imageKind(), captureGeneration) }

    /** Transfer immutable logo bytes once before capture begins; the caller must not modify them. */
    fun installLogo(bytes: ByteArray) {
        synchronized(monitor) {
            check(!closed && logoFrame == null && captureId == null)
            logoFrame = Frame(bytes = bytes, byteCount = bytes.size, publicationVersion = ++lastPublicationVersion)
        }
    }

    /** Apply the saved fallback whenever no frame belongs to the current capture generation. */
    fun updateFallbackPolicy(policy: PostStopImage) {
        synchronized(monitor) {
            if (closed || fallbackPolicy == policy) return
            fallbackPolicy = policy
        }
        wakeReaders()
    }

    /**
     * Fence old producer copies while retaining latest real frame storage and readers.
     * Apply the capture attempt's fresh generation and the fallback; false after disposal.
     */
    fun registerCapture(id: CaptureAttemptId, initialCaptureGeneration: Any): Boolean {
        synchronized(monitor) {
            if (closed) return false
            captureId = id
            captureGeneration = initialCaptureGeneration
            captureStatus = Status.Starting
        }
        wakeReaders()
        return true
    }

    /** Apply the capture session's phase/generation pair atomically; ignore stale attempts without draining readers. */
    fun updateCaptureStatus(id: CaptureAttemptId, status: Status, captureGeneration: Any?) {
        synchronized(monitor) {
            if (closed || captureId != id) return
            captureStatus = status
            this.captureGeneration = captureGeneration
        }
        wakeReaders()
    }

    /**
     * [copyTo] runs at most once, synchronously outside the monitor, writing exactly [byteCount]
     * bytes from offset zero without retaining the array; [byteCount] must be positive.
     * Generation identity is never reused, including across attempts. Closed/stale generations admit no copy;
     * generation replacement rejects publication.
     * Failed copies return eligible storage before rethrowing.
     * True means the selected image kind changed, avoiding a web-state refresh for every JPEG.
     */
    fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit): Boolean {
        var copyBuffer = synchronized(monitor) {
            if (closed || captureGeneration !== expectedCaptureGeneration) return false
            val buffer = spareBuffer
            spareBuffer = null
            buffer
        }
        val imageKindChanged = try {
            require(byteCount > 0)
            val reservedBuffer = copyBuffer
            val buffer = when {
                reservedBuffer == null || reservedBuffer.size > byteCount.toLong() * 2 -> ByteArray(byteCount)
                reservedBuffer.size >= byteCount -> reservedBuffer
                else -> {
                    // Leave room for small increases in JPEG size only when replacing an undersized spare.
                    val capacity = byteCount.toLong() + byteCount / 8
                    ByteArray(if (capacity <= Int.MAX_VALUE) capacity.toInt() else byteCount)
                }
            }
            copyBuffer = buffer
            copyTo(buffer)
            synchronized(monitor) {
                val previousKind = imageKind()
                if (captureGeneration === expectedCaptureGeneration) {
                    replaceLatestRealFrame(
                        PooledFrame(
                            bytes = buffer,
                            byteCount = byteCount,
                            publicationVersion = ++lastPublicationVersion,
                            captureGeneration = expectedCaptureGeneration,
                        ),
                    )
                } else {
                    recycleBuffer(buffer)
                }
                previousKind != imageKind()
            }
        } catch (cause: Throwable) {
            synchronized(monitor) { copyBuffer?.let(::recycleBuffer) }
            throw cause
        }
        wakeReaders()
        return imageKindChanged
    }

    /**
     * Called during admission before headers to pin their JPEG. Null means closed or no image.
     */
    fun openReader(): Reader? = synchronized(monitor) {
        if (closed) return null
        val initialFrame = acquireSelectedFrame() ?: return null
        Reader(initialFrame)
    }

    /**
     * Permanently close producer/reader admission and drop owned storage. HTTP delivery separately closes
     * reader handles and cancels jobs. Writer leases remain valid until release; pending copies
     * cannot publish or refill the pool.
     */
    fun dispose() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            captureId = null
            captureGeneration = null
            replaceLatestRealFrame(null)
            logoFrame = null
            spareBuffer = null
        }
        wakeReaders()
    }

    private fun selectedFrame(): Frame? {
        val latest = latestRealFrame
        if (latest != null && latest.captureGeneration === captureGeneration) return latest
        return when (fallbackPolicy) {
            PostStopImage.Placeholder -> logoFrame
            PostStopImage.LastAvailableFrame -> latest ?: logoFrame
        }
    }

    private fun imageKind(): ImageKind {
        val frame = selectedFrame() ?: return ImageKind.None
        return when {
            frame.captureGeneration == null -> ImageKind.Logo
            frame.captureGeneration === captureGeneration -> ImageKind.Live
            else -> ImageKind.Retained
        }
    }

    private fun replaceLatestRealFrame(next: PooledFrame?) {
        val previous = latestRealFrame
        latestRealFrame = next
        if (previous != null && previous.leaseCount == 0) {
            recycleBuffer(previous.bytes)
        }
    }

    // A resumed reader may enter HTTP delivery. Never wake collectors while holding the store monitor.
    private fun wakeReaders() {
        changeRevision.update { it + 1 }
    }

    private fun recycleBuffer(bytes: ByteArray) {
        if (!closed && spareBuffer == null) spareBuffer = bytes
    }

    private fun acquireSelectedFrame(): Frame? {
        val frame = selectedFrame() ?: return null
        if (frame is PooledFrame) frame.leaseCount++
        return frame
    }

    private fun releaseLease(frame: Frame) {
        if (frame !is PooledFrame) return
        frame.leaseCount--
        if (frame !== latestRealFrame && frame.leaseCount == 0) {
            recycleBuffer(frame.bytes)
        }
    }

    /**
     * Read [bytes] only while holding an acquisition; never modify them. Only [byteCount] bytes
     * are valid. Null [captureGeneration] identifies the logo. [publicationVersion] advances on
     * logo installation and accepted capture publications, not reselection or rejected copies.
     */
    open class Frame internal constructor(
        val bytes: ByteArray,
        val byteCount: Int,
        val publicationVersion: Long,
        val captureGeneration: Any? = null,
    )

    private class PooledFrame(bytes: ByteArray, byteCount: Int, publicationVersion: Long, captureGeneration: Any) :
        Frame(bytes, byteCount, publicationVersion, captureGeneration) {
        var leaseCount = 0
    }

    /**
     * One response's initial lease pins the JPEG before headers. [close] can revoke it before
     * handoff under the store monitor; afterwards only the writer's try/finally releases it.
     */
    inner class Reader internal constructor(initialFrame: Frame) {
        private var readerClosed = false
        private var initialLease: Frame? = initialFrame

        /** Pinned header length survives initial handoff and selection changes. */
        val initialByteCount: Int = initialFrame.byteCount

        /** Wake-only revision: capture changes and reader cutoffs both unblock an empty-image wait. */
        val changeRevision: StateFlow<Long> get() = this@JpegStore.changeRevision

        val isClosed: Boolean
            get() = synchronized(monitor) { closed || readerClosed }

        /**
         * Transfer the initial lease or admit a selected image. Release each non-null result exactly once with [releaseFrame].
         * On null, end if [isClosed], otherwise wait for [changeRevision]. Observe its revision before this
         * call so a concurrent publication or cutoff cannot leave the writer waiting for a lost wakeup.
         */
        fun acquireFrame(): Frame? = synchronized(monitor) {
            if (closed || readerClosed) return null
            val frame = initialLease
            if (frame != null) {
                initialLease = null
                return frame
            }
            acquireSelectedFrame()
        }

        fun releaseFrame(frame: Frame) {
            synchronized(monitor) { releaseLease(frame) }
        }

        /** External cutoff must wake a writer waiting for a frame. */
        fun close() = closeReader(wakeWriter = true)

        /** The writer is done, so there is no need to wake other responses on the shared revision. */
        fun finishWriting() = closeReader(wakeWriter = false)

        private fun closeReader(wakeWriter: Boolean) {
            synchronized(monitor) {
                if (readerClosed) return
                readerClosed = true
                initialLease?.let(::releaseLease)
                initialLease = null
            }
            if (wakeWriter) wakeReaders()
        }
    }

    enum class ImageKind { None, Logo, Live, Retained }

    /** Selection is independent of capture phase; [captureGeneration] fences obsolete slow observations. */
    data class Snapshot(val captureStatus: Status, val imageKind: ImageKind, val captureGeneration: Any?)
}
