package io.screenstream.capture.jpeg.internal.encoding.resources

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.encoding.EncodingOwner
import io.screenstream.capture.jpeg.internal.encoding.JpegEncodingInput
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegFacade
import java.nio.ByteBuffer

internal sealed interface EncodingRetirement {
    /** The resource owner completed retirement under its backing-specific release contract. */
    data object Closed : EncodingRetirement

    /** Retirement is unproved. The caller retains the resource owner even when no cause is available. */
    class Retained(internal val cause: Throwable?) : EncodingRetirement
}

internal enum class CaptureLoanDisposition { Filled, Discarded, }

/**
 * Owns one RGBA backing allocation. Allocation methods adopt a returned buffer before checking its exact
 * writable direct range, so a malformed allocation remains owned for retirement.
 *
 * [lend] creates the sole [JpegEncodingInput] capability for one Capture loan. [settleCaptureLoan] returns a
 * discarded loan to idle or marks a filled loan ready for encoding. [discardReady] can still discard a ready loan.
 * After [enterEncoding], only [releaseAfterEncodingUse] can return that loan to idle, even if compression never
 * starts. Loan settlement requires the original input and buffer identities and remains due through cancellation,
 * terminal state, elapsed time, and reference loss.
 *
 * Lending, marking a loan ready, entering encoding use, and returning a loan to idle reset the same view to
 * position zero and a limit equal to its capacity.
 */
internal sealed class RgbaCarrier(
    val layout: Rgba8888Layout,
    initialBuffer: ByteBuffer?,
    pendingAllocation: Boolean,
) {
    private enum class CarrierOwnership { PendingAllocation, Idle, LoanedToCapture, ReadyForEncoding, InEncodingUse, FreeAttemptClaimed, Retired, }

    private var buffer: ByteBuffer? = initialBuffer
    private var ownership: CarrierOwnership = if (pendingAllocation) {
        check(initialBuffer == null)
        CarrierOwnership.PendingAllocation
    } else {
        checkNotNull(initialBuffer)
        CarrierOwnership.Idle
    }
    private var input: JpegEncodingInput? = null
    private var freeFailure: Throwable? = null

    protected fun backingBuffer(): ByteBuffer = checkNotNull(buffer)

    protected fun adoptReturnedBacking(returnedBuffer: ByteBuffer) {
        buffer = returnedBuffer
        ownership = CarrierOwnership.Idle
    }

    protected fun closePendingWithoutAllocation() {
        check((ownership == CarrierOwnership.PendingAllocation) && (buffer == null) && (input == null))
        ownership = CarrierOwnership.Retired
    }

    protected fun detachBackingAndRetire() {
        val ownershipAllowsDetach = (ownership == CarrierOwnership.Idle) || (ownership == CarrierOwnership.FreeAttemptClaimed)
        check((ownershipAllowsDetach && (input == null)))
        buffer = null
        ownership = CarrierOwnership.Retired
    }

    protected fun claimFreeAttempt() {
        check((ownership == CarrierOwnership.Idle) && (input == null))
        ownership = CarrierOwnership.FreeAttemptClaimed
    }

    protected fun recordFreeFailure(cause: Exception) {
        check((ownership == CarrierOwnership.FreeAttemptClaimed && input == null))
        check(freeFailure == null)
        freeFailure = cause
    }

    @Synchronized
    fun lend(owner: EncodingOwner): JpegEncodingInput? {
        if (ownership != CarrierOwnership.Idle || input != null || buffer == null) return null
        val writableBuffer = backingBuffer()
        writableBuffer.clear()
        val exactInput = JpegEncodingInput(owner, this, writableBuffer)
        input = exactInput
        ownership = CarrierOwnership.LoanedToCapture
        return exactInput
    }

    /** The JPEG encoder owner handles submission and result reporting separately from Capture settlement. */
    @Synchronized
    fun settleCaptureLoan(expectedInput: JpegEncodingInput, disposition: CaptureLoanDisposition): JpegEncodingInput? {
        if (!owns(expectedInput, CarrierOwnership.LoanedToCapture)) return null
        if (disposition === CaptureLoanDisposition.Filled) {
            backingBuffer().clear()
            ownership = CarrierOwnership.ReadyForEncoding
        } else {
            releaseToIdle()
        }
        return expectedInput
    }

    @Synchronized
    fun enterEncoding(expectedInput: JpegEncodingInput): ByteBuffer? {
        if (!owns(expectedInput, CarrierOwnership.ReadyForEncoding)) return null
        val exactBuffer = backingBuffer()
        exactBuffer.clear()
        ownership = CarrierOwnership.InEncodingUse
        return exactBuffer
    }

    @Synchronized
    fun releaseAfterEncodingUse(expectedInput: JpegEncodingInput): Boolean {
        if (!owns(expectedInput, CarrierOwnership.InEncodingUse)) return false
        releaseToIdle()
        return true
    }

    @Synchronized
    fun discardReady(expectedInput: JpegEncodingInput): JpegEncodingInput? {
        if (!owns(expectedInput, CarrierOwnership.ReadyForEncoding)) return null
        releaseToIdle()
        return expectedInput
    }

    @Synchronized
    fun ownsCaptureLoan(expectedInput: JpegEncodingInput): Boolean =
        owns(expectedInput, CarrierOwnership.LoanedToCapture)

    @Synchronized
    fun ownsReadyLoan(expectedInput: JpegEncodingInput): Boolean =
        owns(expectedInput, CarrierOwnership.ReadyForEncoding)

    @get:Synchronized
    val isIdle: Boolean
        get() = ownership == CarrierOwnership.Idle && input == null && buffer != null

    @Synchronized
    fun retireIfIdle(): EncodingRetirement {
        if (!isIdle) {
            return EncodingRetirement.Retained(freeFailure)
        }
        return retireBacking()
    }

    protected abstract fun retireBacking(): EncodingRetirement

    private fun owns(expectedInput: JpegEncodingInput, expectedOwnership: CarrierOwnership): Boolean =
        ownership == expectedOwnership && input === expectedInput && expectedInput.carrier === this && expectedInput.buffer === buffer

    private fun releaseToIdle() {
        backingBuffer().clear()
        input = null
        ownership = CarrierOwnership.Idle
    }
}

