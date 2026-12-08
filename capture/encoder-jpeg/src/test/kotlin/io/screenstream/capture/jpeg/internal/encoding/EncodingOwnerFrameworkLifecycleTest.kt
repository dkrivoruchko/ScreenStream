package io.screenstream.capture.jpeg.internal.encoding

import android.graphics.Bitmap
import android.os.Build
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.verify
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import io.screenstream.capture.jpeg.internal.encoding.production.DefaultEncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.production.EncodingProductionFactory
import io.screenstream.capture.jpeg.internal.encoding.transaction.FrameworkEncodedTransaction
import io.screenstream.capture.jpeg.internal.encoding.transaction.ManagedEncodedTransaction
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.jpeg.internal.storage.ImmutableEncodedPayload
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchOutcome
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class EncodingOwnerFrameworkLifecycleTest {
    // Verification: ENC-05
    // Verification: ENC-06
    @Test
    fun retirementWaitsForFrameworkCompressionAndRetiresBitmapBeforeCarrier() {
        val layout = Rgba8888Layout.create(2, 2)
        val bitmap = spyk(Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888))
        val compressionEntered = CountDownLatch(1)
        val compressionMayReturn = CountDownLatch(1)
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, any(), any()) } answers {
            compressionEntered.countDown()
            assertTrue(compressionMayReturn.await(5L, TimeUnit.SECONDS), "Held Framework compression was not released")
            callOriginal()
        }
        try {
            mockkStatic(Bitmap::class) {
                every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
                ControlledNonInlineDispatcher().use { dispatcher ->
                    val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
                    var worker: ControlledNonInlineDispatcher.TaskHandle? = null
                    try {
                        prepareReadyJpegLayout(owner, dispatcher, layout)
                        val input = requireInput(owner)
                        val result = RecordingEncodingResultCallback()
                        val retirement = RecordingRetirement()
                        every { bitmap.recycle() } answers {
                            assertTrue(input.carrier.isIdle)
                            callOriginal()
                        }
                        fillOpaqueRgba(input)
                        val settlement = input.submitForEncoding(80) { outcome ->
                            assertTrue(input.carrier.isIdle)
                            result.onResult(outcome)
                        }
                        assertSame(EncodingInputSettlement.Transferred, settlement)
                        worker = checkNotNull(dispatcher.scheduleNextAcceptedTask())
                        assertTrue(compressionEntered.await(5L, TimeUnit.SECONDS), "Framework compression did not enter")

                        owner.requestRetirement(retirement::record)
                        result.assertNoResultReported()
                        retirement.assertPending()
                        assertFalse(bitmap.isRecycled)
                        assertFalse(input.carrier.isIdle)
                        assertInputBorrowFails(owner)
                        assertPreparationRejected(owner, layout)

                        compressionMayReturn.countDown()
                        worker.awaitSuccessfulCompletion()
                        result.assertReturnedExactlyOnce(EncodingResult.SuppressedByCutoff)
                        retirement.assertPending()
                        assertFalse(bitmap.isRecycled)
                        assertTrue(input.carrier.isIdle)

                        runNextAcceptedTaskToCompletion(dispatcher)
                        retirement.requireResult().getOrThrow()
                        verify(exactly = 1) { bitmap.recycle() }
                        assertTrue(bitmap.isRecycled)
                        assertNull(input.carrier.lend(owner))
                        result.assertReturnedExactlyOnce(EncodingResult.SuppressedByCutoff)
                    } finally {
                        compressionMayReturn.countDown()
                        worker?.awaitCompletion()
                        owner.requestRetirement()
                        drainAcceptedTasks(dispatcher)
                    }
                }
            }
        } finally {
            clearMocks(bitmap, answers = true)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    // Verification: ENC-05
    @Test
    fun preparationSubmissionRejectionWithoutCauseReportsFailureInlineAndAllowsRetry() {
        exercisePreparationSubmissionFailure(DispatchOutcome.Reject, expectedCause = null)
    }

    // Verification: ENC-05
    @Test
    fun preparationSubmissionRejectionWithCauseReportsExactCauseAndAllowsRetry() {
        val cause = IllegalStateException("preparation dispatch failed")
        exercisePreparationSubmissionFailure(DispatchOutcome.Throw(cause), expectedCause = cause)
    }

    private fun exercisePreparationSubmissionFailure(outcome: DispatchOutcome, expectedCause: Throwable?) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(2, 2)
            val owner = EncodingOwner(dispatcher, { error("preparation read the codec clock") }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
            val rejected = RecordingPreparation()
            dispatcher.enqueue(outcome)

            owner.prepare(layout, onPreparationResult = rejected::record)
            val failed = rejected.requireFailure()
            if (expectedCause == null) {
                assertEquals("JPEG preparation was rejected", failed.cause?.message)
            } else {
                assertSame(expectedCause, failed.cause)
            }
            assertNull(dispatcher.scheduleNextAcceptedTask())

            prepareReadyJpegLayout(owner, dispatcher, layout)
            assertSame(EncodingInputSettlement.Settled, requireInput(owner).discard())
            assertSame(failed, rejected.requireFailure())
            retireReadyOwner(owner, dispatcher)
        }
    }

    // Verification: ENC-05
    @Test
    fun inlineCodecDispatchCannotEnterPreparationAndAllowsRetry() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(widthPx = 2, heightPx = 2)
            var invokeInline = true
            var dispatchFailure: Exception? = null
            val owner = EncodingOwner(
                { task ->
                    if (invokeInline) {
                        task.run()
                        dispatchFailure?.let { throw it }
                        true
                    } else {
                        dispatcher.tryDispatch(task)
                    }
                },
                clock = { 0L },
                backendMode = JpegBackendMode.FrameworkOnly,
                output = JpegOutput(JpegOptions()),
            )
            for (failure in listOf(null, IllegalStateException("dispatch failed after reentrant entry"))) {
                dispatchFailure = failure
                val rejected = RecordingPreparation()
                owner.prepare(layout, onPreparationResult = rejected::record)
                assertEquals(
                    "NonInlineDispatcher invoked a task reentrantly on the calling thread",
                    rejected.requireFailure().cause?.message,
                )
                assertInputBorrowFails(owner)
            }
            invokeInline = false
            prepareReadyJpegLayout(owner, dispatcher, layout)
            assertSame(EncodingInputSettlement.Settled, requireInput(owner).discard())
            retireReadyOwner(owner, dispatcher)
        }
    }

    // Verification: ENC-05
    @Test
    fun earlyProductionWaitsForDispatchAndRejectedWorkStillRetires() {
        val dispatchFailure = IllegalStateException("dispatch failed after the worker arrived")
        for (outcome in listOf(DispatchOutcome.Accept, DispatchOutcome.Reject, DispatchOutcome.Throw(dispatchFailure))) {
            ControlledNonInlineDispatcher().use { dispatcher ->
                val layout = Rgba8888Layout.create(2, 2)
                val result = RecordingEncodingResultCallback()
                val retirement = RecordingRetirement()
                val clockReads = AtomicInteger()
                lateinit var owner: EncodingOwner
                lateinit var earlyTask: ControlledNonInlineDispatcher.TaskHandle
                var enterEarly = false
                val earlyDispatcher = NonInlineDispatcher { task ->
                    check(dispatcher.tryDispatch(task))
                    if (!enterEarly) return@NonInlineDispatcher true
                    enterEarly = false

                    earlyTask = checkNotNull(dispatcher.scheduleNextAcceptedTask())
                    awaitDispatchWait(earlyTask)
                    result.assertNoResultReported()
                    assertEquals(0, clockReads.get())
                    if (outcome !== DispatchOutcome.Accept) {
                        owner.requestRetirement(retirement::record)
                        retirement.assertPending()
                    }
                    when (outcome) {
                        DispatchOutcome.Accept -> true
                        DispatchOutcome.Reject -> false
                        is DispatchOutcome.Throw -> throw outcome.failure
                    }
                }
                owner = EncodingOwner(
                    earlyDispatcher,
                    clock = { clockReads.getAndIncrement().toLong() },
                    output = JpegOutput(),
                    backendMode = JpegBackendMode.FrameworkOnly,
                )
                prepareReadyJpegLayout(owner, dispatcher, layout)
                val input = requireInput(owner)
                fillOpaqueRgba(input)

                enterEarly = true
                val settlement = input.submitForEncoding(jpegQuality = 80, onEncodingResult = result)
                earlyTask.awaitSuccessfulCompletion()

                if (outcome === DispatchOutcome.Accept) {
                    assertSame(EncodingInputSettlement.Transferred, settlement)
                    assertIs<EncodingResult.Encoded>(result.requireSingleReportedResult())
                    retireReadyOwner(owner, dispatcher)
                } else {
                    assertInputSettlementFailedInternally(settlement, (outcome as? DispatchOutcome.Throw)?.failure)
                    result.assertNoResultReported()
                    assertEquals(0, clockReads.get())
                    retirement.assertPending()
                    runNextAcceptedTaskToCompletion(dispatcher)
                    retirement.requireResult().getOrThrow()
                    assertNull(dispatcher.scheduleNextAcceptedTask())
                }
            }
        }
    }

    // Verification: ENC-05
    @Test
    fun returnedOperationCannotClearSuccessorReservedDuringResultCallback() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(2, 2)
            val owner = EncodingOwner(dispatcher, clock = { 0L }, output = JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
            val first = RecordingPreparation()
            val next = RecordingPreparation()
            val callbackEntered = CountDownLatch(1)
            val releaseCallback = CountDownLatch(1)
            owner.prepare(layout) {
                first.record(it)
                callbackEntered.countDown()
                assertTrue(releaseCallback.await(5L, TimeUnit.SECONDS))
            }
            val firstTask = checkNotNull(dispatcher.scheduleNextAcceptedTask())
            try {
                assertTrue(callbackEntered.await(5L, TimeUnit.SECONDS))
                first.requireResult().requireReady()
                owner.prepare(layout, onPreparationResult = next::record)
                next.assertPending()

            } finally {
                releaseCallback.countDown()
                firstTask.awaitSuccessfulCompletion()
            }
            first.requireResult().requireReady()
            assertInputBorrowFails(owner)
            next.assertPending()
            runNextAcceptedTaskToCompletion(dispatcher)
            next.requireResult().requireReady()
            assertSame(EncodingInputSettlement.Settled, requireInput(owner).discard())
            retireReadyOwner(owner, dispatcher)
        }
    }

    // Verification: ENC-05
    @Test
    fun errorFromAcceptedProductionRetainsItsReservationAndDefersRetirement() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(2, 2)
            val failure = AssertionError("uncontained codec failure")
            val owner = EncodingOwner(dispatcher, clock = { throw failure }, output = JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
            prepareReadyJpegLayout(owner, dispatcher, layout)
            val input = requireInput(owner)
            fillOpaqueRgba(input)
            val returned = RecordingEncodingResultCallback()

            assertSame(EncodingInputSettlement.Transferred, input.submitForEncoding(jpegQuality = 80, onEncodingResult = returned))
            val task = checkNotNull(dispatcher.scheduleNextAcceptedTask())
            assertSame(failure, task.awaitCompletion())

            assertFalse(input.carrier.isIdle)
            assertPreparationRejected(owner, layout)
            val attemptsBefore = dispatcher.dispatchAttempts()
            val retirement = RecordingRetirement()
            owner.requestRetirement(retirement::record)
            assertEquals(attemptsBefore, dispatcher.dispatchAttempts())
            retirement.assertPending()
            assertNull(input.carrier.lend(owner))
            returned.assertNoResultReported()
        }
    }

    // Verification: ENC-05
    @Test
    fun equalFrameworkPreparationReturnsReadyTwiceAndPreservesSettledCarrierIdentity() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(widthPx = 2, heightPx = 2)
            val owner = EncodingOwner(
                dispatcher,
                clock = { throw AssertionError("preparation read the production clock") },
                backendMode = JpegBackendMode.FrameworkOnly,
                output = JpegOutput(JpegOptions()),
            )
            val firstLoan = AtomicReference<JpegEncodingInput?>()
            owner.prepare(layout) { result ->
                // Borrowing in the callback verifies that preparation has already cleared the owner's reservation.
                result.requireReady()
                val input = (owner.tryBorrow() as? JpegEncodingInput) ?: error("Prepared target did not lend an input")
                assertWritableBufferLayout(input, layout)
                assertSame(EncodingInputSettlement.Settled, input.discard())
                check(firstLoan.compareAndSet(null, input))
            }
            assertNull(firstLoan.get())
            runNextAcceptedTaskToCompletion(dispatcher)
            val firstInput = checkNotNull(firstLoan.get())

            val equalLayout = Rgba8888Layout.create(2, 2)
            prepareReadyJpegLayout(owner, dispatcher, equalLayout)
            val secondInput = owner.tryBorrow()
                    as? JpegEncodingInput ?: error("Prepared target did not lend an input")
            assertNotSame(firstInput, secondInput)
            assertSame(firstInput.carrier, secondInput.carrier)
            assertSame(firstInput.buffer, secondInput.buffer)
            assertWritableBufferLayout(secondInput, layout)
            assertSame(EncodingInputSettlement.Settled, secondInput.discard())
            retireReadyOwner(owner, dispatcher)
        }
    }

    // Verification: ENC-05
    // Verification: ENC-06
    @Test
    fun preparationRetryRecyclesRetainedInvalidBitmapAndRestoresReadiness() {
        val layout = Rgba8888Layout.create(2, 2)
        val invalid = spyk(Bitmap.createBitmap(layout.widthPx + 1, layout.heightPx, Bitmap.Config.ARGB_8888))
        val valid = Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        val allocations = AtomicInteger()
        try {
            mockkStatic(Bitmap::class) {
                every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } answers {
                    when (allocations.getAndIncrement()) {
                        0 -> invalid
                        1 -> {
                            assertTrue(invalid.isRecycled, "The rejected Bitmap must recycle before reallocation")
                            valid
                        }

                        else -> throw AssertionError("Unexpected Framework Bitmap allocation")
                    }
                }
                ControlledNonInlineDispatcher().use { dispatcher ->
                    val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
                    val failed = checkNotNull(prepareJpegLayout(owner, dispatcher, layout))
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertTrue(failed.cause is IllegalStateException)
                    assertInputBorrowFails(owner)
                    assertFalse(invalid.isRecycled)

                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val recovered = requireInput(owner)
                    assertWritableBufferLayout(recovered, layout)
                    assertSame(EncodingInputSettlement.Settled, recovered.discard())
                    assertTrue(invalid.isRecycled)

                    retireReadyOwner(owner, dispatcher)
                    verify(exactly = 1) { invalid.recycle() }
                    assertTrue(valid.isRecycled)
                }
            }
        } finally {
            if (!invalid.isRecycled) invalid.recycle()
            if (!valid.isRecycled) valid.recycle()
        }
    }

    // Verification: ENC-06
    @Test
    fun bitmapRecycleExceptionBlocksShapeReplacementAndIsNotRetried() {
        val oldLayout = Rgba8888Layout.create(2, 2)
        val newLayout = Rgba8888Layout.create(3, 2)
        val bitmap = spyk(Bitmap.createBitmap(oldLayout.widthPx, oldLayout.heightPx, Bitmap.Config.ARGB_8888))
        val recycleFailure = IllegalStateException("Bitmap recycle failed")
        every { bitmap.recycle() } throws recycleFailure
        try {
            mockkStatic(Bitmap::class) {
                every { Bitmap.createBitmap(oldLayout.widthPx, oldLayout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
                every { Bitmap.createBitmap(newLayout.widthPx, newLayout.heightPx, Bitmap.Config.ARGB_8888) } throws
                        AssertionError("Unproved recycle allowed successor Bitmap allocation")

                ControlledNonInlineDispatcher().use { dispatcher ->
                    val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
                    prepareReadyJpegLayout(owner, dispatcher, oldLayout)
                    val original = requireInput(owner)
                    assertSame(EncodingInputSettlement.Settled, original.discard())

                    val failed = checkNotNull(prepareJpegLayout(owner, dispatcher, newLayout))
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertSame(recycleFailure, failed.cause)
                    assertInputBorrowFails(owner)

                    val retirement = RecordingRetirement()
                    owner.requestRetirement(retirement::record)
                    runNextAcceptedTaskToCompletion(dispatcher)
                    assertSame(recycleFailure, retirement.requireResult().exceptionOrNull())
                    assertTrue(original.carrier.isIdle)
                    assertFalse(bitmap.isRecycled)
                    verify(exactly = 1) { bitmap.recycle() }
                    assertInputBorrowFails(owner)
                }
            }
        } finally {
            clearMocks(bitmap, answers = true)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    // Verification: ENC-05
    // Verification: ENC-06
    @Test
    fun cutoffDuringOldBitmapRetirementPreventsSuccessorLayoutSetup() {
        val oldLayout = Rgba8888Layout.create(2, 2)
        val newLayout = Rgba8888Layout.create(3, 2)
        val bitmap = spyk(Bitmap.createBitmap(oldLayout.widthPx, oldLayout.heightPx, Bitmap.Config.ARGB_8888))
        val recycleEntered = CountDownLatch(1)
        val recycleMayReturn = CountDownLatch(1)
        every { bitmap.recycle() } answers {
            recycleEntered.countDown()
            assertTrue(recycleMayReturn.await(5L, TimeUnit.SECONDS), "Held Bitmap recycle was not released")
            callOriginal()
        }
        try {
            mockkStatic(Bitmap::class) {
                every { Bitmap.createBitmap(oldLayout.widthPx, oldLayout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
                every { Bitmap.createBitmap(newLayout.widthPx, newLayout.heightPx, Bitmap.Config.ARGB_8888) } throws
                        AssertionError("Cutoff allowed successor Bitmap allocation")

                ControlledNonInlineDispatcher().use { dispatcher ->
                    val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
                    prepareReadyJpegLayout(owner, dispatcher, oldLayout)
                    val original = requireInput(owner)
                    assertSame(EncodingInputSettlement.Settled, original.discard())
                    val replacement = RecordingPreparation()
                    val retirement = RecordingRetirement()
                    owner.prepare(newLayout, onPreparationResult = replacement::record)
                    val worker = checkNotNull(dispatcher.scheduleNextAcceptedTask())
                    try {
                        assertTrue(recycleEntered.await(5L, TimeUnit.SECONDS), "Old Bitmap recycle did not enter")
                        assertInputBorrowFails(owner)
                        replacement.assertPending()

                        owner.requestRetirement(retirement::record)
                        retirement.assertPending()
                    } finally {
                        recycleMayReturn.countDown()
                        worker.awaitSuccessfulCompletion()
                    }

                    assertEquals("JPEG preparation was closed", replacement.requireFailure().cause?.message)
                    retirement.requireResult().getOrThrow()
                    assertTrue(bitmap.isRecycled)
                    assertNull(original.carrier.lend(owner))
                    assertInputBorrowFails(owner)
                }
            }
        } finally {
            clearMocks(bitmap, answers = true)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    // Verification: ENC-07
    // Verification: FWK-01
    @Test
    fun swallowedCompressionStreamFaultIsInternalAndAbortsBeforeCarrierRecovery() {
        exerciseFrameworkCompressionFailure(swallowStreamFault = true)
    }

    // Verification: ENC-05
    @Test
    fun cutoffBeforePreparationEntryReportsClosedFailureWhenQueuedWorkRuns() {
        val layout = Rgba8888Layout.create(2, 2)
        mockkStatic(Bitmap::class) {
            every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } throws
                    AssertionError("Fenced preparation tried to create a Bitmap")
            ControlledNonInlineDispatcher().use { dispatcher ->
                val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), backendMode = JpegBackendMode.FrameworkOnly)
                val preparation = RecordingPreparation()
                val retirement = RecordingRetirement()
                owner.prepare(layout, onPreparationResult = preparation::record)

                preparation.assertPending()
                assertPreparationRejected(owner, layout)
                assertInputBorrowFails(owner)

                owner.requestRetirement(retirement::record)
                preparation.assertPending()
                retirement.assertPending()
                runNextAcceptedTaskToCompletion(dispatcher)

                assertEquals("JPEG preparation was closed", preparation.requireFailure().cause?.message)
                retirement.requireResult().getOrThrow()
                assertInputBorrowFails(owner)
            }
        }
    }

    // Verification: ENC-01
    // Verification: ENC-02
    @Test
    @Config(
        manifest = Config.NONE,
        sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.O, Build.VERSION_CODES.CINNAMON_BUN],
    )
    fun frameworkOnlyEncodesOnSupportedSdkBandsWithoutNativeAccess() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(3, 2)
            val owner = EncodingOwner(
                dispatcher,
                clock = TwoSampleClock(startNanos = 100L, finishNanos = 137L),
                output = JpegOutput(),
                nativeJpeg = FailFastNativeJpegFacade,
                backendMode = JpegBackendMode.FrameworkOnly,
            )
            prepareReadyJpegLayout(owner, dispatcher, layout)
            val input = requireInput(owner)
            val result = RecordingEncodingResultCallback()
            fillOpaqueRgba(input)

            assertSame(EncodingInputSettlement.Transferred, input.submitForEncoding(80, result))
            result.assertNoResultReported()
            runNextAcceptedTaskToCompletion(dispatcher)

            val encoded = assertIs<EncodingResult.Encoded>(result.requireSingleReportedResult())
            assertEquals(37L, encoded.encodeDurationNanos)
            assertTrue(encoded.payload.byteCount > 0)
            val successor = requireInput(owner)
            assertSame(input.buffer, successor.buffer)
            assertSame(EncodingInputSettlement.Settled, successor.discard())
            retireReadyOwner(owner, dispatcher)
        }
    }

    // Verification: ENC-01
    @Test
    fun consumerlessJpegSubmissionsCompleteEachLoanOnce() {
        val layout = Rgba8888Layout.create(2, 2)
        val info = mockk<CaptureOutputInfo>()
        every { info.parameters } returns ScreenCaptureParameters.DEFAULT
        val revision = mockk<CaptureRevision>()
        every { revision.outputInfo } returns info
        every { revision.status } returns CaptureRevision.Status.Active
        val publications = mutableListOf<Runnable>()
        val output = JpegOutput(worker = { publications += it })
        output.attach(clock = { 0L }) { true }
        output.captureInputChanged(CaptureInputChange.Active(revision))

        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, clock = { 0L }, output = output, backendMode = JpegBackendMode.FrameworkOnly)
            prepareReadyJpegLayout(owner, dispatcher, layout)
            val receipts = List(2) { mutableListOf<TransferredInputResult>() }
            var previous: JpegEncodingInput? = null
            for (loanReceipts in receipts) {
                val input = requireInput(owner)
                previous?.let { first ->
                    assertNotSame(first, input)
                    assertSame(first.buffer, input.buffer)
                }
                previous = input
                fillOpaqueRgba(input)
                assertSame(
                    EncodingInputSettlement.Transferred,
                    input.submit(revision, presentationTimeNs = 0L) {
                        loanReceipts += it
                    },
                )
                assertTrue(loanReceipts.isEmpty())
                // Join the operation's runnable, including result reporting after it releases its reservation.
                runNextAcceptedTaskToCompletion(dispatcher)
                assertSame(EncodingInputSettlement.Settled, loanReceipts.single())
            }
            output.cutoff()
            retireReadyOwner(owner, dispatcher)
            publications.forEach(Runnable::run)
            assertEquals(2L, output.stats.value.committedFrameCount)
            assertEquals(List(2) { listOf<TransferredInputResult>(EncodingInputSettlement.Settled) }, receipts)
        }
    }

    // Verification: ENC-01
    // Verification: ENC-07
    // Verification: FWK-01
    @Test
    fun frameworkCompressionRejectionAbortsTransactionAndRelendsExactCarrier() {
        exerciseFrameworkCompressionFailure(swallowStreamFault = false)
    }

    private fun exerciseFrameworkCompressionFailure(swallowStreamFault: Boolean) {
        val layout = Rgba8888Layout.create(2, 2)
        val bitmap = spyk(Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888))
        val tentativeBytes = byteArrayOf(0x50, 0x41, 0x52, 0x54)
        val recoveredBytes = byteArrayOf(0x4E, 0x45, 0x57)
        var firstAttempt = true
        every { bitmap.compress(Bitmap.CompressFormat.JPEG, any(), any()) } answers {
            val output = thirdArg<OutputStream>()
            if (firstAttempt) {
                firstAttempt = false
                output.write(tentativeBytes)
                if (swallowStreamFault) {
                    assertFailsWith<RuntimeException> { output.write(tentativeBytes, -1, 1) }
                }
                false
            } else {
                output.write(recoveredBytes)
                true
            }
        }
        try {
            mockkStatic(Bitmap::class) {
                every { Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888) } returns bitmap
                ControlledNonInlineDispatcher().use { dispatcher ->
                    val factory = RecordingFrameworkProductionFactory()
                    val owner = EncodingOwner(
                        dispatcher,
                        clock = { 0L },
                        output = JpegOutput(),
                        nativeJpeg = FailFastNativeJpegFacade,
                        productionFactory = factory,
                        backendMode = JpegBackendMode.FrameworkOnly,
                    )
                    prepareReadyJpegLayout(owner, dispatcher, layout)
                    val rejected = requireInput(owner)
                    val rejectedResult = RecordingEncodingResultCallback()
                    fillOpaqueRgba(rejected)
                    assertSame(EncodingInputSettlement.Transferred, rejected.submitForEncoding(80, rejectedResult))
                    rejectedResult.assertNoResultReported()
                    runNextAcceptedTaskToCompletion(dispatcher)

                    val result = rejectedResult.requireSingleReportedResult()
                    if (swallowStreamFault) {
                        val failure = assertIs<EncodingResult.Failed>(result)
                        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                        assertNull(failure.cause)
                    } else {
                        assertSame(EncodingResult.CompressionRejected, result)
                    }
                    val aborted = checkNotNull(factory.firstTransaction)
                    assertEquals(tentativeBytes.size, aborted.acceptedByteCount)
                    assertAbortedWithoutPayload(aborted)

                    val recovered = requireInput(owner)
                    val recoveredResult = RecordingEncodingResultCallback()
                    assertNotSame(rejected, recovered)
                    assertSame(rejected.carrier, recovered.carrier)
                    assertSame(rejected.buffer, recovered.buffer)
                    fillOpaqueRgba(recovered)
                    assertSame(EncodingInputSettlement.Transferred, recovered.submitForEncoding(80, recoveredResult))
                    runNextAcceptedTaskToCompletion(dispatcher)

                    val encoded = assertIs<EncodingResult.Encoded>(recoveredResult.requireSingleReportedResult())
                    assertContentEquals(recoveredBytes, assertIs<ImmutableEncodedPayload>(encoded.payload).toByteArray())
                    retireReadyOwner(owner, dispatcher)
                }
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    // Verification: ENC-05
    // Verification: ENC-07
    @Test
    fun cutoffBeforeProductionEntryReportsSuppressedByCutoff() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(2, 2)
            val factory = RecordingFrameworkProductionFactory()
            val owner = EncodingOwner(
                dispatcher,
                clock = { throw AssertionError("Fenced production read the clock") },
                output = JpegOutput(),
                productionFactory = factory,
                backendMode = JpegBackendMode.FrameworkOnly,
            )
            prepareReadyJpegLayout(owner, dispatcher, layout)
            val returned = RecordingEncodingResultCallback()
            val retirement = RecordingRetirement()
            val input = requireInput(owner)
            val settlement = input.submitForEncoding(80) { result ->
                assertAbortedWithoutPayload(checkNotNull(factory.firstTransaction))
                assertTrue(input.carrier.isIdle)
                returned.onResult(result)
            }
            assertSame(EncodingInputSettlement.Transferred, settlement)

            owner.requestRetirement(retirement::record)
            returned.assertNoResultReported()
            retirement.assertPending()
            assertInputBorrowFails(owner)
            runNextAcceptedTaskToCompletion(dispatcher)

            returned.assertReturnedExactlyOnce(EncodingResult.SuppressedByCutoff)
            retirement.assertPending()
            runNextAcceptedTaskToCompletion(dispatcher)
            retirement.requireResult().getOrThrow()
            assertNull(input.carrier.lend(owner))
            assertInputBorrowFails(owner)
            returned.assertReturnedExactlyOnce(EncodingResult.SuppressedByCutoff)
        }
    }

    // Verification: ENC-05
    // Verification: ENC-07
    @Test
    fun productionSubmissionRejectionWithoutCauseFailsSettlementAndAllowsCarrierReuse() {
        exerciseFrameworkProductionSubmissionFailure(expectedCause = null) { dispatcher ->
            dispatcher.enqueueReject()
        }
    }

    // Verification: ENC-05
    // Verification: ENC-07
    @Test
    fun productionSubmissionRejectionWithCauseFailsSettlementAndAllowsCarrierReuse() {
        val failure = IllegalStateException("production dispatch failed")
        exerciseFrameworkProductionSubmissionFailure(expectedCause = failure) { dispatcher ->
            dispatcher.enqueueThrow(failure)
        }
    }

    private fun exerciseFrameworkProductionSubmissionFailure(
        expectedCause: Throwable?,
        arrangeFailure: (ControlledNonInlineDispatcher) -> Unit,
    ) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val layout = Rgba8888Layout.create(2, 2)
            val factory = RecordingFrameworkProductionFactory()
            val owner = EncodingOwner(
                dispatcher,
                clock = { throw AssertionError("Rejected production read the clock") },
                output = JpegOutput(),
                productionFactory = factory,
                backendMode = JpegBackendMode.FrameworkOnly,
            )
            prepareReadyJpegLayout(owner, dispatcher, layout)
            val resultCallback = RecordingEncodingResultCallback()
            val input = requireInput(owner)
            arrangeFailure(dispatcher)

            val settlement = input.submitForEncoding(jpegQuality = 80, onEncodingResult = resultCallback)

            assertInputSettlementFailedInternally(settlement, expectedCause)
            assertAbortedWithoutPayload(checkNotNull(factory.firstTransaction))
            resultCallback.assertNoResultReported()
            assertNull(dispatcher.scheduleNextAcceptedTask())
            val reusable = requireInput(owner)
            assertSame(input.carrier, reusable.carrier)
            assertSame(input.buffer, reusable.buffer)
            assertWritableBufferLayout(reusable, layout)
            assertSame(EncodingInputSettlement.Settled, reusable.discard())
            resultCallback.assertNoResultReported()
            retireReadyOwner(owner, dispatcher)
            resultCallback.assertNoResultReported()
        }
    }

    private fun assertAbortedWithoutPayload(transaction: ManagedEncodedTransaction) {
        assertSame(ManagedEncodedTransaction.State.Aborted, transaction.state)
        assertNull(transaction.committedPayload)
    }

    private fun requireInput(owner: EncodingOwner): JpegEncodingInput = assertIs<JpegEncodingInput>(owner.tryBorrow())

    private fun assertWritableBufferLayout(input: JpegEncodingInput, layout: Rgba8888Layout) {
        assertTrue(input.buffer.isDirect)
        assertFalse(input.buffer.isReadOnly)
        assertEquals(0, input.buffer.position())
        assertEquals(layout.byteCount, input.buffer.limit())
        assertEquals(layout.byteCount, input.buffer.capacity())
    }

    private fun fillOpaqueRgba(input: JpegEncodingInput) {
        for (pixelOffset in 0 until input.buffer.capacity() step Rgba8888Layout.BYTES_PER_PIXEL) {
            input.buffer.put(pixelOffset, 0x20.toByte())
            input.buffer.put(pixelOffset + 1, 0x70.toByte())
            input.buffer.put(pixelOffset + 2, 0xB0.toByte())
            input.buffer.put(pixelOffset + 3, 0xFF.toByte())
        }
        assertEquals(0, input.buffer.position())
    }

    private fun runNextAcceptedTaskToCompletion(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.scheduleNextAcceptedTask() ?: error("expected accepted Encoding work")
        task.awaitSuccessfulCompletion()
    }

    private fun drainAcceptedTasks(dispatcher: ControlledNonInlineDispatcher) {
        while (true) {
            val task = dispatcher.scheduleNextAcceptedTask() ?: return
            task.awaitSuccessfulCompletion()
        }
    }

    private fun awaitDispatchWait(task: ControlledNonInlineDispatcher.TaskHandle) {
        assertTrue(task.awaitEntered())
        val thread = checkNotNull(task.enteredThread)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state != Thread.State.WAITING) {
            check(!task.completed && System.nanoTime() < deadline) { "Worker did not wait for dispatch acceptance" }
            Thread.yield()
        }
        assertFalse(task.completed)
    }

    private fun assertInputBorrowFails(owner: EncodingOwner) {
        val result = owner.tryBorrow()
        assertInputFailedInternal(result)
    }

    private fun retireReadyOwner(owner: EncodingOwner, dispatcher: ControlledNonInlineDispatcher) {
        val retirement = RecordingRetirement()
        owner.requestRetirement(retirement::record)
        runNextAcceptedTaskToCompletion(dispatcher)
        retirement.requireResult().getOrThrow()
        assertInputBorrowFails(owner)
    }

    private fun assertPreparationRejected(owner: EncodingOwner, layout: Rgba8888Layout) {
        val rejected = RecordingPreparation()
        owner.prepare(layout, onPreparationResult = rejected::record)
        assertEquals("JPEG preparation was rejected", rejected.requireFailure().cause?.message)
    }

    private fun assertInputFailedInternal(result: EncoderInputResult) {
        val failure = assertIs<EncoderInputFailure>(result)
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
    }

    private fun assertInputSettlementFailedInternally(settlement: EncodingInputSettlement, expectedCause: Throwable?) {
        val failure = assertIs<EncoderInputFailure>(settlement)
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertSame(expectedCause, failure.cause)
    }

    private class RecordingEncodingResultCallback : EncodingResultCallback {
        private val recorded = AtomicReference<EncodingResult?>()

        override fun onResult(result: EncodingResult) {
            check(recorded.compareAndSet(null, result)) { "Encoding reported more than one result" }
        }

        fun assertNoResultReported() = assertNull(recorded.get())

        fun assertReturnedExactlyOnce(expected: EncodingResult) = assertSame(expected, requireSingleReportedResult())

        fun requireSingleReportedResult(): EncodingResult =
            assertNotNull(recorded.get(), "Encoding did not report a result")
    }

    private class RecordingRetirement {
        private val recorded = AtomicReference<Result<Unit>?>()

        fun record(result: Result<Unit>) {
            check(recorded.compareAndSet(null, result)) { "Retirement reported more than one result" }
        }

        fun assertPending() = assertNull(recorded.get())

        fun requireResult(): Result<Unit> = assertNotNull(recorded.get(), "Retirement did not report a result")
    }

    private class TwoSampleClock(
        private val startNanos: Long,
        private val finishNanos: Long,
    ) : ElapsedRealtimeClock {
        private val sampleIndex = AtomicInteger()

        override fun nowNanos(): Long = when (sampleIndex.getAndIncrement()) {
            0 -> startNanos
            1 -> finishNanos
            else -> throw AssertionError("Framework production sampled an unexpected clock value")
        }
    }

    private class RecordingFrameworkProductionFactory : EncodingProductionFactory by DefaultEncodingProductionFactory {
        var firstTransaction: FrameworkEncodedTransaction? = null
            private set

        override fun createFrameworkTransaction(): FrameworkEncodedTransaction = FrameworkEncodedTransaction().also { transaction ->
            if (firstTransaction == null) firstTransaction = transaction
        }
    }

    private object FailFastNativeJpegFacade : NativeJpegFacade {
        override fun resolveLibraryLoadStatus(): NativeJpegProcess.LibraryLoadStatus = failNativeAccess("resolveLibraryLoadStatus")

        override fun isPlatformCompressorAvailable(): Boolean = failNativeAccess("isPlatformCompressorAvailable")

        override fun newResultBlock(): ByteBuffer = failNativeAccess("newResultBlock")

        override fun allocateCarrier(carrierByteCount: Long): ByteBuffer = failNativeAccess("allocateCarrier")

        override fun freeCarrier(carrierBuffer: ByteBuffer): Unit = failNativeAccess("freeCarrier")

        override fun compress(
            carrierBuffer: ByteBuffer,
            rgbaByteCount: Long,
            widthPx: Int,
            heightPx: Int,
            rowByteCount: Int,
            quality: Int,
            sink: NativeSegmentSink,
            resultBlock: ByteBuffer,
        ): Unit = failNativeAccess("compress")

        private fun failNativeAccess(method: String): Nothing =
            throw AssertionError("FrameworkOnly crossed NativeJpegFacade.$method")
    }
}

