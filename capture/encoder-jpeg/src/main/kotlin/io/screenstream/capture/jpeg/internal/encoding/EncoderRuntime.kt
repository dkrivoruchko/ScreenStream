package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.encoding.production.FrameworkJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.production.FrameworkJpegResult
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegResult
import io.screenstream.capture.jpeg.internal.encoding.resources.EncodingRetirement
import io.screenstream.capture.jpeg.internal.encoding.resources.FrameworkBitmapOwner
import io.screenstream.capture.jpeg.internal.encoding.resources.ManagedDirectCarrier
import io.screenstream.capture.jpeg.internal.encoding.resources.NativeMallocCarrier
import io.screenstream.capture.jpeg.internal.encoding.resources.RgbaCarrier
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.NativeEncodedTransaction
import java.nio.ByteBuffer

/**
 * Native compression health for one encoder session. Initial health depends on the backend mode and, when needed,
 * the library-load outcome and compressor support. Once enabled, only a safely settled compressor rejection can
 * disable it. The disabled state lasts through runtime replacement.
 */
internal class NativeHealthCell(initial: State) {
    internal enum class State { Enabled, Disabled, }

    internal var state: State = initial
        private set

    /** Returns true only for the transition from enabled to disabled. */
    internal fun disable(): Boolean {
        if (state == State.Disabled) return false
        state = State.Disabled
        return true
    }
}

internal sealed interface EncoderBackendState {
    val carrier: RgbaCarrier

    class NativeOnNativeCarrier(override val carrier: NativeMallocCarrier) : EncoderBackendState
    class Framework(override val carrier: RgbaCarrier) : EncoderBackendState
}

internal sealed interface CarrierAllocationDecision {
    val nativeHealthCell: NativeHealthCell?

    class AllocateNativeCarrier(override val nativeHealthCell: NativeHealthCell) : CarrierAllocationDecision

    class AllocateManagedCarrier(override val nativeHealthCell: NativeHealthCell) : CarrierAllocationDecision

    class Failed(
        override val nativeHealthCell: NativeHealthCell?,
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable?,
    ) : CarrierAllocationDecision
}

internal sealed interface EncoderRuntimeCreation {
    class Created(internal val runtime: EncoderRuntime) : EncoderRuntimeCreation

    /** [retainedRuntime] holds any adopted backing that still requires retirement. */
    class Failed(
        internal val problem: ScreenCaptureProblem,
        internal val cause: Throwable?,
        internal val retainedRuntime: EncoderRuntime?,
    ) : EncoderRuntimeCreation
}

/**
 * Holds the carrier and codec resources for one checked layout. Framework requires a prepared Bitmap owner before
 * the carrier can be lent. Safe native fallback keeps the native carrier. A later input preparation establishes
 * Framework readiness. A retirement-only runtime keeps adopted resources rooted until release is proved.
 */
