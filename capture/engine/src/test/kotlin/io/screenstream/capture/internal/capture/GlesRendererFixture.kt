package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.os.Build
import android.os.Handler
import android.view.Surface
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class GlesRendererFixture(openRenderer: Boolean = true, sdkInt: Int = Build.VERSION_CODES.TIRAMISU) : AutoCloseable {
    val egl = GraphicsTestEglPlatform()
    val gl = GraphicsTestGlesPlatform()
    val eglOwner = EglOwner(egl, gl)
    val source = RendererTargetPlatform()
    val clock = RendererClock()
    private val plan = graphicsTestPlan()
    private val storage = ByteBuffer.allocateDirect(plan.rgbaLayout.byteCount + 2 * GUARD_SIZE)
    val carrier: ByteBuffer
    var afterTransfer: () -> Unit = {}
    private var transferredBytes: ByteArray? = null
    val renderer: GlesRenderer
    var namespaceProof: EglOwner.GLNamespaceDestroyedProof? = null
        private set
    private var closed = false
    private val targetOwner: TargetOwner

    init {
        val precision = eglOwner.open()
        targetOwner = TargetOwner(
            captureHandler = mockk<Handler>(),
            eglOwner = eglOwner,
            frameSignalSink = { throw AssertionError("The renderer fixture installs no frame listener") },
            callbackBoundary = object : CaptureCallbackBoundary {
                override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
                    throw AssertionError("Unexpected target callback", failure)
                }
            },
            expectedProjectionToken = ProjectionOwner.Token(),
            platformSdkInt = sdkInt,
            platform = source,
        )
        targetOwner.open(plan)
        renderer = GlesRenderer(
            eglOwner = eglOwner,
            targetOwner = targetOwner,
            fragmentPrecision = precision,
            readbackClock = clock,
            platformSdkInt = sdkInt,
        )
        if (openRenderer) openRenderer()
        for (index in 0 until storage.capacity()) storage.put(index, SENTINEL)
        carrier = storage.duplicate().apply {
            position(GUARD_SIZE)
            limit(GUARD_SIZE + plan.rgbaLayout.byteCount)
        }.slice()
        gl.pixelSeed = { source.latchedSeed }
        gl.afterPixelWrite = {
            // A failed Read promises no usable pixels. Observe the write before the postchecks.
            transferredBytes = carrierBytes()
            assertGuardsUnchanged()
            afterTransfer()
        }
    }

    val sourceTexture: Int get() = targetOwner.requireOesTextureName()

    fun openRenderer() = renderer.open(plan)

    fun applyPlan(replacement: CapturePlan) {
        eglOwner.requireCurrentBinding()
        eglOwner.checkTargetAndOutputLimits(replacement)
        renderer.applyAfterPreflight(replacement)
    }

    fun carrierBytes(): ByteArray = ByteArray(carrier.capacity()) { storage.get(it + GUARD_SIZE) }

    fun assertGuardsUnchanged() {
        for (offset in 0 until GUARD_SIZE) {
            assertEquals(SENTINEL, storage.get(offset), "prefix guard byte $offset")
            assertEquals(SENTINEL, storage.get(GUARD_SIZE + carrier.capacity() + offset), "suffix guard byte $offset")
        }
    }

    fun assertTransferredPixels() {
        assertContentEquals(ByteArray(carrier.capacity()) { it.toByte() }, transferredBytes)
        assertGuardsUnchanged()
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
        gl.beforeDraw = { throw AssertionError("Unexpected draw for a rejected read") }
        gl.beforePixelWrite = { throw AssertionError("Unexpected transfer for a rejected read") }
    }

    override fun close() = retire(expectedFailure = null)

    fun retire(expectedFailure: Throwable?) {
        if (closed) return
        closed = true
        val healthy = eglOwner.isHealthy
        val rendererRetirement = renderer.close()
        val listenerRemoval = targetOwner.fenceAndRemoveListener()
        val targetRetirement = targetOwner.releaseKnownUnattached(listenerRemoval.proof)
        val eglRetirement = eglOwner.close(allowInitializationRelease = !targetOwner.blocksEglInitializationRelease)
        assertSame(expectedFailure, rendererRetirement.cleanupFailure)
        assertNull(listenerRemoval.failure)
        assertNull(targetRetirement.cleanupFailure)
        assertNull(eglRetirement.cleanupFailure)
        assertNull(eglRetirement.residue)

        val proof = assertNotNull(eglRetirement.namespaceDestroyedProof)
        namespaceProof = proof
        assertTrue(proof.matches(eglOwner))
        if (healthy) {
            assertNull(rendererRetirement.residue)
            assertNull(targetRetirement.residue)
            assertFalse(gl.hasLiveFramebuffers)
            assertTrue(gl.liveTextures.isEmpty())
        } else {
            assertNotNull(targetRetirement.glNameResidue)
        }
        if (rendererRetirement.residue != null) assertNotNull(rendererRetirement.glNameResidue)
        rendererRetirement.glNameResidue?.let {
            assertTrue(proof.retires(it))
            assertTrue(renderer.retireGLNamesAfterContextDestroyed(proof))
            assertNull(renderer.close().residue)
        }
        targetRetirement.glNameResidue?.let {
            assertTrue(proof.retires(it))
            assertTrue(targetOwner.retireOesTextureNameAfterContextDestroyed(proof))
            assertNull(targetOwner.releaseKnownUnattached(listenerRemoval.proof).residue)
        }
    }

    private companion object {
        private const val GUARD_SIZE = 4
        private const val SENTINEL: Byte = 0x5A
    }
}

