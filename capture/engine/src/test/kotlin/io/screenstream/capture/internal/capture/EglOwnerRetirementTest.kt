package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLContext
import io.mockk.mockk
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class EglOwnerRetirementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun pbufferOutOfMemoryEscapesBeforeCleanupAndLeavesTheAcquiredContextForClose() {
        val fixture = EglOwnerFixture()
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

    @Test
    fun pbufferFailureAllowsOneContextDestructionAttempt() {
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
            val fixture = EglOwnerFixture()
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

            if (case.acquisitionFailure != null) {
                assertSame(case.acquisitionFailure, assertFailsWith<IllegalArgumentException>(case.name) { fixture.open() })
            } else {
                val acquisitionFailure = assertFailsWith<CaptureBoundaryFailure>(case.name) { fixture.open() }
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

    @Test
    fun anotherThreadCannotRetireTheBindingOrRunGlesCommands() {
        val fixture = openedEglFixture()

        val rejected = onAnotherThread {
            val retirement = fixture.owner.close(allowInitializationRelease = true)
            assertRejectsGlesWork(fixture)
            retirement
        }

        assertNull(rejected.cleanupFailure)
        assertNotNull(rejected.residue)
        assertNull(rejected.namespaceDestroyedProof)
        assertFalse(fixture.egl.unbindAttempted)
        assertFalse(fixture.egl.contextDestroyAttempted)
        assertCleanCloseWithoutRetry(fixture)
    }

    private fun <T> onAnotherThread(action: () -> T): T {
        val task = FutureTask<T> { action() }
        val worker = Thread(task, "egl-non-owner")
        worker.start()
        try {
            return task.get(5, TimeUnit.SECONDS)
        } finally {
            worker.join(5_000L)
            check(!worker.isAlive) { "EGL test worker did not finish" }
        }
    }

    @Test
    fun unprovedUnbindRetainsBothResourcesAndBlocksAllDependentReleases() {
        val unbindException = IllegalStateException("unbind failed")
        listOf(
            UnbindFailureCase("returned false", returnedFalse = true),
            UnbindFailureCase("returned true without proof", currentContextAfterReturn = mockk()),
            UnbindFailureCase("threw Exception", failure = unbindException),
        ).forEach { case ->
            val blocked = openedEglFixture()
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

    @Test
    fun closeReportsTheFirstFailureAndAttemptsIndependentCleanup() {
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
            val fixture = openedEglFixture()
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
            if (expectedFailure == null || case.contextFailure != null) {
                assertNull(repeated.namespaceDestroyedProof, case.name)
            } else {
                assertTrue(assertNotNull(repeated.namespaceDestroyedProof, case.name).matches(fixture.owner), case.name)
            }
        }
    }

    @Test
    fun contextDestructionOutOfMemoryLeavesIndependentCleanupForTheNextClose() {
        val fixture = openedEglFixture()
        val outOfMemory = OutOfMemoryError("context destroy OOME")
        fixture.egl.destroyContextFailure = outOfMemory

        val escaped = assertFailsWith<OutOfMemoryError> {
            fixture.owner.close(allowInitializationRelease = true)
        }

        assertSame(outOfMemory, escaped)
        assertTrue(fixture.egl.contextDestroyAttempted)
        assertFalse(fixture.egl.pbufferDestroyAttempted)
        assertFalse(fixture.egl.threadReleaseAttempted)

        val second = fixture.owner.close(allowInitializationRelease = true)
        val repeated = fixture.owner.close(allowInitializationRelease = true)
        assertTrue(fixture.egl.contextDestroyAttempted)
        assertTrue(fixture.egl.pbufferDestroyAttempted)
        assertTrue(fixture.egl.threadReleaseAttempted)
        assertNull(second.cleanupFailure)
        assertNotNull(second.residue)
        assertNull(second.namespaceDestroyedProof)
        assertNull(repeated.cleanupFailure)
        assertNotNull(repeated.residue)
        assertNull(repeated.namespaceDestroyedProof)
    }

    @Test
    fun failedInitialBindNeedsCleanupOnItsOriginalThread() {
        val failedBindFixture = EglOwnerFixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
        }
        val failure = assertFailsWith<CaptureBoundaryFailure> { failedBindFixture.open() }
        assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
        val otherThread = onAnotherThread { failedBindFixture.owner.close(allowInitializationRelease = true) }
        assertNotNull(otherThread.residue)
        assertNull(otherThread.namespaceDestroyedProof)
        assertFalse(failedBindFixture.egl.unbindAttempted)
        assertCleanCloseWithoutRetry(failedBindFixture)
    }

    @Test
    fun failedInitialBindDoesNotProveThatTheContextIsUnbound() {
        val unproved = EglOwnerFixture().apply {
            egl.bindResult = false
            egl.enqueueError(EGL14.EGL_BAD_ALLOC)
            egl.unbindCurrentContextOverride = egl.context
        }
        val failure = assertFailsWith<CaptureBoundaryFailure> { unproved.open() }
        assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)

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

    @Test
    fun failedInitializationNeverReleasesAnUnprovedReference() {
        for (failure in listOf(null, IllegalStateException("initialize"))) {
            val fixture = EglOwnerFixture()
            fixture.egl.initializeResult = false
            fixture.egl.initializeFailure = failure
            if (failure == null) {
                val denied = assertFailsWith<CaptureBoundaryFailure> { fixture.open() }
                assertSame(ScreenCaptureProblem.InternalFailure, denied.problem)
            } else {
                assertSame(failure, assertFailsWith<IllegalStateException> { fixture.open() })
            }

            repeat(2) {
                val retirement = fixture.owner.close(allowInitializationRelease = true)
                assertNull(retirement.cleanupFailure)
                assertNull(retirement.namespaceDestroyedProof)
                if (failure == null) assertNull(retirement.residue) else assertNotNull(retirement.residue)
            }
            assertFalse(fixture.egl.displayReleaseAttempted)
            assertFalse(fixture.egl.threadReleaseAttempted)
        }
    }

    @Test
    fun failedDisplayReleaseIsNeverRetriedAndStillAllowsThreadRelease() {
        val exception = IllegalStateException("display release")
        val abort = AssertionError("display release")
        for (failure in listOf(null, exception, abort)) {
            val fixture = openedEglFixture()
            fixture.egl.displayReleaseResult = false
            fixture.egl.initializationReleaseFailure = failure
            if (failure === abort) {
                assertSame(abort, assertFailsWith<AssertionError> { fixture.owner.close(allowInitializationRelease = true) })
                assertFalse(fixture.egl.threadReleaseAttempted)
            }
            repeat(2) {
                val retirement = fixture.owner.close(allowInitializationRelease = true)
                assertNotNull(retirement.residue)
                assertTrue(assertNotNull(retirement.namespaceDestroyedProof).matches(fixture.owner))
                when (failure) {
                    null -> assertNotNull(retirement.cleanupFailure)
                    exception -> assertSame(exception, retirement.cleanupFailure)
                    else -> assertNull(retirement.cleanupFailure)
                }
            }
            assertTrue(fixture.egl.displayReleaseAttempted)
            assertTrue(fixture.egl.threadReleaseAttempted)
        }
    }

    @Test
    fun displayReleaseFailureTakesPrecedenceOverThreadReleaseFailure() {
        val displayFailure = IllegalStateException("display release")
        val threadFailure = IllegalStateException("thread release")
        val bothFailed = openedEglFixture()
        bothFailed.egl.initializationReleaseFailure = displayFailure
        bothFailed.egl.releaseThreadFailure = threadFailure
        val both = bothFailed.owner.close(allowInitializationRelease = true)
        assertSame(displayFailure, both.cleanupFailure)
        assertNotNull(both.residue)
        assertTrue(bothFailed.egl.threadReleaseAttempted)
        assertEquals(expected = true, actual = both.namespaceDestroyedProof?.matches(bothFailed.owner))
    }

    @Test
    fun denyingDisplayReleaseIsPermanentEvenAfterContextDestruction() {
        val denied = openedEglFixture()
        val retained = denied.owner.close(allowInitializationRelease = false)
        assertNotNull(retained.residue)
        assertEquals(expected = true, actual = retained.namespaceDestroyedProof?.matches(denied.owner))

        assertNotNull(denied.owner.close(allowInitializationRelease = true).residue)
        assertFalse(denied.egl.displayReleaseAttempted)
        assertTrue(denied.egl.threadReleaseAttempted)
    }

    @Test
    fun failedThreadReleaseIsTheLastEglCallAndRetainsResidue() {
        val fixture = openedEglFixture().apply { egl.releaseThreadResult = false }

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

    @Test
    fun failedPbufferReleaseRetainsTheDisplayButProvesTheContextWasDestroyed() {
        val fixture = openedEglFixture()
        fixture.egl.destroySurfaceResult = false
        fixture.egl.enqueueError(EGL14.EGL_BAD_SURFACE)
        val first = fixture.owner.close(allowInitializationRelease = true)
        val cause = assertNotNull(first.cleanupFailure)

        for (outcome in listOf(first, fixture.owner.close(allowInitializationRelease = true))) {
            assertSame(cause, outcome.cleanupFailure)
            assertSame(cause, outcome.residue)
            assertTrue(assertNotNull(outcome.namespaceDestroyedProof).matches(fixture.owner))
        }
        assertFalse(fixture.egl.displayReleaseAttempted)
        assertTrue(fixture.egl.threadReleaseAttempted)
    }

    private enum class InterruptedRelease { Unbind, Surface, ThreadState }

    @Test
    fun interruptedRetirementSkipsUncertainReleasesAndCompletesOnlyIndependentWork() {
        for (step in InterruptedRelease.entries) {
            val fixture = openedEglFixture()
            val abort = AssertionError("Interrupted $step")
            when (step) {
                InterruptedRelease.Unbind -> fixture.egl.unbindFailure = abort
                InterruptedRelease.Surface -> fixture.egl.destroySurfaceFailure = abort
                InterruptedRelease.ThreadState -> fixture.egl.releaseThreadFailure = abort
            }

            assertSame(abort, assertFailsWith<AssertionError> { fixture.owner.close(allowInitializationRelease = true) })
            assertEquals(step == InterruptedRelease.ThreadState, fixture.egl.threadReleaseAttempted)

            val unbound = step != InterruptedRelease.Unbind
            repeat(2) {
                val outcome = fixture.owner.close(allowInitializationRelease = true)
                assertNull(outcome.cleanupFailure)
                assertNotNull(outcome.residue)
                if (unbound) assertTrue(assertNotNull(outcome.namespaceDestroyedProof).matches(fixture.owner))
                else assertNull(outcome.namespaceDestroyedProof)
                assertEquals(unbound, fixture.egl.contextDestroyAttempted)
                assertEquals(unbound, fixture.egl.pbufferDestroyAttempted)
                assertEquals(step == InterruptedRelease.ThreadState, fixture.egl.displayReleaseAttempted)
                assertEquals(unbound, fixture.egl.threadReleaseAttempted)
            }
        }
    }

    private data class UnbindFailureCase(
        val name: String,
        val returnedFalse: Boolean = false,
        val currentContextAfterReturn: EGLContext? = null,
        val failure: Exception? = null,
    )

    private data class PbufferFailureCase(
        val name: String,
        val eglError: Int?,
        val acquisitionFailure: IllegalArgumentException?,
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
}
