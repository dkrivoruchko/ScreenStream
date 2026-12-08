package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.encoding.EncoderRuntime
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import io.screenstream.capture.jpeg.internal.encoding.encodingSettlementUnproved
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction

/**
 * Owns one tentative transaction and retains its exact ready loan and runtime through execution or local cleanup.
 */
internal sealed class JpegProductionAttempt {
    internal sealed interface ResourceCleanupState {
        data object Pending : ResourceCleanupState
        data object Settled : ResourceCleanupState

        class Failure : ResourceCleanupState {
            private var firstCleanupFailure: Exception? = null

            internal val cause: Exception
                get() = checkNotNull(firstCleanupFailure)

            internal val hasFailure: Boolean
                get() = firstCleanupFailure != null

            internal inline fun attempt(crossinline block: () -> Throwable?) {
                try {
                    when (val cause = block()) {
                        null -> Unit
                        is Exception -> record(cause)
                        else -> throw cause
                    }
                } catch (failure: Exception) {
                    record(failure)
                }
            }

            private fun record(failure: Exception) {
                if (firstCleanupFailure == null) firstCleanupFailure = failure
            }

        }
    }

    private var resourceCleanupState: ResourceCleanupState = ResourceCleanupState.Pending

    internal abstract val runtime: EncoderRuntime
    internal abstract val input: JpegEncodingInput
    internal abstract val hasRecordedResult: Boolean

    internal abstract fun execute(clock: ElapsedRealtimeClock)
    internal open fun skipBeforeEntry() = Unit
    protected abstract fun cleanupResources(cleanup: ResourceCleanupState.Failure)

    /**
     * Drops the transaction's reference to the exact committed payload. A success result retains that payload
     * for reporting. The JPEG output owner checks the capture revision before committing the frame.
     */
    internal open fun detachTransactionPayload(): Exception? = null

    /**
     * Settles the attempt's owned resources while cleanup is pending. Once the sequence returns, later calls reuse
     * its recorded outcome, including the first [Exception] if one occurred. Other throwables escape the sequence.
     */
    internal fun settleResources(): Exception? {
        if (resourceCleanupState == ResourceCleanupState.Pending) {
            val cleanup = ResourceCleanupState.Failure()
            cleanupResources(cleanup)
            resourceCleanupState = if (cleanup.hasFailure) cleanup else ResourceCleanupState.Settled
        }
        return (resourceCleanupState as? ResourceCleanupState.Failure)?.cause
    }

    protected inline fun settleProductionCarrier(
        input: JpegEncodingInput,
        crossinline discardReady: () -> Boolean,
        crossinline releaseEntered: () -> Boolean,
        cleanup: ResourceCleanupState.Failure,
    ) {
        cleanup.attempt {
            val released = when {
                input.carrier.ownsReadyLoan(input) -> discardReady()
                input.carrier.isIdle -> true
                else -> releaseEntered()
            }
            encodingSettlementUnproved.takeUnless { released }
        }
        cleanup.attempt {
            encodingSettlementUnproved.takeUnless { input.carrier.isIdle }
        }
    }

    protected fun detachCommittedPayloadIfPresent(transaction: ManagedEncodedTransaction) {
        if (transaction.state != ManagedEncodedTransaction.State.Committed) return
        val payload = transaction.committedPayload ?: return
        check(transaction.detachCommittedPayload(payload))
    }

    protected fun settleProducerTransaction(transaction: ManagedEncodedTransaction): Throwable? {
        when (transaction.state) {
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.ProducerClosed,
            ManagedEncodedTransaction.State.Faulted,
                -> if (!transaction.abort()) return encodingSettlementUnproved

            ManagedEncodedTransaction.State.Aborted -> Unit
            ManagedEncodedTransaction.State.Committed -> transaction.committedPayload?.let { payload ->
                if (!transaction.detachCommittedPayload(payload)) return encodingSettlementUnproved
            }
        }
        return if (
            (transaction.state == ManagedEncodedTransaction.State.Aborted) ||
            ((transaction.state == ManagedEncodedTransaction.State.Committed) && (transaction.committedPayload == null))
        ) {
            null
        } else {
            encodingSettlementUnproved
        }
    }
}