internal class EncoderRuntime private constructor(
    internal val layout: Rgba8888Layout,
    initialBackendState: EncoderBackendState,
    initialBitmapOwner: FrameworkBitmapOwner?,
    private var usable: Boolean,
) {
    internal var backendState: EncoderBackendState = initialBackendState
        private set

    private var frameworkBitmapOwner: FrameworkBitmapOwner? = initialBitmapOwner

    internal val carrier: RgbaCarrier
        get() = backendState.carrier

    internal fun requireFrameworkBitmapOwner(): FrameworkBitmapOwner = checkNotNull(frameworkBitmapOwner)

    internal fun markRetirementOnly() {
        usable = false
    }

    internal fun canReuseForLayout(requiredLayout: Rgba8888Layout): Boolean =
        usable && isBackendReady && layout.hasSameDimensionsAs(requiredLayout)

    internal fun canPrepareFrameworkBitmap(requiredLayout: Rgba8888Layout): Boolean =
        (usable) && (backendState !is EncoderBackendState.NativeOnNativeCarrier) &&
                (frameworkBitmapOwner == null) && (carrier.isIdle) && (layout.hasSameDimensionsAs(requiredLayout))

    internal fun lendCarrier(owner: EncodingOwner): JpegEncodingInput? =
        if (usable && isBackendReady) carrier.lend(owner) else null

    internal fun newFrameworkProduction(
        expectedInput: JpegEncodingInput,
        transaction: FrameworkEncodedTransaction,
        jpegQuality: Int,
    ): FrameworkJpegProduction? {
        if ((!usable || (backendState is EncoderBackendState.NativeOnNativeCarrier) || (jpegQuality !in JpegOptions.QUALITY_RANGE) ||
                    (expectedInput.carrier !== carrier))
        ) {
            return null
        }
        return FrameworkJpegProduction(this, expectedInput, transaction, jpegQuality)
    }

    internal fun enterFrameworkCarrierUse(production: FrameworkJpegProduction): ByteBuffer? {
        if (!ownsFrameworkProduction(production) || !usable || backendState is EncoderBackendState.NativeOnNativeCarrier
            || frameworkBitmapOwner?.isPrepared != true || !production.transaction.isFreshOpen
        ) {
            return null
        }
        return carrier.enterEncoding(production.input)
    }

    internal fun releaseFrameworkCarrierAfterUse(production: FrameworkJpegProduction): Boolean =
        ownsFrameworkProduction(production) && carrier.releaseAfterEncodingUse(production.input)

    internal fun discardFrameworkReadyInput(production: FrameworkJpegProduction): Boolean =
        ownsFrameworkProduction(production) && carrier.discardReady(production.input) === production.input

    internal fun skipFrameworkBeforeEntry(production: FrameworkJpegProduction): FrameworkJpegResult.SkippedBeforeEntry? {
        if (!ownsFrameworkProduction(production)) return null
        when (production.transaction.state) {
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.ProducerClosed,
            ManagedEncodedTransaction.State.Faulted,
                -> Unit

            ManagedEncodedTransaction.State.Aborted, ManagedEncodedTransaction.State.Committed -> return null
        }
        if (carrier.discardReady(production.input) !== production.input) return null
        check(production.transaction.abort())
        return FrameworkJpegResult.SkippedBeforeEntry(production.transaction)
    }

    internal fun newNativeProduction(
        expectedInput: JpegEncodingInput,
        transaction: NativeEncodedTransaction,
        jpegQuality: Int,
        healthCell: NativeHealthCell,
        nativeJpeg: NativeJpegFacade,
    ): NativeJpegProduction? {
        val backend = backendState as? EncoderBackendState.NativeOnNativeCarrier ?: return null
        if (!usable || expectedInput.carrier !== backend.carrier || jpegQuality !in JpegOptions.QUALITY_RANGE) {
            return null
        }
        return NativeJpegProduction(this, expectedInput, transaction, jpegQuality, healthCell, nativeJpeg)
    }

    internal fun enterNativeCarrierUse(production: NativeJpegProduction): ByteBuffer? {
        val backend = backendState as? EncoderBackendState.NativeOnNativeCarrier ?: return null
        if (production.runtime !== this || production.input.carrier !== backend.carrier ||
            production.healthCell.state != NativeHealthCell.State.Enabled || !production.transaction.isFreshOpen || !usable
        ) return null
        return carrier.enterEncoding(production.input)
    }

    internal fun releaseNativeCarrierAfterUse(production: NativeJpegProduction): Boolean =
        production.runtime === this && production.input.carrier === carrier &&
                carrier.releaseAfterEncodingUse(production.input)

    internal fun discardNativeReadyInput(production: NativeJpegProduction): Boolean =
        production.runtime === this && production.input.carrier === carrier &&
                carrier.discardReady(production.input) === production.input

    internal fun skipNativeBeforeEntry(production: NativeJpegProduction): NativeJpegResult? {
        if (production.runtime !== this || production.input.carrier !== carrier || production.hasResultBlock) return null
        when (production.transaction.state) {
            ManagedEncodedTransaction.State.Open,
            ManagedEncodedTransaction.State.ProducerClosed,
            ManagedEncodedTransaction.State.Faulted,
                -> Unit

            ManagedEncodedTransaction.State.Aborted, ManagedEncodedTransaction.State.Committed -> return null
        }
        if (carrier.discardReady(production.input) !== production.input) return null
        check(production.transaction.abort())
        return production.recordSkippedBeforeEntry()
    }

    /** Keeps the native carrier while invalidating readiness until Framework input preparation succeeds. */
    internal fun switchNativeToFramework(): Boolean {
        val backend = backendState as? EncoderBackendState.NativeOnNativeCarrier ?: return false
        backendState = EncoderBackendState.Framework(backend.carrier)
        return true
    }

    internal fun newFrameworkBitmapOwnerCandidate(): FrameworkBitmapOwner {
        check(backendState !is EncoderBackendState.NativeOnNativeCarrier)
        check(frameworkBitmapOwner == null)
        check(carrier.isIdle)
        return FrameworkBitmapOwner(layout)
    }

    internal fun prepareFrameworkBitmapOwner(candidate: FrameworkBitmapOwner): FrameworkBitmapOwner.Creation {
        check(backendState !is EncoderBackendState.NativeOnNativeCarrier)
        check(frameworkBitmapOwner == null)
        check(carrier.isIdle)
        check(candidate.layout === layout)
        return candidate.allocateIntoPendingOwner()
    }

    internal fun installFrameworkBitmapOwner(creation: FrameworkBitmapOwner.Creation.Created): Boolean {
        if (backendState is EncoderBackendState.NativeOnNativeCarrier || frameworkBitmapOwner != null || !creation.owner.isPrepared) {
            return false
        }
        frameworkBitmapOwner = creation.owner
        return true
    }

    internal fun retainFailedFrameworkBitmapOwner(creation: FrameworkBitmapOwner.Creation.Failed): Boolean {
        val residue = creation.retainedOwner ?: return false
        if (frameworkBitmapOwner != null) return false
        frameworkBitmapOwner = residue
        return true
    }

    internal fun retireFrameworkBitmapOwner(): EncodingRetirement {
        val owner = frameworkBitmapOwner ?: return EncodingRetirement.Closed
        if (!carrier.isIdle || owner.isInUse) return EncodingRetirement.Retained(null)
        return when (val bitmapRetirement = owner.retireIfIdle()) {
            EncodingRetirement.Closed -> {
                frameworkBitmapOwner = null
                EncodingRetirement.Closed
            }

            is EncodingRetirement.Retained -> bitmapRetirement
        }
    }

    internal fun retireCarrier(): EncodingRetirement {
        if (frameworkBitmapOwner != null || !carrier.isIdle) return EncodingRetirement.Retained(null)
        return carrier.retireIfIdle()
    }

    private fun ownsFrameworkProduction(production: FrameworkJpegProduction): Boolean =
        production.runtime === this && production.input.carrier === carrier

    private val isBackendReady: Boolean
        get() = when (backendState) {
            is EncoderBackendState.NativeOnNativeCarrier -> frameworkBitmapOwner == null
            is EncoderBackendState.Framework -> frameworkBitmapOwner?.isPrepared == true
        }

    internal companion object {
        /**
         * Chooses the carrier backing for a new runtime. [JpegBackendMode.FrameworkOnly] bypasses the native facade.
         * [JpegBackendMode.Auto] uses the shared library-load outcome and probes compressor support only when it
         * needs to establish session health. A fresh Framework runtime uses a managed carrier.
         */
        internal fun decideCarrierAllocation(
            backendMode: JpegBackendMode,
            existingHealthCell: NativeHealthCell?,
            nativeJpeg: NativeJpegFacade,
        ): CarrierAllocationDecision {
            if (backendMode == JpegBackendMode.FrameworkOnly) {
                return CarrierAllocationDecision.AllocateManagedCarrier(existingHealthCell ?: NativeHealthCell(NativeHealthCell.State.Disabled))
            }
            return when (nativeJpeg.resolveLibraryLoadStatus()) {
                NativeJpegProcess.LibraryLoadStatus.Loaded -> {
                    if (existingHealthCell != null) {
                        when (existingHealthCell.state) {
                            NativeHealthCell.State.Enabled -> CarrierAllocationDecision.AllocateNativeCarrier(existingHealthCell)
                            NativeHealthCell.State.Disabled -> CarrierAllocationDecision.AllocateManagedCarrier(existingHealthCell)
                        }
                    } else {
                        try {
                            if (nativeJpeg.isPlatformCompressorAvailable()) {
                                CarrierAllocationDecision.AllocateNativeCarrier(NativeHealthCell(NativeHealthCell.State.Enabled))
                            } else {
                                CarrierAllocationDecision.AllocateManagedCarrier(NativeHealthCell(NativeHealthCell.State.Disabled))
                            }
                        } catch (failure: Exception) {
                            CarrierAllocationDecision.Failed(
                                nativeHealthCell = null,
                                problem = ScreenCaptureProblem.InternalFailure,
                                cause = failure,
                            )
                        }
                    }
                }

                NativeJpegProcess.LibraryLoadStatus.CleanUnavailable -> {
                    if (existingHealthCell?.state == NativeHealthCell.State.Enabled) {
                        CarrierAllocationDecision.Failed(
                            nativeHealthCell = existingHealthCell,
                            problem = ScreenCaptureProblem.InternalFailure,
                            cause = IllegalStateException("enabled Session Native health contradicts sticky clean unavailability"),
                        )
                    } else {
                        CarrierAllocationDecision.AllocateManagedCarrier(
                            nativeHealthCell = existingHealthCell ?: NativeHealthCell(NativeHealthCell.State.Disabled),
                        )
                    }
                }

                NativeJpegProcess.LibraryLoadStatus.Poisoned -> CarrierAllocationDecision.Failed(
                    nativeHealthCell = existingHealthCell,
                    problem = ScreenCaptureProblem.InternalFailure,
                    cause = null,
                )
            }
        }

        internal fun allocateNativeRuntime(
            layout: Rgba8888Layout,
            carrierDecision: CarrierAllocationDecision.AllocateNativeCarrier,
            candidate: NativeMallocCarrier,
        ): EncoderRuntimeCreation {
            check(candidate.layout === layout)
            return when (val creation = candidate.allocateIntoPendingOwner()) {
                is NativeMallocCarrier.Creation.Created -> {
                    EncoderRuntimeCreation.Created(
                        EncoderRuntime(
                            layout = layout,
                            initialBackendState = when (carrierDecision.nativeHealthCell.state) {
                                NativeHealthCell.State.Enabled -> EncoderBackendState.NativeOnNativeCarrier(creation.carrier)
                                NativeHealthCell.State.Disabled -> EncoderBackendState.Framework(creation.carrier)
                            },
                            initialBitmapOwner = null,
                            usable = true,
                        ),
                    )
                }

                is NativeMallocCarrier.Creation.Failed -> EncoderRuntimeCreation.Failed(
                    problem = creation.problem,
                    cause = creation.cause,
                    retainedRuntime = creation.retainedCarrier?.let { retained ->
                        EncoderRuntime(
                            layout = layout,
                            initialBackendState = when (carrierDecision.nativeHealthCell.state) {
                                NativeHealthCell.State.Enabled -> EncoderBackendState.NativeOnNativeCarrier(retained)
                                NativeHealthCell.State.Disabled -> EncoderBackendState.Framework(retained)
                            },
                            initialBitmapOwner = null,
                            usable = false,
                        )
                    },
                )
            }
        }

        internal fun allocateManagedRuntime(
            layout: Rgba8888Layout,
            candidate: ManagedDirectCarrier,
        ): EncoderRuntimeCreation {
            check(candidate.layout === layout)
            return when (val creation = candidate.allocateIntoPendingOwner()) {
                is ManagedDirectCarrier.Creation.Created -> EncoderRuntimeCreation.Created(
                    EncoderRuntime(
                        layout = layout,
                        initialBackendState = EncoderBackendState.Framework(creation.carrier),
                        initialBitmapOwner = null,
                        usable = true,
                    ),
                )

                is ManagedDirectCarrier.Creation.Failed -> EncoderRuntimeCreation.Failed(
                    problem = creation.problem,
                    cause = creation.cause,
                    retainedRuntime = creation.retainedCarrier?.let { retained ->
                        EncoderRuntime(
                            layout = layout,
                            initialBackendState = EncoderBackendState.Framework(retained),
                            initialBitmapOwner = null,
                            usable = false,
                        )
                    },
                )
            }
        }
    }
}
