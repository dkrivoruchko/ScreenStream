package io.screenstream.capture.vnc.internal

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.vnc.CaptureRun
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncEncoderStats
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The input worker prepares storage and compares one candidate at a time. Loan handback never
 * waits for it. Only input readers delay replacement, so a socket lease cannot block capture.
 */
internal class CaptureSession(private val encoder: VncEncoder, private val capacity: Int) : CaptureRun, RgbaSession {
    private val gate = encoder.gate
    private var admission: (() -> Boolean)? = null
    private var cutoff = false
    private var workerFailure: InputFailure? = null
    private var inputWorkerStarted = false
    private var pendingPreparation: RgbaPreparation? = null
    private var installedPreparation: RgbaPreparation? = null
    private var bufferSize: FramebufferSize? = null
    private val freeBuffers = ArrayDeque<ByteBuffer>(capacity)
    private var buffersInUse = 0
    private var candidateSlotTaken = false
    private var awaitingBuffer = false
    private var candidate: ScreenFrame? = null
    private var activeRevision: CaptureRevision? = null
    private var continuity = Any()
    private var lastRevision: CaptureRevision? = null
    private var rawUpdates = 0L
    private var zrleUpdates = 0L
    private var encodingFailures = 0L
    private var meanEncodingNs = 0.0
    private var meanUpdateBytes = 0.0
    private var cachedStats: VncEncoderStats? = VncEncoderStats.EMPTY

    override fun snapshotStats(): VncEncoderStats = synchronized(gate) {
        cachedStats?.let { return it }
        val hasUpdates = rawUpdates != 0L || zrleUpdates != 0L
        VncEncoderStats(
            rawUpdateCount = rawUpdates,
            zrleUpdateCount = zrleUpdates,
            averageEncodingDuration = if (hasUpdates) meanEncodingNs.nanoseconds else null,
            averageUpdateByteCount = if (hasUpdates) meanUpdateBytes else null,
            encodingFailureCount = encodingFailures,
        ).also { cachedStats = it }
    }

    internal fun recordEncodedLocked(zrle: Boolean, durationNs: Long, byteCount: Long) {
        if (cutoff) return
        if (rawUpdates < Long.MAX_VALUE - zrleUpdates) {
            val count = rawUpdates + zrleUpdates + 1L
            meanEncodingNs += (durationNs - meanEncodingNs) / count
            meanUpdateBytes += (byteCount - meanUpdateBytes) / count
        }
        if (zrle) {
            if (zrleUpdates < Long.MAX_VALUE) zrleUpdates++
        } else if (rawUpdates < Long.MAX_VALUE) {
            rawUpdates++
        }
        cachedStats = null
    }

    internal fun recordEncodingFailureLocked() {
        if (cutoff || encodingFailures == Long.MAX_VALUE) return
        encodingFailures++
        cachedStats = null
    }

    override fun attach(isAdmissionOpen: () -> Boolean): RgbaSession = synchronized(gate) {
        check(!cutoff && admission == null)
        admission = isAdmissionOpen
        this
    }

    private fun isOpenLocked(): Boolean = !cutoff && encoder.isOpenLocked() && admission?.invoke() == true

    override fun onCaptureInputChanged(change: CaptureInputChange) {
        synchronized(gate) {
            if (!isOpenLocked()) return
            when (change) {
                is CaptureInputChange.Paused -> {
                    activeRevision = null
                    if (change.imageContinuityLost) invalidateContinuityLocked()
                }

                is CaptureInputChange.Active -> {
                    val previous = lastRevision
                    if (previous?.outputInfo?.hasSameImageConfigurationAs(change.revision.outputInfo) == false) {
                        invalidateContinuityLocked()
                    }
                    activeRevision = change.revision
                    lastRevision = change.revision
                    encoder.resumeLocked()
                }
            }
            gate.notifyAll()
        }
    }

    internal fun usableLocked(frame: ScreenFrame): Boolean {
        val destination = activeRevision ?: return false
        return frame.continuity === continuity && isOpenLocked() &&
                destination.status == CaptureRevision.Status.Active &&
                destination.outputInfo.hasSameImageConfigurationAs(frame.revision.outputInfo)
    }

