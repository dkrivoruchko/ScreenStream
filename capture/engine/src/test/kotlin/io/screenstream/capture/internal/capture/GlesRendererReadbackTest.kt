package io.screenstream.capture.internal.capture

import android.hardware.DataSpace
import android.opengl.EGL14
import android.opengl.GLES20
import android.os.Build
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class GlesRendererReadbackTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun api32ReadLatchesAndFillsWithoutQueryingDataSpace() {
        GlesRendererFixture(sdkInt = Build.VERSION_CODES.S_V2).use { fixture ->
            fixture.source.readDataSpace = { throw AssertionError("Dataspace queried on API 32") }
            fixture.source.pendingSeed = 37
            assertSuccessfulRendererRead(fixture, seed = 37)
        }
    }

    @Test
    fun api33AcceptsDciP3AndUnknownDataSpaces() {
        for (space in listOf(DataSpace.DATASPACE_DCI_P3, DataSpace.DATASPACE_UNKNOWN)) {
            GlesRendererFixture().use { fixture ->
                fixture.source.readDataSpace = { space }
                assertSuccessfulRendererRead(fixture)
            }
        }
    }

    @Test
    fun positionAndLimitChangesDuringReadbackRejectOnlyTheRead() {
        val changes = listOf<(ByteBuffer) -> Unit>(
            { carrier -> carrier.position(1) },
            { carrier -> carrier.limit(carrier.capacity() - 1) },
        )
        for (change in changes) {
            GlesRendererFixture().use { fixture ->
                fixture.gl.beforePixelWrite = { change(fixture.carrier) }

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertTransferredPixels()
                fixture.carrier.clear()
                fixture.gl.beforePixelWrite = {}
                fixture.source.pendingSeed = 37
                assertSuccessfulRendererRead(fixture, seed = 37)
            }
        }
    }

    @Test
    fun carrierRangeIsCheckedAfterSuccessfulEglPostcheck() {
        GlesRendererFixture().use { fixture ->
            fixture.egl.afterReadbackProbe = { fixture.carrier.limit(fixture.carrier.capacity() - 1) }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertTransferredPixels()

            fixture.carrier.clear()
            fixture.egl.afterReadbackProbe = {}
            fixture.source.pendingSeed = 37
            assertSuccessfulRendererRead(fixture, seed = 37)
        }
    }

    @Test
    fun glesFailureTakesPrecedenceOverCarrierChangeAndSkipsEglPostcheck() {
        GlesRendererFixture().use { fixture ->
            // Acquiring a new image can drain pending GL errors, including one from a misplaced pre-latch bind.
            fixture.source.beforeLatch = { fixture.gl.getError() }
            fixture.gl.beforeTextureBind = { fixture.gl.nextError = GLES20.GL_OUT_OF_MEMORY }
            fixture.gl.beforePixelWrite = { fixture.carrier.position(1) }
            fixture.egl.afterReadbackProbe = { throw AssertionError("EGL check entered after a GLES failure") }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertTransferredPixels()
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun postReadEglFailureWinsOverCarrierRangeMismatch() {
        GlesRendererFixture().use { fixture ->
            fixture.gl.beforePixelWrite = { fixture.carrier.position(1) }
            fixture.egl.readbackBindingError = EGL14.EGL_CONTEXT_LOST

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertTransferredPixels()
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun invalidLoansPreserveThePendingSourceAfterASuccessfulRead() {
        GlesRendererFixture().use { fixture ->
            assertSuccessfulRendererRead(fixture)
            fixture.source.pendingSeed = 37
            val previousLatchHook = fixture.source.beforeLatch
            fixture.source.beforeLatch = { throw AssertionError("An invalid loan entered latch") }
            val byteCount = fixture.carrier.capacity()
            val invalid = listOf(
                fixture.carrier.apply { position(1) },
                ByteBuffer.allocate(byteCount),
                ByteBuffer.allocateDirect(byteCount).asReadOnlyBuffer(),
                ByteBuffer.allocateDirect(byteCount - 1),
                ByteBuffer.allocateDirect(byteCount + 1).apply { limit(byteCount) },
                ByteBuffer.allocateDirect(byteCount).apply { limit(byteCount - 1) },
            )
            for (loan in invalid) {
                val position = loan.position()
                val limit = loan.limit()
                val storage = loan.duplicate().apply { clear() }
                val before = ByteArray(storage.capacity()) { storage.get(it) }

                assertFailsWith<IllegalStateException> { fixture.renderer.readFrameInto(loan) }

                assertEquals(position, loan.position())
                assertEquals(limit, loan.limit())
                assertContentEquals(before, ByteArray(storage.capacity()) { storage.get(it) })
                fixture.assertGuardsUnchanged()
                assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            }

            fixture.source.beforeLatch = previousLatchHook
            fixture.carrier.clear()
            assertSuccessfulRendererRead(fixture, seed = 37)
        }
    }

    @Test
    fun invalidBindingBeforeLatchLeavesLoanAndSourceUntouched() {
        for (binding in LostBinding.entries) {
            GlesRendererFixture().use { fixture ->
                val before = fixture.carrierBytes()
                binding.disturb(fixture.egl)
                fixture.source.beforeLatch = { throw AssertionError("A mismatched tuple entered latch") }
                fixture.egl.afterReadbackProbe = { throw AssertionError("A mismatched tuple entered the EGL rebind") }
                fixture.disallowDrawAndRead()

                val failure = assertFailsWith<CaptureBoundaryFailure>(binding.name) { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                assertContentEquals(before, fixture.carrierBytes())
                fixture.assertGuardsUnchanged()
                fixture.egl.restoreOwnedBinding()
                assertFurtherReadsFailBeforeLatch(fixture)
            }
        }
    }

    private enum class LostBinding(val disturb: GraphicsTestEglPlatform.() -> Unit) {
        Display({ currentDisplay = EGL14.EGL_NO_DISPLAY }),
        Context({ currentContext = EGL14.EGL_NO_CONTEXT }),
        ReadSurface({ currentReadSurface = EGL14.EGL_NO_SURFACE }),
        DrawSurface({ currentDrawSurface = EGL14.EGL_NO_SURFACE }),
    }

    @Test
    fun invalidBindingAfterTransferRejectsBeforeOrAfterRebind() {
        for (binding in LostBinding.entries) {
            for (beforeRebind in listOf(true, false)) {
                GlesRendererFixture().use { fixture ->
                    if (beforeRebind) {
                        fixture.afterTransfer = { binding.disturb(fixture.egl) }
                        fixture.egl.afterReadbackProbe = { throw AssertionError("EGL rebound a mismatched tuple") }
                    } else {
                        fixture.egl.afterReadbackProbe = { binding.disturb(fixture.egl) }
                    }

                    val phase = if (beforeRebind) "before rebind" else "after rebind"
                    val failure = assertFailsWith<CaptureBoundaryFailure>("Lost $binding $phase") {
                        fixture.renderer.readFrameInto(fixture.carrier)
                    }

                    assertSame(ScreenCaptureProblem.InternalFailure, failure.problem, "Lost $binding $phase")
                    assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                    fixture.assertTransferredPixels()
                    fixture.egl.restoreOwnedBinding()
                    assertFurtherReadsFailBeforeLatch(fixture)
                }
            }
        }
    }

    @Test
    fun throwableEscapingReadBindingIsPreservedAndPreventsFurtherReads() {
        for (injected in listOf(IllegalArgumentException("EGL rebind threw"), AssertionError("EGL rebind aborted"))) {
            GlesRendererFixture().use { fixture ->
                fixture.egl.afterReadbackProbe = { throw injected }

                val escaped = assertFails { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(injected, escaped)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertTransferredPixels()
                assertFurtherReadsFailBeforeLatch(fixture)
            }
        }
    }

    @Test
    fun api33DisplayP3ConsumesTheSourceWithoutDrawingAndAllowsTheNextSrgbFrame() {
        GlesRendererFixture().use { fixture ->
            fixture.source.pendingSeed = 19
            fixture.source.readDataSpace = { DataSpace.DATASPACE_DISPLAY_P3 }

            val failure = assertReadRejectedWithoutDrawing(fixture)
            assertEquals(19, fixture.source.latchedSeed, "The rejected P3 image was not acquired")
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, failure.problem)

            fixture.source.pendingSeed = 37
            fixture.source.readDataSpace = { DataSpace.DATASPACE_SRGB }
            fixture.allowDrawAndRead()
            assertSuccessfulRendererRead(fixture, seed = 37)
        }
    }

    @Test
    fun fixedStateFailureConsumesFirstSupportedImageAndInvalidatesTheGraph() {
        GlesRendererFixture(openRenderer = false).use { fixture ->
            val injected = IllegalStateException("Failed to configure pixel packing")
            fixture.gl.beforePackAlignment = { throw injected }
            fixture.openRenderer()
            fixture.source.readDataSpace = { DataSpace.DATASPACE_DISPLAY_P3 }
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, assertReadRejectedWithoutDrawing(fixture).problem)

            fixture.source.readDataSpace = { DataSpace.DATASPACE_SRGB }
            val failure = assertReadRejectedWithoutDrawing(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(injected, failure.physicalCause)
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun failedGlesPostprobeTakesPrecedenceOverDisplayP3Rejection() {
        for ((error, problem) in listOf(
            GLES20.GL_INVALID_OPERATION to ScreenCaptureProblem.InternalFailure,
            GLES20.GL_OUT_OF_MEMORY to ScreenCaptureProblem.ResourceExhausted,
        )) {
            GlesRendererFixture().use { fixture ->
                fixture.source.readDataSpace = {
                    fixture.gl.nextError = error
                    DataSpace.DATASPACE_DISPLAY_P3
                }

                val failure = assertReadRejectedWithoutDrawing(fixture)
                assertSame(problem, failure.problem)
                assertFurtherReadsFailBeforeLatch(fixture)
            }
        }
    }

    @Test
    fun displayP3DefersScalarPlanUniformUploadUntilTheNextSupportedImage() {
        GlesRendererFixture().use { fixture ->
            assertSuccessfulRendererRead(fixture)
            val injected = IllegalStateException("Cannot upload a scalar plan uniform")
            fixture.gl.beforePlanUniformUpload = { throw injected }
            fixture.applyPlan(graphicsTestPlan(colorMode = ColorMode.Grayscale))

            fixture.source.readDataSpace = { DataSpace.DATASPACE_DISPLAY_P3 }
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, assertReadRejectedWithoutDrawing(fixture).problem)

            fixture.source.readDataSpace = { DataSpace.DATASPACE_SRGB }
            val failure = assertReadRejectedWithoutDrawing(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(injected, failure.physicalCause)
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun nonfiniteTransformPoisonsGraphWithoutDrawingOrWriting() {
        GlesRendererFixture().use { fixture ->
            fixture.source.nonfiniteTransformIndex = 6

            val failure = assertReadRejectedWithoutDrawing(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun throwingLatchConsumesSourceWithoutDrawingOrWriting() {
        GlesRendererFixture().use { fixture ->
            val injected = IllegalStateException("Cannot acquire source image")
            fixture.source.beforeLatch = { throw injected }

            val failure = assertReadRejectedWithoutDrawing(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(injected, failure.physicalCause)
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun transformFailureConsumesTheImageAndTakesPrecedenceOverProbeErrors() {
        assertMetadataFailure { onQuery -> beforeTransform = onQuery }
    }

    @Test
    fun dataSpaceFailureConsumesTheImageAndTakesPrecedenceOverProbeErrors() {
        assertMetadataFailure { onQuery -> readDataSpace = onQuery }
    }

    private fun assertMetadataFailure(inject: RendererTargetPlatform.(() -> Nothing) -> Unit) {
        GlesRendererFixture().use { fixture ->
            val cause = IllegalArgumentException("Cannot query latched image")
            fixture.source.inject {
                fixture.gl.nextError = GLES20.GL_OUT_OF_MEMORY
                throw cause
            }

            val failure = assertReadRejectedWithoutDrawing(fixture)

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(cause, failure.physicalCause)
            assertEquals(GLES20.GL_NO_ERROR, fixture.gl.nextError, "The metadata failure skipped the error probe")
            assertFurtherReadsFailBeforeLatch(fixture)
        }
    }

    @Test
    fun drawFailureConsumesTheSourceWithoutWritingAndBlocksReuse() {
        assertFailedTransfer(expectedPrefix = byteArrayOf()) { cause -> beforeDraw = { throw cause } }
    }

    @Test
    fun interruptedTransferWritesOnlyTheFirstPixelAndBlocksReuse() {
        assertFailedTransfer(expectedPrefix = byteArrayOf(0, 1, 2, 3)) { cause -> afterFirstPixel = { throw cause } }
    }

    private fun assertFailedTransfer(expectedPrefix: ByteArray, inject: GraphicsTestGlesPlatform.(Exception) -> Unit) {
        GlesRendererFixture().use { fixture ->
            val cause = IllegalStateException("Transfer interrupted")
            val expected = fixture.carrierBytes()
            expectedPrefix.copyInto(expected)
            fixture.gl.inject(cause)

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(cause, failure.physicalCause)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            assertContentEquals(expected, fixture.carrierBytes())
            fixture.assertGuardsUnchanged()
            assertFurtherReadsFailBeforeLatch(fixture)
            assertOnlyOwnedContextRetiresNames(fixture)
        }
    }

    @Test
    fun readbackDurationMeasuresOnlyPixelTransfer() {
        GlesRendererFixture().use { fixture ->
            fixture.gl.beforeDraw = { fixture.clock.nanos += 23 }
            fixture.afterTransfer = { fixture.clock.nanos += 11 }
            fixture.egl.afterReadbackProbe = { fixture.clock.nanos += 47 }

            assertEquals(11L, fixture.renderer.readFrameInto(fixture.carrier))
            fixture.assertWrittenPixels()

            fixture.afterTransfer = {}
            fixture.source.pendingSeed = 17
            assertEquals(0L, fixture.renderer.readFrameInto(fixture.carrier))
            fixture.assertWrittenPixels(17)
        }
    }

    @Test
    fun backwardsRendererClockRejectsOnlyTheCompletedTransfer() {
        assertIs<CapturePhysicalException>(failedDurationCause(finishNanos = 99L))
    }

    @Test
    fun elapsedTimeOverflowRejectsOnlyTheCompletedTransfer() {
        assertIs<ArithmeticException>(failedDurationCause(finishNanos = Long.MIN_VALUE))
    }

    private fun failedDurationCause(finishNanos: Long): Throwable {
        GlesRendererFixture().use { fixture ->
            fixture.clock.nanos = 100L
            fixture.afterTransfer = { fixture.clock.nanos = finishNanos }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertTransferredPixels()

            fixture.afterTransfer = {}
            fixture.clock.nanos = 200L
            fixture.source.pendingSeed = 37
            assertSuccessfulRendererRead(fixture, seed = 37)
            return failure.physicalCause
        }
    }

    private fun assertReadRejectedWithoutDrawing(fixture: GlesRendererFixture): CaptureBoundaryFailure {
        fixture.disallowDrawAndRead()
        val bytesBefore = fixture.carrierBytes()

        val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

        assertContentEquals(bytesBefore, fixture.carrierBytes())
        fixture.assertGuardsUnchanged()
        assertEquals(0, fixture.carrier.position())
        assertEquals(fixture.carrier.capacity(), fixture.carrier.limit())
        assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
        return failure
    }
}
