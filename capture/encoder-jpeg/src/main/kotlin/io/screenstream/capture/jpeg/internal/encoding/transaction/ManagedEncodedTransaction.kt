package io.screenstream.capture.jpeg.internal.encoding.transaction

import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload

/**
 * One production attempt serializes access to these tentative mutable segments. Closing the producer ends writes
 * and leaves output tentative. Commit transfers the exact outer and inner arrays to [ImmutableEncodedPayload] and
 * drops the producer's mutable aliases. The JPEG output owner checks the capture revision before committing
 * the frame.
 *
 * The first fault is sticky. Checked byte-count overflow is resource exhaustion. Callers can contain an
 * [OutOfMemoryError] thrown by the codec only if it is the exact error the transaction recorded at its allocation site.
 */
internal sealed class ManagedEncodedTransaction {
    internal enum class State { Open, ProducerClosed, Faulted, Committed, Aborted, }

    internal enum class FailureKind { ResourceExhausted, InternalFailure, }

    private val tentativeSegments: ArrayList<ByteArray> = ArrayList()

    internal var state: State = State.Open
        private set

    internal var acceptedByteCount: Int = 0
        private set

    internal var failureKind: FailureKind? = null
        private set

    private var failureCauseSlot: Throwable? = null
    private var committedPayloadSlot: ImmutableEncodedPayload? = null

    internal val committedPayload: ImmutableEncodedPayload?
        get() = if (state == State.Committed) committedPayloadSlot else null

    internal val isFreshOpen: Boolean
        get() = (state == State.Open) && (acceptedByteCount == 0)

    /** Matches the first recorded resource-exhaustion throwable by identity while faulted. */
    internal fun matchesRecordedAllocationError(expectedCause: OutOfMemoryError): Boolean =
        ((state == State.Faulted) && (failureKind == FailureKind.ResourceExhausted) && (failureCauseSlot === expectedCause))

    /**
     * Freezes positive output from a closed producer after the caller establishes codec success. Commit returns
     * false for a faulted transaction and faults an open or empty producer. Committed and aborted transactions
     * reject another commit.
     */
    internal fun commit(): Boolean {
        when (state) {
            State.Open -> {
                recordFault(kind = FailureKind.InternalFailure)
                return false
            }

            State.ProducerClosed -> Unit
            State.Faulted -> return false
            State.Committed, State.Aborted -> throw transactionFailureSignal
        }
        if (acceptedByteCount <= 0) {
            recordFault(kind = FailureKind.InternalFailure)
            return false
        }

        val frozenSegments = try {
            buildExactSegments(tentativeSegments)
        } catch (failure: Exception) {
            recordFault(FailureKind.InternalFailure, failure)
            return false
        } ?: return false

        val payload = try {
            ImmutableEncodedPayload(segments = frozenSegments, byteCount = acceptedByteCount)
        } catch (allocationFailure: OutOfMemoryError) {
            recordFault(FailureKind.ResourceExhausted, allocationFailure)
            return false
        } catch (failure: Exception) {
            recordFault(FailureKind.InternalFailure, failure)
            return false
        }

        committedPayloadSlot = payload
        tentativeSegments.clear()
        releaseProducerReferences()
        state = State.Committed
        return true
    }

    /** Drops the transaction's reference once, by exact payload identity and without copying. */
    internal fun detachCommittedPayload(expectedPayload: ImmutableEncodedPayload): Boolean {
        if ((state != State.Committed) || (committedPayloadSlot !== expectedPayload)) {
            return false
        }
        committedPayloadSlot = null
        return true
    }

    /**
     * Releases tentative arrays and the recorded throwable while preserving the first failure kind. An already
     * aborted transaction returns false. A committed transaction rejects abort.
     */
    internal fun abort(): Boolean {
        when (state) {
            State.Committed -> throw transactionFailureSignal
            State.Aborted -> return false
            State.Open, State.ProducerClosed, State.Faulted -> Unit
        }

        tentativeSegments.clear()
        releaseProducerReferences()
        failureCauseSlot = null
        state = State.Aborted
        return true
    }

    protected fun requireOpenProducer() {
        when (state) {
            State.Open -> Unit
            State.Faulted -> throw checkNotNull(failureCauseSlot)
            State.ProducerClosed -> recordFaultAndThrow(kind = FailureKind.InternalFailure)
            State.Committed, State.Aborted -> throw transactionFailureSignal
        }
    }

    protected fun closeProducer() {
        when (state) {
            State.Open -> state = State.ProducerClosed
            State.ProducerClosed -> Unit
            State.Faulted -> Unit
            State.Committed, State.Aborted -> throw transactionFailureSignal
        }
    }

    protected fun checkedByteCountAfterWrite(additionalByteCount: Int): Int {
        if (additionalByteCount < 0) {
            recordFaultAndThrow(kind = FailureKind.InternalFailure)
        }
        if (additionalByteCount > Int.MAX_VALUE - acceptedByteCount) {
            recordFaultAndThrow(kind = FailureKind.ResourceExhausted)
        }
        return acceptedByteCount + additionalByteCount
    }

    protected fun recordAcceptedByteCount(newByteCount: Int) {
        check(newByteCount in acceptedByteCount..Int.MAX_VALUE)
        acceptedByteCount = newByteCount
    }

    protected fun appendSegment(segment: ByteArray) {
        check(segment.isNotEmpty())
        tentativeSegments.add(segment)
    }

    protected fun recordFaultAndThrow(kind: FailureKind, cause: Throwable = transactionFailureSignal): Nothing {
        recordFault(kind, cause)
        throw checkNotNull(failureCauseSlot)
    }

    protected abstract fun buildExactSegments(segments: List<ByteArray>): Array<ByteArray>?

    protected open fun releaseProducerReferences() = Unit

    protected fun recordFault(kind: FailureKind, cause: Throwable = transactionFailureSignal) {
        if (state == State.Faulted) return
        check(state == State.Open || state == State.ProducerClosed)
        failureKind = kind
        failureCauseSlot = cause
        state = State.Faulted
    }

    private companion object {
        private val transactionFailureSignal: Throwable = object : RuntimeException("encoded assembly failure", null, false, false) {}
    }
}
