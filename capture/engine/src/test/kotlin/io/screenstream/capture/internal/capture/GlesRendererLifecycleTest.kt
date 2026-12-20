package io.screenstream.capture.internal.capture

import android.opengl.GLES20
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.Rgba8888Layout
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class GlesRendererLifecycleTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun rendererRejectsSecondOpenAfterFailureOrRetirement() {
        for (firstOpenFails in listOf(false, true)) {
            GlesRendererFixture(openRenderer = false).use { fixture ->
                if (firstOpenFails) {
                    val denied = assertFailsWith<CaptureBoundaryFailure> {
                        fixture.renderer.open(graphicsTestPlan(widthPx = 4097))
                    }
                    assertSame(ScreenCaptureProblem.ResourceExhausted, denied.problem)
                } else {
                    fixture.openRenderer()
                    assertSuccessfulRendererRead(fixture)
                    val retirement = fixture.renderer.close()
                    assertNull(retirement.cleanupFailure)
                    assertNull(retirement.residue)
                }
                fixture.gl.beforeShaderCreation = { throw AssertionError("A second Open reached GLES acquisition") }

                assertFailsWith<IllegalStateException> { fixture.openRenderer() }
            }
        }
    }

    @Test
    fun incompleteOutputFramebufferRetainsNamesUntilExactNamespaceDestruction() {
        for (blueBits in listOf(8, 6)) {
            GlesRendererFixture(openRenderer = false).use { fixture ->
                fixture.gl.incompleteFramebuffer = true
                fixture.gl.outputBlueBits = blueBits

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFailedOpenBlocksRendering(fixture)
                assertOnlyOwnedContextRetiresNames(fixture)
            }
        }
    }

    @Test
    fun partialReplacementOfEqualByteCountOutputRequiresExactNamespaceRetirement() {
        GlesRendererFixture().use { fixture ->
            assertSuccessfulRendererRead(fixture)
            // Reshape the 2 x 1 output without changing the source or the loan size.
            val replacement = graphicsTestPlan(layout = Rgba8888Layout.create(widthPx = 1, heightPx = 2))
            val injected = IllegalStateException("Replacement texture bind failed")
            fixture.gl.beforeTextureBind = { throw injected }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.applyPlan(replacement) }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(injected, failure.physicalCause)
            fixture.gl.beforeNameDeletion = { throw AssertionError("Failed replacement deleted a name individually") }
            assertFurtherReadsFailBeforeLatch(fixture)
            assertOnlyOwnedContextRetiresNames(fixture)
        }
    }

    @Test
    fun guardedReadsFollowEachReshapeEvenWhenTheByteCountIsUnchanged() {
        GlesRendererFixture().use { fixture ->
            assertSuccessfulRendererRead(fixture)
            // The transfer model gives each row a distinct prefix. Old and new layouts both use eight bytes.
            fixture.applyPlan(graphicsTestPlan(layout = Rgba8888Layout.create(1, 2)))
            fixture.source.pendingSeed = 37
            assertEquals(0L, fixture.renderer.readFrameInto(fixture.carrier))
            assertContentEquals(byteArrayOf(37, 38, 39, 40, 53, 54, 55, 56), fixture.carrierBytes())
            fixture.assertGuardsUnchanged()
            assertEquals(0, fixture.carrier.position())
            assertEquals(8, fixture.carrier.limit())

            fixture.applyPlan(graphicsTestPlan())
            fixture.source.pendingSeed = 71
            assertSuccessfulRendererRead(fixture, seed = 71)

            val retirement = fixture.renderer.close()
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertFalse(fixture.gl.hasLiveFramebuffers)
            assertEquals(setOf(fixture.sourceTexture), fixture.gl.liveTextures)
        }
    }

    @Test
    fun missingOutputNamesOrInsufficientColorDepthInvalidateThePreviousOutput() {
        for ((fault, problem) in listOf(
            GraphicsTestGlesPlatform.SetupFault.TextureName to ScreenCaptureProblem.InternalFailure,
            GraphicsTestGlesPlatform.SetupFault.FramebufferName to ScreenCaptureProblem.InternalFailure,
            null to ScreenCaptureProblem.CaptureUnavailable,
        )) {
            GlesRendererFixture().use { fixture ->
                assertSuccessfulRendererRead(fixture)
                fixture.gl.setupFault = fault
                if (fault == null) fixture.gl.outputRedBits = 7
                val failure = assertFailsWith<CaptureBoundaryFailure> {
                    fixture.applyPlan(graphicsTestPlan(layout = Rgba8888Layout.create(1, 2)))
                }

                assertSame(problem, failure.problem)
                fixture.gl.beforeNameDeletion = { throw AssertionError("Unusable replacement attempted individual deletion") }
                assertFurtherReadsFailBeforeLatch(fixture)
                assertOnlyOwnedContextRetiresNames(fixture)
            }
        }
    }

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
            GlesRendererFixture(openRenderer = false).use { fixture ->
                fixture.gl.outputRedBits = case.red
                fixture.gl.outputGreenBits = case.green
                fixture.gl.outputBlueBits = case.blue
                fixture.gl.nextError = case.glError

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

                assertSame(case.problem, failure.problem)
                assertFailedOpenBlocksRendering(fixture)
                assertOnlyOwnedContextRetiresNames(fixture)
            }
        }
    }

    @Test
    fun rendererDrawsAfterShaderRetirementAndReleasesItsCurrentProgram() {
        GlesRendererFixture().use { fixture ->
            assertTrue(fixture.gl.liveShaders.isEmpty())
            assertSuccessfulRendererRead(fixture)
            val program = fixture.gl.currentProgram
            assertTrue(fixture.gl.hasLiveProgram(program))

            val retirement = fixture.renderer.close()

            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertFalse(fixture.gl.hasLiveProgram(program))
        }
    }

    @Test
    fun shaderRetirementFailureLeavesNamesForExactNamespaceDestruction() {
        GlesRendererFixture(openRenderer = false).use { fixture ->
            fixture.gl.shaderDeletionError = GLES20.GL_OUT_OF_MEMORY

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

            assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
            fixture.gl.beforeNameDeletion = { throw AssertionError("Unproved GLES deletion was retried") }
            assertFailedOpenBlocksRendering(fixture)
            assertOnlyOwnedContextRetiresNames(fixture)
        }
    }

    @Test
    fun failedShaderCompilationLeavesItsNameToExactNamespaceDestruction() {
        GlesRendererFixture(openRenderer = false).use { fixture ->
            fixture.gl.shaderCompiles = false
            fixture.gl.beforeNameDeletion = { throw AssertionError("Failed setup deleted a name individually") }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertTrue(fixture.gl.liveShaders.isNotEmpty())
            assertOnlyOwnedContextRetiresNames(fixture)
        }
    }

    @Test
    fun failedSetupRequiresNamespaceDestructionOnlyAfterAcquiringAName() {
        for (fault in GraphicsTestGlesPlatform.SetupFault.entries) {
            GlesRendererFixture(openRenderer = false).use { fixture ->
                fixture.gl.setupFault = fault
                fixture.gl.beforeNameDeletion = { throw AssertionError("Failed setup deleted individual GL names") }

                val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.openRenderer() }

                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem, fault.name)
                assertFailedOpenBlocksRendering(fixture)
                if (fault == GraphicsTestGlesPlatform.SetupFault.VertexName) {
                    val retirement = fixture.renderer.close()
                    assertNull(retirement.cleanupFailure)
                    assertNull(retirement.residue)
                } else {
                    assertOnlyOwnedContextRetiresNames(fixture)
                }
            }
        }
    }

    @Test
    fun rendererDeletionFailureIsNeverRetriedAndOnlyAnExactContextProofSettlesTheNames() {
        GlesRendererFixture().use { fixture ->
            assertSuccessfulRendererRead(fixture)
            val injected = IllegalStateException("Framebuffer deletion failed")
            fixture.gl.beforeNameDeletion = { throw injected }
            val first = fixture.renderer.close()

            val failure = assertIs<CaptureBoundaryFailure>(first.cleanupFailure)
            assertSame(injected, failure.physicalCause)
            assertSame(failure, first.residue)
            fixture.gl.beforeNameDeletion = { throw AssertionError("Unproved renderer deletion retried") }
            assertFurtherReadsFailBeforeLatch(fixture)
            assertOnlyOwnedContextRetiresNames(fixture, failure)
        }
    }

    private fun assertFailedOpenBlocksRendering(fixture: GlesRendererFixture) {
        val failure = assertFailsWith<CaptureBoundaryFailure> {
            fixture.eglOwner.runGlesGroup { throw AssertionError("Failed setup allowed further GLES work") }
        }
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        fixture.source.beforeLatch = { throw AssertionError("Failed setup entered latch") }
        fixture.disallowDrawAndRead()
        val before = fixture.carrierBytes()

        assertFailsWith<IllegalStateException> { fixture.renderer.readFrameInto(fixture.carrier) }

        assertTrue(fixture.renderer.canRestoreSourceOpportunityAfterReadFailure)
        assertContentEquals(before, fixture.carrierBytes())
        fixture.assertGuardsUnchanged()
        assertEquals(0, fixture.carrier.position())
        assertEquals(fixture.carrier.capacity(), fixture.carrier.limit())
    }

    private class ColorDepthCase(
        val red: Int = 8,
        val green: Int? = 8,
        val blue: Int = 8,
        val glError: Int = GLES20.GL_NO_ERROR,
        val problem: ScreenCaptureProblem,
    )
}
