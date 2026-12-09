package io.screenstream.capture.encoder

import io.screenstream.capture.ScreenCaptureProblem
import java.nio.ByteBuffer

/**
 * Layout of a tightly packed, top-down RGBA8888 image with a positive byte range addressable by [Int].
 *
 * @property widthPx positive width in pixels.
 * @property heightPx positive height in pixels.
 * @property rowByteCount bytes in an unpadded row, equal to [widthPx] times [BYTES_PER_PIXEL].
 * @property byteCount bytes in the full image, equal to [rowByteCount] times [heightPx].
 */
public class Rgba8888Layout private constructor(
    public val widthPx: Int,
    public val heightPx: Int,
    public val rowByteCount: Int,
    public val byteCount: Int,
) {
    /** Compares width and height. Different shapes can have the same byte count. */
    public fun hasSameDimensionsAs(other: Rgba8888Layout): Boolean =
        (widthPx == other.widthPx) && (heightPx == other.heightPx)

    public companion object {
        public const val BYTES_PER_PIXEL: Int = 4

        /**
         * Calculates the row and total byte counts for the given pixel dimensions.
         *
         * @throws IllegalArgumentException if either dimension is nonpositive.
         * @throws ArithmeticException if the row or total byte count exceeds [Int.MAX_VALUE].
         */
        public fun create(widthPx: Int, heightPx: Int): Rgba8888Layout {
            require(widthPx > 0)
            require(heightPx > 0)
            val rowByteCount = Math.multiplyExact(widthPx.toLong(), BYTES_PER_PIXEL.toLong())
            if (rowByteCount > Int.MAX_VALUE.toLong()) {
                throw ArithmeticException("RGBA row exceeds the addressable Int range")
            }
            val byteCount = Math.multiplyExact(rowByteCount, heightPx.toLong())
            if (byteCount > Int.MAX_VALUE.toLong()) {
                throw ArithmeticException("RGBA carrier exceeds the addressable Int range")
            }
            return Rgba8888Layout(
                widthPx = widthPx,
                heightPx = heightPx,
                rowByteCount = rowByteCount.toInt(),
                byteCount = byteCount.toInt(),
            )
        }
    }
}

/** The immediate result of trying to borrow one input from an [EncoderSession]. */
public sealed interface EncoderInputResult {
    /** Input is temporarily unavailable. Signal [EncoderInputEvents.inputAvailable] when it becomes available. */
    public data object Busy : EncoderInputResult

    /**
     * An exclusive write capability for one tightly packed top-down RGBA8888 image.
     *
     * At lending, [buffer] must be direct and writable, at position zero, with limit and capacity equal to
     * the prepared [Rgba8888Layout.byteCount]. The engine has exclusive access during the loan. Keep the
     * buffer accessible and leave its contents, position, and limit untouched until the engine hands it back
     * through [submit] or [discard].
     *
     * @property buffer exact object supplied by the lender.
     */
    public abstract class Borrowed protected constructor(
        public val buffer: ByteBuffer,
    ) : EncoderInputResult {
        /**
         * Returns the unused or obsolete loan without processing or an asynchronous result callback.
         * Late capture cleanup can call this from the thread reporting the read result.
         */
        public abstract fun discard(): EncodingInputSettlement.Immediate

        /**
         * Returns the filled loan to its lender for processing and returns promptly. A direct RGBA implementation can
         * consume the pixels synchronously and return [EncodingInputSettlement.Settled]. Return
         * [EncodingInputSettlement.Transferred] to take responsibility for deferred work and its exact result.
         *
         * @param revision immutable applied capture information with currentness evidence for these pixels.
         * @param presentationTimeNs the elapsed-realtime nanosecond sample used to grant the installed read. The
         * engine samples it before borrowing and latches the source image later. Elapsed realtime includes deep sleep.
         * @param onComplete report the exact outcome once when transferred work settles or its failure is known.
         * The callback can run before this call returns [EncodingInputSettlement.Transferred]. A failed settlement
         * can leave resources retained. Transfer alone gives no progress or callback-delivery guarantee. A synchronous
         * settlement does not invoke this callback.
         */
        public abstract fun submit(
            revision: CaptureRevision,
            presentationTimeNs: Long,
            onComplete: (TransferredInputResult) -> Unit,
        ): EncodingInputSettlement
    }
}

/**
 * Outcome of returning the exact input to its lender by submission or discard.
 *
 * [Transferred] completes the engine's loan return. The encoder session retains the resources and responsibility
 * for settlement. Cutoff can overlap deferred work, and transfer alone gives no callback-delivery guarantee.
 *
 * [Settled] returned from `submit` or `discard` proves the carrier returned synchronously and no deferred work
 * remains for this input.
 */
public sealed interface EncodingInputSettlement {
    /** The encoder session owns deferred settlement and reports its result through the exact loan's callback. */
    public data object Transferred : EncodingInputSettlement

    /** A synchronous handback outcome with no deferred result. */
    public sealed interface Immediate : EncodingInputSettlement

    /** Successful settlement, either as a synchronous handback or as completion of a transferred input. */
    public data object Settled : Immediate, TransferredInputResult
}

/** Outcome of a transferred input, reported once through `onComplete`. */
public sealed interface TransferredInputResult {
    /**
     * The transferred work finished and invalidated encoder input readiness. The engine reconciles the layout before
     * borrowing again.
     */
    public data object TargetReadinessInvalidated : TransferredInputResult
}

/**
 * Failure of input preparation, borrowing, synchronous handback, or deferred processing.
 * The operation reporting the failure determines its scope. A failure alone supplies no resource release evidence.
 *
 * @property problem stable capture problem.
 * @property cause optional diagnostic context.
 */
public class EncoderInputFailure(
    public val problem: ScreenCaptureProblem,
    public val cause: Throwable? = null,
) : EncoderInputResult, EncodingInputSettlement.Immediate, TransferredInputResult
