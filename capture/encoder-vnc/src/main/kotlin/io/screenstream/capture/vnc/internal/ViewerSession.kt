package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.EncodingPreferences
import io.screenstream.capture.vnc.EncodingProfile
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.WriteResult
import java.util.BitSet
import java.util.zip.Deflater

internal class ViewerSession(
    private val encoder: VncEncoder,
    override val initialSize: FramebufferSize,
    private val onReady: (CloseReason?) -> Unit,
) : Viewer {
    override val initialFormat = PixelFormat.RGBA
    private val gate = encoder.gate
    private var requestedPixels = PixelRegion(initialSize)
    private var dirtyPixels = PixelRegion(initialSize).apply { fill() }
    private var format = initialFormat
    private var profile = EncodingProfile.Raw
    private val prefersZrle: Boolean get() = profile != EncodingProfile.Raw
    private var supportsDesktopSize = false
    private var scheduled = false
    private var activeUpdate: Update? = null
    private var closeReason: CloseReason? = null

    // Only the worker may touch the stream during preparation, including after closure.
    private var compressor: Deflater? = null

    override fun setPixelFormat(format: PixelFormat): Boolean {
        if (!format.isSupported()) {
            terminate(CloseReason.UnsupportedPixelFormat)
            return false
        }
        synchronized(gate) {
            if (closeReason != null) return false
            if (this.format != format) {
                this.format = format
                activeUpdate?.cancelBeforeCommitLocked()
            }
        }
        return true
    }

    override fun setEncodings(preferences: EncodingPreferences) {
        val newProfile = preferences.profile
        val canResize = preferences.supportsDesktopSize
        synchronized(gate) {
            if (profile != newProfile || supportsDesktopSize != canResize) {
                profile = newProfile
                supportsDesktopSize = canResize
                activeUpdate?.cancelBeforeCommitLocked()
            }
        }
    }

    override fun request(rect: UpdateRect, incremental: Boolean) {
        synchronized(gate) {
            if (closeReason != null) return
            requestedPixels.add(rect)
            if (!incremental) dirtyPixels.add(rect)
            // Clip separately under each possible outcome of an in-flight DesktopSize.
            activeUpdate?.resizeRequests?.add(rect)
            scheduleLocked()
        }
    }

    internal fun imageChangedLocked(changes: BitSet?) {
        val screenSize = encoder.screen?.size
        if (changes == null || screenSize != dirtyPixels.size) {
            dirtyPixels.fill()
            if (changes == null || activeUpdate?.resizeRequests?.size != screenSize) activeUpdate?.cancelBeforeCommitLocked()
        } else if (changes.isEmpty) {
            return
        } else {
            dirtyPixels.markChanged(changes)
        }
        scheduleLocked()
    }

    internal fun scheduleLocked() {
        if (scheduled || activeUpdate != null || closeReason != null || requestedPixels.isEmpty) return
        val size = encoder.screen?.size ?: requestedPixels.size
        if (size == requestedPixels.size && !dirtyPixels.sharesBlockWith(requestedPixels)) return
        scheduled = true
        encoder.enqueueLocked(this)
    }

    internal fun pendingWriteLocked(): PendingWrite? {
        val update = activeUpdate ?: return null
        if (!update.committed) return null
        return update.pendingWrite ?: PendingWriteHandle().also { update.pendingWrite = it }
    }

    /** Refers only to the viewer. A host timer retains the viewer but no settled update through it. */
    private inner class PendingWriteHandle : PendingWrite {
        override val viewer: Viewer get() = this@ViewerSession

        override fun expire(): Boolean = terminate(CloseReason.Expired, this)
    }

    // Screen Sharing requests depth 32 but expects three-byte ZRLE pixels for this layout.
    // Keep the requested format intact so a later SetEncodings can restore standard packing.
    private fun encodingFormatLocked(): PixelFormat =
        if (profile == EncodingProfile.AppleZRLE && format == BGRX_DEPTH_32) BGRX_DEPTH_24 else format

    private fun reserveLocked(): Update? {
        scheduled = false
        if (closeReason != null || !encoder.isOpenLocked()) return null
        val frame = encoder.screen
        if (frame != null && !frame.usableLocked()) return null
        val target = frame?.size?.takeIf { it != requestedPixels.size }
        val selected = if (target != null) {
            null
        } else {
            takeRequestedPixelsLocked() ?: return null
        }
        val update = Update(requestedPixels, selected, target, encodingFormatLocked(), prefersZrle, supportsDesktopSize, frame?.continuity)
        requestedPixels = PixelRegion(requestedPixels.size)
        if (target == null) update.frame = frame?.retainLocked()
        activeUpdate = update
        return update
    }

    private fun takeRequestedPixelsLocked(): PixelRegion? {
        if (dirtyPixels.isEmpty) return null
        if (!requestedPixels.isFull) return dirtyPixels.takeRequested(requestedPixels)
        return dirtyPixels.also { dirtyPixels = PixelRegion(it.size) }
    }

    internal fun prepare(worker: UpdateEncoder) {
        val update = try {
            synchronized(gate) { reserveLocked() } ?: return
        } catch (_: OutOfMemoryError) {
            terminate(CloseReason.EncodingFailed)
            return
        }
        if (update.resizeRequests != null && !update.resizeSupported) {
            finishPreparation(update, null, CloseReason.ResizeUnsupported)
            return
        }
        val screenUpdate = update.frame != null
        var byteCount = 0L
        val startedNs = if (screenUpdate) System.nanoTime() else 0L
        val encoded = try {
            if (worker.encode(update)) {
                // Sealing flips the buffers, changing the last block's position.
                if (screenUpdate) byteCount = update.output.byteCount
                update.output.seal()
            } else null
        } catch (_: OutOfMemoryError) {
            return finishPreparation(update, null, CloseReason.EncodingFailed)
        } catch (_: Exception) {
            return finishPreparation(update, null, CloseReason.EncodingFailed)
        }
        val durationNs = if (screenUpdate && encoded != null) System.nanoTime() - startedNs else 0L
        finishPreparation(update, encoded, null, durationNs, byteCount)
    }

    private fun finishPreparation(
        update: Update,
        encoded: WriteResult.Ready?,
        failure: CloseReason?,
        durationNs: Long = 0L,
        byteCount: Long = 0L,
    ) {
        var retired: Deflater? = null
        var terminalFailure: CloseReason? = null
        val ready = synchronized(gate) {
            // Sealed output counts even if publication loses a race. The reservation can outlive its run.
            val owner = update.frame?.owner
            if (owner != null && owner === encoder.run) {
                when {
                    encoded != null -> owner.recordEncodedLocked(update.useZrle, durationNs, byteCount)
                    failure == CloseReason.EncodingFailed -> owner.recordEncodingFailureLocked()
                }
            }
            update.endPreparationLocked()
            when {
                closeReason != null -> {
                    activeUpdate = null
                    retired = takeCompressorLocked()
                }

                failure == CloseReason.ResizeUnsupported && !update.validLocked() -> update.restoreLocked()
                failure != null -> terminalFailure = failure
                encoded == null || !update.validLocked() -> update.restoreLocked()
                else -> update.result = encoded
            }
            update.result != null
        }
        if (ready) {
            signal(null)
        } else {
            update.output.release()
            retired?.end()
            terminalFailure?.let { terminate(it) }
        }
    }

    override fun poll(): PollResult = synchronized(gate) {
        closeReason?.let { return PollResult.Closed(it) }
        val update = activeUpdate ?: return PollResult.Wait
        if (update.result == null || update.claimed) return PollResult.Wait
        update.claimed = true
        update
    }

    override fun close() {
        terminate(CloseReason.Closed)
    }

    private fun terminate(cause: CloseReason, pendingWrite: PendingWrite? = null): Boolean {
        val retired: Deflater?
        val unused: UpdateOutput?
        synchronized(gate) {
            if (closeReason != null) return false
            val update = activeUpdate
            // Only a committed update has a handle, and it keeps that handle until it settles.
            if (pendingWrite != null && update?.pendingWrite !== pendingWrite) return false
            closeReason = cause
            encoder.removeLocked(this)
            update?.cancelled = true
            retired = if (update?.preparing == true) null else takeCompressorLocked()
            // A failed update has no result, and its worker or writer releases the output.
            unused = if (update != null && !update.preparing && !update.claimed) {
                activeUpdate = null
                if (update.result != null) update.output else null
            } else null
        }
        unused?.release()
        retired?.end()
        signal(cause)
        return true
    }

    private fun takeCompressorLocked(): Deflater? = compressor.also { compressor = null }

    private fun signal(reason: CloseReason?) {
        try {
            onReady(reason)
        } catch (_: Exception) {
            terminate(CloseReason.DeliveryFailed)
        }
    }

    /** A reservation becomes the writer's lease only after publication and a successful poll. */
    internal inner class Update(
        val demand: PixelRegion,
        val selected: PixelRegion?,
        target: FramebufferSize?,
        val pixelFormat: PixelFormat,
        val useZrle: Boolean,
        val resizeSupported: Boolean,
        private val sourceContinuity: Any?,
    ) : PollResult.Prepared {
        val output = UpdateOutput(encoder.blocks)
        val resizeRequests = target?.let { PixelRegion(it) }
        override val pixelEncoding: PixelEncoding?
            get() = when {
                resizeRequests != null -> null
                useZrle -> PixelEncoding.ZRLE
                else -> PixelEncoding.Raw
            }

        var pendingWrite: PendingWrite? = null
        var frame: ScreenFrame? = null
        var preparing = true
            private set
        var committed = false
        var claimed = false
        var result: WriteResult.Ready? = null

        @Volatile
        var cancelled = false

        fun endPreparationLocked() {
            frame?.releaseLocked()
            frame = null
            preparing = false
        }

        fun cancelBeforeCommitLocked() {
            if (!committed) cancelled = true
        }

        fun validLocked(): Boolean {
            if (!encoder.isOpenLocked() || activeUpdate !== this || cancelled) return false
            if (committed) return true
            val screen = encoder.screen
            return screen?.continuity === sourceContinuity && screen?.usableLocked() != false &&
                    (screen?.size ?: demand.size) == (resizeRequests?.size ?: demand.size) &&
                    encodingFormatLocked() == pixelFormat && prefersZrle == useZrle && supportsDesktopSize == resizeSupported
        }

        /**
         * Commit just before feeding the first tile. Once the stream advances, dropping this
         * update would leave the viewer unable to decode later rectangles on the connection.
         */
        fun commitZrle(): Deflater? {
            val stream = compressor ?: Deflater(Deflater.BEST_SPEED).also { compressor = it }
            synchronized(gate) {
                if (!validLocked()) return null
                committed = true
            }
            return stream
        }

        override fun beginWrite(): WriteResult = synchronized(gate) {
            if (!validLocked()) return WriteResult.Cancelled
            committed = true
            checkNotNull(result)
        }

        fun restoreLocked() {
            activeUpdate = null
            if (requestedPixels.isEmpty) requestedPixels = demand else requestedPixels.add(demand)
            if (selected != null) {
                if (dirtyPixels.isEmpty) dirtyPixels = selected else dirtyPixels.add(selected)
            }
            scheduleLocked()
        }

        override fun finish(outcome: DeliveryOutcome) {
            val deliveredOrCancelled = synchronized(gate) {
                if (activeUpdate !== this || !claimed) return
                claimed = false
                result = null
                settleDeliveryLocked(outcome)
            }
            output.release()
            if (!deliveredOrCancelled) terminate(CloseReason.DeliveryFailed)
        }

        private fun settleDeliveryLocked(outcome: DeliveryOutcome): Boolean {
            when {
                // Global close can cancel even committed ZRLE before this viewer gets its close callback.
                closeReason != null || (outcome == DeliveryOutcome.Cancelled && !encoder.isOpenLocked()) -> activeUpdate = null
                outcome == DeliveryOutcome.Cancelled && !committed -> restoreLocked()
                outcome == DeliveryOutcome.Sent && committed -> {
                    if (resizeRequests != null) adoptResizeLocked(resizeRequests)
                    activeUpdate = null
                    scheduleLocked()
                }

                else -> return false
            }
            return true
        }

        private fun adoptResizeLocked(requests: PixelRegion) {
            requestedPixels = requests
            dirtyPixels = PixelRegion(requests.size).apply { fill() }
        }
    }

    private companion object {
        val BGRX_DEPTH_32 = PixelFormat(32, 32, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0)
        val BGRX_DEPTH_24 = PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0)
    }
}
