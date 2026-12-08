package io.screenstream.capture.jpeg.internal.encoding.production

import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload

/**
 * Success carries its transaction's exact committed payload. Compression rejection and cutoff before entry
 * require an aborted transaction. An internal failure can leave resource settlement unproved.
 */
internal sealed interface FrameworkJpegResult {
    enum class FailureKind { CompressionRejected, ResourceExhausted, InternalFailure, }

    val transaction: FrameworkEncodedTransaction

    class Success(
        override val transaction: FrameworkEncodedTransaction,
        internal val payload: ImmutableEncodedPayload,
        internal val encodeDurationNanos: Long,
    ) : FrameworkJpegResult {
        init {
            require(encodeDurationNanos >= 0L)
            require(transaction.state == ManagedEncodedTransaction.State.Committed)
            require(transaction.committedPayload === payload)
        }
    }

    class Failure(
        override val transaction: FrameworkEncodedTransaction,
        internal val failureKind: FailureKind,
        internal val cause: Throwable?,
    ) : FrameworkJpegResult {
        init {
            if (failureKind == FailureKind.CompressionRejected) require(cause == null)
            check(hasValidTransactionState())
        }

        private fun hasValidTransactionState(): Boolean = when (failureKind) {
            FailureKind.CompressionRejected -> transaction.state == ManagedEncodedTransaction.State.Aborted
            FailureKind.ResourceExhausted ->
                (transaction.state == ManagedEncodedTransaction.State.Aborted) ||
                        ((transaction.state == ManagedEncodedTransaction.State.Committed) &&
                                (transaction.committedPayload == null))

            FailureKind.InternalFailure -> true
        }
    }

    class SkippedBeforeEntry(
        override val transaction: FrameworkEncodedTransaction,
    ) : FrameworkJpegResult {
        init {
            require(transaction.state == ManagedEncodedTransaction.State.Aborted)
        }
    }
}
