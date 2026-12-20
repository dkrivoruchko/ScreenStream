package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.view.Surface
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class TargetOwnerLifecycleTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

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

    @Test
    fun interruptedOpenRollsBackOnlyAcquiredResourcesOnce() {
        for (step in TargetOpenStep.entries) {
            TargetFixture().use { fixture ->
                val platform = fixture.platform
                val failure = OutOfMemoryError("Out of memory during $step")
                when (step) {
                    TargetOpenStep.CreateSurfaceTexture -> platform.beforeTextureCreation = { throw failure }
                    TargetOpenStep.SetDefaultBufferSize -> platform.beforeBufferSize = { throw failure }
                    TargetOpenStep.CreateSurface -> platform.beforeSurfaceCreation = { throw failure }
                }

                val thrown = assertFailsWith<OutOfMemoryError> { fixture.target.open(graphicsTestPlan()) }
                assertSame(failure, thrown)
                assertFalse(platform.producerReleased)
                assertFalse(platform.consumerReleased)
                assertEquals(setOf(platform.textureName), fixture.gl.liveTextures)
                repeat(2) {
                    val rollback = fixture.target.rollbackUnattached()
                    assertNull(rollback.cleanupFailure)
                    assertNull(rollback.residue)
                }
                assertFalse(platform.producerReleased)
                assertEquals(step != TargetOpenStep.CreateSurfaceTexture, platform.consumerReleased)
                assertTrue(fixture.gl.liveTextures.isEmpty())
                val retirement = fixture.retireEgl()
                assertNull(retirement.cleanupFailure)
                assertNull(retirement.residue)
            }
        }
    }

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
                assertSame(injected, firstRelease.residue)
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
                assertSame(injected, repeatedRelease.residue)
            }
        }
    }

    @Test
    fun installationThrowAfterRegistrationRequiresOneFencedClearBeforeRelease() {
        for (clearFailure in listOf(null, IllegalStateException("Listener clear failed"))) {
            TargetFixture().use { fixture ->
                fixture.target.open(graphicsTestPlan())
                val installFailure = IllegalStateException("Listener registered before failure")
                fixture.platform.afterListenerRegistration = { throw installFailure }
                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.target.installListener() }
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertSame(installFailure, failure.physicalCause)

                val deliver = fixture.platform.queuedFrameCallback()
                var clearAttempted = false
                fixture.platform.beforeListenerClear = {
                    assertFalse(clearAttempted, "Listener clear retried")
                    clearAttempted = true
                    deliver(fixture.platform.texture)
                    if (clearFailure != null) throw clearFailure
                }
                val removal = fixture.target.fenceAndRemoveListener()
                assertTrue(clearAttempted)
                deliver(fixture.platform.texture)
                assertTrue(fixture.frameSignals.isEmpty())
                val repeated = fixture.target.fenceAndRemoveListener()
                assertSame(clearFailure, removal.failure)
                assertSame(clearFailure, repeated.failure)

                val release = fixture.target.releaseKnownUnattached(removal.proof)
                if (clearFailure == null) {
                    assertNotNull(removal.proof)
                    assertNotNull(repeated.proof)
                    assertNull(release.cleanupFailure)
                    assertNull(release.residue)
                    assertTrue(fixture.platform.producerReleased)
                    assertTrue(fixture.platform.consumerReleased)
                } else {
                    assertNull(removal.proof)
                    assertNull(repeated.proof)
                    assertNotNull(release.cleanupFailure)
                    assertNotNull(release.residue)
                    assertFalse(fixture.platform.producerReleased)
                    assertFalse(fixture.platform.consumerReleased)
                    assertTrue(fixture.target.blocksEglInitializationRelease)
                }
            }
        }
    }

    @Test
    fun onlyTheRegisteredTextureSignalsItsSourceBeforeListenerRemoval() {
        TargetFixture().use { fixture ->
            fixture.target.open(graphicsTestPlan())
            fixture.target.installListener()
            val deliver = fixture.platform.queuedFrameCallback()

            deliver(mockk())
            assertTrue(fixture.frameSignals.isEmpty())

            deliver(fixture.platform.texture)
            assertSame(fixture.target.sourceAvailability, fixture.frameSignals.single())
            fixture.frameSignals.clear()

            fixture.platform.beforeListenerClear = {
                deliver(fixture.platform.texture)
                assertTrue(fixture.frameSignals.isEmpty(), "Callback during listener removal offered a source")
            }
            val removal = fixture.target.fenceAndRemoveListener()
            assertNull(removal.failure)
            deliver(fixture.platform.texture)
            assertTrue(fixture.frameSignals.isEmpty())

            val retired = fixture.target.releaseKnownUnattached(assertNotNull(removal.proof))
            assertNull(retired.cleanupFailure)
            assertNull(retired.residue)
        }
    }

    @Test
    fun listenerFailureNamesTheExactSourceAndFencedDeliveryCannotReportAgain() {
        val failure = IllegalStateException("frame signal failed")
        TargetFixture().use { fixture ->
            fixture.signalFailure = failure
            fixture.target.open(graphicsTestPlan())
            fixture.target.installListener()
            val queued = fixture.platform.queuedFrameCallback()
            queued(fixture.platform.texture)
            val removal = fixture.target.fenceAndRemoveListener()
            queued(fixture.platform.texture)
            val (identity, reported) = fixture.failures.single()
            assertSame(fixture.target.sourceAvailability.token, assertIs<CaptureCallbackIdentity.Target>(identity).sourceToken)
            assertSame(failure, reported)
            assertNull(fixture.target.releaseKnownUnattached(removal.proof).residue)
        }
    }

    @Test
    fun listenerRegistrationClosesRollbackAndUnrelatedSurfaceReceiptsCannotReleaseTheTarget() {
        for (replaced in listOf(false, true)) {
            TargetFixture().use { fixture ->
                val target = fixture.target
                target.open(graphicsTestPlan())
                target.installListener()
                assertNotNull(target.rollbackUnattached().residue)
                val listener = assertNotNull(target.fenceAndRemoveListener().proof)
                val other = mockk<Surface>()
                assertNotNull(target.releaseAfterDisplayDetach(listener, ProjectionOwner.VirtualDisplayDetachProof(other)).residue)
                assertFailsWith<IllegalStateException> {
                    target.recordSurfaceReplacement(ProjectionOwner.SurfaceReplacementProof(other, target.producerSurface))
                }
                assertNotNull(target.releaseAfterReplacement(listener).residue)
                assertFalse(fixture.platform.producerReleased)
                assertFalse(fixture.platform.consumerReleased)

                val released = if (replaced) {
                    target.recordSurfaceReplacement(ProjectionOwner.SurfaceReplacementProof(target.producerSurface, other))
                    target.releaseAfterReplacement(listener)
                } else {
                    target.releaseAfterDisplayDetach(listener, ProjectionOwner.VirtualDisplayDetachProof(target.producerSurface))
                }
                assertNull(released.cleanupFailure)
                assertNull(released.residue)
                assertTrue(fixture.platform.producerReleased)
                assertTrue(fixture.platform.consumerReleased)
                assertTrue(fixture.gl.liveTextures.isEmpty())
            }
        }
    }

    @Test
    fun onlyTheTargetsProjectionCanProveDisplayReleaseOrAbsence() {
        for (createDisplay in listOf(false, true)) {
            fun registeredOwner(): ProjectionOwner {
                val platform = RecordingProjectionPlatform().apply { creationResult = mockk() }
                return projectionOwner(mockk(), platform).also { owner ->
                    assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
                }
            }

            val projection = registeredOwner()
            val foreignProjection = registeredOwner()
            val foreignSurface = mockk<Surface>()
            TargetFixture(projection.token).use { fixture ->
                val target = fixture.target
                val plan = graphicsTestPlan()
                target.open(plan)
                target.installListener()
                val surface = target.producerSurface
                try {
                    if (createDisplay) {
                        for ((owner, attachment) in listOf(projection to surface, foreignProjection to foreignSurface)) {
                            assertSame(
                                ProjectionOwner.VirtualDisplayCreationResult.Created,
                                owner.createVirtualDisplay(target.targetWidthPx, target.targetHeightPx, plan.densityDpi),
                            )
                            assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(attachment))
                        }
                    }

                    val removal = target.fenceAndRemoveListener()
                    assertNull(removal.failure)
                    val listenerProof = assertNotNull(removal.proof)
                    val foreignProof = assertNotNull(foreignProjection.retireDisplay(foreignSurface).releaseProof)
                    val denied = target.releaseAfterDisplayRelease(listenerProof, foreignProof)
                    assertIs<CapturePhysicalException>(denied.cleanupFailure)
                    assertSame(denied.cleanupFailure, denied.residue)
                    assertFalse(fixture.platform.producerReleased)
                    assertFalse(fixture.platform.consumerReleased)
                    assertEquals(setOf(fixture.platform.textureName), fixture.gl.liveTextures)

                    val ownProof = assertNotNull(projection.retireDisplay(surface).releaseProof)
                    val released = target.releaseAfterDisplayRelease(listenerProof, ownProof)
                    assertNull(released.cleanupFailure)
                    assertNull(released.residue)
                    assertTrue(fixture.platform.producerReleased)
                    assertTrue(fixture.platform.consumerReleased)
                    assertTrue(fixture.gl.liveTextures.isEmpty())
                    assertNull(fixture.retireEgl().residue)
                } finally {
                    for ((owner, attachment) in listOf(projection to surface, foreignProjection to foreignSurface)) {
                        owner.fenceCallbacks()
                        owner.stopProjectionAndUnregisterCallback()
                        owner.retireDisplay(attachment)
                    }
                }
            }
        }
    }

    private enum class TargetOpenStep { CreateSurfaceTexture, SetDefaultBufferSize, CreateSurface }

    private class TargetFixture(projectionToken: ProjectionOwner.Token = ProjectionOwner.Token()) : AutoCloseable {
        val gl = GraphicsTestGlesPlatform()
        val platform = TargetTestPlatform()
        val frameSignals = mutableListOf<SourceAvailability>()
        var signalFailure: Exception? = null
        val failures = mutableListOf<Pair<CaptureCallbackIdentity, Exception>>()
        private val eglOwner = EglOwner(GraphicsTestEglPlatform(), gl).also { it.open() }
        val target = TargetOwner(
            captureHandler = mockk(),
            eglOwner = eglOwner,
            frameSignalSink = { source ->
                signalFailure?.let { throw it }
                frameSignals += source
            },
            callbackBoundary = object : CaptureCallbackBoundary {
                override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
                    if (failure !== signalFailure) throw AssertionError("Unexpected Target callback failure", failure)
                    failures += identity to failure
                }
            },
            expectedProjectionToken = projectionToken,
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            platform = platform,
        )

        fun retireEgl(): EglOwner.EglRetirementOutcome =
            eglOwner.close(allowInitializationRelease = !target.blocksEglInitializationRelease)

        override fun close() {
            val removal = target.fenceAndRemoveListener()
            if (removal.proof != null) target.releaseKnownUnattached(removal.proof)
            retireEgl()
        }
    }

    private class TargetTestPlatform : TargetPlatform {
        val texture: SurfaceTexture = mockk()
        private val surface: Surface = mockk()
        private var listener: SurfaceTexture.OnFrameAvailableListener? = null
        var textureName: Int = 0
        var beforeTextureCreation: () -> Unit = {}
        var beforeBufferSize: () -> Unit = {}
        var beforeSurfaceCreation: () -> Unit = {}
        var afterListenerRegistration: () -> Unit = {}
        var beforeListenerClear: () -> Unit = {}
        var beforeProducerRelease: () -> Unit = {}
        var beforeConsumerRelease: () -> Unit = {}
        var producerReleased = false
            private set
        var consumerReleased = false
            private set

        fun queuedFrameCallback(): (SurfaceTexture) -> Unit = assertNotNull(listener)::onFrameAvailable

        override fun createSurfaceTexture(oesTextureName: Int): SurfaceTexture {
            textureName = oesTextureName
            beforeTextureCreation()
            return texture
        }

        override fun setDefaultBufferSize(surfaceTexture: SurfaceTexture, widthPx: Int, heightPx: Int) {
            assertSame(texture, surfaceTexture)
            beforeBufferSize()
        }

        override fun createSurface(surfaceTexture: SurfaceTexture): Surface {
            assertSame(texture, surfaceTexture)
            beforeSurfaceCreation()
            return surface
        }

        override fun setFrameListener(
            surfaceTexture: SurfaceTexture,
            listener: SurfaceTexture.OnFrameAvailableListener,
            handler: Handler,
        ) {
            assertSame(texture, surfaceTexture)
            this.listener = listener
            afterListenerRegistration()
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
