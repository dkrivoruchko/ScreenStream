package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.RgbaSessionFixture
import io.screenstream.capture.jpeg.TIMEOUT_MS
import io.screenstream.capture.jpeg.internal.encoding.NativeJpegCompressor.Result
import io.screenstream.capture.jpeg.latest
import io.screenstream.capture.jpeg.withSession
import io.screenstream.capture.sink.CaptureRevision
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class JpegBackendTest {
    @Test
    fun frameworkRechecksTheBufferAfterNativeRejection() = withSession(mockFramework = true) {
        start()
        val loan = input.loan()
        nativeResult = {
            // Simulate a faulty native attempt leaving the buffer at the wrong position.
            loan.buffer.position(1)
            Result.SafeCompressorRejection
        }
        beforeCopy = { throw IllegalArgumentException("Invalid input reached the bitmap") }
        submit(1, loan = loan)
        val report = checkNotNull(input.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertSame(ScreenCaptureProblem.InternalFailure, report.problem)
        assertIs<IllegalStateException>(report.cause)
        assertEquals(listOf(1 to 80), nativeCalls.toList())
        assertTrue(frameworkCalls.isEmpty())
        awaitCounts(0, 0, failed = 1)
    }

    @Test
    fun safeNativeRejectionUsesFrameworkForRetryAndNextFrame() = withSession(mockFramework = true) {
        nativeResult = { Result.SafeCompressorRejection }
        start()
        submit(1)
        awaitCounts(1, 1)
        latest().checkFrame(1, 80, revision.info)
        submit(2)
        awaitCounts(2, 2)
        assertEquals(listOf(1 to 80), nativeCalls.toList())
        assertEquals(listOf(1 to 80, 2 to 80), frameworkCalls.toList())
        assertEquals(1, probes.get())
    }

    @Test
    fun qualityChangeSkipsOldQualityRetryAndReencodesWithFramework() {
        // Returning to 80 must not make the original quality generation eligible for a retry.
        for (updates in listOf(listOf(0), listOf(65, 80))) {
            withSession(mockFramework = true) {
                val encoding = barrier()
                nativeResult = {
                    encoding.stopHere()
                    Result.SafeCompressorRejection
                }
                start()
                submit(6)
                encoding.awaitEntry()
                for (quality in updates) assertTrue(encoder.tryUpdateQuality(quality))
                encoding.release()
                assertEquals(0L, awaitCounts(1, 1, failed = 1).staleFrameCount)
                latest().checkFrame(6, updates.last(), revision.info)
                assertEquals(listOf(6 to 80), nativeCalls.toList())
                assertEquals(listOf(6 to updates.last()), frameworkCalls.toList())
            }
        }
    }

    @Test
    fun obsoleteAtNativeRejectionSkipsRetryEvenAfterCompatibleResume() = withSession(mockFramework = true) {
        val encoding = barrier()
        nativeResult = {
            encoding.stopHere()
            Result.SafeCompressorRejection
        }
        start()
        submit(1)
        encoding.awaitEntry()
        revision.status = CaptureRevision.Status.Obsolete
        encoding.release()
        awaitCounts(0, 0, failed = 1)
        assertTrue(frameworkCalls.isEmpty())
        pause()
        resumeAndDrain()
        assertTrue(frameworkCalls.isEmpty())
        submit(2)
        awaitCounts(1, 1, failed = 1)
        latest().checkFrame(2, 80, revision.info)
        assertEquals(listOf(1 to 80), nativeCalls.toList())
        assertEquals(listOf(2 to 80), frameworkCalls.toList())
        assertEquals(1, probes.get())
    }

    @Test
    fun resourceFailureDuringPauseNeitherRetriesNorDisablesNative() = withSession(mockFramework = true) {
        val encoding = barrier()
        nativeResult = {
            if (it == 1) {
                encoding.stopHere()
                Result.ResourceExhausted
            } else Result.Success
        }
        start()
        submit(1)
        encoding.awaitEntry()
        pause()
        encoding.release()
        awaitCounts(0, 0, failed = 1)
        resumeAndDrain()
        assertEquals(1, nativeCalls.size)
        submit(2)
        awaitCounts(1, 1, failed = 1)
        assertTrue(frameworkCalls.isEmpty())
        assertEquals(1, probes.get())
    }

    @Test
    fun unavailableNativeAndFailedOrEmptyFrameworkOutputKeepPreviousPublication() = withSession(nativeAvailable = false) {
        frameworkEncode = { red, quality, output ->
            if (red != 3) output.write(byteArrayOf(red.toByte(), quality.toByte()))
            red != 2
        }
        start()
        submit(1)
        awaitCounts(1, 1)
        submit(2)
        awaitCounts(1, 1, failed = 1)
        latest().checkFrame(1, 80, revision.info)
        submit(3)
        awaitCounts(1, 1, failed = 2)
        latest().checkFrame(1, 80, revision.info)
        assertEquals(1, probes.get())
        assertTrue(nativeCalls.isEmpty())
    }

    @Test
    fun nativeRejectionAndFailedFrameworkRetryCountAsOneFailure() = withSession(mockFramework = true) {
        nativeResult = { Result.SafeCompressorRejection }
        frameworkEncode = { _, _, output ->
            output.write(42)
            false
        }
        start()
        submit(1)
        awaitCounts(0, 0, failed = 1)
        assertEquals(listOf(1 to 80), nativeCalls.toList())
        assertEquals(listOf(1 to 80), frameworkCalls.toList())
    }

    @Test
    fun swallowedWriteErrorOverridesSuccessfulFrameworkResult() = withSession(JpegBackendMode.FrameworkOnly) {
        lateinit var failure: IndexOutOfBoundsException
        frameworkEncode = { _, _, output ->
            output.write(42)
            failure = assertFailsWith<IndexOutOfBoundsException> { output.write(byteArrayOf(1), 0, 2) }
            true
        }
        start()
        submit(1)
        val (problem, cause) = checkNotNull(revision.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        joinWorker()
        assertSame(ScreenCaptureProblem.InternalFailure, problem)
        assertSame(failure, cause)
        awaitCounts(0, 0, failed = 1)
    }

    @Test
    fun workerFailureBeforeFirstRevisionReportsOriginalCauseToPreparation() = withSession {
        val failure = LinkageError("ready")
        attach()
        prepare { throw failure }
        val report = checkNotNull(input.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        joinWorker()
        assertSame(ScreenCaptureProblem.InternalFailure, report.problem)
        assertSame(failure, report.cause)
        assertFalse(encoder.tryUpdateQuality(70))
    }

    @Test
    fun probeFailureStopsWorkerBeforeCompression() = withSession(mockFramework = true) {
        val failure = IllegalStateException("probe")
        probeFailure = failure
        checkNativeFailure(failure)
        assertTrue(nativeCalls.isEmpty())
    }

    @Test
    fun thrownNativeFailureStopsWorkerWithoutFrameworkRetry() = withSession(mockFramework = true) {
        val failure = UnsatisfiedLinkError("JNI invocation")
        nativeResult = { throw failure }
        checkNativeFailure(failure)
        assertEquals(listOf(1 to 80), nativeCalls.toList())
    }

    private fun RgbaSessionFixture.checkNativeFailure(failure: Throwable) {
        start()
        submit(1)
        val (problem, cause) = checkNotNull(revision.failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertSame(ScreenCaptureProblem.InternalFailure, problem)
        assertSame(failure, cause)
        joinWorker()
        awaitCounts(0, 0, failed = 1)
        assertFalse(encoder.tryUpdateQuality(70))
        assertEquals(1, probes.get())
        assertTrue(frameworkCalls.isEmpty())
    }
}