internal class RendererClock(var nanos: Long = 100L) : ElapsedRealtimeClock {
    override fun nowNanos(): Long = nanos
}

internal class RendererTargetPlatform : TargetPlatform {
    private val surfaceTexture: SurfaceTexture = mockk()
    private val surface: Surface = mockk()
    var pendingSeed = 0
    var latchedSeed = -1
        private set
    var beforeLatch: () -> Unit = {}
    var beforeTransform: () -> Unit = {}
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
        beforeTransform()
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

internal fun assertSuccessfulRendererRead(fixture: GlesRendererFixture, seed: Int = 0) {
    assertEquals(0L, fixture.renderer.readFrameInto(fixture.carrier), "The test clock did not advance")
    fixture.assertWrittenPixels(seed)
    assertEquals(0, fixture.carrier.position())
    assertEquals(fixture.carrier.capacity(), fixture.carrier.limit())
}

internal fun assertFurtherReadsFailBeforeLatch(fixture: GlesRendererFixture) {
    fixture.source.beforeLatch = { throw AssertionError("An unusable graph entered latch") }
    fixture.disallowDrawAndRead()

    val loan = ByteBuffer.allocateDirect(fixture.carrier.capacity())
    val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.renderer.readFrameInto(loan) }

    assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
    assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
    assertContentEquals(ByteArray(loan.capacity()), ByteArray(loan.capacity()) { loan.get(it) })
}

internal fun assertOnlyOwnedContextRetiresNames(fixture: GlesRendererFixture, expectedFailure: Throwable? = null) {
    val partialRetirement = fixture.renderer.close()
    assertSame(expectedFailure, partialRetirement.cleanupFailure)
    val residue = assertNotNull(partialRetirement.glNameResidue)
    val foreignProof = destroyGraphicsTestNamespace()

    assertFalse(foreignProof.retires(residue))
    assertFalse(fixture.renderer.retireGLNamesAfterContextDestroyed(foreignProof))
    assertNotNull(fixture.renderer.close().glNameResidue)
    fixture.retire(expectedFailure)
    assertTrue(assertNotNull(fixture.namespaceProof).retires(residue))
    assertNull(fixture.renderer.close().residue)
}
