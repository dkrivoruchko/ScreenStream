package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.encoding.production.DefaultEncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.EncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.FrameworkJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.production.FrameworkJpegResult
import io.screenstream.capture.jpeg.internal.encoding.production.JpegProductionAttempt
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegDisposition
import io.screenstream.capture.jpeg.internal.encoding.production.NativeJpegProduction
import io.screenstream.capture.jpeg.internal.encoding.resources.CaptureLoanDisposition
import io.screenstream.capture.jpeg.internal.encoding.resources.EncodingRetirement
import io.screenstream.capture.jpeg.internal.encoding.resources.FrameworkBitmapOwner
import io.screenstream.capture.jpeg.internal.encoding.resources.ManagedDirectCarrier
import io.screenstream.capture.jpeg.internal.encoding.resources.NativeMallocCarrier
import io.screenstream.capture.jpeg.internal.output.JpegOutput

/**
 * Dispatches an operation wrapper promptly without reentrant execution on the submitting thread. A true return
 * establishes acceptance. The wrapper can start on another thread before dispatch resolves, but rejection
 * prevents the operation body from entering.
 */
internal fun interface NonInlineDispatcher {
    fun tryDispatch(task: Runnable): Boolean
}

/**
 * Owns codec resources and physical retirement for one JPEG session. JPEG output decides whether to commit a
 * reported payload.
 *
 * Preparation, production, and retirement share one operation slot. The owner gate serializes admission and
 * handoff. Outside the gate, the exact reservation or [JpegEncodingInput] protects resource use. A loan blocks
 * preparation and retirement until it settles or transfers to a production reservation. Retirement keeps
 * outstanding loans and entered work rooted until settlement is proved.
 */
