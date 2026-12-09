package io.screenstream.capture.internal.capture

import android.opengl.GLES20
import io.screenstream.capture.ScreenCaptureProblem
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class EglOwnerGlesGroupTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun commandAndProbeFailuresPreserveThePrimaryProblemAndBlockFurtherWork() {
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
            GlesFailureCase("classified probe", ScreenCaptureProblem.CaptureUnavailable, probeFailure = classified),
            GlesFailureCase(
                "GL exhaustion before malformed command evidence",
                ScreenCaptureProblem.ResourceExhausted,
                glError = GLES20.GL_OUT_OF_MEMORY,
                commandsSucceeded = false,
            ),
        )
        for (case in cases) {
            val fixture = openedEglFixture()
            val failure = assertFailsWith<CaptureBoundaryFailure> {
                fixture.owner.runGlesGroup {
                    try {
                        case.commandFailure?.let { throw it }
                        case.commandsSucceeded
                    } finally {
                        // An ordinary command failure still requires one check after the commands finish.
                        fixture.gl.nextProbe = {
                            case.probeFailure?.let { throw it }
                            case.glError
                        }
                    }
                }
            }
            assertNull(fixture.gl.nextProbe, "Missing error check after ${case.name}")
            assertSame(case.problem, failure.problem, case.name)
            if ((case.commandFailure ?: case.probeFailure) === classified) {
                assertSame(classified, failure, case.name)
                assertSame(physicalCause, failure.physicalCause, case.name)
            } else {
                (case.commandFailure ?: case.probeFailure)?.let { cause ->
                    assertSame(cause, failure.physicalCause, case.name)
                }
            }
            assertRejectsGlesWork(fixture)
            assertCleanCloseWithoutRetry(fixture)
        }
    }

    @Test
    fun commandOutOfMemoryEscapesWithoutProbeOrCleanup() {
        val fixture = openedEglFixture()
        val failure = OutOfMemoryError("command OOME")
        fixture.gl.nextProbe = { throw AssertionError("The GLES postprobe ran after a command OOME") }

        val escaped = assertFailsWith<OutOfMemoryError> {
            fixture.owner.runGlesGroup { throw failure }
        }

        assertSame(failure, escaped)
        assertNotNull(fixture.gl.nextProbe, "A command OOME must bypass the error check")
        assertFalse(fixture.egl.contextDestroyAttempted)
        assertFalse(fixture.egl.pbufferDestroyAttempted)
        assertFalse(fixture.egl.threadReleaseAttempted)
        assertRejectsGlesWork(fixture)
        assertCleanCloseWithoutRetry(fixture)
    }

    @Test
    fun probeOutOfMemoryEscapesEvenAfterAnOrdinaryCommandFailure() {
        for (commandFails in listOf(false, true)) {
            val fixture = openedEglFixture()
            val failure = OutOfMemoryError("postprobe OOME")

            val escaped = assertFailsWith<OutOfMemoryError> {
                fixture.owner.runGlesGroup {
                    try {
                        if (commandFails) throw IllegalStateException("Command failed before the probe")
                        true
                    } finally {
                        fixture.gl.nextProbe = { throw failure }
                    }
                }
            }

            assertSame(failure, escaped)
            assertFalse(fixture.egl.contextDestroyAttempted)
            assertFalse(fixture.egl.pbufferDestroyAttempted)
            assertFalse(fixture.egl.threadReleaseAttempted)
            assertRejectsGlesWork(fixture)
            assertCleanCloseWithoutRetry(fixture)
        }
    }

    @Test
    fun failureReadingCurrentBindingPoisonsEvenARestoredTuple() {
        for (cause in listOf(IllegalStateException("Lost binding"), AssertionError("Query aborted"))) {
            val fixture = openedEglFixture()
            fixture.egl.currentDisplayFailure = cause

            assertSame(cause, assertFails { fixture.owner.requireCurrentBinding() })

            fixture.egl.currentDisplayFailure = null
            assertRejectsGlesWork(fixture)
            assertCleanCloseWithoutRetry(fixture)
        }
    }

    private class GlesFailureCase(
        val name: String,
        val problem: ScreenCaptureProblem,
        val glError: Int = GLES20.GL_NO_ERROR,
        val commandFailure: Exception? = null,
        val probeFailure: Exception? = null,
        val commandsSucceeded: Boolean = true,
    )
}
