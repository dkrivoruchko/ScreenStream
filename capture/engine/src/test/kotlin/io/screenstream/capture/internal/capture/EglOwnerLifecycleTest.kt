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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.Buffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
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
internal class EglOwnerLifecycleTest {
    private var savedNoDisplay: EGLDisplay? = null
    private var savedNoContext: EGLContext? = null
    private var savedNoSurface: EGLSurface? = null

    @BeforeTest
    fun installOpaqueEglSentinels() {
        savedNoDisplay = EglSentinelAccess.noDisplay()
        savedNoContext = EglSentinelAccess.noContext()
        savedNoSurface = EglSentinelAccess.noSurface()
        EglSentinelAccess.setNoDisplay(mockk())
        EglSentinelAccess.setNoContext(mockk())
        EglSentinelAccess.setNoSurface(mockk())
    }

    @AfterTest
    fun restoreOpaqueEglSentinels() {
        EglSentinelAccess.setNoDisplay(savedNoDisplay)
        EglSentinelAccess.setNoContext(savedNoContext)
        EglSentinelAccess.setNoSurface(savedNoSurface)
    }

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

            assertSame(case.expected, fixture.owner.open())

            assertRequiredConfigAttributes(fixture.egl.chooseConfigAttributes.single())
            assertContentEquals(
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                fixture.egl.contextAttributes.single(),
            )
            assertContentEquals(
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                fixture.egl.pbufferAttributes.single(),
            )
            val (display, surface, context) = fixture.egl.makeCurrentCalls.single()
            assertSame(fixture.egl.ownedDisplay, display)
            assertSame(fixture.egl.pbuffer, surface)
            assertSame(fixture.egl.context, context)
            assertTrue(fixture.owner.isHealthy)
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertNull(retirement.residue)
        }

        listOf(
            Fixture(highFloatRange = intArrayOf(1, 0), highFloatPrecision = 1),
            Fixture(maxTextureSize = 0),
        ).forEach { malformed ->
            val failure = assertFailsWith<CaptureBoundaryFailure> { malformed.owner.open() }
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertFalse(malformed.owner.isHealthy)
            assertEquals(1, malformed.gl.calls.count { it == "getError" })
            malformed.owner.close(allowInitializationRelease = true)
        }
    }

    // Verification: CAP-03
    @Test
    fun textureAndViewportLimitsIndependentlyBoundTargetAndOutput() {
        val textureLimited = Fixture(maxTextureSize = 64, maxViewportWidth = 100, maxViewportHeight = 100)
        textureLimited.owner.open()
        textureLimited.owner.checkTargetAndOutputLimits(plan(64, 64, 64, 64))
        for (denied in listOf(plan(64, 65, 64, 64), plan(64, 64, 65, 64))) {
            assertCapacityDenialKeepsOwnerUsable(textureLimited, denied)
        }
        assertNull(textureLimited.owner.close(allowInitializationRelease = true).residue)

        val viewportLimited = Fixture(maxTextureSize = 100, maxViewportWidth = 80, maxViewportHeight = 60)
        viewportLimited.owner.open()
        viewportLimited.owner.checkTargetAndOutputLimits(plan(80, 60, 80, 60))
        for (denied in listOf(plan(81, 60, 80, 60), plan(80, 61, 80, 60), plan(80, 60, 81, 60), plan(80, 60, 80, 61))) {
            assertCapacityDenialKeepsOwnerUsable(viewportLimited, denied)
        }
        assertNull(viewportLimited.owner.close(allowInitializationRelease = true).residue)
    }

    private fun assertCapacityDenialKeepsOwnerUsable(fixture: Fixture, denied: CapturePlan) {
        val result = assertFailsWith<CaptureBoundaryFailure> { fixture.owner.checkTargetAndOutputLimits(denied) }
        assertSame(ScreenCaptureProblem.ResourceExhausted, result.problem)
        assertTrue(fixture.owner.isHealthy)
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
            val currentFailure = assertFailsWith<CaptureBoundaryFailure> { fixture.owner.open() }
            assertSame(ScreenCaptureProblem.InternalFailure, currentFailure.problem, case.name)
            assertTrue(fixture.gl.calls.isEmpty(), case.name)
            assertCleanCloseWithoutRetry(fixture)
        }
    }

    // Verification: CAP-03
    @Test
    fun glesPostprobeFollowsTheCommandAndQuarantinesOnFailure() {
        val healthy = openedFixture()
        healthy.gl.clearCalls()
        healthy.owner.runGlesGroup {
            healthy.gl.calls += "command"
            true
        }
        assertEquals(listOf("command", "getError"), healthy.gl.calls)
        assertTrue(healthy.owner.isHealthy)
        assertNull(healthy.owner.close(allowInitializationRelease = true).residue)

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
            fixture.gl.clearCalls()
            val failure = assertFailsWith<CaptureBoundaryFailure> {
                fixture.owner.runGlesGroup {
                    fixture.gl.calls += "command"
                    fixture.gl.enqueueError(case.probeFailure ?: case.glError)
                    case.commandFailure?.let { throw it }
                    case.commandsSucceeded
                }
            }
            assertEquals(listOf("command", "getError"), fixture.gl.calls, case.name)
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
            fixture.gl.clearCalls()
            val failure = OutOfMemoryError("command OOME")

            val escaped = assertFailsWith<OutOfMemoryError> {
                fixture.owner.runGlesGroup { throw failure }
            }

            assertSame(failure, escaped)
            assertTrue(fixture.gl.calls.isEmpty())
            assertEquals(0, fixture.egl.destroyContextCalls.size)
            assertEquals(0, fixture.egl.destroySurfaceCalls.size)
            assertEquals(0, fixture.egl.releaseThreadCount)
            fixture.owner.close(allowInitializationRelease = true)
        }

        openedFixture().let { fixture ->
            fixture.gl.clearCalls()
            val failure = OutOfMemoryError("postprobe OOME")
            fixture.gl.enqueueError(failure)

            val escaped = assertFailsWith<OutOfMemoryError> {
                fixture.owner.runGlesGroup { true }
            }

            assertSame(failure, escaped)
            assertEquals(listOf("getError"), fixture.gl.calls)
            assertEquals(0, fixture.egl.destroyContextCalls.size)
            assertEquals(0, fixture.egl.destroySurfaceCalls.size)
            assertEquals(0, fixture.egl.releaseThreadCount)
            fixture.owner.close(allowInitializationRelease = true)
        }

        Fixture().let { fixture ->
            val failure = OutOfMemoryError("pbuffer OOME")
            fixture.egl.createPbufferFailure = failure

            val escaped = assertFailsWith<OutOfMemoryError> { fixture.owner.open() }

            assertSame(failure, escaped)
            assertEquals(0, fixture.egl.destroyContextCalls.size)
            assertEquals(0, fixture.egl.makeCurrentCalls.size)
            assertEquals(0, fixture.egl.releaseThreadCount)
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertNull(retirement.cleanupFailure)
            assertNull(retirement.residue)
            assertEquals(expected = true, actual = retirement.namespaceDestroyedProof?.matches(fixture.owner))
            assertEquals(1, fixture.egl.destroyContextCalls.size)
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

            val acquisitionFailure = captureThrowable { fixture.owner.open() }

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
            assertEquals(0, fixture.egl.destroyContextCalls.size, case.name)
            assertEquals(0, fixture.egl.makeCurrentCalls.size, case.name)
            assertEquals(0, fixture.egl.destroySurfaceCalls.size, case.name)
            assertEquals(0, fixture.egl.releaseThreadCount, case.name)

            val first = fixture.owner.close(allowInitializationRelease = true)
            val callsAfterFirst = fixture.egl.calls.toList()
            val repeated = fixture.owner.close(allowInitializationRelease = true)

            assertEquals(1, fixture.egl.destroyContextCalls.size, case.name)
            assertSame(fixture.egl.ownedDisplay, fixture.egl.destroyContextCalls.single().display, case.name)
            assertSame(fixture.egl.context, fixture.egl.destroyContextCalls.single().context, case.name)
            assertEquals(0, fixture.egl.destroySurfaceCalls.size, case.name)
            assertEquals(0, fixture.egl.releaseThreadCount, case.name)
            assertEquals(if (case.destroyOutcome == DestroyOutcome.Success) 1 else 0, fixture.egl.releaseDisplayCount, case.name)
            assertEquals(callsAfterFirst, fixture.egl.calls, case.name)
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
                    assertSame(first.cleanupFailure, first.residue, case.name)
                    assertNull(first.namespaceDestroyedProof, case.name)
                    assertSame(first.cleanupFailure, repeated.cleanupFailure, case.name)
                    assertSame(first.residue, repeated.residue, case.name)
                }

                is DestroyOutcome.Throw -> {
                    assertSame(destroy.failure, first.cleanupFailure, case.name)
                    assertSame(destroy.failure, first.residue, case.name)
                    assertNull(first.namespaceDestroyedProof, case.name)
                    assertSame(destroy.failure, repeated.cleanupFailure, case.name)
                    assertSame(destroy.failure, repeated.residue, case.name)
                }
            }
        }
    }

    // Verification: CAP-03
    @Test
    fun bindingThreadAndUnbindGateRetirement() {
        val fixture = openedFixture()
        fixture.gl.clearCalls()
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
        assertFalse(worker.isAlive, "worker did not finish")

        assertNull(wrongThreadClose.get().cleanupFailure)
        assertNotNull(wrongThreadClose.get().residue)
        assertNull(wrongThreadClose.get().namespaceDestroyedProof)
        assertTrue(wrongThreadGles.get() is CaptureBoundaryFailure)
        assertSame(ScreenCaptureProblem.InternalFailure, (wrongThreadGles.get() as CaptureBoundaryFailure).problem)
        assertFalse(commandEntered)
        assertTrue(fixture.gl.calls.isEmpty())
        assertEquals(1, fixture.egl.makeCurrentCalls.size)
        assertEquals(0, fixture.egl.destroyContextCalls.size)
        assertNull(fixture.owner.close(allowInitializationRelease = true).residue)
        assertExactUnbindCall(fixture)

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
            val callsBefore = blocked.egl.calls.size

            val first = blocked.owner.close(allowInitializationRelease = true)
            val callsAfterFirst = blocked.egl.calls.toList()
            val repeated = blocked.owner.close(allowInitializationRelease = true)

            assertNotNull(first.cleanupFailure)
            assertSame(first.cleanupFailure, first.residue)
            assertNull(first.namespaceDestroyedProof)
            assertSame(first.cleanupFailure, repeated.cleanupFailure)
            assertSame(first.residue, repeated.residue)
            assertEquals(callsAfterFirst, blocked.egl.calls)
            assertEquals(2, blocked.egl.makeCurrentCalls.size)
            assertExactUnbindCall(blocked)
            assertEquals(0, blocked.egl.destroyContextCalls.size)
            assertEquals(0, blocked.egl.destroySurfaceCalls.size)
            assertEquals(0, blocked.egl.releaseDisplayCount, case.name)
            assertEquals(0, blocked.egl.releaseThreadCount)
            assertTrue(blocked.egl.calls.size > callsBefore)
            case.failure?.let { failure ->
                assertSame(failure, first.cleanupFailure, case.name)
                assertSame(failure, first.residue, case.name)
            }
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
            val callsBefore = fixture.egl.calls.size

            val first = fixture.owner.close(allowInitializationRelease = true)
            val suffix = fixture.egl.calls.drop(callsBefore)
            val callsAfterFirst = fixture.egl.calls.toList()
            val repeated = fixture.owner.close(allowInitializationRelease = true)

            assertEquals(
                listOf("makeCurrent:unbind", "currentContext", "destroyContext", "destroySurface") +
                        (if ((case.contextFailure == null) && (case.surfaceFailure == null)) listOf("releaseDisplayInitialization") else emptyList()) +
                        "releaseThread",
                suffix,
                case.name,
            )
            assertEquals(callsAfterFirst, fixture.egl.calls, case.name)
            assertEquals(2, fixture.egl.makeCurrentCalls.size, case.name)
            assertExactUnbindCall(fixture)
            assertEquals(1, fixture.egl.destroyContextCalls.size, case.name)
            assertEquals(1, fixture.egl.destroySurfaceCalls.size, case.name)
            assertEquals(1, fixture.egl.releaseThreadCount, case.name)
            val expectedDisplayReleases = if ((case.contextFailure == null) && (case.surfaceFailure == null)) 1 else 0
            assertEquals(expectedDisplayReleases, fixture.egl.releaseDisplayCount, case.name)
            assertSame(fixture.egl.context, fixture.egl.destroyContextCalls.single().context, case.name)
            assertSame(fixture.egl.pbuffer, fixture.egl.destroySurfaceCalls.single().surface, case.name)

            val expectedFailure = case.contextFailure ?: case.surfaceFailure ?: case.releaseFailure
            assertSame(expectedFailure, first.cleanupFailure, case.name)
            assertSame(expectedFailure, first.residue, case.name)
            assertSame(first.cleanupFailure, repeated.cleanupFailure, case.name)
            assertSame(first.residue, repeated.residue, case.name)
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
        assertExactUnbindCall(rawOomeFixture)
        assertEquals(1, rawOomeFixture.egl.destroyContextCalls.size)
        assertEquals(0, rawOomeFixture.egl.destroySurfaceCalls.size)
        assertEquals(0, rawOomeFixture.egl.releaseThreadCount)
        val callsBeforeSecond = rawOomeFixture.egl.calls.size
        val second = rawOomeFixture.owner.close(allowInitializationRelease = true)
        assertEquals(
            listOf("destroySurface", "releaseThread"),
            rawOomeFixture.egl.calls.drop(callsBeforeSecond),
        )
        val callsAfterSecond = rawOomeFixture.egl.calls.toList()
        val repeated = rawOomeFixture.owner.close(allowInitializationRelease = true)
        assertEquals(1, rawOomeFixture.egl.destroyContextCalls.size)
        assertEquals(1, rawOomeFixture.egl.destroySurfaceCalls.size)
        assertSame(rawOomeFixture.egl.ownedDisplay, rawOomeFixture.egl.destroySurfaceCalls.single().display)
        assertSame(rawOomeFixture.egl.pbuffer, rawOomeFixture.egl.destroySurfaceCalls.single().surface)
        assertEquals(1, rawOomeFixture.egl.releaseThreadCount)
        assertNull(second.cleanupFailure)
        assertNotNull(second.residue)
        assertNull(second.namespaceDestroyedProof)
        assertNull(repeated.cleanupFailure)
        assertNotNull(repeated.residue)
        assertNull(repeated.namespaceDestroyedProof)
        assertEquals(callsAfterSecond, rawOomeFixture.egl.calls)
    }

    // Verification: CAP-03
    @Test
    fun initialBadAllocRequiresIndependentSameThreadUnbindProof() {
        val failedBindFixture = Fixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
        }
        val failure = assertFailsWith<CaptureBoundaryFailure> { failedBindFixture.owner.open() }
        assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
        val otherThread = AtomicReference<EglOwner.EglRetirementOutcome>()
        val worker = Thread { otherThread.set(failedBindFixture.owner.close(allowInitializationRelease = true)) }
        worker.start()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNotNull(otherThread.get().residue)
        assertEquals(1, failedBindFixture.egl.makeCurrentCalls.size)
        assertCleanCloseWithoutRetry(failedBindFixture)
        assertEquals(1, failedBindFixture.egl.releaseDisplayCount)

        val unproved = Fixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
            egl.unbindCurrentContextOverride = egl.context
        }
        assertFailsWith<CaptureBoundaryFailure> { unproved.owner.open() }

        val first = unproved.owner.close(allowInitializationRelease = true)
        val calls = unproved.egl.calls.toList()
        val repeated = unproved.owner.close(allowInitializationRelease = true)
        assertNotNull(first.cleanupFailure)
        assertSame(first.cleanupFailure, repeated.cleanupFailure)
        assertSame(first.residue, repeated.residue)
        assertNull(first.namespaceDestroyedProof)
        assertExactUnbindCall(unproved)
        assertEquals(calls, unproved.egl.calls)
        assertEquals(0, unproved.egl.destroyContextCalls.size)
        assertEquals(0, unproved.egl.destroySurfaceCalls.size)
        assertEquals(0, unproved.egl.releaseDisplayCount)
        assertEquals(0, unproved.egl.releaseThreadCount)
    }

    // Verification: CAP-03
    @Test
    fun initializationAcquisitionAndReleaseAreMonotone() {
        listOf(false, true).forEach { throws ->
            val fixture = Fixture()
            val failure = IllegalStateException("initialize")
            fixture.egl.initializeResult = false
            if (throws) fixture.egl.initializeFailure = failure
            val opening = captureThrowable { fixture.owner.open() }
            if (throws) assertSame(failure, opening) else assertIs<CaptureBoundaryFailure>(opening)
            val first = fixture.owner.close(allowInitializationRelease = true)
            val calls = fixture.egl.calls.toList()
            if (throws) assertNotNull(first.residue) else assertNull(first.residue)
            fixture.owner.close(allowInitializationRelease = true)
            assertEquals(calls, fixture.egl.calls)
            assertEquals(0, fixture.egl.releaseDisplayCount)
        }
        val noObjects = Fixture().apply { egl.selectedConfigCount = 0 }
        val configFailure = assertFailsWith<CaptureBoundaryFailure> { noObjects.owner.open() }
        assertSame(ScreenCaptureProblem.InternalFailure, configFailure.problem)
        val configRetirement = noObjects.owner.close(allowInitializationRelease = true)
        assertNull(configRetirement.cleanupFailure)
        assertNull(configRetirement.residue)
        assertNull(configRetirement.namespaceDestroyedProof)
        noObjects.owner.close(allowInitializationRelease = true)
        assertTrue(noObjects.egl.createContextCalls.isEmpty())
        assertTrue(noObjects.egl.destroyContextCalls.isEmpty())
        assertEquals(1, noObjects.egl.releaseDisplayCount)
        assertEquals(0, noObjects.egl.releaseThreadCount)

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
            val calls = fixture.egl.calls.toList()
            fixture.owner.close(allowInitializationRelease = true)
            assertEquals(calls, fixture.egl.calls)
            assertEquals(1, fixture.egl.releaseDisplayCount)
            assertEquals(1, fixture.egl.releaseThreadCount)
        }
        val threadFailure = IllegalStateException("thread release")
        val bothFailed = openedFixture()
        bothFailed.egl.initializationReleaseFailure = ordinary
        bothFailed.egl.releaseThreadFailure = threadFailure
        val both = bothFailed.owner.close(allowInitializationRelease = true)
        assertSame(ordinary, both.cleanupFailure)
        assertSame(ordinary, both.residue)
        assertEquals(1, bothFailed.egl.releaseThreadCount)
        assertEquals(expected = true, actual = both.namespaceDestroyedProof?.matches(bothFailed.owner))

        val denied = openedFixture()
        val retained = denied.owner.close(allowInitializationRelease = false)
        assertNotNull(retained.residue)
        assertEquals(expected = true, actual = retained.namespaceDestroyedProof?.matches(denied.owner))
        val calls = denied.egl.calls.toList()
        assertNotNull(denied.owner.close(allowInitializationRelease = true).residue)
        assertEquals(calls, denied.egl.calls)
        assertEquals(0, denied.egl.releaseDisplayCount)
        assertEquals(1, denied.egl.releaseThreadCount)
    }

    // Verification: CAP-03
    @Test
    fun sharedAndroidDisplaySurvivesOtherOwnersHeldOrUnprovedRetirement() {
        listOf(false, true).forEach { retainA ->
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
                if (!retainA) assertTrue(model.cleanupEntered.await(5, TimeUnit.SECONDS))
                else assertNotNull(closingA.get(5, TimeUnit.SECONDS).residue)
                threadB.submit<EglOwner.FragmentPrecision> { b.owner.open() }.get(5, TimeUnit.SECONDS)
                assertEquals(b.textureName, threadB.submit<Int> { b.createTexture() }.get(5, TimeUnit.SECONDS))
                model.assertLive(a, b)
                assertNotSame(a.thread, b.thread)
                model.cleanupMayReturn.countDown()
                val retiredA = closingA.get(5, TimeUnit.SECONDS)
                if (retainA) {
                    assertNotNull(retiredA.residue)
                    assertNull(retiredA.namespaceDestroyedProof)
                    model.assertLive(a, b)
                    assertEquals(0, a.releases)
                } else {
                    assertNull(retiredA.residue)
                    val proof = assertNotNull(retiredA.namespaceDestroyedProof, "Owner A must prove namespace destruction")
                    assertTrue(proof.matches(a.owner))
                    assertFalse(proof.matches(b.owner))
                    assertFalse(proof.retires(EglOwner.GLNameResidue(b.owner, IllegalStateException("unretired B name"))))
                    model.assertLive(b)
                    assertEquals(1, a.contextDestructions)
                    assertEquals(1, a.surfaceDestructions)
                    assertEquals(1, a.releases)
                    assertEquals(1, a.threadReleases)
                }
                val repeatedA = threadA.submit<EglOwner.EglRetirementOutcome> {
                    a.owner.close(allowInitializationRelease = true)
                }.get(5, TimeUnit.SECONDS)
                if (retainA) assertNotNull(repeatedA.residue) else assertNull(repeatedA.residue)
                assertEquals(if (retainA) 0 else 1, a.releases)
                assertEquals(b.textureName, threadB.submit<Int> { b.createTexture() }.get(5, TimeUnit.SECONDS))
                val retiredB = threadB.submit<EglOwner.EglRetirementOutcome> {
                    b.owner.close(allowInitializationRelease = true)
                }.get(5, TimeUnit.SECONDS)
                assertNull(retiredB.residue)
                assertEquals(1, b.contextDestructions)
                assertEquals(1, b.surfaceDestructions)
                assertEquals(1, b.releases)
                assertEquals(1, b.threadReleases)
                if (retainA) model.assertLive(a) else model.assertLive()
            } finally {
                model.cleanupMayReturn.countDown()
                threadA.shutdownNow()
                threadB.shutdownNow()
                assertTrue(threadA.awaitTermination(5, TimeUnit.SECONDS))
                assertTrue(threadB.awaitTermination(5, TimeUnit.SECONDS))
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
        private val clients = mutableListOf<Client>()
        private val contexts = mutableSetOf<EGLContext>()
        private val surfaces = mutableSetOf<EGLSurface>()
        private val bindings = mutableMapOf<Thread, Pair<EGLContext, EGLSurface>>()
        private var references = 0
        val cleanupEntered = CountDownLatch(1)
        val cleanupMayReturn = CountDownLatch(1)

        fun client(holdDestruction: Boolean = false, denyUnbind: Boolean = false): Client =
            Client(holdDestruction, denyUnbind, 700 + clients.size).also { clients += it }

        fun assertLive(vararg expected: Client) = synchronized(lock) {
            assertEquals(expected.size, references)
            assertEquals(expected.map { it.context }.toSet(), contexts)
            assertEquals(expected.map { it.surface }.toSet(), surfaces)
        }

        private fun releaseReference() {
            check(references > 0)
            references -= 1
            if (references == 0) {
                contexts.clear()
                surfaces.clear()
            }
        }

        inner class Client(private val holdDestruction: Boolean, private val denyUnbind: Boolean, val textureName: Int) {
            val context: EGLContext = mockk()
            val surface: EGLSurface = mockk()
            private val config: EGLConfig = mockk()
            var thread: Thread? = null
            var releases = 0
            var contextDestructions = 0
            var surfaceDestructions = 0
            var threadReleases = 0
            private val baseGl = RecordingGlesPlatform(4096, 4096, 4096, intArrayOf(127, 127), 23)
            private val gl = object : GlesPlatform by baseGl {
                override fun genTextures(names: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    names[0] = textureName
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
                override fun initialize(display: EGLDisplay, version: IntArray): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    references += 1
                    thread = Thread.currentThread()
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
                    assertSame(thread, Thread.currentThread())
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
                        if (!cleanupMayReturn.await(5, TimeUnit.SECONDS)) throw AssertionError("A cleanup was not released")
                    }
                    return synchronized(lock) {
                        assertSame(this@Client.context, context)
                        check(bindings.values.none { it.first === context })
                        check(contexts.remove(context))
                        contextDestructions += 1
                        true
                    }
                }

                override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean = synchronized(lock) {
                    assertSame(this@Client.surface, surface)
                    check(bindings.values.none { it.second === surface })
                    check(surfaces.remove(surface))
                    surfaceDestructions += 1
                    true
                }

                override fun releaseDisplayInitialization(display: EGLDisplay): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    check(context !in contexts && surface !in surfaces)
                    check(releases++ == 0)
                    releaseReference()
                    true
                }

                override fun releaseThread(): Boolean = synchronized(lock) {
                    assertSame(thread, Thread.currentThread())
                    check(!bindings.containsKey(Thread.currentThread()))
                    check(threadReleases++ == 0)
                    true
                }

                override fun getError(): Int = EGL14.EGL_BAD_ACCESS
            }
            val owner = EglOwner(platform, gl)

            fun createTexture(): Int {
                val names = IntArray(1)
                owner.runGlesGroup { api -> api.genTextures(names); names[0] != 0 }
                return names[0]
            }

            private fun requireLiveBinding() {
                check(references > 0 && context in contexts && surface in surfaces)
                check(bindings[Thread.currentThread()] == context to surface)
            }
        }
    }

    private fun assertCleanCloseWithoutRetry(fixture: Fixture) {
        val callsBeforeClose = fixture.egl.calls.size
        val first = fixture.owner.close(allowInitializationRelease = true)
        val callsAfterFirst = fixture.egl.calls.toList()
        val repeated = fixture.owner.close(allowInitializationRelease = true)

        assertNull(first.cleanupFailure)
        assertNull(first.residue)
        assertEquals(expected = true, actual = first.namespaceDestroyedProof?.matches(fixture.owner))
        assertExactUnbindCall(fixture)
        assertEquals(
            listOf("makeCurrent:unbind", "currentContext", "destroyContext", "destroySurface", "releaseDisplayInitialization", "releaseThread"),
            fixture.egl.calls.drop(callsBeforeClose),
        )
        assertNull(repeated.cleanupFailure)
        assertNull(repeated.residue)
        assertNull(repeated.namespaceDestroyedProof)
        assertEquals(callsAfterFirst, fixture.egl.calls)
    }

    private fun assertExactUnbindCall(fixture: Fixture) {
        val unbind = fixture.egl.makeCurrentCalls.single { it.context === EGL14.EGL_NO_CONTEXT }
        assertSame(fixture.egl.ownedDisplay, unbind.display)
        assertSame(EGL14.EGL_NO_SURFACE, unbind.surface)
        assertSame(EGL14.EGL_NO_CONTEXT, unbind.context)
    }

    private fun assertRequiredConfigAttributes(attributes: IntArray) {
        assertEquals(EGL14.EGL_NONE, attributes.last())
        val pairs = attributes.dropLast(1).chunked(2).associateBy(keySelector = { it[0] }) { it[1] }
        assertTrue(checkNotNull(pairs[EGL14.EGL_SURFACE_TYPE]) and EGL14.EGL_PBUFFER_BIT != 0)
        assertTrue(checkNotNull(pairs[EGL14.EGL_RENDERABLE_TYPE]) and EGL14.EGL_OPENGL_ES2_BIT != 0)
        assertTrue(checkNotNull(pairs[EGL14.EGL_CONFORMANT]) and EGL14.EGL_OPENGL_ES2_BIT != 0)
        assertTrue(checkNotNull(pairs[EGL14.EGL_RED_SIZE]) >= 8)
        assertTrue(checkNotNull(pairs[EGL14.EGL_GREEN_SIZE]) >= 8)
        assertTrue(checkNotNull(pairs[EGL14.EGL_BLUE_SIZE]) >= 8)
        assertTrue(checkNotNull(pairs[EGL14.EGL_ALPHA_SIZE]) >= 8)
        assertEquals(0, pairs[EGL14.EGL_DEPTH_SIZE])
        assertEquals(0, pairs[EGL14.EGL_STENCIL_SIZE])
    }

    private fun assertQuarantinedBeforeAnotherGroup(fixture: Fixture) {
        assertFalse(fixture.owner.isHealthy)
        val callsBefore = fixture.gl.calls.toList()
        var commandEntered = false
        val failure = assertFailsWith<CaptureBoundaryFailure> {
            fixture.owner.runGlesGroup {
                commandEntered = true
                true
            }
        }
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertFalse(commandEntered)
        assertEquals(callsBefore, fixture.gl.calls)
    }

    private fun openedFixture(): Fixture = Fixture().also { it.owner.open() }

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

    private data class MakeCurrentCall(
        val display: EGLDisplay,
        val surface: EGLSurface,
        val context: EGLContext,
    )

    private data class ContextCall(val display: EGLDisplay, val context: EGLContext)

    private data class SurfaceCall(val display: EGLDisplay, val surface: EGLSurface)

    private class RecordingEglPlatform : EglPlatform {
        val ownedDisplay: EGLDisplay = mockk()
        val config: EGLConfig = mockk()
        val context: EGLContext = mockk()
        val pbuffer: EGLSurface = mockk()
        val calls = mutableListOf<String>()
        val chooseConfigAttributes = mutableListOf<IntArray>()
        val contextAttributes = mutableListOf<IntArray>()
        val pbufferAttributes = mutableListOf<IntArray>()
        val makeCurrentCalls = mutableListOf<MakeCurrentCall>()
        val createContextCalls = mutableListOf<ContextCall>()
        val destroyContextCalls = mutableListOf<ContextCall>()
        val destroySurfaceCalls = mutableListOf<SurfaceCall>()
        var releaseDisplayCount = 0
        var initializeResult = true
        var initializeFailure: Throwable? = null
        var displayReleaseResult = true
        var initializationReleaseFailure: Throwable? = null
        var releaseThreadCount = 0
        var selectedConfig: EGLConfig? = config
        var selectedConfigCount = 1
        var createdContext: EGLContext = context
        var createdPbuffer: EGLSurface = pbuffer
        var createContextFailure: Throwable? = null
        var createPbufferFailure: Throwable? = null
        var bindResult = true
        var unbindResult = true
        var bindFailure: Throwable? = null
        var unbindFailure: Throwable? = null
        var destroyContextResult = true
        var destroySurfaceResult = true
        var releaseThreadResult = true
        var destroyContextFailure: Throwable? = null
        var destroySurfaceFailure: Throwable? = null
        var releaseThreadFailure: Throwable? = null
        var bindCurrentDisplayOverride: EGLDisplay? = null
        var bindCurrentContextOverride: EGLContext? = null
        var bindCurrentReadSurfaceOverride: EGLSurface? = null
        var bindCurrentDrawSurfaceOverride: EGLSurface? = null
        var unbindCurrentContextOverride: EGLContext? = null
        private val errors = ArrayDeque<Any>()
        private var currentDisplayValue: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var currentContextValue: EGLContext = EGL14.EGL_NO_CONTEXT
        private var currentReadSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE
        private var currentDrawSurfaceValue: EGLSurface = EGL14.EGL_NO_SURFACE

        override val currentDisplay: EGLDisplay
            get() {
                calls += "currentDisplay"
                return currentDisplayValue
            }

        override val currentContext: EGLContext
            get() {
                calls += "currentContext"
                return currentContextValue
            }

        override val currentReadSurface: EGLSurface
            get() {
                calls += "currentReadSurface"
                return currentReadSurfaceValue
            }

        override val currentDrawSurface: EGLSurface
            get() {
                calls += "currentDrawSurface"
                return currentDrawSurfaceValue
            }

        fun enqueueError(value: Int) {
            errors.addLast(value)
        }

        override fun getDefaultDisplay(): EGLDisplay {
            calls += "getDisplay"
            return ownedDisplay
        }

        override fun initialize(display: EGLDisplay, version: IntArray): Boolean {
            calls += "initialize"
            assertSame(this.ownedDisplay, display)
            initializeFailure?.let { throw it }
            version[0] = 1
            version[1] = 5
            return initializeResult
        }

        override fun chooseConfig(
            display: EGLDisplay,
            attributes: IntArray,
            configs: Array<EGLConfig?>,
            count: IntArray,
        ): Boolean {
            calls += "chooseConfig"
            assertSame(this.ownedDisplay, display)
            chooseConfigAttributes += attributes.copyOf()
            configs[0] = selectedConfig
            count[0] = selectedConfigCount
            return true
        }

        override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext {
            calls += "createContext"
            createContextCalls += ContextCall(display, context)
            assertSame(this.ownedDisplay, display)
            assertSame(this.config, config)
            contextAttributes += attributes.copyOf()
            createContextFailure?.let { throw it }
            return createdContext
        }

        override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface {
            calls += "createPbufferSurface"
            assertSame(this.ownedDisplay, display)
            assertSame(this.config, config)
            pbufferAttributes += attributes.copyOf()
            createPbufferFailure?.let { throw it }
            return createdPbuffer
        }

        override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean {
            val unbind = context === EGL14.EGL_NO_CONTEXT
            calls += if (unbind) "makeCurrent:unbind" else "makeCurrent:bind"
            makeCurrentCalls += MakeCurrentCall(display, surface, context)
            if (unbind) {
                unbindFailure?.let { throw it }
                if (unbindResult) {
                    currentDisplayValue = EGL14.EGL_NO_DISPLAY
                    currentContextValue = unbindCurrentContextOverride ?: EGL14.EGL_NO_CONTEXT
                    currentReadSurfaceValue = EGL14.EGL_NO_SURFACE
                    currentDrawSurfaceValue = EGL14.EGL_NO_SURFACE
                }
                return unbindResult
            }
            bindFailure?.let { throw it }
            if (bindResult) {
                currentDisplayValue = bindCurrentDisplayOverride ?: display
                currentContextValue = bindCurrentContextOverride ?: context
                currentReadSurfaceValue = bindCurrentReadSurfaceOverride ?: surface
                currentDrawSurfaceValue = bindCurrentDrawSurfaceOverride ?: surface
            }
            return bindResult
        }

        override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
            calls += "destroyContext"
            destroyContextCalls += ContextCall(display, context)
            destroyContextFailure?.let { throw it }
            return destroyContextResult
        }

        override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean {
            calls += "destroySurface"
            destroySurfaceCalls += SurfaceCall(display, surface)
            destroySurfaceFailure?.let { throw it }
            return destroySurfaceResult
        }

        override fun releaseDisplayInitialization(display: EGLDisplay): Boolean {
            calls += "releaseDisplayInitialization"
            assertSame(ownedDisplay, display)
            releaseDisplayCount += 1
            initializationReleaseFailure?.let { throw it }
            return displayReleaseResult
        }

        override fun releaseThread(): Boolean {
            calls += "releaseThread"
            releaseThreadCount += 1
            releaseThreadFailure?.let { throw it }
            return releaseThreadResult
        }

        override fun getError(): Int {
            calls += "getError"
            val result = if (errors.isEmpty()) EGL14.EGL_SUCCESS else errors.removeFirst()
            (result as? Throwable)?.let { throw it }
            return result as Int
        }
    }

    private class RecordingGlesPlatform(
        private val maxTextureSize: Int,
        private val maxViewportWidth: Int,
        private val maxViewportHeight: Int,
        highFloatRange: IntArray,
        private val highFloatPrecision: Int,
    ) : GlesPlatform {
        val calls = mutableListOf<String>()
        private val highFloatRange = highFloatRange.copyOf()
        private val errors = ArrayDeque<Any>()

        fun enqueueError(value: Any) {
            errors.addLast(value)
        }

        fun clearCalls() {
            calls.clear()
        }

        override fun getError(): Int {
            calls += "getError"
            val result = if (errors.isEmpty()) GLES20.GL_NO_ERROR else errors.removeFirst()
            if (result is Throwable) throw result
            return result as Int
        }

        override fun getInteger(name: Int, values: IntArray) {
            calls += "getInteger:$name"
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
            calls += "getShaderPrecisionFormat"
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
