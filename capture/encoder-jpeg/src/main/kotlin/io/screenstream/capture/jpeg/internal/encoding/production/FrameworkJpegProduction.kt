package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.encoding.EncoderRuntime
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import io.screenstream.capture.jpeg.internal.encoding.checkedJpegEncodeDurationNanos
import io.screenstream.capture.jpeg.internal.encoding.encodingSettlementUnproved
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction

/**
 * Uses its exact ready carrier and the runtime's Bitmap. After a normal compressor return, producer close and
 * any transaction fault take precedence over the compressor Boolean. A fault-free `false` is a recoverable
 * rejection only after Bitmap and carrier use settle and the transaction aborts cleanly.
 */
internal class FrameworkJpegProduction(
    override val runtime: EncoderRuntime,
    override val input: JpegEncodingInput,
    internal val transaction: FrameworkEncodedTransaction,
    private val jpegQuality: Int,
) : JpegProductionAttempt() {
    internal var result: FrameworkJpegResult? = null
        private set

    override val hasRecordedResult: Boolean
        get() = result != null

    init {
        require(jpegQuality in JpegOptions.QUALITY_RANGE)
        require(input.carrier === runtime.carrier)
    }

    override fun execute(clock: ElapsedRealtimeClock) {
        check(result == null)
        result = executeProduction(clock)
    }

    override fun skipBeforeEntry() {
        check(result == null)
        result = checkNotNull(runtime.skipFrameworkBeforeEntry(this))
    }

    override fun cleanupResources(cleanup: ResourceCleanupState.Failure) {
        cleanup.attempt {
            val owner = runtime.requireFrameworkBitmapOwner()
            if (owner.isInUse && !owner.finishUse()) encodingSettlementUnproved else null
        }
        settleProductionCarrier(
            input = input,
            discardReady = { runtime.discardFrameworkReadyInput(this) },
            releaseEntered = { runtime.releaseFrameworkCarrierAfterUse(this) },
            cleanup = cleanup,
        )
        cleanup.attempt { settleProducerTransaction(transaction) }
    }

    override fun detachTransactionPayload(): Exception? = try {
        when (val jpeg = checkNotNull(result)) {
            is FrameworkJpegResult.Success -> check(jpeg.transaction.detachCommittedPayload(jpeg.payload))
            is FrameworkJpegResult.Failure -> detachCommittedPayloadIfPresent(jpeg.transaction)
            is FrameworkJpegResult.SkippedBeforeEntry -> Unit
        }
        null
    } catch (failure: Exception) {
        failure
    }

    /**
     * On success, encode duration starts just before copying RGBA pixels into the Bitmap and ends after compression
     * and producer close. Bitmap and carrier settlement and transaction commit follow the finish sample.
     */
    private fun executeProduction(clock: ElapsedRealtimeClock): FrameworkJpegResult {
        val carrierBuffer = try {
            runtime.enterFrameworkCarrierUse(this)
        } catch (failure: Exception) {
            val resourceSettlementFailure = settleBitmapAndCarrier(bitmapUseStarted = false, carrierEntered = false)
            return settleFrameworkFailure(fallbackCause = failure, primaryFailure = failure, cleanupFailure = resourceSettlementFailure)
        } ?: run {
            val cause = IllegalStateException("Framework production did not own its exact ready carrier")
            val resourceSettlementFailure = settleBitmapAndCarrier(bitmapUseStarted = false, carrierEntered = false)
            return settleFrameworkFailure(fallbackCause = cause, primaryFailure = cause, cleanupFailure = resourceSettlementFailure)
        }
        val bitmapOwner = try {
            runtime.requireFrameworkBitmapOwner()
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = false, cause = failure)
        }
        val bitmapUseAcquired = try {
            bitmapOwner.beginUse()
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = false, cause = failure)
        }
        if (!bitmapUseAcquired) {
            return settleEnteredFrameworkFailure(
                bitmapUseStarted = false,
                cause = IllegalStateException("Framework Bitmap was not available for the admitted production"),
            )
        }

        val startedAtNanos = try {
            clock.nowNanos()
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }
        try {
            bitmapOwner.copyRgbaFromCarrier(carrierBuffer)
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }

        val compressed = try {
            bitmapOwner.compressJpeg(jpegQuality, transaction)
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        } catch (failure: OutOfMemoryError) {
            if (!transaction.matchesRecordedAllocationError(failure)) throw failure
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }

        try {
            transaction.outputStream.close()
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }

        if (transaction.state == ManagedEncodedTransaction.State.Faulted) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = null)
        }
        if (!compressed) return settleCompressionRejected()

        val finishedAtNanos = try {
            clock.nowNanos()
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }
        val durationNanos = try {
            checkedJpegEncodeDurationNanos(startedAtNanos, finishedAtNanos)
        } catch (failure: Exception) {
            return settleEnteredFrameworkFailure(bitmapUseStarted = true, cause = failure)
        }

        val resourceSettlementFailure = settleBitmapAndCarrier(bitmapUseStarted = true, carrierEntered = true)
        resourceSettlementFailure?.let {
            return settleFrameworkFailure(fallbackCause = it, primaryFailure = null, cleanupFailure = it)
        }

        val committed = try {
            transaction.commit()
        } catch (failure: Exception) {
            return settleFrameworkFailure(fallbackCause = failure, primaryFailure = failure, cleanupFailure = null)
        }
        if (!committed) {
            return settleFrameworkFailure(fallbackCause = null, primaryFailure = null, cleanupFailure = null)
        }
        val payload = transaction.committedPayload
            ?: return FrameworkJpegResult.Failure(
                transaction = transaction,
                failureKind = FrameworkJpegResult.FailureKind.InternalFailure,
                cause = IllegalStateException("Committed Framework transaction had no payload"),
            )
        return FrameworkJpegResult.Success(transaction, payload, durationNanos)
    }

    private fun settleEnteredFrameworkFailure(bitmapUseStarted: Boolean, cause: Throwable?): FrameworkJpegResult.Failure {
        val resourceSettlementFailure = settleBitmapAndCarrier(bitmapUseStarted = bitmapUseStarted, carrierEntered = true)
        return settleFrameworkFailure(fallbackCause = cause ?: resourceSettlementFailure, primaryFailure = cause, cleanupFailure = resourceSettlementFailure)
    }

    private fun settleBitmapAndCarrier(bitmapUseStarted: Boolean, carrierEntered: Boolean): Exception? {
        var ordinaryFailure: Exception? = null
        if (bitmapUseStarted) {
            try {
                if (!runtime.requireFrameworkBitmapOwner().finishUse()) {
                    ordinaryFailure = encodingSettlementUnproved
                }
            } catch (failure: Exception) {
                ordinaryFailure = failure
            }
        }
        try {
            val released = if (carrierEntered) {
                runtime.releaseFrameworkCarrierAfterUse(this)
            } else {
                runtime.discardFrameworkReadyInput(this)
            }
            if ((!released) && (ordinaryFailure == null)) {
                ordinaryFailure = encodingSettlementUnproved
            }
        } catch (failure: Exception) {
            if (ordinaryFailure == null) ordinaryFailure = failure
        }
        return ordinaryFailure
    }

    private fun settleCompressionRejected(): FrameworkJpegResult.Failure {
        val resourceSettlementFailure = settleBitmapAndCarrier(bitmapUseStarted = true, carrierEntered = true)
        resourceSettlementFailure?.let {
            return settleFrameworkFailure(fallbackCause = it, primaryFailure = null, cleanupFailure = it)
        }
        val abortFailure = abortTransaction()
        abortFailure?.let {
            return FrameworkJpegResult.Failure(transaction = transaction, failureKind = FrameworkJpegResult.FailureKind.InternalFailure, cause = it)
        }
        return FrameworkJpegResult.Failure(transaction = transaction, failureKind = FrameworkJpegResult.FailureKind.CompressionRejected, cause = null)
    }

    /** Cleanup or abort failure forces [FrameworkJpegResult.FailureKind.InternalFailure], even after resource exhaustion. */
    private fun settleFrameworkFailure(fallbackCause: Throwable?, primaryFailure: Throwable?, cleanupFailure: Throwable?): FrameworkJpegResult.Failure {
        val failureKind = transaction.failureKind
        val abortFailure = abortTransaction()
        val cause: Throwable?
        val jpegProblem: FrameworkJpegResult.FailureKind
        when {
            abortFailure != null -> {
                cause = primaryFailure ?: fallbackCause ?: cleanupFailure ?: abortFailure
                jpegProblem = FrameworkJpegResult.FailureKind.InternalFailure
            }

            cleanupFailure != null -> {
                cause = primaryFailure ?: fallbackCause ?: cleanupFailure
                jpegProblem = FrameworkJpegResult.FailureKind.InternalFailure
            }

            failureKind == ManagedEncodedTransaction.FailureKind.ResourceExhausted -> {
                cause = primaryFailure ?: fallbackCause
                jpegProblem = FrameworkJpegResult.FailureKind.ResourceExhausted
            }

            else -> {
                cause = fallbackCause
                jpegProblem = FrameworkJpegResult.FailureKind.InternalFailure
            }
        }
        return FrameworkJpegResult.Failure(transaction = transaction, failureKind = jpegProblem, cause = cause)
    }

    private fun abortTransaction(): Exception? = try {
        when (transaction.state) {
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.ProducerClosed,
            ManagedEncodedTransaction.State.Faulted,
                -> if (transaction.abort()) null else encodingSettlementUnproved

            ManagedEncodedTransaction.State.Aborted -> null
            ManagedEncodedTransaction.State.Committed -> encodingSettlementUnproved
        }
    } catch (failure: Exception) {
        failure
    }
}
