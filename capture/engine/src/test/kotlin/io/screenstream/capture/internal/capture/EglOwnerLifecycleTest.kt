package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import io.mockk.mockk
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ImageRect
import io.screenstream.capture.Mirror
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.Rgba8888Layout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.Buffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class EglOwnerLifecycleTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    // Verification: CAP-03
    @Test
    fun openRequestsEs2PbufferAndChoosesOnlyValidFragmentPrecision() {
        listOf(
            PrecisionCase(intArrayOf(127, 127), 23, EglOwner.FragmentPrecision.High),
            PrecisionCase(intArrayOf(0, 0), 0, EglOwner.FragmentPrecision.Medium),
        ).forEach { case ->
            val fixture = Fixture(
                maxTextureSize = 64,
                maxViewportWidth = 80,
                maxViewportHeight = 80,
                highFloatRange = case.range,
                highFloatPrecision = case.precision,
            )

            assertSame(case.expected, fixture.open())

            assertRequiredConfigAttributes(assertNotNull(fixture.egl.configAttributes))
            val contextAttributes = attributePairs(assertNotNull(fixture.egl.contextAttributes))
            assertEquals(2, contextAttributes[EGL14.EGL_CONTEXT_CLIENT_VERSION])
            assertTrue(fixture.egl.hasOwnedBinding())
            assertGlesWorkIsUsable(fixture)
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertNull(retirement.residue)
        }

        listOf(
            Fixture(highFloatRange = intArrayOf(1, 0), highFloatPrecision = 1),
            Fixture(maxTextureSize = 0),
        ).forEach { malformed ->
            val failure = assertFailsWith<CaptureBoundaryFailure> { malformed.open() }
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertQuarantinedBeforeAnotherGroup(malformed)
            malformed.owner.close(allowInitializationRelease = true)
        }
    }

    // Verification: CAP-03
    @Test
    fun openRejectsASecondAttemptAfterCleanRetirement() {
        val opened = openedFixture()
        val failedAfterBinding = Fixture(maxTextureSize = 0)
        val failedBeforeDisplay = Fixture().apply { egl.returnedDisplay = EGL14.EGL_NO_DISPLAY }
        for (failed in listOf(failedAfterBinding, failedBeforeDisplay)) {
            assertFailsWith<CaptureBoundaryFailure> { failed.open() }
        }

        for (fixture in listOf(opened, failedAfterBinding, failedBeforeDisplay)) {
            assertNull(fixture.owner.close(allowInitializationRelease = true).residue)
            fixture.egl.beforeGetDisplay = { throw AssertionError("A second Open tried to acquire a display") }

            assertFailsWith<IllegalStateException> { fixture.open() }
        }
    }

    // Verification: CAP-03
    @Test
    fun boundContextRequiresAnExactExternalImageExtensionWithACleanProbe() {
        val privateExtension = "ANDROID_EMU_CHECKSUM_HELPER_v1"
        val fixture = Fixture()
        fixture.gl.extensionString = " $privateExtension GL_OES_EGL_image_external_essl3  GL_OES_EGL_image_external GL_EXT_texture_format_BGRA8888 "
        fixture.open()
        fixture.owner.checkTargetAndOutputLimits(plan(64, 64, 64, 64))
        assertGlesWorkIsUsable(fixture)
        assertCleanCloseWithoutRetry(fixture)

        val missingExtension = "$privateExtension GL_OES_EGL_image_external_essl3 GL_EXT_texture_format_BGRA8888"
        val cases = listOf(
            Triple(missingExtension, GLES20.GL_NO_ERROR, ScreenCaptureProblem.CaptureUnavailable),
            Triple("", GLES20.GL_NO_ERROR, ScreenCaptureProblem.CaptureUnavailable),
            Triple(null, GLES20.GL_NO_ERROR, ScreenCaptureProblem.InternalFailure),
            Triple("GL_OES_EGL_image_external\tGL_EXT_texture_format_BGRA8888", GLES20.GL_NO_ERROR, ScreenCaptureProblem.InternalFailure),
            Triple("GL_OES_EGL_image_external $privateExtension\u0000", GLES20.GL_NO_ERROR, ScreenCaptureProblem.InternalFailure),
            Triple(missingExtension, GLES20.GL_OUT_OF_MEMORY, ScreenCaptureProblem.ResourceExhausted),
        )
        for ((extensions, glError, problem) in cases) {
            val denied = Fixture()
            denied.gl.extensionString = extensions
            denied.gl.enqueueError(glError)

            val failure = assertFailsWith<CaptureBoundaryFailure> { denied.open() }

            assertSame(problem, failure.problem, "extensions=$extensions, glError=$glError")
            assertQuarantinedBeforeAnotherGroup(denied)
            assertCleanCloseWithoutRetry(denied)
        }
    }

    // Verification: TGT-01
    @Test
    fun textureAndViewportLimitsIndependentlyBoundTargetAndOutput() {
        val textureLimited = Fixture(maxTextureSize = 64, maxViewportWidth = 100, maxViewportHeight = 100)
        textureLimited.open()
        textureLimited.owner.checkTargetAndOutputLimits(plan(64, 64, 64, 64))
        for (denied in listOf(plan(64, 65, 64, 64), plan(64, 64, 65, 64))) {
            assertCapacityDenialKeepsOwnerUsable(textureLimited, denied)
        }
        assertNull(textureLimited.owner.close(allowInitializationRelease = true).residue)

        val viewportLimited = Fixture(maxTextureSize = 100, maxViewportWidth = 80, maxViewportHeight = 60)
        viewportLimited.open()
        viewportLimited.owner.checkTargetAndOutputLimits(plan(80, 60, 80, 60))
        for (denied in listOf(plan(81, 60, 80, 60), plan(80, 61, 80, 60), plan(80, 60, 81, 60), plan(80, 60, 80, 61))) {
            assertCapacityDenialKeepsOwnerUsable(viewportLimited, denied)
        }
        assertNull(viewportLimited.owner.close(allowInitializationRelease = true).residue)
    }

    private fun assertCapacityDenialKeepsOwnerUsable(fixture: Fixture, denied: CapturePlan) {
        val result = assertFailsWith<CaptureBoundaryFailure> { fixture.owner.checkTargetAndOutputLimits(denied) }
        assertSame(ScreenCaptureProblem.ResourceExhausted, result.problem)
        assertGlesWorkIsUsable(fixture)
    }

    // Verification: CAP-03
    @Test
    fun openRejectsAnUnprovedInitialBindingBeforeGlesEntry() {
        listOf(
            OpenBindingFailureCase("makeCurrent false") { platform ->
                platform.bindResult = false
                platform.enqueueError(EGL14.EGL_BAD_CONTEXT)
            },
            OpenBindingFailureCase("current display mismatch") { platform ->
                platform.bindCurrentDisplayOverride = mockk()
            },
            OpenBindingFailureCase("current context mismatch") { platform ->
                platform.bindCurrentContextOverride = mockk()
            },
            OpenBindingFailureCase("current read mismatch") { platform ->
                platform.bindCurrentReadSurfaceOverride = mockk()
            },
            OpenBindingFailureCase("current draw mismatch") { platform ->
                platform.bindCurrentDrawSurfaceOverride = mockk()
            },
        ).forEach { case ->
            val fixture = Fixture()
            case.configure(fixture.egl)
            fixture.gl.beforeGlesOperation = { throw AssertionError("GLES entered with an unproved initial binding") }
            val currentFailure = assertFailsWith<CaptureBoundaryFailure> { fixture.open() }
            assertSame(ScreenCaptureProblem.InternalFailure, currentFailure.problem, case.name)
            assertCleanCloseWithoutRetry(fixture)
        }
    }

    // Verification: CAP-03
    @Test
    fun glesPostprobeFollowsTheCommandAndQuarantinesOnFailure() {
        val commandFailure = IllegalStateException("command failed")
        val probeFailure = IllegalArgumentException("postprobe failed")
        val physicalCause = IllegalArgumentException("already classified")
        val classified = CaptureBoundaryFailure(ScreenCaptureProblem.CaptureUnavailable, physicalCause)
        val cases = listOf(
            GlesFailureCase("out of memory", ScreenCaptureProblem.ResourceExhausted, glError = GLES20.GL_OUT_OF_MEMORY),
            GlesFailureCase("ordinary GL error", ScreenCaptureProblem.InternalFailure, glError = GLES20.GL_INVALID_OPERATION),
            GlesFailureCase(
                "command before probe exception",
                ScreenCaptureProblem.InternalFailure,
                commandFailure = commandFailure,
                probeFailure = probeFailure,
            ),
            GlesFailureCase(
                "classified command before GL error",
                ScreenCaptureProblem.CaptureUnavailable,
                glError = GLES20.GL_OUT_OF_MEMORY,
                commandFailure = classified,
            ),
            GlesFailureCase("probe exception", ScreenCaptureProblem.InternalFailure, probeFailure = probeFailure),
            GlesFailureCase("unsuccessful command", ScreenCaptureProblem.InternalFailure, commandsSucceeded = false),
        )
        for (case in cases) {
            val fixture = openedFixture()
            val failure = assertFailsWith<CaptureBoundaryFailure> {
                fixture.owner.runGlesGroup {
                    fixture.gl.enqueueError(case.probeFailure ?: case.glError)
                    case.commandFailure?.let { throw it }
                    case.commandsSucceeded
                }
            }
            assertSame(case.problem, failure.problem, case.name)
            if (case.commandFailure === classified) {
                assertSame(classified, failure, case.name)
                assertSame(physicalCause, failure.physicalCause, case.name)
            } else {
                (case.commandFailure ?: case.probeFailure)?.let { cause ->
                    assertSame(cause, failure.physicalCause, case.name)
                }
            }
            assertQuarantinedBeforeAnotherGroup(fixture)
            assertNull(fixture.owner.close(allowInitializationRelease = true).residue)
        }
    }

    // Verification: CAP-03
    @Test
    fun outOfMemoryEscapesBeforeCleanup() {
        openedFixture().let { fixture ->
            val failure = OutOfMemoryError("command OOME")
            fixture.gl.beforeProbe = { throw AssertionError("The GLES postprobe ran after a command OOME") }

            val escaped = assertFailsWith<OutOfMemoryError> {
                fixture.owner.runGlesGroup { throw failure }
            }

            assertSame(failure, escaped)
            assertFalse(fixture.egl.contextDestroyAttempted)
            assertFalse(fixture.egl.pbufferDestroyAttempted)
            assertFalse(fixture.egl.threadReleaseAttempted)
            assertQuarantinedBeforeAnotherGroup(fixture)
            fixture.owner.close(allowInitializationRelease = true)
        }

        openedFixture().let { fixture ->
            val failure = OutOfMemoryError("postprobe OOME")
            fixture.gl.enqueueError(failure)

            val escaped = assertFailsWith<OutOfMemoryError> {
                fixture.owner.runGlesGroup { true }
            }

            assertSame(failure, escaped)
            assertFalse(fixture.egl.contextDestroyAttempted)
            assertFalse(fixture.egl.pbufferDestroyAttempted)
            assertFalse(fixture.egl.threadReleaseAttempted)
            assertQuarantinedBeforeAnotherGroup(fixture)
            fixture.owner.close(allowInitializationRelease = true)
        }

        Fixture().let { fixture ->
            val failure = OutOfMemoryError("pbuffer OOME")
            fixture.egl.createPbufferFailure = failure

            val escaped = assertFailsWith<OutOfMemoryError> { fixture.open() }

            assertSame(failure, escaped)
            assertFalse(fixture.egl.contextDestroyAttempted)
            assertFalse(fixture.egl.bindingAttempted)
            assertFalse(fixture.egl.threadReleaseAttempted)
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertEquals(expected = true, actual = retirement.namespaceDestroyedProof?.matches(fixture.owner))
            assertTrue(fixture.egl.contextDestroyAttempted)
        }
    }

    // Verification: CAP-03
    @Test
    fun pbufferFailureRetiresContextOnce() {
        val acquisitionException = IllegalArgumentException("pbuffer failed")
        val destroyException = IllegalStateException("context destroy failed")
        val cases = listOf(
            PbufferFailureCase("bad-alloc", EGL14.EGL_BAD_ALLOC, null, DestroyOutcome.Success),
            PbufferFailureCase("bad-alloc/destroy-false", EGL14.EGL_BAD_ALLOC, null, DestroyOutcome.ReturnFalse),
            PbufferFailureCase("bad-alloc/destroy-throws", EGL14.EGL_BAD_ALLOC, null, DestroyOutcome.Throw(destroyException)),
            PbufferFailureCase("exception", null, acquisitionException, DestroyOutcome.Success),
            PbufferFailureCase("other-egl-error", EGL14.EGL_BAD_SURFACE, null, DestroyOutcome.Success),
        )

        cases.forEach { case ->
            val fixture = Fixture()
            if (case.eglError != null) {
                fixture.egl.createdPbuffer = EGL14.EGL_NO_SURFACE
                fixture.egl.enqueueError(case.eglError)
            } else {
                fixture.egl.createPbufferFailure = case.acquisitionFailure
            }
            when (val destroy = case.destroyOutcome) {
                DestroyOutcome.Success -> Unit
                DestroyOutcome.ReturnFalse -> {
                    fixture.egl.destroyContextResult = false
                    fixture.egl.enqueueError(EGL14.EGL_BAD_CONTEXT)
                }

                is DestroyOutcome.Throw -> fixture.egl.destroyContextFailure = destroy.failure
            }

            val acquisitionFailure = captureThrowable { fixture.open() }

            if (case.acquisitionFailure != null) {
                assertSame(case.acquisitionFailure, acquisitionFailure)
            } else {
                assertIs<CaptureBoundaryFailure>(acquisitionFailure, case.name)
                val expected = if (case.eglError == EGL14.EGL_BAD_ALLOC) {
                    ScreenCaptureProblem.ResourceExhausted
                } else {
                    ScreenCaptureProblem.InternalFailure
                }
                assertSame(expected, acquisitionFailure.problem, case.name)
            }
            assertFalse(fixture.egl.contextDestroyAttempted, case.name)
            assertFalse(fixture.egl.bindingAttempted, case.name)
            assertFalse(fixture.egl.pbufferDestroyAttempted, case.name)
            assertFalse(fixture.egl.threadReleaseAttempted, case.name)

            val first = fixture.owner.close(allowInitializationRelease = true)
            val repeated = fixture.owner.close(allowInitializationRelease = true)

            assertTrue(fixture.egl.contextDestroyAttempted, case.name)
            assertFalse(fixture.egl.pbufferDestroyAttempted, case.name)
            assertFalse(fixture.egl.threadReleaseAttempted, case.name)
            assertEquals(case.destroyOutcome == DestroyOutcome.Success, fixture.egl.displayReleaseAttempted, case.name)
            when (val destroy = case.destroyOutcome) {
                DestroyOutcome.Success -> {
                    assertNull(first.cleanupFailure, case.name)
                    assertNull(first.residue, case.name)
                    assertEquals(
                        expected = true,
                        actual = first.namespaceDestroyedProof?.matches(fixture.owner),
                        message = case.name,
                    )
                    assertNull(repeated.cleanupFailure, case.name)
                    assertNull(repeated.residue, case.name)
                }

                DestroyOutcome.ReturnFalse -> {
                    assertNotNull(first.cleanupFailure, case.name)
                    assertNotNull(first.residue, case.name)
                    assertNull(first.namespaceDestroyedProof, case.name)
                    assertNotNull(repeated.cleanupFailure, case.name)
                    assertNotNull(repeated.residue, case.name)
                    assertNull(repeated.namespaceDestroyedProof, case.name)
                }

                is DestroyOutcome.Throw -> {
                    assertSame(destroy.failure, first.cleanupFailure, case.name)
                    assertNotNull(first.residue, case.name)
                    assertNull(first.namespaceDestroyedProof, case.name)
                    assertSame(destroy.failure, repeated.cleanupFailure, case.name)
                    assertNotNull(repeated.residue, case.name)
                    assertNull(repeated.namespaceDestroyedProof, case.name)
                }
            }
        }
    }

    // Verification: CAP-03
    @Test
    fun bindingThreadAndUnbindGateRetirement() {
        val fixture = openedFixture()
        val wrongThreadClose = AtomicReference<EglOwner.EglRetirementOutcome>()
        val wrongThreadGles = AtomicReference<Throwable>()
        var commandEntered = false
        val worker = Thread {
            wrongThreadClose.set(fixture.owner.close(allowInitializationRelease = true))
            wrongThreadGles.set(
                captureThrowable {
                    fixture.owner.runGlesGroup {
                        commandEntered = true
                        true
                    }
                },
            )
        }
        worker.start()
        worker.join(5_000L)
        check(!worker.isAlive) { "EGL test worker did not finish" }

        assertNull(wrongThreadClose.get().cleanupFailure)
        assertNotNull(wrongThreadClose.get().residue)
        assertNull(wrongThreadClose.get().namespaceDestroyedProof)
        assertTrue(wrongThreadGles.get() is CaptureBoundaryFailure)
        assertSame(ScreenCaptureProblem.InternalFailure, (wrongThreadGles.get() as CaptureBoundaryFailure).problem)
        assertFalse(commandEntered)
        assertFalse(fixture.egl.unbindAttempted)
        assertFalse(fixture.egl.contextDestroyAttempted)
        assertNull(fixture.owner.close(allowInitializationRelease = true).residue)

        val unbindException = IllegalStateException("unbind failed")
        listOf(
            UnbindFailureCase("returned false", returnedFalse = true),
            UnbindFailureCase("returned true without proof", currentContextAfterReturn = mockk()),
            UnbindFailureCase("threw Exception", failure = unbindException),
        ).forEach { case ->
            val blocked = openedFixture()
            if (case.returnedFalse) {
                blocked.egl.unbindResult = false
                blocked.egl.enqueueError(EGL14.EGL_BAD_CONTEXT)
            }
            blocked.egl.unbindCurrentContextOverride = case.currentContextAfterReturn
            blocked.egl.unbindFailure = case.failure
            val first = blocked.owner.close(allowInitializationRelease = true)
            val repeated = blocked.owner.close(allowInitializationRelease = true)

            for (outcome in listOf(first, repeated)) {
                assertNotNull(outcome.cleanupFailure, case.name)
                assertNotNull(outcome.residue, case.name)
                assertNull(outcome.namespaceDestroyedProof, case.name)
                case.failure?.let { assertSame(it, outcome.cleanupFailure, case.name) }
            }
            assertTrue(blocked.egl.unbindAttempted)
            assertFalse(blocked.egl.contextDestroyAttempted)
            assertFalse(blocked.egl.pbufferDestroyAttempted)
            assertFalse(blocked.egl.displayReleaseAttempted, case.name)
            assertFalse(blocked.egl.threadReleaseAttempted)
        }
    }

    // Verification: CAP-03
    @Test
    fun closeRunsCleanupAndPreservesFailurePrecedence() {
        val contextFailure = IllegalStateException("context destroy failed")
        val surfaceFailure = IllegalArgumentException("surface destroy failed")
        val releaseFailure = UnsupportedOperationException("thread release failed")
        val cases = listOf(
            CloseCase("success"),
            CloseCase("context", contextFailure = contextFailure),
            CloseCase("surface", surfaceFailure = surfaceFailure),
            CloseCase("release", releaseFailure = releaseFailure),
            CloseCase(
                "all",
                contextFailure = contextFailure,
                surfaceFailure = surfaceFailure,
                releaseFailure = releaseFailure,
            ),
        )

        cases.forEach { case ->
            val fixture = openedFixture()
            fixture.egl.destroyContextFailure = case.contextFailure
            fixture.egl.destroySurfaceFailure = case.surfaceFailure
            fixture.egl.releaseThreadFailure = case.releaseFailure

            val first = fixture.owner.close(allowInitializationRelease = true)
            val repeated = fixture.owner.close(allowInitializationRelease = true)

            assertTrue(fixture.egl.contextDestroyAttempted, case.name)
            assertTrue(fixture.egl.pbufferDestroyAttempted, case.name)
            assertTrue(fixture.egl.threadReleaseAttempted, case.name)
            val canReleaseDisplay = case.contextFailure == null && case.surfaceFailure == null
            assertEquals(canReleaseDisplay, fixture.egl.displayReleaseAttempted, case.name)

            val expectedFailure = case.contextFailure ?: case.surfaceFailure ?: case.releaseFailure
            for (outcome in listOf(first, repeated)) {
                assertSame(expectedFailure, outcome.cleanupFailure, case.name)
                if (expectedFailure == null) {
                    assertNull(outcome.residue, case.name)
                } else {
                    assertNotNull(outcome.residue, case.name)
                }
            }
            if (case.contextFailure == null) {
                assertEquals(
                    expected = true,
                    actual = first.namespaceDestroyedProof?.matches(fixture.owner),
                    message = case.name,
                )
            } else {
                assertNull(first.namespaceDestroyedProof, case.name)
            }
            if (expectedFailure == null) {
                assertNull(repeated.namespaceDestroyedProof, case.name)
            }
        }

        val rawOomeFixture = openedFixture()
        val rawOome = OutOfMemoryError("context destroy OOME")
        rawOomeFixture.egl.destroyContextFailure = rawOome

        val escaped = assertFailsWith<OutOfMemoryError> {
            rawOomeFixture.owner.close(allowInitializationRelease = true)
        }

        assertSame(rawOome, escaped)
        assertTrue(rawOomeFixture.egl.contextDestroyAttempted)
        assertFalse(rawOomeFixture.egl.pbufferDestroyAttempted)
        assertFalse(rawOomeFixture.egl.threadReleaseAttempted)

        val second = rawOomeFixture.owner.close(allowInitializationRelease = true)
        val repeated = rawOomeFixture.owner.close(allowInitializationRelease = true)
        assertTrue(rawOomeFixture.egl.contextDestroyAttempted)
        assertTrue(rawOomeFixture.egl.pbufferDestroyAttempted)
        assertTrue(rawOomeFixture.egl.threadReleaseAttempted)
        assertNull(second.cleanupFailure)
        assertNotNull(second.residue)
        assertNull(second.namespaceDestroyedProof)
        assertNull(repeated.cleanupFailure)
        assertNotNull(repeated.residue)
        assertNull(repeated.namespaceDestroyedProof)
    }

    // Verification: CAP-03
    @Test
    fun initialBadAllocRequiresIndependentSameThreadUnbindProof() {
        val failedBindFixture = Fixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
        }
        val failure = assertFailsWith<CaptureBoundaryFailure> { failedBindFixture.open() }
        assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
        val otherThread = AtomicReference<EglOwner.EglRetirementOutcome>()
        val worker = Thread { otherThread.set(failedBindFixture.owner.close(allowInitializationRelease = true)) }
        worker.start()
        worker.join(5_000)
        check(!worker.isAlive) { "EGL test worker did not finish" }
        assertNotNull(otherThread.get().residue)
        assertFalse(failedBindFixture.egl.unbindAttempted)
        assertCleanCloseWithoutRetry(failedBindFixture)

        val unproved = Fixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
            egl.unbindCurrentContextOverride = egl.context
        }
        assertFailsWith<CaptureBoundaryFailure> { unproved.open() }

        val first = unproved.owner.close(allowInitializationRelease = true)
        val repeated = unproved.owner.close(allowInitializationRelease = true)
        for (outcome in listOf(first, repeated)) {
            assertNotNull(outcome.cleanupFailure)
            assertNotNull(outcome.residue)
            assertNull(outcome.namespaceDestroyedProof)
        }
        assertFalse(unproved.egl.contextDestroyAttempted)
        assertFalse(unproved.egl.pbufferDestroyAttempted)
        assertFalse(unproved.egl.displayReleaseAttempted)
        assertFalse(unproved.egl.threadReleaseAttempted)
    }

    // Verification: CAP-03
    @Test
    fun missingDisplayReportsTheSentinelAndAnyEglError() {
        for (error in listOf(EGL14.EGL_SUCCESS, EGL14.EGL_BAD_PARAMETER)) {
            val fixture = Fixture().apply {
                egl.returnedDisplay = EGL14.EGL_NO_DISPLAY
                egl.enqueueError(error)
            }

            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.open() }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            val diagnostic = assertNotNull(failure.physicalCause.message)
            if (error == EGL14.EGL_BAD_PARAMETER) {
                assertTrue("0x300c" in diagnostic)
            } else {
                assertFalse(Regex("0x[0-9a-fA-F]+").containsMatchIn(diagnostic))
            }
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertFalse(fixture.egl.displayReleaseAttempted)
        }
    }

    // Verification: CAP-03
    @Test
    fun initializationAcquisitionAndReleaseAreMonotone() {
        listOf(false, true).forEach { throws ->
            val fixture = Fixture()
            val failure = IllegalStateException("initialize")
            fixture.egl.initializeResult = false
            if (throws) fixture.egl.initializeFailure = failure
            val opening = captureThrowable { fixture.open() }
            if (throws) assertSame(failure, opening) else assertIs<CaptureBoundaryFailure>(opening)
            val first = fixture.owner.close(allowInitializationRelease = true)

            if (throws) assertNotNull(first.residue) else assertNull(first.residue)
            fixture.owner.close(allowInitializationRelease = true)
            assertFalse(fixture.egl.displayReleaseAttempted)
        }

        val ordinary = IllegalStateException("display release")
        val raw = AssertionError("display release")
        listOf(null, ordinary, raw).forEach { failure ->
            val fixture = openedFixture()
            fixture.egl.displayReleaseResult = false
            fixture.egl.initializationReleaseFailure = failure
            val first = if (failure === raw) {
                assertSame(raw, captureThrowable { fixture.owner.close(allowInitializationRelease = true) })
                fixture.owner.close(allowInitializationRelease = true)
            } else fixture.owner.close(allowInitializationRelease = true)
            assertNotNull(first.residue)
            assertEquals(expected = true, actual = first.namespaceDestroyedProof?.matches(fixture.owner))
            if (failure === ordinary) assertSame(ordinary, first.cleanupFailure)

            fixture.owner.close(allowInitializationRelease = true)
            assertTrue(fixture.egl.displayReleaseAttempted)
            assertTrue(fixture.egl.threadReleaseAttempted)
        }
        val threadFailure = IllegalStateException("thread release")
        val bothFailed = openedFixture()
        bothFailed.egl.initializationReleaseFailure = ordinary
        bothFailed.egl.releaseThreadFailure = threadFailure
        val both = bothFailed.owner.close(allowInitializationRelease = true)
        assertSame(ordinary, both.cleanupFailure)
        assertNotNull(both.residue)
        assertTrue(bothFailed.egl.threadReleaseAttempted)
        assertEquals(expected = true, actual = both.namespaceDestroyedProof?.matches(bothFailed.owner))

        val denied = openedFixture()
        val retained = denied.owner.close(allowInitializationRelease = false)
        assertNotNull(retained.residue)
        assertEquals(expected = true, actual = retained.namespaceDestroyedProof?.matches(denied.owner))

        assertNotNull(denied.owner.close(allowInitializationRelease = true).residue)
        assertFalse(denied.egl.displayReleaseAttempted)
        assertTrue(denied.egl.threadReleaseAttempted)
    }

    // Verification: CAP-03
    @Test
    fun zeroMatchingConfigsIsCaptureUnavailableWithoutContextCreation() {
        val fixture = Fixture().apply {
            // EGL only defines array entries below the returned count.
            egl.selectedConfigCount = 0
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
            egl.beforeCreateContext = { throw AssertionError("Zero configs still entered context creation") }
        }

        val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.open() }

        assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
        assertEquals("No EGL config matches the ES2 RGBA8888 pbuffer request", failure.physicalCause.message)
        val retirement = fixture.owner.close(allowInitializationRelease = true)
        assertNull(retirement.cleanupFailure)
        assertNull(retirement.residue)
        assertNull(retirement.namespaceDestroyedProof)
        assertTrue(fixture.egl.displayReleaseAttempted)
        assertFalse(fixture.egl.threadReleaseAttempted)
        assertNull(fixture.owner.close(allowInitializationRelease = true).residue)
    }

    // Verification: CAP-03
    @Test
    fun malformedConfigCountOrMissingConfigIsInternalFailure() {
        val excessiveCount = Fixture().apply { egl.selectedConfigCount = 2 }
        val unwrittenCount = Fixture().apply { egl.selectedConfigCount = null }
        val missingConfig = Fixture().apply { egl.selectedConfig = null }

        for (fixture in listOf(excessiveCount, unwrittenCount, missingConfig)) {
            val failure = assertFailsWith<CaptureBoundaryFailure> { fixture.open() }

            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(fixture.egl.contextCreationAttempted)
            assertNull(fixture.owner.close(allowInitializationRelease = true).residue)
            assertTrue(fixture.egl.displayReleaseAttempted)
        }
    }

    // Verification: CAP-03
    @Test
    fun failedThreadReleaseIsTheLastEglCallAndRetainsResidue() {
        val fixture = openedFixture().apply { egl.releaseThreadResult = false }

        val first = fixture.owner.close(allowInitializationRelease = true)

        val repeated = fixture.owner.close(allowInitializationRelease = true)

        for (outcome in listOf(first, repeated)) {
            assertNotNull(outcome.cleanupFailure)
            assertNotNull(outcome.residue)
            assertTrue(assertNotNull(outcome.namespaceDestroyedProof).matches(fixture.owner))
        }
        assertTrue(fixture.egl.displayReleaseAttempted)
        assertTrue(fixture.egl.threadReleaseAttempted)
    }

    // Verification: CAP-03
    @Test
    fun sharedAndroidDisplaySurvivesOtherOwnersHeldOrUnprovedRetirement() {
        for (retainA in listOf(false, true)) {
            val model = SharedDisplayModel()
            val a = model.client(holdDestruction = !retainA, denyUnbind = retainA)
            val b = model.client()
            val threadA = Executors.newSingleThreadExecutor()
            val threadB = Executors.newSingleThreadExecutor()
            try {
                threadA.submit<EglOwner.FragmentPrecision> { a.owner.open() }.get(5, TimeUnit.SECONDS)
                val closingA = threadA.submit<EglOwner.EglRetirementOutcome> {
                    a.owner.close(allowInitializationRelease = true)
                }
                if (retainA) {
                    assertNotNull(closingA.get(5, TimeUnit.SECONDS).residue)
                } else {
                    check(model.cleanupEntered.await(5, TimeUnit.SECONDS)) { "Owner A did not reach the cleanup gate" }
                }
                threadB.submit<EglOwner.FragmentPrecision> { b.owner.open() }.get(5, TimeUnit.SECONDS)
                threadB.submit { b.createTexture() }.get(5, TimeUnit.SECONDS)

                model.cleanupMayReturn.countDown()
                val retiredA = closingA.get(5, TimeUnit.SECONDS)
                if (retainA) {
                    assertNotNull(retiredA.residue)
                    assertNull(retiredA.namespaceDestroyedProof)
                } else {
                    assertNull(retiredA.residue)
                    val proof = assertNotNull(retiredA.namespaceDestroyedProof)
                    assertTrue(proof.matches(a.owner))
                    assertFalse(proof.retires(EglOwner.GLNameResidue(b.owner, IllegalStateException("Unretired B name"))))
                }
                val repeatedA = threadA.submit<EglOwner.EglRetirementOutcome> {
                    a.owner.close(allowInitializationRelease = true)
                }.get(5, TimeUnit.SECONDS)
                if (retainA) assertNotNull(repeatedA.residue) else assertNull(repeatedA.residue)

                threadB.submit { b.createTexture() }.get(5, TimeUnit.SECONDS)
                val retiredB = threadB.submit<EglOwner.EglRetirementOutcome> {
                    b.owner.close(allowInitializationRelease = true)
                }.get(5, TimeUnit.SECONDS)
                assertNull(retiredB.cleanupFailure)
                assertNull(retiredB.residue)
            } finally {
                model.cleanupMayReturn.countDown()
                threadA.shutdownNow()
                threadB.shutdownNow()
                val aExited = threadA.awaitTermination(5, TimeUnit.SECONDS)
                val bExited = threadB.awaitTermination(5, TimeUnit.SECONDS)
                check(aExited && bExited) { "Shared-display test workers did not finish" }
            }
        }
    }

    /**
     * Simulates cooperating callers with separate bindings and initialization references on one display. Tests can
     * hold one client's context destruction or reject its unbind while the other performs GLES work. This covers
     * owner isolation under the shared-display model.
     */
    private class SharedDisplayModel {
        private val lock = Any()
        private val display: EGLDisplay = mockk()
        private val contexts = mutableSetOf<EGLContext>()
        private val surfaces = mutableSetOf<EGLSurface>()
        private val bindings = mutableMapOf<Thread, Pair<EGLContext, EGLSurface>>()
        private var references = 0
        private var nextTexture = 1
        val cleanupEntered = CountDownLatch(1)
        val cleanupMayReturn = CountDownLatch(1)

        fun client(holdDestruction: Boolean = false, denyUnbind: Boolean = false): Client =
            Client(holdDestruction, denyUnbind)

        private fun releaseReference() {
            check(references > 0)
            references -= 1
            if (references == 0) {
                contexts.clear()
                surfaces.clear()
            }
        }

        inner class Client(private val holdDestruction: Boolean, private val denyUnbind: Boolean) {
            val context: EGLContext = mockk()
            val surface: EGLSurface = mockk()
            private val config: EGLConfig = mockk()
            private var ownsInitialization = false
            private var threadReleased = false
            private val baseGl = RecordingGlesPlatform(4096, 4096, 4096, intArrayOf(127, 127), 23)
            private val gl = object : GlesPlatform by baseGl {
                override fun genTextures(names: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    names[0] = nextTexture++
                }

                override fun getInteger(name: Int, values: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    baseGl.getInteger(name, values)
                }

                override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    baseGl.getFragmentHighFloatPrecisionFormat(range, precision)
                }
            }
            private val platform = object : EglPlatform {
                override val currentDisplay: EGLDisplay
                    get() = synchronized(lock) { if (bindings.containsKey(Thread.currentThread())) display else EGL14.EGL_NO_DISPLAY }
                override val currentContext: EGLContext
                    get() = synchronized(lock) { bindings[Thread.currentThread()]?.first ?: EGL14.EGL_NO_CONTEXT }
                override val currentReadSurface: EGLSurface
                    get() = synchronized(lock) { bindings[Thread.currentThread()]?.second ?: EGL14.EGL_NO_SURFACE }
                override val currentDrawSurface: EGLSurface get() = currentReadSurface
                override fun getDefaultDisplay(): EGLDisplay = display
                override fun initialize(display: EGLDisplay): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    check(!ownsInitialization)
                    ownsInitialization = true
                    references += 1
                    true
                }

                override fun chooseConfig(display: EGLDisplay, attributes: IntArray, configs: Array<EGLConfig?>, count: IntArray): Boolean {
                    configs[0] = config
                    count[0] = 1
                    return true
                }

                override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext = synchronized(lock) {
                    check(references > 0)
                    check(contexts.add(context))
                    context
                }

                override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface = synchronized(lock) {
                    check(references > 0)
                    check(surfaces.add(surface))
                    surface
                }

                override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean = synchronized(lock) {
                    if (context === EGL14.EGL_NO_CONTEXT) {
                        if (denyUnbind) return@synchronized false
                        bindings.remove(Thread.currentThread())
                    } else {
                        check(references > 0 && context in contexts && surface in surfaces)
                        bindings[Thread.currentThread()] = context to surface
                    }
                    true
                }

                override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
                    // Never hold the model monitor across the test gate: B must execute while A is held.
                    if (holdDestruction) {
                        cleanupEntered.countDown()
                        cleanupMayReturn.await()
                    }
                    return synchronized(lock) {
                        assertSame(this@Client.context, context)
                        check(bindings.values.none { it.first === context })
                        check(contexts.remove(context))
                        true
                    }
                }

                override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean = synchronized(lock) {
                    assertSame(this@Client.surface, surface)
                    check(bindings.values.none { it.second === surface })
                    check(surfaces.remove(surface))
                    true
                }

                override fun releaseDisplayInitialization(display: EGLDisplay): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    check(context !in contexts && surface !in surfaces)
                    check(ownsInitialization)
                    ownsInitialization = false
                    releaseReference()
                    true
                }

                override fun releaseThread(): Boolean = synchronized(lock) {
                    check(!bindings.containsKey(Thread.currentThread()))
                    check(!threadReleased)
                    threadReleased = true
                    true
                }

                override fun getError(): Int = EGL14.EGL_BAD_ACCESS
            }
            val owner = EglOwner(platform, gl)

            fun createTexture() {
                val names = IntArray(1)
                owner.runGlesGroup { api ->
                    api.genTextures(names)
                    names[0] != 0
                }
            }

            private fun requireLiveBinding() {
                check(references > 0 && context in contexts && surface in surfaces)
                check(bindings[Thread.currentThread()] == context to surface)
            }
        }
    }

    private fun assertCleanCloseWithoutRetry(fixture: Fixture) {
        val first = fixture.owner.close(allowInitializationRelease = true)
        val repeated = fixture.owner.close(allowInitializationRelease = true)

        assertNull(first.cleanupFailure)
        assertNull(first.residue)
        assertTrue(assertNotNull(first.namespaceDestroyedProof).matches(fixture.owner))
        assertTrue(fixture.egl.displayReleaseAttempted)
        assertTrue(fixture.egl.threadReleaseAttempted)
        assertNull(repeated.cleanupFailure)
        assertNull(repeated.residue)
        assertNull(repeated.namespaceDestroyedProof)
    }

    private fun attributePairs(attributes: IntArray): Map<Int, Int> {
        assertEquals(EGL14.EGL_NONE, attributes.last())
        return attributes.dropLast(1).chunked(2).associate { it[0] to it[1] }
    }

    private fun assertRequiredConfigAttributes(attributes: IntArray) {
        val pairs = attributePairs(attributes)
        assertTrue(pairs.getValue(EGL14.EGL_SURFACE_TYPE) and EGL14.EGL_PBUFFER_BIT != 0)
        assertTrue(pairs.getValue(EGL14.EGL_RENDERABLE_TYPE) and EGL14.EGL_OPENGL_ES2_BIT != 0)
        assertTrue(pairs.getValue(EGL14.EGL_CONFORMANT) and EGL14.EGL_OPENGL_ES2_BIT != 0)
        assertTrue(pairs.getValue(EGL14.EGL_RED_SIZE) >= 8)
        assertTrue(pairs.getValue(EGL14.EGL_GREEN_SIZE) >= 8)
        assertTrue(pairs.getValue(EGL14.EGL_BLUE_SIZE) >= 8)
        assertTrue(pairs.getValue(EGL14.EGL_ALPHA_SIZE) >= 8)
    }

    private fun assertGlesWorkIsUsable(fixture: Fixture) {
        val size = IntArray(1)
        fixture.owner.runGlesGroup { gl ->
            gl.getInteger(GLES20.GL_MAX_TEXTURE_SIZE, size)
            size[0] > 0
        }
    }

    private fun assertQuarantinedBeforeAnotherGroup(fixture: Fixture) {
        val failure = assertFailsWith<CaptureBoundaryFailure> {
            fixture.owner.runGlesGroup { throw AssertionError("The unusable graph entered GLES work") }
        }
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
    }

    private fun openedFixture(): Fixture = Fixture().also { it.open() }

    private fun captureThrowable(block: () -> Unit): Throwable {
        try {
            block()
        } catch (failure: Throwable) {
            return failure
        }
        throw AssertionError("expected a Throwable")
    }

    private fun plan(
        targetWidthPx: Int,
        targetHeightPx: Int,
        outputWidthPx: Int,
        outputHeightPx: Int,
    ): CapturePlan = CapturePlan(
        appliedSourceRect = ImageRect.create(0, 0, targetWidthPx, targetHeightPx),
        rotation = Rotation.Degrees0,
        mirror = Mirror.None,
        colorMode = ColorMode.Color,
        sourceWidthPx = targetWidthPx,
        sourceHeightPx = targetHeightPx,
        densityDpi = 1,
        targetMode = CaptureTargetMode.Full,
        minimumTargetWidthPx = targetWidthPx,
        minimumTargetHeightPx = targetHeightPx,
        rgbaLayout = Rgba8888Layout.create(outputWidthPx, outputHeightPx),
    )

    private class Fixture(
        maxTextureSize: Int = 4_096,
        maxViewportWidth: Int = 4_096,
        maxViewportHeight: Int = 4_096,
        highFloatRange: IntArray = intArrayOf(127, 127),
        highFloatPrecision: Int = 23,
    ) {
        val egl = RecordingEglPlatform()
        val gl = RecordingGlesPlatform(
            maxTextureSize = maxTextureSize,
            maxViewportWidth = maxViewportWidth,
            maxViewportHeight = maxViewportHeight,
            highFloatRange = highFloatRange,
            highFloatPrecision = highFloatPrecision,
        )
        val owner = EglOwner(egl, gl)
        private var opening = false

        init {
            gl.beforeExtensionQuery = {
                assertTrue(opening, "The extension query must run during Open")
                assertTrue(egl.hasOwnedBinding(), "The extension query needs the owned current EGL binding")
            }
        }

        fun open(): EglOwner.FragmentPrecision {
            opening = true
            try {
                return owner.open()
            } finally {
                opening = false
            }
        }
    }

    private class PrecisionCase(
        val range: IntArray,
        val precision: Int,
        val expected: EglOwner.FragmentPrecision,
    )

    private class GlesFailureCase(
        val name: String,
        val problem: ScreenCaptureProblem,
        val glError: Int = GLES20.GL_NO_ERROR,
        val commandFailure: Exception? = null,
        val probeFailure: Exception? = null,
        val commandsSucceeded: Boolean = true,
    )

    private data class OpenBindingFailureCase(
        val name: String,
        val configure: (RecordingEglPlatform) -> Unit,
    )

    private data class UnbindFailureCase(
        val name: String,
        val returnedFalse: Boolean = false,
        val currentContextAfterReturn: EGLContext? = null,
        val failure: Exception? = null,
    )

    private data class PbufferFailureCase(
        val name: String,
        val eglError: Int?,
        val acquisitionFailure: Throwable?,
        val destroyOutcome: DestroyOutcome,
    )

    private sealed interface DestroyOutcome {
        data object Success : DestroyOutcome
        data object ReturnFalse : DestroyOutcome
        data class Throw(val failure: Exception) : DestroyOutcome
    }

    private data class CloseCase(
        val name: String,
        val contextFailure: Exception? = null,
        val surfaceFailure: Exception? = null,
        val releaseFailure: Exception? = null,
    )

    private class RecordingEglPlatform : EglPlatform {
        val ownedDisplay: EGLDisplay = mockk()
        var returnedDisplay: EGLDisplay = ownedDisplay
        val config: EGLConfig = mockk()
        val context: EGLContext = mockk()
        val pbuffer: EGLSurface = mockk()
        var configAttributes: IntArray? = null
            private set
        var contextAttributes: IntArray? = null
            private set
        var contextCreationAttempted = false
            private set
        var bindingAttempted = false
            private set
        var unbindAttempted = false
            private set
        var contextDestroyAttempted = false
            private set
        var pbufferDestroyAttempted = false
            private set
        var displayReleaseAttempted = false
            private set
        var threadReleaseAttempted = false
            private set
        var beforeGetDisplay: () -> Unit = {}
        var beforeCreateContext: () -> Unit = {}
        var initializeResult = true
        var initializeFailure: Throwable? = null
        var displayReleaseResult = true
        var initializationReleaseFailure: Throwable? = null
        var selectedConfig: EGLConfig? = config
        var selectedConfigCount: Int? = 1
        var createdPbuffer: EGLSurface = pbuffer
        var createPbufferFailure: Throwable? = null
        var bindResult = true
        var unbindResult = true
        var unbindFailure: Throwable? = null
        var destroyContextResult = true
        var releaseThreadResult = true
        var destroyContextFailure: Throwable? = null
        var destroySurfaceFailure: Throwable? = null
        var releaseThreadFailure: Throwable? = null
        var bindCurrentDisplayOverride: EGLDisplay? = null
        var bindCurrentContextOverride: EGLContext? = null
        var bindCurrentReadSurfaceOverride: EGLSurface? = null
        var bindCurrentDrawSurfaceOverride: EGLSurface? = null
        var unbindCurrentContextOverride: EGLContext? = null
        private val errors = ArrayDeque<Int>()
        private var currentDisplayValue: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var currentContextValue: EGLContext = EGL14.EGL_NO_CONTEXT
        private var currentReadSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE
        private var currentDrawSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE
        private var initializationAcquired = false
        private var contextOutstanding = false
        private var pbufferOutstanding = false
        private var unbindConfirmed = false

        override val currentDisplay: EGLDisplay
            get() {
                requireThreadReleaseWasLast()
                return currentDisplayValue
            }

        override val currentContext: EGLContext
            get() {
                requireThreadReleaseWasLast()
                if (unbindAttempted && unbindResult && currentContextValue === EGL14.EGL_NO_CONTEXT) {
                    unbindConfirmed = true
                }
                return currentContextValue
            }

        override val currentReadSurface: EGLSurface
            get() {
                requireThreadReleaseWasLast()
                return currentReadSurfaceValue
            }

        override val currentDrawSurface: EGLSurface
            get() {
                requireThreadReleaseWasLast()
                return currentDrawSurfaceValue
            }

        fun hasOwnedBinding(): Boolean = currentDisplayValue === ownedDisplay && currentContextValue === context &&
                currentReadSurfaceValue === pbuffer && currentDrawSurfaceValue === pbuffer

        fun enqueueError(value: Int) {
            errors.addLast(value)
        }

        override fun getDefaultDisplay(): EGLDisplay {
            requireThreadReleaseWasLast()
            beforeGetDisplay()
            return returnedDisplay
        }

        override fun initialize(display: EGLDisplay): Boolean {
            requireThreadReleaseWasLast()
            assertSame(ownedDisplay, display)
            initializeFailure?.let { throw it }
            initializationAcquired = initializeResult
            return initializeResult
        }

        override fun chooseConfig(
            display: EGLDisplay,
            attributes: IntArray,
            configs: Array<EGLConfig?>,
            count: IntArray,
        ): Boolean {
            requireThreadReleaseWasLast()
            assertSame(ownedDisplay, display)
            configAttributes = attributes.copyOf()
            configs[0] = selectedConfig
            selectedConfigCount?.let { count[0] = it }
            return true
        }

        override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext {
            requireThreadReleaseWasLast()
            beforeCreateContext()
            contextCreationAttempted = true
            assertSame(ownedDisplay, display)
            assertSame(this.config, config)
            contextAttributes = attributes.copyOf()
            contextOutstanding = true
            return context
        }

        override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface {
            requireThreadReleaseWasLast()
            assertSame(ownedDisplay, display)
            assertSame(this.config, config)
            createPbufferFailure?.let { throw it }
            pbufferOutstanding = createdPbuffer !== EGL14.EGL_NO_SURFACE
            return createdPbuffer
        }

        override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
            requireThreadReleaseWasLast()
            assertSame(ownedDisplay, display)
            if (context === EGL14.EGL_NO_CONTEXT) {
                assertTrue(bindingAttempted, "Unbinding without a binding attempt")
                assertFalse(unbindAttempted, "Unbind was retried")
                assertSame(EGL14.EGL_NO_SURFACE, surface)
                unbindAttempted = true
                unbindFailure?.let { throw it }
                if (unbindResult) {
                    currentDisplayValue = EGL14.EGL_NO_DISPLAY
                    currentContextValue = unbindCurrentContextOverride ?: EGL14.EGL_NO_CONTEXT
                    currentReadSurfaceValue = EGL14.EGL_NO_SURFACE
                    currentDrawSurfaceValue = EGL14.EGL_NO_SURFACE
                }
                return unbindResult
            }
            assertSame(this.context, context)
            assertSame(pbuffer, surface)
            bindingAttempted = true
            if (bindResult) {
                currentDisplayValue = bindCurrentDisplayOverride ?: display
                currentContextValue = bindCurrentContextOverride ?: context
                currentReadSurfaceValue = bindCurrentReadSurfaceOverride ?: surface
                currentDrawSurfaceValue = bindCurrentDrawSurfaceOverride ?: surface
            }
            return bindResult
        }

        override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
            requireThreadReleaseWasLast()
            requireConfirmedUnbindIfNeeded()
            assertSame(ownedDisplay, display)
            assertSame(this.context, context)
            assertTrue(contextOutstanding, "No context was acquired")
            assertFalse(contextDestroyAttempted, "Context destruction was retried")
            contextDestroyAttempted = true
            destroyContextFailure?.let { throw it }
            if (destroyContextResult) contextOutstanding = false
            return destroyContextResult
        }

        override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean {
            requireThreadReleaseWasLast()
            requireConfirmedUnbindIfNeeded()
            assertSame(ownedDisplay, display)
            assertSame(pbuffer, surface)
            assertTrue(pbufferOutstanding, "No pbuffer was acquired")
            assertFalse(pbufferDestroyAttempted, "Pbuffer destruction was retried")
            pbufferDestroyAttempted = true
            destroySurfaceFailure?.let { throw it }
            pbufferOutstanding = false
            return true
        }

        override fun releaseDisplayInitialization(display: EGLDisplay): Boolean {
            requireThreadReleaseWasLast()
            assertSame(ownedDisplay, display)
            assertTrue(initializationAcquired, "No display initialization was acquired")
            assertFalse(contextOutstanding || pbufferOutstanding, "Display release preceded destruction")
            assertFalse(displayReleaseAttempted, "Display release was retried")
            displayReleaseAttempted = true
            initializationReleaseFailure?.let { throw it }
            return displayReleaseResult
        }

        override fun releaseThread(): Boolean {
            requireThreadReleaseWasLast()
            requireConfirmedUnbindIfNeeded()
            assertTrue(bindingAttempted, "Thread release without a binding attempt")
            threadReleaseAttempted = true
            releaseThreadFailure?.let { throw it }
            return releaseThreadResult
        }

        override fun getError(): Int {
            requireThreadReleaseWasLast()
            return errors.pollFirst() ?: EGL14.EGL_SUCCESS
        }

        private fun requireThreadReleaseWasLast() {
            assertFalse(threadReleaseAttempted, "An EGL operation followed thread release")
        }

        private fun requireConfirmedUnbindIfNeeded() {
            assertTrue(!bindingAttempted || unbindConfirmed, "Retirement preceded confirmation of unbinding")
        }
    }

    private class RecordingGlesPlatform(
        private val maxTextureSize: Int,
        private val maxViewportWidth: Int,
        private val maxViewportHeight: Int,
        highFloatRange: IntArray,
        private val highFloatPrecision: Int,
    ) : GlesPlatform {
        private val highFloatRange = highFloatRange.copyOf()
        private val errors = ArrayDeque<Any>()

        fun enqueueError(value: Any) {
            errors.addLast(value)
        }

        var beforeGlesOperation: () -> Unit = {}
        var beforeProbe: () -> Unit = {}
        var beforeExtensionQuery: () -> Unit = {}

        override fun getError(): Int {
            beforeGlesOperation()
            beforeProbe()
            val result = if (errors.isEmpty()) GLES20.GL_NO_ERROR else errors.removeFirst()
            if (result is Throwable) throw result
            return result as Int
        }

        var extensionString: String? = "GL_OES_EGL_image_external"

        override fun getExtensions(): String? {
            beforeGlesOperation()
            beforeExtensionQuery()
            return extensionString
        }

        override fun getInteger(name: Int, values: IntArray) {
            beforeGlesOperation()
            when (name) {
                GLES20.GL_MAX_TEXTURE_SIZE -> values[0] = maxTextureSize
                GLES20.GL_MAX_VIEWPORT_DIMS -> {
                    values[0] = maxViewportWidth
                    values[1] = maxViewportHeight
                }

                else -> unexpected("getInteger($name)")
            }
        }

        override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) {
            beforeGlesOperation()
            range[0] = highFloatRange[0]
            range[1] = highFloatRange[1]
            precision[0] = highFloatPrecision
        }

        override fun genTextures(names: IntArray): Unit = unexpected("genTextures")
        override fun bindTexture(target: Int, texture: Int): Unit = unexpected("bindTexture")
        override fun texParameter(target: Int, name: Int, value: Int): Unit = unexpected("texParameter")
        override fun texImage2D(width: Int, height: Int): Unit = unexpected("texImage2D")
        override fun deleteTextures(names: IntArray): Unit = unexpected("deleteTextures")
        override fun genFramebuffers(names: IntArray): Unit = unexpected("genFramebuffers")
        override fun bindFramebuffer(framebuffer: Int): Unit = unexpected("bindFramebuffer")
        override fun framebufferTexture2D(texture: Int): Unit = unexpected("framebufferTexture2D")
        override fun checkFramebufferStatus(): Int = unexpected("checkFramebufferStatus")
        override fun deleteFramebuffers(names: IntArray): Unit = unexpected("deleteFramebuffers")
        override fun createShader(type: Int): Int = unexpected("createShader")
        override fun shaderSource(shader: Int, source: String): Unit = unexpected("shaderSource")
        override fun compileShader(shader: Int): Unit = unexpected("compileShader")
        override fun getShaderCompileStatus(shader: Int, status: IntArray): Unit = unexpected("getShaderStatus")
        override fun deleteShader(shader: Int): Unit = unexpected("deleteShader")
        override fun createProgram(): Int = unexpected("createProgram")
        override fun attachShader(program: Int, shader: Int): Unit = unexpected("attachShader")
        override fun bindAttribLocation(program: Int, index: Int, name: String): Unit = unexpected("bindAttribLocation")
        override fun linkProgram(program: Int): Unit = unexpected("linkProgram")
        override fun getProgramLinkStatus(program: Int, status: IntArray): Unit = unexpected("getProgramStatus")
        override fun getUniformLocation(program: Int, name: String): Int = unexpected("getUniformLocation")
        override fun detachShader(program: Int, shader: Int): Unit = unexpected("detachShader")
        override fun deleteProgram(program: Int): Unit = unexpected("deleteProgram")
        override fun useProgram(program: Int): Unit = unexpected("useProgram")
        override fun viewport(width: Int, height: Int): Unit = unexpected("viewport")
        override fun activeTexture(textureUnit: Int): Unit = unexpected("activeTexture")
        override fun uniform1i(location: Int, value: Int): Unit = unexpected("uniform1i")
        override fun uniform1f(location: Int, value: Float): Unit = unexpected("uniform1f")
        override fun uniformMatrix4fv(location: Int, values: FloatArray): Unit = unexpected("uniformMatrix4fv")
        override fun vertexAttribPointer(index: Int, values: Buffer): Unit = unexpected("vertexAttribPointer")
        override fun enableVertexAttribArray(index: Int): Unit = unexpected("enableVertexAttribArray")
        override fun enableAllColorChannels(): Unit = unexpected("colorMask")
        override fun setPackAlignmentToOne(): Unit = unexpected("packAlignmentOne")
        override fun disable(capability: Int): Unit = unexpected("disable")
        override fun drawTriangleStrip(): Unit = unexpected("drawTriangleStrip")
        override fun readPixels(width: Int, height: Int, carrier: Buffer): Unit = unexpected("readPixels")

        private fun unexpected(operation: String): Nothing =
            throw AssertionError("Unexpected GLES call: $operation")
    }
}