    private fun invalidateContinuityLocked() {
        continuity = Any()
        lastRevision = null
        encoder.publishLocked(null, null)
        candidate?.let {
            candidate = null
            candidateSlotTaken = false
            it.releaseLocked()
        }
    }

    private fun replacePreparationLocked(input: RgbaPreparation) {
        installedPreparation = null
        awaitingBuffer = false
        val size = bufferSize
        if (size != null) {
            val target = input.layout
            if (size.width != target.widthPx || size.height != target.heightPx) {
                invalidateContinuityLocked()
                freeBuffers.clear()
                bufferSize = null
            }
        }
        pendingPreparation = input
    }

    override fun prepare(input: RgbaPreparation) {
        val start = synchronized(gate) {
            if (!isOpenLocked()) return@synchronized false
            replacePreparationLocked(input)
            if (inputWorkerStarted) {
                gate.notifyAll()
                return
            }
            inputWorkerStarted = true
            true
        }
        if (!start) {
            input.reject(closedFailure())
            return
        }
        try {
            Thread({ processInput() }, "VncCapture").start()
        } catch (failure: OutOfMemoryError) {
            inputFailed(failure)
        } catch (failure: Exception) {
            inputFailed(failure)
        }
    }

    private fun processInput() {
        try {
            while (true) {
                val work = synchronized(gate) { nextWorkLocked() } ?: return
                work()
            }
        } catch (failure: OutOfMemoryError) {
            inputFailed(failure)
        } catch (failure: Exception) {
            inputFailed(failure)
        }
    }

    private fun nextWorkLocked(): (() -> Unit)? {
        while (true) {
            if (cutoff) return null
            val preparation = pendingPreparation
            if (preparation != null && (bufferSize != null || buffersInUse == 0)) {
                return { prepareStorage(preparation) }
            }
            val next = candidate
            if (next != null && next.usableLocked()) {
                candidate = null
                val baseline = if (!next.compared && encoder.hasViewersLocked()) encoder.screen?.retainLocked() else null
                return { compare(next, baseline) }
            }
            val input = installedPreparation
            if (awaitingBuffer && isOpenLocked() && !candidateSlotTaken && input != null &&
                (freeBuffers.isNotEmpty() || buffersInUse < capacity)
            ) {
                return { supplyStorage(input) }
            }
            gate.wait()
        }
    }