/** Retirement clears this carrier owner's reference to the direct view. The managed runtime governs reclamation. */
internal class ManagedDirectCarrier(layout: Rgba8888Layout) : RgbaCarrier(layout, initialBuffer = null, pendingAllocation = true) {
    internal sealed interface Creation {
        class Created(
            internal val carrier: ManagedDirectCarrier,
        ) : Creation

        class Failed(
            internal val problem: ScreenCaptureProblem,
            internal val cause: Throwable,
            internal val retainedCarrier: ManagedDirectCarrier?,
        ) : Creation
    }

    private var allocationAttempted: Boolean = false

    internal fun allocateIntoPendingOwner(
        allocateDirectBuffer: (Int) -> ByteBuffer = { byteCount -> ByteBuffer.allocateDirect(byteCount) },
    ): Creation {
        check(!allocationAttempted)
        allocationAttempted = true
        val returnedBuffer = try {
            allocateDirectBuffer(layout.byteCount)
        } catch (allocationFailure: OutOfMemoryError) {
            closePendingWithoutAllocation()
            return Creation.Failed(problem = ScreenCaptureProblem.ResourceExhausted, cause = allocationFailure, retainedCarrier = null)
        } catch (failure: Exception) {
            closePendingWithoutAllocation()
            return Creation.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = failure, retainedCarrier = null)
        }

        adoptReturnedBacking(returnedBuffer)
        try {
            returnedBuffer.clear()
            check(layout.isExactWritableDirectBuffer(returnedBuffer))
        } catch (failure: Exception) {
            return Creation.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = failure, retainedCarrier = this)
        }
        return Creation.Created(this)
    }

    override fun retireBacking(): EncodingRetirement {
        detachBackingAndRetire()
        return EncodingRetirement.Closed
    }
}

/**
 * Keeps the original JNI allocation view strongly reachable and supplies that identity for its single free
 * attempt. The owner claims the attempt before JNI entry and detaches the view after a normal free return.
 * The lifetime of the native allocation ends at free, even if a Java reference to the view remains.
 */
internal class NativeMallocCarrier(
    layout: Rgba8888Layout,
    private val nativeJpeg: NativeJpegFacade,
) : RgbaCarrier(layout, initialBuffer = null, pendingAllocation = true) {
    internal sealed interface Creation {
        class Created(internal val carrier: NativeMallocCarrier) : Creation

        class Failed(
            internal val problem: ScreenCaptureProblem,
            internal val cause: Throwable,
            internal val retainedCarrier: NativeMallocCarrier?,
        ) : Creation
    }

    private var allocationAttempted: Boolean = false

    internal fun allocateIntoPendingOwner(): Creation {
        check(!allocationAttempted)
        allocationAttempted = true
        val returnedBuffer = try {
            nativeJpeg.allocateCarrier(layout.byteCount.toLong())
        } catch (allocationFailure: OutOfMemoryError) {
            closePendingWithoutAllocation()
            return Creation.Failed(problem = ScreenCaptureProblem.ResourceExhausted, cause = allocationFailure, retainedCarrier = null)
        } catch (failure: Exception) {
            closePendingWithoutAllocation()
            return Creation.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = failure, retainedCarrier = null)
        }

        adoptReturnedBacking(returnedBuffer)
        val validationFailure = try {
            returnedBuffer.clear()
            check(layout.isExactWritableDirectBuffer(returnedBuffer))
            null
        } catch (failure: Exception) {
            failure
        }
        if (validationFailure == null) return Creation.Created(this)

        return Creation.Failed(problem = ScreenCaptureProblem.InternalFailure, cause = validationFailure, retainedCarrier = this)
    }

    override fun retireBacking(): EncodingRetirement {
        val exactBuffer = backingBuffer()
        claimFreeAttempt()
        return try {
            nativeJpeg.freeCarrier(exactBuffer)
            detachBackingAndRetire()
            EncodingRetirement.Closed
        } catch (failure: Exception) {
            recordFreeFailure(failure)
            EncodingRetirement.Retained(failure)
        }
    }
}