internal fun prepareReadyJpegLayout(
    owner: EncodingOwner,
    dispatcher: ControlledNonInlineDispatcher,
    layout: Rgba8888Layout,
) = prepareJpegLayout(owner, dispatcher, layout).requireReady()

internal fun prepareJpegLayout(
    owner: EncodingOwner,
    dispatcher: ControlledNonInlineDispatcher,
    layout: Rgba8888Layout,
): EncoderInputFailure? {
    val preparation = RecordingPreparation()
    owner.prepare(layout, onPreparationResult = preparation::record)
    preparation.assertPending()
    checkNotNull(dispatcher.scheduleNextAcceptedTask()) { "Expected accepted JPEG preparation" }.awaitSuccessfulCompletion()
    return preparation.requireResult()
}

private fun EncoderInputFailure?.requireReady() {
    if (this != null) throw AssertionError("JPEG preparation failed with $problem", cause)
}

private class RecordingPreparation {
    private val result = CompletableFuture<EncoderInputFailure?>()

    fun record(failure: EncoderInputFailure?) {
        check(result.complete(failure)) { "JPEG preparation completed more than once" }
    }

    fun assertPending() = assertFalse(result.isDone)

    fun requireResult(): EncoderInputFailure? {
        check(result.isDone) { "JPEG preparation did not complete" }
        return result.getNow(null)
    }

    fun requireFailure(): EncoderInputFailure {
        val failed = checkNotNull(requireResult()) { "JPEG preparation did not fail" }
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        return failed
    }
}
