package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.mockk.mockk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class GLRendererReadbackTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    // Verification: CAP-04
    // Verification: P3-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun legacyReadLatchesAndFillsWithoutQueryingDataspace() {
        RendererFixture().use { fixture ->
            fixture.targetPlatform.readDataSpace = { throw AssertionError("Dataspace queried on API 32") }
            fixture.targetPlatform.pendingSeed = 37
            assertSuccessfulRead(fixture, seed = 37)
        }
    }

    // Verification: CAP-04
    @Test
    fun nonDisplayP3DataspaceRemainsBestEffort() {
        RendererFixture().use { fixture ->
            fixture.targetPlatform.readDataSpace = { DataSpace.DATASPACE_DCI_P3 }
            assertSuccessfulRead(fixture)
        }
    }

    // Verification: CAP-04
    @Test
    fun positionAndLimitChangesDuringReadbackRejectOnlyTheRead() {
        val changes = listOf<(ByteBuffer) -> Unit>(
            { carrier -> carrier.position(1) },
            { carrier -> carrier.limit(carrier.capacity() - 1) },
        )
        for (change in changes) {
            RendererFixture().use { fixture ->
                fixture.gl.beforePixelWrite = { change(fixture.carrier) }

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertWrittenPixels()
                fixture.carrier.clear()
                fixture.gl.beforePixelWrite = {}
                fixture.targetPlatform.pendingSeed = 37
                assertSuccessfulRead(fixture, seed = 37)
            }
        }
    }

    // Verification: CAP-04
    @Test
    fun carrierRangeIsCheckedAfterSuccessfulEglPostcheck() {
        RendererFixture().use { fixture ->
            fixture.eglPlatform.afterReadbackProbe = { fixture.carrier.limit(fixture.carrier.capacity() - 1) }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertWrittenPixels()

            fixture.carrier.clear()
            fixture.eglPlatform.afterReadbackProbe = {}
            fixture.targetPlatform.pendingSeed = 37
            assertSuccessfulRead(fixture, seed = 37)
        }
    }

    // Verification: CAP-04
    @Test
    fun glesFailureTakesPrecedenceOverCarrierChangeAndSkipsEglPostcheck() {
        RendererFixture().use { fixture ->
            fixture.gl.beforePixelWrite = {
                fixture.carrier.position(1)
                fixture.gl.nextError = GLES20.GL_OUT_OF_MEMORY
            }
            fixture.eglPlatform.afterReadbackProbe = { throw AssertionError("EGL check entered after a GLES failure") }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertWrittenPixels()
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    // Verification: CAP-04
    @Test
    fun postReadEglFailureWinsOverCarrierRangeMismatch() {
        RendererFixture().use { fixture ->
            fixture.gl.beforePixelWrite = { fixture.carrier.position(1) }
            fixture.eglPlatform.readbackBindingError = EGL14.EGL_CONTEXT_LOST

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertTrue(failure.physicalCause.message.orEmpty().contains("0x300e"))
            assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.assertWrittenPixels()
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    // Verification: CAP-04
    @Test
    fun rejectionBeforeLatchDoesNotReusePreviousReadRestorationEvidence() {
        RendererFixture().use { fixture ->
            assertSuccessfulRead(fixture)
            fixture.targetPlatform.pendingSeed = 37
            val previousLatchHook = fixture.targetPlatform.beforeLatch
            fixture.targetPlatform.beforeLatch = { throw AssertionError("An invalid loan entered latch") }
            val bytesBefore = fixture.carrierBytes()
            fixture.carrier.position(1)

            assertFailsWith<Exception> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertContentEquals(bytesBefore, fixture.carrierBytes())
            fixture.assertGuardsUnchanged()
            assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)

            fixture.targetPlatform.beforeLatch = previousLatchHook
            fixture.carrier.clear()
            assertSuccessfulRead(fixture, seed = 37)
        }
    }

    // Verification: CAP-03
    // Verification: CAP-04
    @Test
    fun wrongReadSurfaceBeforeLatchRejectsWithoutGraphicsWork() {
        RendererFixture().use { fixture ->
            fixture.eglPlatform.currentReadSurface = EGL14.EGL_NO_SURFACE
            fixture.targetPlatform.beforeLatch = { throw AssertionError("A mismatched tuple entered latch") }
            fixture.eglPlatform.afterReadbackProbe = { throw AssertionError("A mismatched tuple entered the EGL rebind") }
            fixture.disallowDrawAndRead()

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
            fixture.eglPlatform.restoreOwnedSurfaces()
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    // Verification: CAP-03
    // Verification: CAP-04
    @Test
    fun wrongDrawSurfaceAfterPixelsRejectsBeforeOrAfterMakeCurrent() {
        for (mismatchBeforeMakeCurrent in listOf(false, true)) {
            RendererFixture().use { fixture ->
                val changeDrawSurface = { fixture.eglPlatform.currentDrawSurface = EGL14.EGL_NO_SURFACE }
                if (mismatchBeforeMakeCurrent) {
                    fixture.gl.afterPixelWrite = changeDrawSurface
                    fixture.eglPlatform.afterReadbackProbe = { throw AssertionError("EGL rebound a mismatched tuple") }
                } else {
                    fixture.eglPlatform.afterReadbackProbe = changeDrawSurface
                }

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertWrittenPixels()
                fixture.eglPlatform.restoreOwnedSurfaces()
                assertUnusableBeforeNextLatch(fixture)
            }
        }
    }

    // Verification: CAP-04
    @Test
    fun throwableEscapingReadBindingIsPreservedAndPreventsFurtherReads() {
        for (injected in listOf(IllegalArgumentException("EGL rebind threw"), AssertionError("EGL rebind aborted"))) {
            RendererFixture().use { fixture ->
                fixture.eglPlatform.afterReadbackProbe = { throw injected }

                val escaped = assertFailsWith<Throwable> { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(injected, escaped)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertWrittenPixels()
                assertUnusableBeforeNextLatch(fixture)
            }
        }
    }

    // Verification: CAP-04
    // Verification: P3-01
    @Test
    fun exactDisplayP3ConsumesSourceWithoutDrawingOrWriting() {
        RendererFixture().use { fixture ->
            fixture.targetPlatform.readDataSpace = { DataSpace.DATASPACE_DISPLAY_P3 }

            val failure = assertRejectedAfterLatchWithoutRead(fixture)
            assertSame(ScreenCaptureProblem.UnsupportedColorSpace, failure.problem)

            fixture.targetPlatform.pendingSeed = 37
            fixture.targetPlatform.readDataSpace = { DataSpace.DATASPACE_SRGB }
            fixture.allowDrawAndRead()
            assertSuccessfulRead(fixture, seed = 37)
        }
    }

    // Verification: CAP-04
    @Test
    fun failedGlesPostprobeTakesPrecedenceOverDisplayP3Rejection() {
        RendererFixture().use { fixture ->
            fixture.targetPlatform.readDataSpace = {
                fixture.gl.nextError = GLES20.GL_INVALID_OPERATION
                DataSpace.DATASPACE_DISPLAY_P3
            }

            val failure = assertRejectedAfterLatchWithoutRead(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    // Verification: CAP-04
    @Test
    fun nonfiniteTransformPoisonsGraphWithoutDrawingOrWriting() {
        RendererFixture().use { fixture ->
            fixture.targetPlatform.nonfiniteTransformIndex = 6

            val failure = assertRejectedAfterLatchWithoutRead(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    // Verification: CAP-04
    @Test
    fun throwingLatchConsumesSourceWithoutDrawingOrWriting() {
        RendererFixture().use { fixture ->
            val injected = IllegalStateException("Cannot acquire source image")
            fixture.targetPlatform.beforeLatch = { throw injected }

            val failure = assertRejectedAfterLatchWithoutRead(fixture)
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(injected, failure.physicalCause)
            assertUnusableBeforeNextLatch(fixture)
        }
    }

    @Test
    fun readbackDurationMeasuresOnlyPixelTransfer() {
        RendererFixture().use { fixture ->
            fixture.gl.beforeDraw = { fixture.clock.nanos += 23 }
            fixture.gl.afterPixelWrite = { fixture.clock.nanos += 11 }
            fixture.eglPlatform.afterReadbackProbe = { fixture.clock.nanos += 47 }

            assertEquals(11L, fixture.renderer.readFrameInto(fixture.carrier))
            fixture.assertWrittenPixels()
        }
    }

    @Test
    fun invalidReadbackDurationConsumesSourceAndLeavesNextReadUsable() {
        for (finishNanos in listOf(99L, Long.MIN_VALUE)) {
            RendererFixture().use { fixture ->
                fixture.clock.nanos = 100L
                fixture.gl.afterPixelWrite = { fixture.clock.nanos = finishNanos }

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(fixture.carrier) }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFalse(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
                fixture.assertWrittenPixels()

                fixture.gl.afterPixelWrite = {}
                fixture.clock.nanos = 200L
                fixture.targetPlatform.pendingSeed = 37
                assertSuccessfulRead(fixture, seed = 37)
            }
        }
    }

    // Verification: CAP-03
    @Test
    fun rendererRejectsSecondOpenAfterFailureOrRetirement() {
        for (firstOpenFails in listOf(false, true)) {
            RendererFixture(openRenderer = false).use { fixture ->
                if (firstOpenFails) {
                    val denied = assertFailsWith<CaptureBoundaryFailure> {
                        fixture.renderer.open(graphicsTestPlan(widthPx = 4097))
                    }
                    assertSame(ScreenCaptureProblem.ResourceExhausted, denied.problem)
                } else {
                    fixture.openRenderer()
                    assertSuccessfulRead(fixture)
                    val retirement = fixture.renderer.close()
                    assertNull(retirement.cleanupFailure)
                    assertNull(retirement.residue)
                }
                fixture.gl.beforeShaderCreation = { throw AssertionError("A second Open reached GLES acquisition") }

                assertFailsWith<IllegalStateException> { fixture.openRenderer() }
            }
        }
    }

    // Verification: CAP-03
    // Verification: CAP-04
    @Test
    fun incompleteOutputFramebufferRetainsNamesUntilExactNamespaceDestruction() {
        for (blueBits in listOf(8, 6)) {
            RendererFixture(openRenderer = false).use { fixture ->
                fixture.gl.incompleteFramebuffer = true
                fixture.gl.outputBlueBits = blueBits

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFailedOpenQuarantinesNamespace(fixture)
                assertExactNamespaceRetiresRendererNames(fixture)
            }
        }
    }

    // Verification: CAP-03
    @Test
    fun insufficientColorDepthRequiresValidMeasurementsAndACleanProbe() {
        val cases = listOf(
            ColorDepthCase(red = 6, problem = ScreenCaptureProblem.CaptureUnavailable),
            ColorDepthCase(green = 6, problem = ScreenCaptureProblem.CaptureUnavailable),
            ColorDepthCase(blue = 6, problem = ScreenCaptureProblem.CaptureUnavailable),
            ColorDepthCase(green = null, blue = 6, problem = ScreenCaptureProblem.InternalFailure),
            ColorDepthCase(green = 6, glError = GLES20.GL_OUT_OF_MEMORY, problem = ScreenCaptureProblem.ResourceExhausted),
        )
        for (case in cases) {
            RendererFixture(openRenderer = false).use { fixture ->
                fixture.gl.outputRedBits = case.red
                fixture.gl.outputGreenBits = case.green
                fixture.gl.outputBlueBits = case.blue
                fixture.gl.nextError = case.glError

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

                assertSame(case.problem, failure.problem)
                assertFailedOpenQuarantinesNamespace(fixture)
            }
        }
    }

    // Verification: CAP-03
    @Test
    fun rendererDrawsAfterShaderRetirementAndReleasesItsCurrentProgram() {
        RendererFixture().use { fixture ->
            assertTrue(fixture.gl.liveShaders.isEmpty())
            assertSuccessfulRead(fixture)
            val program = fixture.gl.currentProgram
            assertTrue(fixture.gl.hasLiveProgram(program))

            val retirement = fixture.renderer.close()

            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertFalse(fixture.gl.hasLiveProgram(program))
        }
    }

    // Verification: CAP-03
    @Test
    fun shaderRetirementFailureLeavesNamesForExactNamespaceDestruction() {
        RendererFixture(openRenderer = false).use { fixture ->
            fixture.gl.shaderDeletionError = GLES20.GL_OUT_OF_MEMORY

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

            assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
            fixture.gl.beforeNameDeletion = { throw AssertionError("Unproved GLES deletion was retried") }
            assertFailedOpenQuarantinesNamespace(fixture)
            assertExactNamespaceRetiresRendererNames(fixture)
        }
    }

    // Verification: CAP-03
    @Test
    fun failedShaderCompilationLeavesItsNameToExactNamespaceDestruction() {
        RendererFixture(openRenderer = false).use { fixture ->
            fixture.gl.shaderCompiles = false
            fixture.gl.beforeNameDeletion = { throw AssertionError("Failed setup deleted a name individually") }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertTrue(fixture.gl.liveShaders.isNotEmpty())
            assertExactNamespaceRetiresRendererNames(fixture)
        }
    }

    private fun assertSuccessfulRead(fixture: RendererFixture, seed: Int = 0) {
        assertTrue(fixture.renderer.readFrameInto(fixture.carrier) >= 0)
        fixture.assertWrittenPixels(seed)
        assertEquals(0, fixture.carrier.position())
        assertEquals(fixture.carrier.capacity(), fixture.carrier.limit())
    }

    private fun assertRejectedAfterLatchWithoutRead(fixture: RendererFixture): CaptureBoundaryFailure {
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

    private fun assertUnusableBeforeNextLatch(fixture: RendererFixture) {
        fixture.targetPlatform.beforeLatch = { throw AssertionError("An unusable graph entered latch") }
        fixture.disallowDrawAndRead()

        val failure = assertFailsWith<CaptureBoundaryFailure> {
            fixture.renderer.readFrameInto(ByteBuffer.allocateDirect(fixture.carrier.capacity()))
        }

        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
    }

    private fun assertFailedOpenQuarantinesNamespace(fixture: RendererFixture) {
        val maxTextureSize = IntArray(1)
        val failure = assertFailsWith<CaptureBoundaryFailure> {
            fixture.eglOwner.runGlesGroup { gl ->
                gl.getInteger(GLES20.GL_MAX_TEXTURE_SIZE, maxTextureSize)
                true
            }
        }
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertEquals(0, maxTextureSize[0], "An unusable graph entered a valid GLES operation")
        fixture.targetPlatform.beforeLatch = { throw AssertionError("Failed Open entered latch") }
        fixture.disallowDrawAndRead()
        assertFailsWith<Exception> { fixture.renderer.readFrameInto(fixture.carrier) }
    }

    private fun assertExactNamespaceRetiresRendererNames(fixture: RendererFixture) {
        val partialRetirement = fixture.renderer.close()
        assertNull(partialRetirement.cleanupFailure)
        val residue = assertNotNull(partialRetirement.glNameResidue)
        val foreignProof = destroyGraphicsTestNamespace()

        assertFalse(foreignProof.retires(residue))
        assertFalse(fixture.renderer.retireGLNamesAfterContextDestroyed(foreignProof))
        assertNotNull(fixture.renderer.close().glNameResidue)
        fixture.close()
        assertTrue(assertNotNull(fixture.namespaceProof).retires(residue))
        assertNull(fixture.renderer.close().residue)
    }

    private class ColorDepthCase(
        val red: Int = 8,
        val green: Int? = 8,
        val blue: Int = 8,
        val glError: Int = GLES20.GL_NO_ERROR,
        val problem: ScreenCaptureProblem,
    )

    private class RendererFixture(openRenderer: Boolean = true) : AutoCloseable {
        val eglPlatform = GraphicsTestEglPlatform()
        val gl = GraphicsTestGlesPlatform()
        val eglOwner = EglOwner(eglPlatform, gl)
        val targetPlatform = RendererTargetPlatform()
        val clock = ReadbackClock()
        private val plan = graphicsTestPlan()
        private val storage = ByteBuffer.allocateDirect(plan.rgbaCarrierByteCount + 2 * GUARD_SIZE)
        val carrier: ByteBuffer
        val renderer: GLRenderer
        var namespaceProof: EglOwner.GLNamespaceDestroyedProof? = null
            private set
        private var closed = false
        private val targetOwner: TargetOwner

        init {
            val precision = eglOwner.open()
            targetOwner = TargetOwner(
                captureHandler = Handler(Looper.getMainLooper()),
                eglOwner = eglOwner,
                frameSignalSink = { throw AssertionError("The renderer fixture installs no frame listener") },
                callbackBoundary = object : CaptureCallbackBoundary {
                    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
                        throw AssertionError("Unexpected target callback", failure)
                    }
                },
                expectedProjectionToken = ProjectionOwner.Token(),
                platformSdkInt = Build.VERSION.SDK_INT,
                platform = targetPlatform,
            )
            targetOwner.open(plan)
            renderer = GLRenderer(
                eglOwner = eglOwner,
                targetOwner = targetOwner,
                precision = precision,
                readbackClock = clock,
                platformSdkInt = Build.VERSION.SDK_INT,
            )
            if (openRenderer) openRenderer()
            for (index in 0 until storage.capacity()) storage.put(index, SENTINEL)
            carrier = storage.duplicate().apply {
                position(GUARD_SIZE)
                limit(GUARD_SIZE + plan.rgbaCarrierByteCount)
            }.slice()
            gl.pixelSeed = { targetPlatform.latchedSeed }
        }

        fun openRenderer() = renderer.open(plan)

        fun carrierBytes(): ByteArray = ByteArray(carrier.capacity()) { storage.get(it + GUARD_SIZE) }

        fun assertGuardsUnchanged() {
            for (offset in 0 until GUARD_SIZE) {
                assertEquals(SENTINEL, storage.get(offset), "prefix guard byte $offset")
                assertEquals(SENTINEL, storage.get(GUARD_SIZE + carrier.capacity() + offset), "suffix guard byte $offset")
            }
        }

        fun assertWrittenPixels(seed: Int = 0) {
            assertContentEquals(ByteArray(carrier.capacity()) { (seed + it).toByte() }, carrierBytes())
            assertGuardsUnchanged()
        }

        fun allowDrawAndRead() {
            gl.beforeDraw = {}
            gl.beforePixelWrite = {}
        }

        fun disallowDrawAndRead() {
            gl.beforeDraw = { throw AssertionError("Read was rejected before drawing") }
            gl.beforePixelWrite = { throw AssertionError("Read was rejected before pixel transfer") }
        }

        override fun close() {
            if (closed) return
            closed = true
            val rendererRetirement = renderer.close()
            assertNull(rendererRetirement.cleanupFailure)
            val listenerRemoval = targetOwner.fenceAndRemoveListener()
            assertNull(listenerRemoval.failure)
            val targetRetirement = targetOwner.releaseKnownUnattached(listenerRemoval.proof)
            assertNull(targetRetirement.cleanupFailure)
            val eglRetirement = eglOwner.close(allowInitializationRelease = !targetOwner.blocksEglInitializationRelease)
            assertNull(eglRetirement.cleanupFailure)
            assertNull(eglRetirement.residue)

            val proof = assertNotNull(eglRetirement.namespaceDestroyedProof)
            namespaceProof = proof
            rendererRetirement.glNameResidue?.let {
                assertTrue(proof.retires(it))
                assertTrue(renderer.retireGLNamesAfterContextDestroyed(proof))
            }
            targetRetirement.glNameResidue?.let {
                assertTrue(proof.retires(it))
                assertTrue(targetOwner.retireOesTextureNameAfterContextDestroyed(proof))
            }
        }
    }

    private class ReadbackClock(var nanos: Long = 100L) : ElapsedRealtimeClock {
        override fun nowNanos(): Long = nanos
    }

    private class RendererTargetPlatform : TargetPlatform {
        private val surfaceTexture: SurfaceTexture = mockk()
        private val surface: Surface = mockk()
        var pendingSeed = 0
        var latchedSeed = 0
            private set
        var beforeLatch: () -> Unit = {}
        var readDataSpace: () -> Int = { DataSpace.DATASPACE_SRGB }
        var nonfiniteTransformIndex: Int? = null

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture = surfaceTexture

        override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
            assertSame(this.surfaceTexture, surfaceTexture)
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
            assertSame(this.surfaceTexture, surfaceTexture)
            return surface
        }

        override fun setFrameListener(
            surfaceTexture: SurfaceTexture,
            listener: SurfaceTexture.OnFrameAvailableListener,
            handler: Handler,
        ) = throw AssertionError("listener installation was not expected")

        override fun clearFrameListener(surfaceTexture: SurfaceTexture) =
            throw AssertionError("listener removal was not expected")

        override fun updateTexImage(surfaceTexture: SurfaceTexture) {
            assertSame(this.surfaceTexture, surfaceTexture)
            beforeLatch()
            latchedSeed = pendingSeed
        }

        override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) {
            assertSame(this.surfaceTexture, surfaceTexture)
            destination.fill(0f)
            for (index in 0..3) destination[5 * index] = 1f
            nonfiniteTransformIndex?.let { destination[it] = Float.NaN }
        }

        override fun dataSpace(surfaceTexture: SurfaceTexture): Int {
            assertSame(this.surfaceTexture, surfaceTexture)
            return readDataSpace()
        }

        override fun releaseSurface(surface: Surface) = assertSame(this.surface, surface)

        override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) = assertSame(this.surfaceTexture, surfaceTexture)
    }

    private companion object {
        private const val GUARD_SIZE = 4
        private const val SENTINEL: Byte = 0x5A
    }
}

internal class GraphicsTestEglPlatform : EglPlatform {
    private val display: EGLDisplay = mockk()
    private val config: EGLConfig = mockk()
    private val context: EGLContext = mockk()
    private val surface: EGLSurface = mockk()
    override var currentDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private set
    override var currentContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private set
    override var currentReadSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    override var currentDrawSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    var readbackBindingError = EGL14.EGL_SUCCESS
    var afterReadbackProbe: () -> Unit = {}

    fun restoreOwnedSurfaces() {
        currentReadSurface = surface
        currentDrawSurface = surface
    }

    override fun getDefaultDisplay(): EGLDisplay = display

    override fun initialize(display: EGLDisplay): Boolean {
        assertSame(this.display, display)
        return true
    }

    override fun chooseConfig(
        display: EGLDisplay,
        attributes: IntArray,
        configs: Array<EGLConfig?>,
        count: IntArray,
    ): Boolean {
        assertSame(this.display, display)
        configs[0] = config
        count[0] = 1
        return true
    }

    override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext {
        assertSame(this.display, display)
        assertSame(this.config, config)
        return context
    }

    override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface {
        assertSame(this.display, display)
        assertSame(this.config, config)
        return surface
    }

    override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
        assertSame(this.display, display)
        if (context === EGL14.EGL_NO_CONTEXT) {
            assertSame(EGL14.EGL_NO_SURFACE, surface)
            currentDisplay = EGL14.EGL_NO_DISPLAY
            currentContext = EGL14.EGL_NO_CONTEXT
            currentReadSurface = EGL14.EGL_NO_SURFACE
            currentDrawSurface = EGL14.EGL_NO_SURFACE
        } else {
            assertSame(this.surface, surface)
            assertSame(this.context, context)
            val isReadbackProbe = currentContext === context
            if (isReadbackProbe && readbackBindingError != EGL14.EGL_SUCCESS) return false
            currentDisplay = display
            currentContext = context
            restoreOwnedSurfaces()
            if (isReadbackProbe) afterReadbackProbe()
        }
        return true
    }

    override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
        assertSame(this.display, display)
        assertSame(this.context, context)
        return true
    }

    override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean {
        assertSame(this.display, display)
        assertSame(this.surface, surface)
        return true
    }

    override fun releaseDisplayInitialization(display: EGLDisplay): Boolean = true
    override fun releaseThread(): Boolean = true
    override fun getError(): Int = readbackBindingError
}

internal class GraphicsTestGlesPlatform : GlesPlatform {
    private class Program {
        val attachedShaders = mutableSetOf<Int>()
        var linked = false
        var deletePending = false
    }

    private var nextName = 1
    private val programs = mutableMapOf<Int, Program>()
    private val shadersPendingDeletion = mutableSetOf<Int>()
    val liveShaders = mutableSetOf<Int>()
    val liveTextures = mutableSetOf<Int>()
    var currentProgram = 0
        private set
    var incompleteFramebuffer = false
    var outputRedBits = 8
    var outputGreenBits: Int? = 8
    var outputBlueBits = 8
    var shaderCompiles = true
    var nextError: Int = GLES20.GL_NO_ERROR
    var shaderDeletionError: Int = GLES20.GL_NO_ERROR
    var beforeShaderCreation: () -> Unit = {}
    var beforeTextureCreation: () -> Unit = {}
    var beforeTextureBind: () -> Unit = {}
    var beforeNameDeletion: () -> Unit = {}
    var beforeDraw: () -> Unit = {}
    var beforePixelWrite: () -> Unit = {}
    var afterPixelWrite: () -> Unit = {}
    var pixelSeed: () -> Int = { 0 }

    fun hasLiveProgram(program: Int): Boolean = program in programs

    override fun getError(): Int {
        val error = nextError
        nextError = GLES20.GL_NO_ERROR
        return error
    }

    override fun getExtensions(): String = "GL_OES_EGL_image_external"

    override fun getInteger(name: Int, values: IntArray) {
        when (name) {
            GLES20.GL_MAX_TEXTURE_SIZE -> values[0] = 4096
            GLES20.GL_MAX_VIEWPORT_DIMS -> {
                values[0] = 4096
                values[1] = 4096
            }

            GLES20.GL_RED_BITS -> values[0] = outputRedBits
            GLES20.GL_GREEN_BITS -> outputGreenBits?.let { values[0] = it }
            GLES20.GL_BLUE_BITS -> values[0] = outputBlueBits
            else -> throw AssertionError("Unexpected integer query: $name")
        }
    }

    override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) {
        range[0] = 127
        range[1] = 127
        precision[0] = 23
    }

    override fun genTextures(names: IntArray) {
        beforeTextureCreation()
        names[0] = nextName++
        liveTextures += names[0]
    }

    override fun bindTexture(target: Int, texture: Int) {
        beforeTextureBind()
        assertTrue(texture in liveTextures)
    }

    override fun texParameter(target: Int, name: Int, value: Int) = Unit
    override fun texImage2D(width: Int, height: Int) = Unit

    override fun deleteTextures(names: IntArray) {
        beforeNameDeletion()
        assertTrue(liveTextures.remove(names[0]), "Deleting a texture that is no longer live")
    }

    override fun genFramebuffers(names: IntArray) {
        names[0] = nextName++
    }

    override fun bindFramebuffer(framebuffer: Int) = Unit
    override fun framebufferTexture2D(texture: Int) = Unit
    override fun checkFramebufferStatus(): Int =
        if (incompleteFramebuffer) GLES20.GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT else GLES20.GL_FRAMEBUFFER_COMPLETE

    override fun deleteFramebuffers(names: IntArray) = beforeNameDeletion()

    override fun createShader(type: Int): Int {
        beforeShaderCreation()
        return nextName++.also { liveShaders += it }
    }

    override fun shaderSource(shader: Int, source: String) = Unit
    override fun compileShader(shader: Int) = Unit

    override fun getShaderCompileStatus(shader: Int, status: IntArray) {
        status[0] = if (shaderCompiles) GLES20.GL_TRUE else GLES20.GL_FALSE
    }

    override fun deleteShader(shader: Int) {
        beforeNameDeletion()
        if (shaderDeletionError != GLES20.GL_NO_ERROR) {
            nextError = shaderDeletionError
            return
        }
        assertTrue(shader in liveShaders, "Deleting a shader that is no longer live")
        shadersPendingDeletion += shader
        retireShaderIfDetached(shader)
    }

    override fun createProgram(): Int = nextName++.also { programs[it] = Program() }

    override fun attachShader(program: Int, shader: Int) {
        assertTrue(shader in liveShaders)
        programs.getValue(program).attachedShaders += shader
    }

    override fun bindAttribLocation(program: Int, index: Int, name: String) = Unit

    override fun linkProgram(program: Int) {
        val candidate = programs.getValue(program)
        candidate.linked = candidate.attachedShaders.isNotEmpty() && liveShaders.containsAll(candidate.attachedShaders)
    }

    override fun getProgramLinkStatus(program: Int, status: IntArray) {
        status[0] = if (programs.getValue(program).linked) GLES20.GL_TRUE else GLES20.GL_FALSE
    }

    override fun getUniformLocation(program: Int, name: String): Int = nextName++

    override fun detachShader(program: Int, shader: Int) {
        assertTrue(programs.getValue(program).attachedShaders.remove(shader), "Detaching a shader that is not attached")
        retireShaderIfDetached(shader)
    }

    override fun deleteProgram(program: Int) {
        beforeNameDeletion()
        if (program == currentProgram) {
            programs.getValue(program).deletePending = true
        } else {
            retireProgram(program)
        }
    }

    override fun useProgram(program: Int) {
        if (program != 0) assertTrue(programs.getValue(program).linked)
        if (currentProgram != program && programs[currentProgram]?.deletePending == true) {
            retireProgram(currentProgram)
        }
        currentProgram = program
    }

    private fun retireProgram(program: Int) {
        val retired = assertNotNull(programs.remove(program), "Deleting a program that is no longer live")
        retired.attachedShaders.forEach(::retireShaderIfDetached)
    }

    private fun retireShaderIfDetached(shader: Int) {
        if (shader in shadersPendingDeletion && programs.values.none { shader in it.attachedShaders }) {
            shadersPendingDeletion.remove(shader)
            liveShaders.remove(shader)
        }
    }

    override fun viewport(width: Int, height: Int) = Unit
    override fun activeTexture(textureUnit: Int) = Unit
    override fun uniform1i(location: Int, value: Int) = Unit
    override fun uniform1f(location: Int, value: Float) = Unit
    override fun uniformMatrix4fv(location: Int, values: FloatArray) = Unit
    override fun vertexAttribPointer(index: Int, values: Buffer) = Unit
    override fun enableVertexAttribArray(index: Int) = Unit
    override fun enableAllColorChannels() = Unit
    override fun setPackAlignmentToOne() = Unit
    override fun disable(capability: Int) = Unit

    override fun drawTriangleStrip() {
        beforeDraw()
        assertTrue(programs.getValue(currentProgram).linked, "Draw requires a live linked program")
    }

    override fun readPixels(width: Int, height: Int, carrier: Buffer) {
        beforePixelWrite()
        val destination = carrier as ByteBuffer
        val byteCount = 4 * width * height
        assertTrue(destination.remaining() >= byteCount, "Pixel transfer would overrun the destination range")
        val start = destination.position()
        val seed = pixelSeed()
        for (index in 0 until byteCount) destination.put(start + index, (seed + index).toByte())
        afterPixelWrite()
    }
}

internal fun graphicsTestPlan(widthPx: Int = 2): CapturePlan = CapturePlan(
    appliedSourceRect = ImageRect.create(0, 0, widthPx, 1),
    rotation = Rotation.Degrees0,
    mirror = Mirror.None,
    colorMode = ColorMode.Color,
    sourceWidthPx = widthPx,
    sourceHeightPx = 1,
    densityDpi = 1,
    targetMode = CaptureTargetMode.Full,
    minimumTargetWidthPx = widthPx,
    minimumTargetHeightPx = 1,
    rgbaLayout = Rgba8888Layout.create(widthPx, 1),
)

internal fun destroyGraphicsTestNamespace(): EglOwner.GLNamespaceDestroyedProof {
    val owner = EglOwner(GraphicsTestEglPlatform(), GraphicsTestGlesPlatform())
    owner.open()
    val result = owner.close(allowInitializationRelease = true)
    assertNull(result.cleanupFailure)
    assertNull(result.residue)
    return assertNotNull(result.namespaceDestroyedProof)
}
