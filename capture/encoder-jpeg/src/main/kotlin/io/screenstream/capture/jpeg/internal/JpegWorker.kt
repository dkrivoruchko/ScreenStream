package io.screenstream.capture.jpeg.internal

import android.os.SystemClock
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.internal.JpegEncoderState.QualityGeneration
import io.screenstream.capture.jpeg.internal.encoding.FrameworkJpegCompressor
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegCompressor
import io.screenstream.capture.jpeg.internal.storage.JpegBlockPool
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaPreparation

/** Serializes preparation and encoding so a layout change cannot release pixels still in use. */
internal class JpegWorker(
    private val state: JpegEncoderState,
    private val session: JpegSession,
) : Runnable {
    private val blockPool = JpegBlockPool()
    private val framework = FrameworkJpegCompressor()
    private var shouldProbeNative = state.backendMode == JpegBackendMode.Auto
    private var native: NativeJpegCompressor? = null
    private var lastAttemptedQualityGeneration: QualityGeneration? = null

    // A pending retry belongs to the last attempted quality generation. Keep only the identity
    // of the source pixels, since the unpublished JPEG's blocks go back to the pool.
    private var pendingResumeRetryMetadata: FrameMetadata? = null
    private var isResumeRetry = false

    override fun run() {
        try {
            while (runIteration()) {
                // Every wakeup competes with cutoff and input changes. Select work again under the lock.
            }
        } catch (failure: Exception) {
            session.reportWorkerFailure(failure)
        } catch (failure: LinkageError) {
            session.reportWorkerFailure(failure)
        } finally {
            try {
                session.requestCutoff()
            } finally {
                blockPool.release()
                framework.release()
            }
        }
    }

    private fun runIteration(): Boolean {
        val preparation: RgbaPreparation?
        val qualityGeneration: QualityGeneration
        var preparationToNotify: RgbaPreparation? = null
        var input: RgbaInput? = null
        var metadata: FrameMetadata? = null
        synchronized(state.gate) {
            if (!state.isAdmissionOpenLocked()) return false
            preparation = session.nextPreparationLocked()
            qualityGeneration = state.qualityGeneration
            if (preparation == null) {
                input = session.takePendingInputLocked()
                metadata = input?.metadata
                val qualityChanged = qualityGeneration !== lastAttemptedQualityGeneration
                // The framework may already have returned the direct buffer and kept the pixels in its bitmap.
                if (metadata == null && (qualityChanged || pendingResumeRetryMetadata != null)) {
                    input = session.compatibleRetainedInputLocked()
                    val retainedMetadata = input?.metadata ?: framework.retainedMetadata?.takeIf { session.canUseImageLocked(it) }
                    if (qualityChanged || retainedMetadata === pendingResumeRetryMetadata) metadata = retainedMetadata
                }
                if (metadata == null) {
                    try {
                        state.gate.wait()
                    } catch (_: InterruptedException) {
                        // An interrupt alone does not close admission.
                    }
                    return true
                }
                // Fresh input or a quality change supersedes the retry. Consume it before encoding
                // so another pause during the retry cannot schedule it again.
                isResumeRetry = !qualityChanged && metadata === pendingResumeRetryMetadata
                pendingResumeRetryMetadata = null
                lastAttemptedQualityGeneration = qualityGeneration
                preparationToNotify = session.takeAvailabilitySignalLocked()
            }
        }

        if (preparation != null) {
            framework.releaseIfDimensionsChanged(preparation.layout)
            session.prepareOnWorker(preparation)
        } else {
            preparationToNotify?.inputAvailable()
            encode(input, checkNotNull(metadata), qualityGeneration)
        }
        return true
    }

    private fun encode(input: RgbaInput?, metadata: FrameMetadata, qualityGeneration: QualityGeneration) {
        var succeeded = false
        try {
            if (shouldProbeNative) {
                shouldProbeNative = false
                native = NativeJpegCompressor.createIfAvailable()
            }
            // One encode includes both attempts if the framework retries. Exclude the native probe.
            val startedAtNs = SystemClock.elapsedRealtimeNanos()
            if (native != null) {
                when (tryEncodeOnce(input, metadata, qualityGeneration, startedAtNs)) {
                    AttemptResult.Success -> {
                        succeeded = true
                        return
                    }

                    AttemptResult.Failure -> return
                    AttemptResult.SafeNativeRejection -> {
                        // The native attempt has discarded its blocks. Switch permanently, then
                        // recheck both the pixels and quality before retrying this particular frame.
                        native = null
                        val canRetryWithFramework = synchronized(state.gate) {
                            qualityGeneration === state.qualityGeneration && session.canUseImageLocked(metadata)
                        }
                        if (!canRetryWithFramework) return
                    }
                }
            }
            if (input != null && !tryCopyToBitmap(input)) return
            check(framework.retainedMetadata === metadata)
            succeeded = tryEncodeOnce(null, metadata, qualityGeneration, startedAtNs) == AttemptResult.Success
        } finally {
            if (!succeeded) synchronized(state.gate) { state.recordEncodingFailureLocked() }
        }
    }

    private fun tryCopyToBitmap(input: RgbaInput): Boolean {
        val failure = try {
            framework.copyInput(input)
        } catch (cause: OutOfMemoryError) {
            // Only the compressor can identify a failed bitmap or scratch allocation.
            InputFailure(ScreenCaptureProblem.InternalFailure, cause)
        } catch (cause: Exception) {
            InputFailure(ScreenCaptureProblem.InternalFailure, cause)
        }
        session.releaseRetainedInput(input)
        if (failure == null) return true
        input.preparation.reportLayoutFailure(failure)
        return false
    }

    private enum class AttemptResult { Success, Failure, SafeNativeRejection }

    private fun tryEncodeOnce(
        input: RgbaInput?,
        metadata: FrameMetadata,
        qualityGeneration: QualityGeneration,
        startedAtNs: Long,
    ): AttemptResult {
        val output = state.acquireOutputBlocks(blockPool) ?: return AttemptResult.Failure
        var published = false
        try {
            val nativeCompressor = native
            val compressionResult = if (nativeCompressor == null) {
                compressWithFramework(qualityGeneration.value, output)
            } else {
                val directInput = checkNotNull(input)
                when (nativeCompressor.compress(directInput.buffer, directInput.layout, qualityGeneration.value, output)) {
                    NativeJpegCompressor.Result.Success -> AttemptResult.Success
                    NativeJpegCompressor.Result.ResourceExhausted -> AttemptResult.Failure
                    NativeJpegCompressor.Result.SafeCompressorRejection -> AttemptResult.SafeNativeRejection
                }
            }
            // A compressor can report success despite a failed write. Check the stream before
            // accepting the result or allowing a native rejection to trigger a retry.
            output.close()
            when (output.failure) {
                JpegBlocks.Failure.InternalFailure -> throw checkNotNull(output.cause)
                JpegBlocks.Failure.ResourceExhausted -> return AttemptResult.Failure
                null -> Unit
            }
            if (compressionResult != AttemptResult.Success) return compressionResult
            if (output.byteCount == 0) return AttemptResult.Failure

            val completedAtNs = SystemClock.elapsedRealtimeNanos()
            val jpeg = EncodedJpeg(metadata, qualityGeneration, output)
            // A quality or capture change can prevent publication of a successful encode.
            synchronized(state.gate) {
                published = state.recordEncodeAndTryPublishLocked(session, jpeg, startedAtNs, completedAtNs)
                if (!published && !isResumeRetry && qualityGeneration === state.qualityGeneration &&
                    session.canScheduleResumeRetryLocked(metadata)
                ) {
                    pendingResumeRetryMetadata = metadata
                }
            }
            return AttemptResult.Success
        } finally {
            if (!published) output.discard()
        }
    }

    private fun compressWithFramework(quality: Int, output: JpegBlocks): AttemptResult = try {
        if (framework.compress(quality, output)) AttemptResult.Success else AttemptResult.Failure
    } catch (failure: Throwable) {
        // Recover only from the exact resource failure recorded by this write.
        if (output.failure != JpegBlocks.Failure.ResourceExhausted || output.cause !== failure) throw failure
        AttemptResult.Failure
    }
}
