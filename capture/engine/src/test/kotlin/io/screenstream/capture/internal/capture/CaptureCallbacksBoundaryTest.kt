package io.screenstream.capture.internal.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class CaptureCallbacksBoundaryTest {
    // Verification: CAP-06
    @Test
    fun callbackExceptionIsReportedOnceWithExactIdentityAndFailure() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        val boundary = RecordingBoundary()

        runCaptureCallback(boundary, identity) { throw failure }

        boundary.assertReported(identity, failure)
    }

    // Verification: CAP-06
    @Test
    fun ordinaryExceptionFromBoundaryIsLocallyContained() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        val boundary = RecordingBoundary(IllegalArgumentException("boundary failure"))

        runCaptureCallback(boundary, identity) { throw failure }

        boundary.assertReported(identity, failure)
    }

    // Verification: CAP-06
    @Test
    fun nonExceptionFromCallbackEscapesUnchangedWithoutReporting() {
        for (expected in listOf(AssertionError("callback error"), DirectThrowable())) {
            val boundary = RecordingBoundary()

            val escaped = assertFailsWith<Throwable> {
                runCaptureCallback(boundary, targetIdentity()) { throw expected }
            }

            assertSame(expected, escaped)
            assertTrue(boundary.delivered.isEmpty())
        }
    }

    // Verification: CAP-06
    @Test
    fun nonExceptionFromBoundaryEscapesUnchangedAfterReporting() {
        val identity = targetIdentity()
        val failure = IllegalStateException("callback failure")
        val boundaryFailure = AssertionError("boundary error")
        val boundary = RecordingBoundary(boundaryFailure)

        val escaped = assertFailsWith<AssertionError> {
            runCaptureCallback(boundary, identity) { throw failure }
        }

        assertSame(boundaryFailure, escaped)
        boundary.assertReported(identity, failure)
    }

    private fun targetIdentity(): CaptureCallbackIdentity =
        CaptureCallbackIdentity.Target(SourceAvailability().token)

    private class RecordingBoundary(private val failureToThrow: Throwable? = null) : CaptureCallbackBoundary {
        val delivered = mutableListOf<Pair<CaptureCallbackIdentity, Exception>>()

        override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
            delivered += identity to failure
            failureToThrow?.let { throw it }
        }

        fun assertReported(identity: CaptureCallbackIdentity, failure: Exception) {
            assertEquals(1, delivered.size)
            val (deliveredIdentity, deliveredFailure) = delivered.single()
            assertSame(identity, deliveredIdentity)
            assertSame(failure, deliveredFailure)
        }
    }

    private class DirectThrowable : Throwable("direct non-Exception Throwable")
}
