package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class TargetOwnerLifecycleTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    // Verification: CAP-03
    @Test
    fun targetRejectsSecondOpenAfterFailureOrRetirement() {
        for (firstOpenFails in listOf(false, true)) {
            TargetFixture().use { fixture ->
                if (firstOpenFails) {
                    val denied = assertFailsWith<CaptureBoundaryFailure> {
                        fixture.target.open(graphicsTestPlan(widthPx = 4097))
                    }
                    assertSame(ScreenCaptureProblem.ResourceExhausted, denied.problem)
                } else {
                    fixture.target.open(graphicsTestPlan())
                    val retired = fixture.target.rollbackUnattached()
                    assertNull(retired.cleanupFailure)
                    assertNull(retired.residue)
                }
                fixture.gl.beforeTextureCreation = { throw AssertionError("A second Open reached OES acquisition") }
                fixture.platform.beforeTextureCreation = { throw AssertionError("A second Open acquired a SurfaceTexture") }

                assertFailsWith<IllegalStateException> { fixture.target.open(graphicsTestPlan()) }
            }
        }
    }

    // Verification: TGT-04
    @Test
    fun interruptedOesSetupLeavesTextureForExactNamespaceDestruction() {
        TargetFixture().use { fixture ->
            val injected = OutOfMemoryError("OES texture bind aborted")
            fixture.gl.beforeTextureBind = { throw injected }
            fixture.gl.beforeNameDeletion = { throw AssertionError("Interrupted GLES setup deleted a texture individually") }
            fixture.platform.beforeTextureCreation = { throw AssertionError("Interrupted OES setup acquired a SurfaceTexture") }

            val escaped = assertFailsWith<OutOfMemoryError> { fixture.target.open(graphicsTestPlan()) }

            assertSame(injected, escaped)
            val rollback = fixture.target.rollbackUnattached()
            assertNull(rollback.cleanupFailure)
            val residue = assertNotNull(rollback.glNameResidue)

            val foreignProof = destroyGraphicsTestNamespace()
            assertFalse(foreignProof.retires(residue))
            assertFalse(fixture.target.retireOesTextureNameAfterContextDestroyed(foreignProof))
            assertNotNull(fixture.target.rollbackUnattached().glNameResidue)

            val retirement = fixture.retireEgl()
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            val ownProof = assertNotNull(retirement.namespaceDestroyedProof)
            assertTrue(ownProof.retires(residue))
            assertTrue(fixture.target.retireOesTextureNameAfterContextDestroyed(ownProof))
            assertNull(fixture.target.rollbackUnattached().residue)
        }
    }

    // Verification: CAP-03
    @Test
    fun releaseRequiresListenerRemovalProofFromThisTarget() {
        TargetFixture().use { fixture ->
            fixture.target.open(graphicsTestPlan())
            fixture.target.installListener()
            val foreignProof = TargetFixture().use { other ->
                assertNotNull(other.target.fenceAndRemoveListener().proof)
            }

            for (proof in listOf(null, foreignProof)) {
                val denied = fixture.target.releaseKnownUnattached(proof)
                assertNotNull(denied.cleanupFailure)
                assertNotNull(denied.residue)
                assertFalse(fixture.platform.producerReleased)
                assertFalse(fixture.platform.consumerReleased)
            }

            val removal = fixture.target.fenceAndRemoveListener()
            assertNull(removal.failure)
            val retired = fixture.target.releaseKnownUnattached(assertNotNull(removal.proof))
            assertNull(retired.cleanupFailure)
            assertNull(retired.residue)
            assertTrue(fixture.platform.producerReleased)
            assertTrue(fixture.platform.consumerReleased)
        }
    }

    // Verification: CAP-03
    @Test
    fun releaseStopsAtFirstAndroidFailureWithoutRetry() {
        for (producerReleaseFails in listOf(true, false)) {
            TargetFixture().use { fixture ->
                fixture.target.open(graphicsTestPlan())
                fixture.target.installListener()
                val proof = assertNotNull(fixture.target.fenceAndRemoveListener().proof)
                val injected = IllegalStateException("Android object release was not proved")
                if (producerReleaseFails) {
                    fixture.platform.beforeProducerRelease = { throw injected }
                    fixture.platform.beforeConsumerRelease = { throw AssertionError("Consumer released after producer failure") }
                } else {
                    fixture.platform.beforeConsumerRelease = { throw injected }
                }
                fixture.gl.beforeNameDeletion = { throw AssertionError("Texture deleted after Android release failure") }

                val firstRelease = fixture.target.releaseKnownUnattached(proof)

                assertSame(injected, firstRelease.cleanupFailure)
                assertNotNull(firstRelease.residue)
                if (producerReleaseFails) {
                    assertFalse(fixture.platform.producerReleased)
                    fixture.platform.beforeProducerRelease = { throw AssertionError("Producer release retried") }
                } else {
                    assertTrue(fixture.platform.producerReleased)
                    fixture.platform.beforeConsumerRelease = { throw AssertionError("Consumer release retried") }
                }
                assertFalse(fixture.platform.consumerReleased)

                val repeatedRelease = fixture.target.releaseKnownUnattached(proof)

                assertSame(injected, repeatedRelease.cleanupFailure)
                assertNotNull(repeatedRelease.residue)
            }
        }
    }

    @Test
    fun onlyOwnUnfencedListenerOffersSourceOpportunity() {
        TargetFixture().use { fixture ->
            fixture.target.open(graphicsTestPlan())
            fixture.target.installListener()
            val deliver = fixture.platform.queuedFrameCallback()

            deliver(mockk())
            assertNull(fixture.offeredSource)

            deliver(fixture.platform.texture)
            assertNotNull(fixture.offeredSource)
            fixture.offeredSource = null

            fixture.platform.beforeListenerClear = {
                deliver(fixture.platform.texture)
                assertNull(fixture.offeredSource, "Callback during listener removal offered a source")
            }
            val removal = fixture.target.fenceAndRemoveListener()
            assertNull(removal.failure)
            deliver(fixture.platform.texture)
            assertNull(fixture.offeredSource)

            val retired = fixture.target.releaseKnownUnattached(assertNotNull(removal.proof))
            assertNull(retired.cleanupFailure)
            assertNull(retired.residue)
        }
    }

    private class TargetFixture : AutoCloseable {
        val gl = GraphicsTestGlesPlatform()
        val platform = TargetTestPlatform()
        var offeredSource: SourceAvailability? = null
        private val eglOwner = EglOwner(GraphicsTestEglPlatform(), gl).also { it.open() }
        val target = TargetOwner(
            captureHandler = Handler(Looper.getMainLooper()),
            eglOwner = eglOwner,
            frameSignalSink = { offeredSource = it },
            callbackBoundary = object : CaptureCallbackBoundary {
                override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
                    throw AssertionError("Unexpected Target callback failure", failure)
                }
            },
            expectedProjectionToken = ProjectionOwner.Token(),
            platformSdkInt = Build.VERSION.SDK_INT,
            platform = platform,
        )

        fun retireEgl(): EglOwner.EglRetirementOutcome =
            eglOwner.close(allowInitializationRelease = !target.blocksEglInitializationRelease)

        override fun close() {
            retireEgl()
        }
    }

    private class TargetTestPlatform : TargetPlatform {
        val texture: SurfaceTexture = mockk()
        private val surface: Surface = mockk()
        private var listener: SurfaceTexture.OnFrameAvailableListener? = null
        var beforeTextureCreation: () -> Unit = {}
        var beforeListenerClear: () -> Unit = {}
        var beforeProducerRelease: () -> Unit = {}
        var beforeConsumerRelease: () -> Unit = {}
        var producerReleased = false
            private set
        var consumerReleased = false
            private set

        fun queuedFrameCallback(): (SurfaceTexture) -> Unit = assertNotNull(listener)::onFrameAvailable

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture {
            beforeTextureCreation()
            return texture
        }

        override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
            assertSame(texture, surfaceTexture)
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
            assertSame(texture, surfaceTexture)
            return surface
        }

        override fun setFrameListener(
            surfaceTexture: SurfaceTexture,
            listener: SurfaceTexture.OnFrameAvailableListener,
            handler: Handler,
        ) {
            assertSame(texture, surfaceTexture)
            this.listener = listener
        }

        override fun clearFrameListener(surfaceTexture: SurfaceTexture) {
            assertSame(texture, surfaceTexture)
            beforeListenerClear()
            listener = null
        }

        override fun updateTexImage(surfaceTexture: SurfaceTexture) =
            throw AssertionError("A source notification must not latch an image")

        override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) =
            throw AssertionError("A source notification must not read a transform")

        override fun dataSpace(surfaceTexture: SurfaceTexture): Int =
            throw AssertionError("A source notification must not query dataspace")

        override fun releaseSurface(surface: Surface) {
            assertSame(this.surface, surface)
            assertFalse(producerReleased, "Producer release was retried")
            beforeProducerRelease()
            producerReleased = true
        }

        override fun releaseSurfaceTexture(surfaceTexture: SurfaceTexture) {
            assertSame(texture, surfaceTexture)
            assertFalse(consumerReleased, "Consumer release was retried")
            beforeConsumerRelease()
            consumerReleased = true
        }
    }
}