    private fun prepareStorage(input: RgbaPreparation) {
        val target = input.layout
        val allocate = synchronized(gate) {
            if (pendingPreparation !== input) return
            isOpenLocked() && bufferSize == null
        }
        val size = FramebufferSize(target.widthPx, target.heightPx).takeIf { it.isSupported }
        val initial = if (allocate && size != null) ByteBuffer.allocateDirect(target.byteCount) else null
        val accepted = synchronized(gate) {
            if (pendingPreparation !== input) return
            pendingPreparation = null
            if (!isOpenLocked() || size == null) return@synchronized false
            if (initial != null) freeBuffers.addLast(initial)
            bufferSize = size
            installedPreparation = input
            true
        }
        when {
            accepted -> input.ready { borrow(input) }
            size == null -> input.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted))
            else -> input.reject(closedFailure())
        }
    }

    private fun supplyStorage(input: RgbaPreparation) {
        val allocate = synchronized(gate) {
            if (!isOpenLocked() || installedPreparation !== input || !awaitingBuffer || candidateSlotTaken) return
            freeBuffers.isEmpty() && buffersInUse < capacity
        }
        val extra = if (allocate) ByteBuffer.allocateDirect(input.layout.byteCount) else null
        synchronized(gate) {
            if (!isOpenLocked() || installedPreparation !== input) return
            if (extra != null) {
                freeBuffers.addLast(extra)
                trimIdleLocked()
            }
            if (!awaitingBuffer || candidateSlotTaken || freeBuffers.isEmpty()) return
            awaitingBuffer = false
        }
        input.inputAvailable()
    }

    private fun borrow(input: RgbaPreparation): BorrowResult = synchronized(gate) {
        if (!isOpenLocked() || input !== installedPreparation) return BorrowResult.Busy
        if (candidateSlotTaken || freeBuffers.isEmpty()) {
            awaitingBuffer = true
            gate.notifyAll()
            return BorrowResult.Busy
        }
        awaitingBuffer = false
        candidateSlotTaken = true
        buffersInUse++
        val buffer = freeBuffers.removeLast()
        buffer.clear()
        Loan(buffer, input, continuity)
    }

    private inner class Loan(buffer: ByteBuffer, private val input: RgbaPreparation, private val loanContinuity: Any) : RgbaLoan(buffer) {
        override fun discard(): Handback.Immediate = handBack(null)

        override fun submit(frame: FrameSubmission): Handback = handBack(frame)

        private fun handBack(frame: FrameSubmission?): Handback.Immediate {
            synchronized(gate) {
                if (frame != null && canSubmitLocked(frame)) {
                    acceptFrameLocked(frame, buffer)
                } else {
                    candidateSlotTaken = false
                    recycleLocked(buffer)
                }
                gate.notifyAll()
            }
            return Handback.Done
        }

        private fun canSubmitLocked(frame: FrameSubmission): Boolean =
            loanContinuity === continuity && input === installedPreparation && isOpenLocked() &&
                    frame.revision.status == CaptureRevision.Status.Active
    }

    private fun acceptFrameLocked(frame: FrameSubmission, buffer: ByteBuffer) {
        activeRevision = frame.revision
        lastRevision = frame.revision
        buffer.clear()
        candidate = ScreenFrame(this, buffer, checkNotNull(bufferSize), frame.revision, frame.readGrantTimeNs, continuity)
    }

    private fun compare(next: ScreenFrame, baseline: ScreenFrame?) {
        next.compareOnce(baseline)
        // This worker rechecks input readiness on return. enqueueLocked wakes workers for new updates.
        synchronized(gate) {
            baseline?.releaseLocked()
            if (next.usableLocked()) {
                candidateSlotTaken = false
                encoder.publishLocked(next, next.takeChangesLocked())
            } else if (isOpenLocked() && next.continuity === continuity) {
                // A pause that preserves image continuity can outlast comparison on a static screen.
                // Keep the slot until a compatible revision becomes active or continuity is lost.
                candidate = next
            } else {
                candidateSlotTaken = false
                next.releaseLocked()
            }
        }
    }

    internal fun recycleLocked(buffer: ByteBuffer) {
        buffersInUse--
        if (!cutoff && bufferSize != null) {
            freeBuffers.addLast(buffer)
            trimIdleLocked()
        }
        if (awaitingBuffer || pendingPreparation != null) gate.notifyAll()
    }

    internal fun trimIdleLocked() {
        if (encoder.hasViewersLocked()) return
        // Readers from departed viewers may still hold older frames. Keep room for
        // the latest image and one candidate independently of those readers.
        var spare = 2
        if (encoder.screen != null) spare--
        if (candidateSlotTaken) spare--
        while (freeBuffers.size > spare) freeBuffers.removeFirst()
    }

    private fun inputFailed(cause: Throwable) {
        val failure = InputFailure(
            if (cause is OutOfMemoryError) ScreenCaptureProblem.ResourceExhausted else ScreenCaptureProblem.InternalFailure,
            cause,
        )
        val preparation: RgbaPreparation?
        val current: RgbaPreparation?
        synchronized(gate) {
            if (cutoff) return
            // The Engine can ignore a superseded rejection and immediately prepare its successor.
            workerFailure = failure
            current = installedPreparation
            preparation = cutoffLocked()
        }
        preparation?.reject(failure)
        current?.reportLayoutFailure(failure)
    }

    private fun cutoffLocked(): RgbaPreparation? {
        if (cutoff) return null
        cutoff = true
        activeRevision = null
        admission = null
        installedPreparation = null
        bufferSize = null
        freeBuffers.clear()
        invalidateContinuityLocked()
        gate.notifyAll()
        return pendingPreparation.also { pendingPreparation = null }
    }

    override fun stop(): List<PendingWrite> {
        val preparation: RgbaPreparation?
        val outstanding = synchronized(gate) {
            preparation = cutoffLocked()
            encoder.stopLocked(this)
        }
        preparation?.reject(closedFailure())
        return outstanding
    }

    override fun requestCutoff() {
        val preparation = synchronized(gate) { cutoffLocked() }
        preparation?.reject(closedFailure())
    }

    override fun requestClose() = requestCutoff()

    private fun closedFailure(): InputFailure = synchronized(gate) {
        workerFailure ?: InputFailure(ScreenCaptureProblem.InternalFailure)
    }
}
