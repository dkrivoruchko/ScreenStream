package io.screenstream.capture.internal.capture

import android.hardware.DataSpace
import android.opengl.EGL14
import android.os.Build
import io.mockk.every
import io.mockk.mockkConstructor
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.Rgba8888Layout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureOwnerReadbackTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun exactDisplayP3ConsumesSourceThenSuccessorSrgbReusesOwner() {
        val samples = ArrayDeque(listOf(100L, 109L))
        CaptureOwnerFixture(initialPlan = graphicsTestPlan(), readbackClock = { samples.removeFirst() }).use { fixture ->
            val source = fixture.open().sourceIdentity
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            fixture.targetPlatform.dataSpace = DataSpace.DATASPACE_DISPLAY_P3
            repeat(2) { fixture.deliverSourceFrame() }
            assertSame(source, fixture.factPort.sourceIdentities.single())

            val failed = assertIs<CaptureReadResult.Failed>(fixture.read(fixture.initialPlan, source, carrier))
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, failed.problem)
            assertTrue(failed.sourceMayHaveBeenConsumed)
            assertFalse(failed.sourceOpportunityAvailable)
            assertSame(CaptureFailureScope.OperationLocal, failed.scope)
            assertUnusedCarrier(carrier)
            assertReadFailure(
                fixture.read(fixture.initialPlan, source, carrier),
                CaptureFailureScope.OperationLocal, consumed = false, available = false,
            )
            assertUnusedCarrier(carrier)
            assertEquals(0, fixture.gles.readbackAttempts)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.latchAttempts)

            fixture.targetPlatform.dataSpace = DataSpace.DATASPACE_SRGB
            fixture.deliverSourceFrame()
            val filled = assertIs<CaptureReadResult.Filled>(fixture.read(fixture.initialPlan, source, carrier))
            assertEquals(9L, filled.readbackDurationNanos)
            assertReadback(fixture.initialPlan, carrier)
            assertEquals(listOf(source, source), fixture.factPort.sourceIdentities)
            fixture.retire()
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    @Test
    fun oversizedBufferPreservesAvailabilityButAnEquivalentPlanCannotClaimIt() {
        CaptureOwnerFixture().use { fixture ->
            val wrongCapacity = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount + 4)
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val equivalentPlan = capturePlan(4, 4)

            val opened = fixture.open()
            fixture.deliverSourceFrame()

            val wrongRange = fixture.read(fixture.initialPlan, opened.sourceIdentity, wrongCapacity)
            assertReadFailure(wrongRange, CaptureFailureScope.OperationLocal, consumed = false, available = true)
            val wrongPlan = fixture.read(equivalentPlan, opened.sourceIdentity, carrier)
            assertReadFailure(wrongPlan, CaptureFailureScope.OperationLocal, consumed = false, available = false)
            assertUnusedCarrier(wrongCapacity)
            assertUnusedCarrier(carrier)
            assertEquals(0, fixture.targetPlatform.latchAttempts.size)
            assertEquals(0, fixture.gles.readbackAttempts)

            assertIs<CaptureReadResult.Filled>(fixture.read(fixture.initialPlan, opened.sourceIdentity, carrier))
            assertReadback(fixture.initialPlan, carrier)
            assertEquals(1, fixture.targetPlatform.latchAttempts.size)
        }
    }

    @Test
    fun invalidBufferIsRejectedBeforeDispatchAndLeavesTheFrameAvailable() {
        CaptureOwnerFixture().use { fixture ->
            val opened = fixture.open()
            val byteCount = fixture.initialPlan.rgbaLayout.byteCount
            val carriers = listOf(
                ByteBuffer.allocate(byteCount).apply {
                    for (index in 0 until capacity()) put(index, CARRIER_SENTINEL)
                },
                sentinelCarrier(byteCount).asReadOnlyBuffer(),
                sentinelCarrier(byteCount).apply { position(1) },
                sentinelCarrier(byteCount).apply { limit(byteCount - 1) },
            )
            fixture.deliverSourceFrame()
            for (carrier in carriers) {
                val bufferPosition = carrier.position()
                val bufferLimit = carrier.limit()
                val bytes = carrierBytes(carrier)
                var posted = false
                var returned = false
                fixture.nextPost = { handler, task ->
                    posted = true
                    handler.post(task)
                }
                val rejected = assertIs<CapturePostResult.Rejected>(
                    fixture.owner.postRead(fixture.initialPlan, opened.sourceIdentity, carrier) { returned = true },
                )
                assertIs<IllegalArgumentException>(rejected.cause)
                fixture.drain()
                assertFalse(posted)
                assertFalse(returned)
                assertEquals(bufferPosition, carrier.position())
                assertEquals(bufferLimit, carrier.limit())
                assertContentEquals(bytes, carrierBytes(carrier))
                fixture.nextPost = null
            }

            val validCarrier = sentinelCarrier(byteCount)
            assertTrue(fixture.targetPlatform.frameAccesses.isEmpty())
            assertEquals(0, fixture.gles.readbackAttempts)
            assertIs<CaptureReadResult.Filled>(fixture.read(fixture.initialPlan, opened.sourceIdentity, validCarrier))
            assertReadback(fixture.initialPlan, validCarrier)
        }
    }

    @Test
    fun stalePlanForeignSourceAndShortLoanDoNotStealTheReusedTargetsOpportunity() {
        CaptureOwnerFixture().use { other ->
            val foreign = other.open().sourceIdentity
            CaptureOwnerFixture().use { fixture ->
                val opened = fixture.open()
                fixture.deliverSourceFrame()
                val plan = capturePlan(4, 4, densityDpi = 480)
                val applied = assertIs<CaptureApplyResult.Applied>(fixture.applyPlan(plan))
                assertSame(opened.sourceIdentity, applied.sourceIdentity)
                val source = applied.sourceIdentity
                val shortCarrier = sentinelCarrier(plan.rgbaLayout.byteCount - Rgba8888Layout.BYTES_PER_PIXEL)
                val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                assertReadFailure(
                    fixture.read(plan, source, shortCarrier),
                    CaptureFailureScope.OperationLocal, consumed = false, available = true,
                )
                assertReadFailure(
                    fixture.read(opened.plan, source, carrier),
                    CaptureFailureScope.OperationLocal, consumed = false, available = false,
                )
                assertReadFailure(
                    fixture.read(plan, foreign, carrier),
                    CaptureFailureScope.OperationLocal, consumed = false, available = false,
                )
                assertUnusedCarrier(shortCarrier)
                assertUnusedCarrier(carrier)
                assertTrue(fixture.targetPlatform.frameAccesses.isEmpty())
                assertIs<CaptureReadResult.Filled>(fixture.read(plan, source, carrier))
                assertReadback(plan, carrier)
                assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.latchAttempts)
                assertTrue(other.targetPlatform.frameAccesses.isEmpty())
            }
        }
    }

    @Test
    fun carrierRangeChangedAfterTransferConsumesOnlyTheCurrentOpportunity() {
        CaptureOwnerFixture().use { fixture ->
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)

            val opened = fixture.open()
            fixture.deliverSourceFrame()
            fixture.gles.graphics.afterPixelWrite = {
                assertReadback(fixture.initialPlan, carrier)
                carrier.limit(carrier.capacity() - 1)
            }
            val changedRange = fixture.read(fixture.initialPlan, opened.sourceIdentity, carrier)
            assertReadFailure(changedRange, CaptureFailureScope.OperationLocal, consumed = true, available = false)

            fixture.gles.graphics.afterPixelWrite = {}
            val nextCarrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val noNewFrame = fixture.read(fixture.initialPlan, opened.sourceIdentity, nextCarrier)
            assertReadFailure(noNewFrame, CaptureFailureScope.OperationLocal, consumed = false, available = false)
            assertUnusedCarrier(nextCarrier)
            assertEquals(1, fixture.targetPlatform.latchAttempts.size)
            assertEquals(1, fixture.gles.readbackAttempts)

            fixture.deliverSourceFrame()
            assertIs<CaptureReadResult.Filled>(fixture.read(fixture.initialPlan, opened.sourceIdentity, nextCarrier))
            assertReadback(fixture.initialPlan, nextCarrier)
        }
    }

    @Test
    fun latchAndMetadataFailuresConsumeTheOpportunityWithoutDrawingOrReturningAFill() {
        val latch = IllegalStateException("acquisition interrupted")
        val transform = IllegalStateException("transform unavailable")
        val dataSpace = IllegalStateException("data space unavailable")
        for (failure in listOf(latch, transform, dataSpace, null)) {
            CaptureOwnerFixture().use { fixture ->
                val source = fixture.open().sourceIdentity
                val target = fixture.targetPlatform
                when (failure) {
                    latch -> target.onLatch = { throw latch }
                    transform -> target.onTransform = { throw transform }
                    dataSpace -> target.onDataSpace = { throw dataSpace }
                    else -> target.onTransform = { it[15] = Float.NaN }
                }
                fixture.gles.graphics.beforeDraw = { fail("Drew an unqualified source") }
                fixture.deliverSourceFrame()
                val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                val failed = assertReadFailure(
                    fixture.read(fixture.initialPlan, source, carrier),
                    CaptureFailureScope.OwnerInvalidated, consumed = true, available = false,
                )
                if (failure == null) assertIs<CapturePhysicalException>(failed.cause) else assertSame(failure, failed.cause)
                fixture.deliverSourceFrame()
                assertSame(source, fixture.factPort.sourceIdentities.single())
                assertReadFailure(
                    fixture.read(fixture.initialPlan, source, carrier),
                    CaptureFailureScope.OwnerInvalidated, consumed = false, available = false,
                )
                assertEquals(listOf(fixture.initialSurfaceTexture), target.latchAttempts)
                assertEquals(0, fixture.gles.readbackAttempts)
                assertUnusedCarrier(carrier)
            }
        }
    }

    @Test
    fun bindingExceptionsCarryTheConsumptionEvidenceOfTheirRead() {
        for (postTransfer in listOf(false, true)) {
            val fixture = CaptureOwnerFixture()
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            val bindingFailure = IllegalStateException(if (postTransfer) "Post-transfer probe failed" else "Pre-latch binding check failed")

            try {
                val opened = fixture.open()
                fixture.deliverSourceFrame()
                if (postTransfer) {
                    fixture.gles.graphics.afterPixelWrite = { assertReadback(fixture.initialPlan, carrier) }
                    fixture.egl.binding.afterReadbackProbe = { throw bindingFailure }
                } else {
                    fixture.egl.nextBindingFailure = bindingFailure
                }
                val result = fixture.read(fixture.initialPlan, opened.sourceIdentity, carrier)
                val failed = assertReadFailure(result, CaptureFailureScope.OwnerInvalidated, consumed = postTransfer, available = false)
                assertSame(bindingFailure, failed.cause)
                val expectedTransfers = if (postTransfer) 1 else 0
                if (!postTransfer) {
                    assertFalse(RetirementEvent.ProjectionStopped in fixture.retirementEvents)
                    assertUnusedCarrier(carrier)
                }
                assertEquals(expectedTransfers, fixture.targetPlatform.latchAttempts.size)
                assertEquals(expectedTransfers, fixture.gles.readbackAttempts)

                fixture.deliverSourceFrame()
                val nextCarrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                val next = fixture.read(fixture.initialPlan, opened.sourceIdentity, nextCarrier)
                assertReadFailure(next, CaptureFailureScope.OwnerInvalidated, consumed = false, available = false)
                assertUnusedCarrier(nextCarrier)
                assertEquals(expectedTransfers, fixture.targetPlatform.latchAttempts.size)
                assertEquals(expectedTransfers, fixture.gles.readbackAttempts)
            } finally {
                fixture.retire()
            }
        }
    }

    @Test
    fun contextLossAfterTransferReturnsFailureBeforeTheLoanIsDiscarded() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val sink = RecordingRgbaSession()
            val loan = sink.lend(fixture.initialPlan.rgbaLayout)
            fixture.deliverSourceFrame()
            fixture.egl.binding.readbackBindingError = EGL14.EGL_CONTEXT_LOST

            val returns = mutableListOf<CaptureReadResult>()
            val failed = fixture.read(fixture.initialPlan, source, loan.buffer) { returned ->
                returns += returned
                assertReadFailure(returned, CaptureFailureScope.OwnerInvalidated, consumed = true, available = false)
                assertReadback(fixture.initialPlan, loan.buffer)
                assertSame(Handback.Done, loan.discard())
            }
            assertEquals(1, fixture.gles.readbackAttempts)
            fixture.retire()
            assertSame(failed, returns.single())
            assertSame(loan, sink.discarded.single())
            assertTrue(fixture.factPort.captureFailures.isEmpty())
        }
    }

    @Test
    fun pixelTransferFailureFencesTheSourceAndRetiresTheContextOnce() {
        CaptureOwnerFixture().use { fixture ->
            val source = fixture.open().sourceIdentity
            val failure = IllegalStateException("pixel transfer failed")
            fixture.gles.graphics.beforePixelWrite = { throw failure }
            fixture.deliverSourceFrame()
            val result = fixture.read(fixture.initialPlan, source, sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)) {
                // Enter the listener during result publication, before Session could request retirement.
                fixture.targetPlatform.listenerFor(fixture.initialSurfaceTexture).onFrameAvailable(fixture.initialSurfaceTexture)
            }
            val failed = assertReadFailure(result, CaptureFailureScope.OwnerInvalidated, consumed = true, available = false)
            assertSame(failure, failed.cause)
            assertSame(source, fixture.factPort.sourceIdentities.single())
            fixture.deliverSourceFrame()
            assertSame(source, fixture.factPort.sourceIdentities.single())
            val next = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
            assertReadFailure(
                fixture.read(fixture.initialPlan, source, next),
                CaptureFailureScope.OwnerInvalidated, consumed = false, available = false,
            )
            assertUnusedCarrier(next)
            assertEquals(1, fixture.gles.readbackAttempts)
            assertEquals(listOf(fixture.initialSurfaceTexture), fixture.targetPlatform.latchAttempts)
            val apply = assertIs<CaptureApplyResult.Failed>(fixture.applyPlan(capturePlan(4, 4, densityDpi = 480)))
            assertSame(ScreenCaptureProblem.InternalFailure, apply.problem)
            assertSame(CaptureFailureScope.OwnerInvalidated, apply.scope)
            assertEquals(listOf(fixture.initialSurface), fixture.projectionPlatform.offeredSurfaces)
            assertTrue(fixture.projectionPlatform.surfacesAtResize.isEmpty())

            fixture.gles.graphics.beforeNameDeletion = { fail("Poisoned names must retire with the namespace") }
            fixture.retire()
            fixture.assertTargetRetiredAfterListenerFence()
            fixture.assertEglRetired()
            fixture.assertProjectionRetiredOnce()
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.DisplayDetached })
            assertEquals(1, fixture.retirementEvents.count { it == RetirementEvent.DisplayReleased })
            fixture.assertQuitRequestedOnce()
            assertEquals(RetirementEvent.QuitRequested, fixture.retirementEvents.last())
            assertTrue(fixture.factPort.captureFailures.isEmpty())
            val rejection = assertIs<CapturePostResult.Rejected>(
                fixture.owner.postRead(fixture.initialPlan, source, next) { fail("Unexpected Read return") },
            )
            assertNull(rejection.cause)
            rejection.acknowledgeSettlement()
            val retired = fixture.retirementEvents.toList()
            fixture.retire()
            assertEquals(retired, fixture.retirementEvents)
        }
    }

    @Test
    fun failedSettlementDoesNotReplaceTheOriginalReadFailure() = checkSettlementFailure(readFailed = true)

    @Test
    fun failedSettlementInvalidatesAnOtherwiseSuccessfulFill() = checkSettlementFailure(readFailed = false)

    private fun checkSettlementFailure(readFailed: Boolean) {
        // A correctly paired reservation cannot fail. Interrupt settlement on the source created by this owner.
        mockkConstructor(SourceAvailability::class) {
            val readCause = IllegalStateException("Read failed before settlement")
            val settlementCause = IllegalStateException("Reservation settlement failed")
            val fixture = CaptureOwnerFixture()
            val carrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)

            try {
                val opened = fixture.open()
                if (readFailed) {
                    // Fail after the Read reserves the opportunity, before it can latch the source.
                    fixture.egl.nextBindingFailure = CaptureBoundaryFailure(ScreenCaptureProblem.ResourceExhausted, readCause)
                }
                fixture.gles.graphics.afterPixelWrite = { assertReadback(fixture.initialPlan, carrier) }
                var settlementAttempted = false
                every { anyConstructed<SourceAvailability>().settleReservation(any()) } answers {
                    if (settlementAttempted) fail("Capture retried the failed reservation settlement")
                    settlementAttempted = true
                    throw settlementCause
                }
                fixture.deliverSourceFrame()
                val failure = assertIs<CaptureReadResult.Failed>(fixture.read(fixture.initialPlan, opened.sourceIdentity, carrier))
                assertTrue(settlementAttempted, "The Read did not reach the injected settlement failure")
                val expectedProblem = if (readFailed) ScreenCaptureProblem.ResourceExhausted else ScreenCaptureProblem.InternalFailure
                assertSame(expectedProblem, failure.problem)
                assertSame(if (readFailed) readCause else settlementCause, failure.cause)
                assertSame(CaptureFailureScope.OwnerInvalidated, failure.scope)
                assertEquals(!readFailed, failure.sourceMayHaveBeenConsumed)
                assertFalse(failure.sourceOpportunityAvailable)
                if (readFailed) assertUnusedCarrier(carrier)
                fixture.assertProjectionRetiredOnce()

                val nextCarrier = sentinelCarrier(fixture.initialPlan.rgbaLayout.byteCount)
                val laterRead = fixture.read(fixture.initialPlan, opened.sourceIdentity, nextCarrier)
                assertReadFailure(laterRead, CaptureFailureScope.OwnerInvalidated, consumed = false, available = false)
                assertUnusedCarrier(nextCarrier)
                val expectedTransfers = if (readFailed) 0 else 1
                assertEquals(expectedTransfers, fixture.targetPlatform.latchAttempts.size)
                assertEquals(expectedTransfers, fixture.gles.readbackAttempts)
            } finally {
                fixture.retire()
            }
        }
    }

    private fun assertReadFailure(
        result: CaptureReadResult,
        scope: CaptureFailureScope,
        consumed: Boolean,
        available: Boolean,
    ): CaptureReadResult.Failed {
        val failure = assertIs<CaptureReadResult.Failed>(result)
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertSame(scope, failure.scope)
        assertEquals(consumed, failure.sourceMayHaveBeenConsumed)
        assertEquals(available, failure.sourceOpportunityAvailable)
        return failure
    }
}