internal class EncodingOwner(
    private val dispatcher: NonInlineDispatcher,
    private val clock: ElapsedRealtimeClock,
    internal val output: JpegOutput,
    private val nativeJpeg: NativeJpegFacade = NativeJpegProcess,
    private val productionFactory: EncodingProductionFactory = DefaultEncodingProductionFactory,
    private val backendMode: JpegBackendMode = JpegBackendMode.Auto,
) {

    /**
     * Reports admission or worker submission failure inline through [onPreparationResult]. Accepted preparation
     * reports after the operation returns normally and releases its reservation. Its callback can run before this
     * invocation returns.
     */
    internal fun prepare(
        layout: Rgba8888Layout,
        onPreparationResult: (EncoderInputFailure?) -> Unit,
    ) {
        val preparationOperation = synchronized(gate) {
            if (retirementRequested || (reservedOperation != null) || (activeInput != null)) null
            else PreparationOperation(layout, onPreparationResult).also {
                preparationSucceeded = false
                reservedOperation = it
            }
        }
        val cause = if (preparationOperation == null) {
            null
        } else {
            val submissionFailure = try {
                if (dispatchReservedOperation(preparationOperation)) return
                null
            } catch (failure: Exception) {
                failure
            }
            tryStartPhysicalRetirement()
            submissionFailure
        }
        onPreparationResult(
            EncoderInputFailure(
                ScreenCaptureProblem.InternalFailure,
                cause ?: IllegalStateException("JPEG preparation was rejected"),
            ),
        )
    }

    private enum class DispatchState { Pending, Accepted, Rejected, Reentrant, Entered }

    /**
     * The operation reserved by the owner is also the runnable published to the dispatcher. This monitor only
     * coordinates acceptance and entry for that exact operation. The owner gate controls its reservation.
     */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private abstract inner class EncoderOperation : Runnable {
        private val submittingThread = Thread.currentThread()
        private var dispatchState = DispatchState.Pending

        fun dispatch(): Boolean {
            check(Thread.currentThread() === submittingThread)
            val accepted = try {
                dispatcher.tryDispatch(this)
            } catch (failure: Exception) {
                resolveDispatch(accepted = false)
                throw failure
            }
            resolveDispatch(accepted)
            return accepted
        }

        private fun resolveDispatch(accepted: Boolean) {
            synchronized(this) {
                if (dispatchState == DispatchState.Reentrant) {
                    throw IllegalStateException("NonInlineDispatcher invoked a task reentrantly on the calling thread")
                }
                check(dispatchState == DispatchState.Pending)
                dispatchState = if (accepted) DispatchState.Accepted else DispatchState.Rejected
                (this as Object).notifyAll()
            }
        }

        final override fun run() {
            if (!awaitAcceptedEntry()) return
            runTask()
            onTaskReturned()
        }

        private fun awaitAcceptedEntry(): Boolean {
            var interrupted = false
            val mayEnter = synchronized(this) {
                if (dispatchState == DispatchState.Pending && Thread.currentThread() === submittingThread) {
                    dispatchState = DispatchState.Reentrant
                    (this as Object).notifyAll()
                }
                while (dispatchState == DispatchState.Pending) {
                    try {
                        (this as Object).wait()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (dispatchState != DispatchState.Accepted) return@synchronized false
                dispatchState = DispatchState.Entered
                true
            }
            if (interrupted) Thread.currentThread().interrupt()
            return mayEnter
        }

        protected abstract fun runTask()
        protected abstract fun onTaskReturned()
    }

    private abstract inner class CutoffAwareOperation : EncoderOperation() {
        abstract fun executeEntered()
        abstract fun reportResult()

        override fun runTask() {
            val mayEnter = synchronized(gate) {
                check(reservedOperation === this)
                !retirementRequested
            }
            if (!mayEnter) {
                settleCutoffBeforeEntry()
                return
            }
            try {
                executeEntered()
            } catch (failure: Exception) {
                recordOrdinaryFailure(failure)
            }
        }

        open fun settleCutoffBeforeEntry() = Unit

        abstract fun recordOrdinaryFailure(failure: Exception)

        /** Clears the owner reservation before invoking the result callback outside the gate. */
        override fun onTaskReturned() {
            val cutoff = synchronized(gate) {
                check(reservedOperation === this)
                reservedOperation = null
                retirementRequested
            }
            try {
                reportResult()
            } finally {
                if (cutoff) tryStartPhysicalRetirement()
            }
        }
    }

    private inner class PreparationOperation(
        private val layout: Rgba8888Layout,
        private val onPreparationResult: (EncoderInputFailure?) -> Unit,
    ) : CutoffAwareOperation() {
        private var reportCutoff = true
        private var preparationFailure: EncoderInputFailure? = null

        override fun executeEntered() {
            preparationFailure = prepareRuntimeForLayout(layout)
            synchronized(gate) {
                reportCutoff = retirementRequested
                preparationSucceeded = !reportCutoff && preparationFailure == null
            }
        }

        override fun recordOrdinaryFailure(failure: Exception) {
            preparationFailure = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
            reportCutoff = false
        }

        override fun reportResult() {
            onPreparationResult(if (reportCutoff) preparationCutoffFailure() else preparationFailure)
        }
    }

    /**
     * An entered attempt can finish and detach its payload during cutoff. Cutoff observed at the result check
     * suppresses that result. JPEG output checks its own cutoff before using a result reported after release
     * of the reservation.
     */
    private inner class ProductionOperation(
        private val production: JpegProductionAttempt,
        private val onEncodingResult: EncodingResultCallback,
    ) : CutoffAwareOperation() {
        private var result: EncodingResult = EncodingResult.SuppressedByCutoff

        override fun executeEntered() {
            production.execute(clock)
            result = resolveEncodingResult(production)
            if (synchronized(gate) { retirementRequested }) result = EncodingResult.SuppressedByCutoff
        }

        override fun settleCutoffBeforeEntry() {
            val skipFailure = try {
                production.skipBeforeEntry()
                null
            } catch (failure: Exception) {
                failure
            }
            settleProductionResources(production, skipFailure)?.let { failure ->
                result = EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, failure)
            }
        }

        override fun recordOrdinaryFailure(failure: Exception) {
            settleProductionResources(production, failure)
            result = EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, failure)
        }

        override fun reportResult() {
            onEncodingResult.onResult(result)
        }
    }

    private inner class RetirementOperation : EncoderOperation() {
        private var physicalRetirementResult: Result<Unit>? = null

        override fun runTask() {
            physicalRetirementResult = try {
                val failure = retireInstalledRuntime()
                if (failure == null) Result.success(Unit) else Result.failure(failure)
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }

        override fun onTaskReturned() {
            completeRetirement(checkNotNull(physicalRetirementResult), expectedOperation = this)
        }
    }

    private val gate: Any = Any()
    private var retirementRequested: Boolean = false
    private var retirementResultCallback: ((Result<Unit>) -> Unit)? = null
    private var retirementResult: Result<Unit>? = null
    private var reservedOperation: EncoderOperation? = null
    private var runtime: EncoderRuntime? = null
    private var preparationSucceeded: Boolean = false
    private var sessionNativeHealth: NativeHealthCell? = null
    private var activeInput: JpegEncodingInput? = null

    internal fun tryBorrow(): EncoderInputResult = synchronized(gate) {
        if (retirementRequested || reservedOperation != null || activeInput != null || !preparationSucceeded) {
            return@synchronized EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        }
        val exactRuntime = runtime
            ?: return@synchronized EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        val input = try {
            exactRuntime.lendCarrier(this)
        } catch (failure: Exception) {
            return@synchronized EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        } ?: return@synchronized EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        activeInput = input
        input
    }

    internal fun discardInput(input: JpegEncodingInput): EncodingInputSettlement.Immediate {
        val exact = synchronized(gate) {
            val candidate = activeInput
                ?: return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
            if (candidate !== input) {
                return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
            }
            candidate
        }
        val settled = try {
            exact.carrier.settleCaptureLoan(exact, CaptureLoanDisposition.Discarded)
        } catch (failure: Exception) {
            return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        if (settled !== exact) {
            return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        }
        return finishSynchronousInputSettlement(exact, EncodingInputSettlement.Settled)
    }

    /**
     * Accepts the exact active loan. On definitive submission failure, attempts to settle it inline without calling
     * [onEncodingResult]. [EncodingInputSettlement.Transferred] records worker acceptance and transfers settlement
     * and reporting to this owner. The callback can run before this call returns.
     *
     * An accepted operation still checks the cutoff fence at worker entry. If fenced, it skips the codec and
     * attempts cleanup before reporting.
     */
    internal fun submitEncoding(
        input: JpegEncodingInput,
        jpegQuality: Int,
        onEncodingResult: EncodingResultCallback,
    ): EncodingInputSettlement {
        val exact = synchronized(gate) {
            val candidate = activeInput
                ?: return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
            if (candidate !== input) {
                return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
            }
            candidate
        }
        val settled = try {
            exact.carrier.settleCaptureLoan(exact, CaptureLoanDisposition.Filled)
        } catch (failure: Exception) {
            return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure)
        }
        if (settled !== exact) {
            return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
        }
        if (synchronized(gate) { retirementRequested }) {
            return settleReadyInputAfterCutoff(exact)
        }
        if (jpegQuality !in JpegOptions.QUALITY_RANGE) {
            return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, null))
        }
        return prepareAndSubmitProduction(exact, jpegQuality, onEncodingResult)
    }

    /**
     * Fences admission immediately. Outstanding loans and operations keep their exact settlement obligations.
     * Carrier release requires an idle carrier and settled Bitmap ownership. When provided, [onRetirementResult]
     * receives the recorded physical retirement outcome as soon as it is available.
     */
    internal fun requestRetirement(onRetirementResult: ((Result<Unit>) -> Unit)? = null) {
        val completed = synchronized(gate) {
            if (retirementRequested && onRetirementResult == null) return
            retirementRequested = true
            val result = retirementResult
            if (result == null && onRetirementResult != null) {
                check(retirementResultCallback == null)
                retirementResultCallback = onRetirementResult
            }
            result
        }
        if (completed == null) tryStartPhysicalRetirement() else onRetirementResult?.invoke(completed)
    }

    private fun dispatchReservedOperation(operation: CutoffAwareOperation, inputToRestoreOnRejection: JpegEncodingInput? = null): Boolean {
        val accepted = try {
            operation.dispatch()
        } catch (failure: Exception) {
            rollbackUnacceptedSubmission(operation, inputToRestoreOnRejection)
            throw failure
        }
        if (accepted) return true

        rollbackUnacceptedSubmission(operation, inputToRestoreOnRejection)
        return false
    }

    private fun rollbackUnacceptedSubmission(operation: CutoffAwareOperation, inputToRestore: JpegEncodingInput?) {
        synchronized(gate) {
            check(this.reservedOperation === operation)
            this.reservedOperation = null
            if (inputToRestore != null) {
                check(activeInput == null)
                activeInput = inputToRestore
            }
        }
    }

    private fun prepareRuntimeForLayout(layout: Rgba8888Layout): EncoderInputFailure? {
        val installedRuntime = synchronized(gate) { runtime }
        if (installedRuntime != null) {
            if (installedRuntime.canReuseForLayout(layout)) return null
            if (installedRuntime.canPrepareFrameworkBitmap(layout)) {
                if (synchronized(gate) { retirementRequested }) return preparationCutoffFailure()
                return prepareAndInstallFrameworkBitmapOwner(installedRuntime)
            }
        }
        installedRuntime?.let { runtimeToRetire ->
            val retirementFailure = retireRuntime(runtimeToRetire)
            retirementFailure?.let { retirementCause ->
                return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, retirementCause)
            }
            synchronized(gate) {
                if (runtime === runtimeToRetire) {
                    runtime = null
                }
            }
        }

        // Old-layout cleanup can overlap cutoff. Claim successor setup only after that cleanup and a fresh fence check.
        val knownNativeHealth = synchronized(gate) {
            if (retirementRequested) return preparationCutoffFailure()
            sessionNativeHealth
        }
        val carrierDecision = EncoderRuntime.decideCarrierAllocation(backendMode, knownNativeHealth, nativeJpeg)
        synchronized(gate) {
            carrierDecision.nativeHealthCell?.let { returned ->
                val existing = sessionNativeHealth
                check(existing == null || existing === returned)
                sessionNativeHealth = returned
            }
        }
        (carrierDecision as? CarrierAllocationDecision.Failed)?.let {
            return EncoderInputFailure(it.problem, it.cause)
        }
        val creation = when (carrierDecision) {
            is CarrierAllocationDecision.AllocateNativeCarrier ->
                EncoderRuntime.allocateNativeRuntime(layout, carrierDecision, NativeMallocCarrier(layout, nativeJpeg))

            is CarrierAllocationDecision.AllocateManagedCarrier ->
                EncoderRuntime.allocateManagedRuntime(layout, ManagedDirectCarrier(layout))

            is CarrierAllocationDecision.Failed -> error("handled above")
        }
        val createdRuntime = when (creation) {
            is EncoderRuntimeCreation.Created -> creation.runtime
            is EncoderRuntimeCreation.Failed -> {
                creation.retainedRuntime?.let { synchronized(gate) { runtime = it } }
                return EncoderInputFailure(creation.problem, creation.cause)
            }
        }
        if (createdRuntime.backendState !is EncoderBackendState.NativeOnNativeCarrier) {
            val frameworkFailure = prepareAndInstallFrameworkBitmapOwner(createdRuntime)
            frameworkFailure?.let { return it }
        }
        synchronized(gate) {
            runtime = createdRuntime
        }
        return null
    }

    private fun preparationCutoffFailure(): EncoderInputFailure =
        EncoderInputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("JPEG preparation was closed"))

    private fun prepareAndInstallFrameworkBitmapOwner(exactRuntime: EncoderRuntime): EncoderInputFailure? {
        return when (val creation = exactRuntime.prepareFrameworkBitmapOwner(exactRuntime.newFrameworkBitmapOwnerCandidate())) {
            is FrameworkBitmapOwner.Creation.Created -> {
                check(exactRuntime.installFrameworkBitmapOwner(creation))
                null
            }

            is FrameworkBitmapOwner.Creation.Failed -> {
                if (creation.retainedOwner != null) check(exactRuntime.retainFailedFrameworkBitmapOwner(creation))
                synchronized(gate) {
                    if (runtime !== exactRuntime) {
                        exactRuntime.markRetirementOnly()
                        runtime = exactRuntime
                    }
                }
                EncoderInputFailure(creation.problem, creation.cause)
            }
        }
    }

    /**
     * A transaction constructor's [OutOfMemoryError] becomes resource exhaustion only after the ready loan settles.
     * An [Exception] from constructing the backend attempt triggers a settlement attempt and internal failure.
     * Other failures at either construction boundary propagate with the ready loan retained.
     */
    private fun prepareAndSubmitProduction(
        exact: JpegEncodingInput,
        jpegQuality: Int,
        onEncodingResult: EncodingResultCallback,
    ): EncodingInputSettlement {
        val exactRuntime = synchronized(gate) { runtime }
            ?: return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, null))
        val healthCell = synchronized(gate) { sessionNativeHealth }
            ?: return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, null))
        val production = when (exactRuntime.backendState) {
            is EncoderBackendState.NativeOnNativeCarrier -> {
                val transaction = try {
                    productionFactory.createNativeTransaction()
                } catch (failure: OutOfMemoryError) {
                    return finishSynchronousInputSettlement(
                        exact,
                        discardReadyInputOnFailure(exact, failure, ScreenCaptureProblem.ResourceExhausted),
                    )
                }
                try {
                    productionFactory.createNativeProduction(
                        runtime = exactRuntime,
                        expectedInput = exact,
                        transaction = transaction,
                        jpegQuality = jpegQuality,
                        healthCell = healthCell,
                        nativeJpeg = nativeJpeg,
                    )
                } catch (failure: Exception) {
                    return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, failure))
                }
            }

            is EncoderBackendState.Framework -> {
                val transaction = try {
                    productionFactory.createFrameworkTransaction()
                } catch (failure: OutOfMemoryError) {
                    return finishSynchronousInputSettlement(
                        exact,
                        discardReadyInputOnFailure(exact, failure, ScreenCaptureProblem.ResourceExhausted),
                    )
                }
                try {
                    productionFactory.createFrameworkProduction(
                        runtime = exactRuntime,
                        expectedInput = exact,
                        transaction = transaction,
                        jpegQuality = jpegQuality,
                    )
                } catch (failure: Exception) {
                    return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, failure))
                }
            }
        } ?: return finishSynchronousInputSettlement(exact, discardReadyInputOnFailure(exact, null))

        // The exact ready loan excludes other operations until this handoff.
        val productionOperation = synchronized(gate) {
            if (retirementRequested) null
            else ProductionOperation(production, onEncodingResult).also {
                activeInput = null
                reservedOperation = it
            }
        }
        if (productionOperation == null) {
            val failure = settleProductionResources(production, cause = null)
            return finishSynchronousInputSettlement(
                exact,
                if (failure == null) EncodingInputSettlement.Settled else
                    EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure),
            )
        }
        val accepted = try {
            dispatchReservedOperation(productionOperation, inputToRestoreOnRejection = exact)
        } catch (failure: Exception) {
            return settleUnacceptedProduction(exact, production, failure)
        }
        if (accepted) return EncodingInputSettlement.Transferred
        return settleUnacceptedProduction(exact, production, null)
    }

    private fun finishSynchronousInputSettlement(
        exact: JpegEncodingInput,
        settlement: EncodingInputSettlement.Immediate,
    ): EncodingInputSettlement.Immediate {
        val cutoff = synchronized(gate) {
            if (activeInput !== exact) {
                return EncoderInputFailure(ScreenCaptureProblem.InternalFailure, null)
            }
            activeInput = null
            retirementRequested
        }
        if (cutoff) tryStartPhysicalRetirement()
        return settlement
    }

    private fun discardReadyInputOnFailure(
        exact: JpegEncodingInput,
        cause: Throwable?,
        failureProblem: ScreenCaptureProblem = ScreenCaptureProblem.InternalFailure,
    ): EncoderInputFailure {
        return try {
            val discarded = exact.carrier.discardReady(exact)
            if (discarded === exact) {
                EncoderInputFailure(failureProblem, cause)
            } else {
                EncoderInputFailure(ScreenCaptureProblem.InternalFailure, cause ?: encodingSettlementUnproved)
            }
        } catch (failure: Exception) {
            EncoderInputFailure(ScreenCaptureProblem.InternalFailure, cause ?: failure)
        }
    }

    private fun settleReadyInputAfterCutoff(exact: JpegEncodingInput): EncodingInputSettlement {
        val failure = try {
            encodingSettlementUnproved.takeUnless { exact.carrier.discardReady(exact) === exact }
        } catch (cause: Exception) {
            cause
        }
        return finishSynchronousInputSettlement(
            exact,
            if (failure == null) EncodingInputSettlement.Settled else
                EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure),
        )
    }

    private fun settleUnacceptedProduction(
        exact: JpegEncodingInput,
        production: JpegProductionAttempt,
        cause: Throwable?,
    ): EncodingInputSettlement {
        val failure = settleProductionResources(production, cause)
        return finishSynchronousInputSettlement(
            exact,
            EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure ?: cause),
        )
    }

    private fun settleProductionResources(production: JpegProductionAttempt, cause: Throwable?): Throwable? {
        return try {
            val physicalFailure = production.settleResources()
            val payloadDetachFailure = if (production.hasRecordedResult) production.detachTransactionPayload() else null
            cause ?: physicalFailure ?: payloadDetachFailure
        } catch (failure: Exception) {
            cause ?: failure
        }
    }

    /**
     * Detaches the transaction's reference to any committed payload before reporting the result to JPEG output. A safely
     * settled native compressor rejection disables native health and returns [EncodingResult.TargetReadinessInvalidated]
     * only while the exact runtime and health cell still belong to this open session. Framework readiness requires
     * a successful later input layout preparation.
     */
    private fun resolveEncodingResult(production: JpegProductionAttempt): EncodingResult {
        val payloadDetachFailure = production.detachTransactionPayload()
        if (payloadDetachFailure != null) {
            return EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, payloadDetachFailure)
        }
        return when (production) {
            is FrameworkJpegProduction -> when (val jpeg = checkNotNull(production.result)) {
                is FrameworkJpegResult.Success -> EncodingResult.Encoded(jpeg.payload, jpeg.encodeDurationNanos)
                is FrameworkJpegResult.Failure -> when (jpeg.failureKind) {
                    FrameworkJpegResult.FailureKind.CompressionRejected -> EncodingResult.CompressionRejected
                    FrameworkJpegResult.FailureKind.ResourceExhausted -> EncodingResult.Failed(ScreenCaptureProblem.ResourceExhausted, jpeg.cause)
                    FrameworkJpegResult.FailureKind.InternalFailure -> EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, jpeg.cause)
                }

                is FrameworkJpegResult.SkippedBeforeEntry -> EncodingResult.SuppressedByCutoff
            }

            is NativeJpegProduction -> with(checkNotNull(production.result)) {
                when (requireDisposition()) {
                    NativeJpegDisposition.AfterProductionEntry.CompleteTransfer ->
                        EncodingResult.Encoded(checkNotNull(payload), encodeDurationNanos)

                    NativeJpegDisposition.AfterProductionEntry.SafeCompressorRejection -> {
                        val targetReadinessInvalidated = synchronized(gate) {
                            !(retirementRequested || runtime !== production.runtime || sessionNativeHealth !== production.healthCell) && production.healthCell.disable() && production.runtime.switchNativeToFramework()
                        }
                        if (targetReadinessInvalidated) EncodingResult.TargetReadinessInvalidated
                        else EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, null)
                    }

                    NativeJpegDisposition.AfterProductionEntry.ResourceExhausted ->
                        EncodingResult.Failed(ScreenCaptureProblem.ResourceExhausted, null)

                    NativeJpegDisposition.AfterProductionEntry.UnsafeInternalFailure ->
                        EncodingResult.Failed(ScreenCaptureProblem.InternalFailure, null)

                    NativeJpegDisposition.SkippedBeforeEntry -> EncodingResult.SuppressedByCutoff
                }
            }
        }
    }

    /**
     * Completes inline when there is no runtime. A definitive worker submission failure keeps the owned resources
     * rooted and records a failed retirement outcome.
     */
    private fun tryStartPhysicalRetirement() {
        val retirementOperation = synchronized(gate) {
            if (!retirementRequested || retirementResult != null || reservedOperation != null || activeInput != null) return
            if (runtime == null) null else RetirementOperation().also { reservedOperation = it }
        }
        if (retirementOperation == null) {
            completeRetirement(Result.success(Unit))
            return
        }
        val failure = try {
            if (retirementOperation.dispatch()) return
            IllegalStateException("JPEG retirement was rejected")
        } catch (failure: Exception) {
            failure
        }
        completeRetirement(Result.failure(failure), expectedOperation = retirementOperation)
    }

    private fun completeRetirement(result: Result<Unit>, expectedOperation: RetirementOperation? = null) {
        val callback = synchronized(gate) {
            if (expectedOperation == null && retirementResult != null) return
            check(reservedOperation === expectedOperation && retirementResult == null)
            retirementResult = result
            reservedOperation = null
            retirementResultCallback.also { retirementResultCallback = null }
        }
        callback?.invoke(result)
    }

    private fun retireInstalledRuntime(): Throwable? {
        val exactRuntime = synchronized(gate) { runtime } ?: return null
        val failure = retireRuntime(exactRuntime)
        if (failure == null) synchronized(gate) {
            if (runtime === exactRuntime) {
                runtime = null
            }
        }
        return failure
    }

    private fun retireRuntime(exactRuntime: EncoderRuntime): Throwable? {
        when (val frameworkRetirement = exactRuntime.retireFrameworkBitmapOwner()) {
            EncodingRetirement.Closed -> Unit
            is EncodingRetirement.Retained -> return frameworkRetirement.cause ?: encodingSettlementUnproved
        }
        return when (val carrierRetirement = exactRuntime.retireCarrier()) {
            EncodingRetirement.Closed -> null
            is EncodingRetirement.Retained -> carrierRetirement.cause ?: encodingSettlementUnproved
        }
    }
}
