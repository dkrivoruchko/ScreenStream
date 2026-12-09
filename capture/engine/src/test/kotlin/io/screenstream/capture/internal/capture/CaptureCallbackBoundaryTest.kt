package io.screenstream.capture.internal.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class CaptureCallbackBoundaryTest {
    @Test
    fun successfulProjectionAndTargetCallbacksRunWithoutAReport() {
        val boundary = RecordingCallbackBoundary()
        val processed = mutableListOf<CaptureCallbackIdentity>()
        val identities = listOf(targetIdentity(), CaptureCallbackIdentity.Projection(ProjectionOwner.Token()))
        for (identity in identities) runCaptureCallback(boundary, identity) { processed += identity }
        assertEquals(identities, processed)
        assertTrue(boundary.reports.isEmpty())
    }

    @Test
    fun callbackExceptionIsReportedOnceWithExactIdentityAndFailure() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        val boundary = RecordingCallbackBoundary()

        runCaptureCallback(boundary, identity) { throw failure }

        boundary.assertReported(identity, failure)
    }

    @Test
    fun failureReporterExceptionIsContainedAfterOneReport() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        val boundary = RecordingCallbackBoundary(IllegalArgumentException("boundary failure"))

        runCaptureCallback(boundary, identity) { throw failure }

        boundary.assertReported(identity, failure)
    }

    @Test
    fun callbackThrowableOutsideExceptionEscapesWithoutAReport() {
        for (expected in listOf(AssertionError("callback error"), DirectThrowable())) {
            val boundary = RecordingCallbackBoundary()

            val escaped = assertFailsWith<Throwable> {
                runCaptureCallback(boundary, targetIdentity()) { throw expected }
            }

            assertSame(expected, escaped)
            assertTrue(boundary.reports.isEmpty())
        }
    }

    @Test
    fun reporterThrowableOutsideExceptionEscapesAfterOneReport() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        for (boundaryFailure in listOf(AssertionError("boundary error"), DirectThrowable())) {
            val boundary = RecordingCallbackBoundary(boundaryFailure)
            val escaped = assertFailsWith<Throwable> {
                runCaptureCallback(boundary, identity) { throw failure }
            }

            assertSame(boundaryFailure, escaped)
            boundary.assertReported(identity, failure)
        }
    }

    private fun targetIdentity(): CaptureCallbackIdentity =
        CaptureCallbackIdentity.Target(SourceAvailability().token)

    private class RecordingCallbackBoundary(private val failureToThrow: Throwable? = null) : CaptureCallbackBoundary {
        val reports = mutableListOf<Pair<CaptureCallbackIdentity, Exception>>()

        override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
            reports += identity to failure
            failureToThrow?.let { throw it }
        }

        fun assertReported(identity: CaptureCallbackIdentity, failure: Exception) {
            val (reportedIdentity, reportedFailure) = reports.single()
            assertSame(identity, reportedIdentity)
            assertSame(failure, reportedFailure)
        }
    }

    private class DirectThrowable : Throwable("direct non-Exception Throwable")
}
