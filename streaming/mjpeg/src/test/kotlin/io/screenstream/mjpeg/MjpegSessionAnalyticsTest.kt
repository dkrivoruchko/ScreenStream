package io.screenstream.mjpeg

import android.app.ForegroundServiceStartNotAllowedException
import android.app.MissingForegroundServiceTypeException
import android.os.SystemClock
import io.screenstream.analytics.EntryPoint
import io.screenstream.analytics.SessionKey
import io.screenstream.analytics.StartFailGroup
import io.screenstream.analytics.StreamMode
import io.screenstream.analytics.StreamingAnalytics
import io.screenstream.analytics.StreamingAnalyticsEvent
import io.screenstream.analytics.StreamingSessionAnalytics
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.analytics.StreamingSessionAnalyticsTracker
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccess.NoGrantReason
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.StopReason
import io.screenstream.mjpeg.http.HttpDelivery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

internal object DiscardingSessionAnalyticsFactory : StreamingSessionAnalyticsFactory {
    private val sink = object : StreamingAnalytics {
        override fun logEvent(event: StreamingAnalyticsEvent) = Unit
    }

    override fun beginConsent(key: SessionKey, streamMode: StreamMode, entryPoint: EntryPoint): StreamingSessionAnalytics =
        StreamingSessionAnalyticsTracker(sink, streamMode, entryPoint) {}

    override fun preflightFailed(streamMode: StreamMode, entryPoint: EntryPoint, startFailGroup: StartFailGroup) = Unit
}

// The adapter isolates observer exceptions, including assertion failures. Inspect calls after it returns.
private class RecordingSessionAnalytics : StreamingSessionAnalyticsFactory by DiscardingSessionAnalyticsFactory {
    data class End(val reason: String?, val activeConsumers: Int, val atElapsedRealtimeMs: Long)

    val attempts = mutableListOf<Triple<SessionKey, StreamMode, EntryPoint>>()
    val consentEvents = mutableListOf<String>()
    val starts = mutableListOf<Pair<Int, Long>>()
    val consumerCounts = mutableListOf<Int>()
    val ends = mutableListOf<End>()

    override fun beginConsent(key: SessionKey, streamMode: StreamMode, entryPoint: EntryPoint): StreamingSessionAnalytics {
        attempts += Triple(key, streamMode, entryPoint)
        val session = DiscardingSessionAnalyticsFactory.beginConsent(key, streamMode, entryPoint)
        return object : StreamingSessionAnalytics by session {
            override fun foregroundFailed(startFailGroup: StartFailGroup) {
                consentEvents += "foreground:$startFailGroup"
            }

            override fun startFailed(startFailGroup: StartFailGroup) {
                consentEvents += startFailGroup.name
            }

            override fun startAborted() {
                consentEvents += "aborted"
            }

            override fun consentCallFinished() {
                consentEvents += "finished"
            }

            override fun started(activeConsumers: Int, atElapsedRealtimeMs: Long) {
                starts += activeConsumers to atElapsedRealtimeMs
            }

            override fun consumersChanged(activeConsumers: Int, atElapsedRealtimeMs: Long) {
                consumerCounts += activeConsumers
            }

            override fun ended(stopReasonRaw: String?, activeConsumers: Int, atElapsedRealtimeMs: Long) {
                ends += End(stopReasonRaw, activeConsumers, atElapsedRealtimeMs)
            }
        }
    }
}

private fun consentAccess(result: () -> ScreenCaptureAccess.ConsentResult) = object : ScreenCaptureAccess by ControlledCaptureAccess() {
    override suspend fun requestConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        val outcome = result()
        if (outcome is ScreenCaptureAccess.ConsentResult.Granted && !prepareForeground()) {
            return ScreenCaptureAccess.ConsentResult.NotGranted(NoGrantReason.ForegroundRejected)
        }
        return outcome
    }
}

internal class MjpegSessionAnalyticsTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    private val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(MjpegStreamingModule().id))

    @Test
    fun consentOutcomesKeepAttemptIdentityAndAlwaysFinishObservation() = runTest {
        val key = SessionKey("MJPEG", attempt.instanceId.uuid, attempt.uuid)
        val outcomes = listOf(
            NoGrantReason.Declined to StartFailGroup.PERMISSION_DENIED.name,
            NoGrantReason.Busy to StartFailGroup.BUSY.name,
            NoGrantReason.EducationDeclined to "aborted",
            NoGrantReason.ForegroundRejected to "aborted",
            NoGrantReason.HostUnavailable to "aborted",
        )
        for ((reason, expected) in outcomes) {
            val recording = RecordingSessionAnalytics()
            val result = ScreenCaptureAccess.ConsentResult.NotGranted(reason)
            val analytics = MjpegSessionAnalytics(recording, attempt)
            assertSame(result, analytics.requestConsent(consentAccess { result }, coroutineContext.job) { true })
            assertEquals(Triple(key, StreamMode.MJPEG, EntryPoint.BUTTON), recording.attempts.single())
            assertEquals(listOf(expected, "finished"), recording.consentEvents, reason.name)
        }
    }

    @Test
    fun rejectedForegroundReturnsNoGrantAndAbortsObservation() = runTest {
        val access = consentAccess { ScreenCaptureAccess.ConsentResult.Granted(object : ScreenCaptureAccess.Grant {}) }
        val recording = RecordingSessionAnalytics()
        val analytics = MjpegSessionAnalytics(recording, attempt)
        val result = analytics.requestConsent(access, coroutineContext.job) { false }
        assertEquals(NoGrantReason.ForegroundRejected, assertIs<ScreenCaptureAccess.ConsentResult.NotGranted>(result).reason)
        assertEquals("aborted", recording.consentEvents.first())
        assertEquals("finished", recording.consentEvents.last())
    }

    @Test
    fun failureAfterConsentIsClassifiedAtTheFailedStage() = runTest {
        val failure = IllegalStateException("Start failed")
        val cases = listOf(
            MjpegCaptureSession.State.Failure("Startup.projection", SecurityException()) to StartFailGroup.BLOCKED,
            MjpegCaptureSession.State.Failure("Startup.projection", failure) to StartFailGroup.FATAL,
            MjpegCaptureSession.State.Failure("Engine.start", SecurityException()) to StartFailGroup.FATAL,
            MjpegCaptureSession.State.Failure("Startup.projectionHandoff", failure) to StartFailGroup.UNKNOWN,
            MjpegCaptureSession.State.Failure("Startup.projection", ConsentLaunchException(failure)) to StartFailGroup.UNKNOWN,
        )
        for ((cause, expected) in cases) {
            val recording = RecordingSessionAnalytics()
            val analytics = MjpegSessionAnalytics(recording, attempt)
            val result = ScreenCaptureAccess.ConsentResult.Granted(object : ScreenCaptureAccess.Grant {})
            assertSame(result, analytics.requestConsent(consentAccess { result }, coroutineContext.job) { true })
            analytics.finishStartupIfPending(cause)
            assertEquals(listOf("finished", expected.name), recording.consentEvents, cause.stage)
        }
    }

    @Test
    fun startupEndingWithoutFailureRecordsAnAbortAfterConsent() = runTest {
        val recording = RecordingSessionAnalytics()
        val analytics = MjpegSessionAnalytics(recording, attempt)
        val result = ScreenCaptureAccess.ConsentResult.Granted(object : ScreenCaptureAccess.Grant {})
        assertSame(result, analytics.requestConsent(consentAccess { result }, coroutineContext.job) { true })
        analytics.finishStartupIfPending(null)
        assertEquals(listOf("finished", "aborted"), recording.consentEvents)
    }

    @Test
    fun consentCancellationAbortsAndSettlesTheOriginalAttempt() = runTest {
        val recording = RecordingSessionAnalytics()
        val cancellation = CancellationException("Consent cancelled")
        val analytics = MjpegSessionAnalytics(recording, attempt)
        val thrown = assertFailsWith<CancellationException> {
            analytics.requestConsent(consentAccess { throw cancellation }, coroutineContext.job) { true }
        }
        assertSame(cancellation, thrown)
        val key = SessionKey("MJPEG", attempt.instanceId.uuid, attempt.uuid)
        assertEquals(Triple(key, StreamMode.MJPEG, EntryPoint.BUTTON), recording.attempts.single())
        assertEquals(listOf("aborted", "finished"), recording.consentEvents)
    }

    @Test
    fun observerStartupFailurePreservesGrantedConsent() = runBlocking {
        var observerAttempted = false
        val factory = object : StreamingSessionAnalyticsFactory by DiscardingSessionAnalyticsFactory {
            override fun beginConsent(key: SessionKey, streamMode: StreamMode, entryPoint: EntryPoint): StreamingSessionAnalytics {
                observerAttempted = true
                error("Observer could not start")
            }
        }
        val grant = object : ScreenCaptureAccess.Grant {}
        val access = consentAccess { ScreenCaptureAccess.ConsentResult.Granted(grant) }

        val result = MjpegSessionAnalytics(factory, attempt).requestConsent(access, coroutineContext.job) { true }

        assertTrue(observerAttempted)
        assertSame(grant, assertIs<ScreenCaptureAccess.ConsentResult.Granted>(result).grant)
    }

    @Test
    fun observerFailurePreservesConsentException() = runBlocking {
        var observerAttempted = false
        val factory = object : StreamingSessionAnalyticsFactory by DiscardingSessionAnalyticsFactory {
            override fun beginConsent(key: SessionKey, streamMode: StreamMode, entryPoint: EntryPoint): StreamingSessionAnalytics {
                val session = DiscardingSessionAnalyticsFactory.beginConsent(key, streamMode, entryPoint)
                return object : StreamingSessionAnalytics by session {
                    override fun startFailed(startFailGroup: StartFailGroup) {
                        observerAttempted = true
                        error("Observer could not record failure")
                    }
                }
            }
        }
        val failure = SecurityException("Consent request failed")
        val access = consentAccess { throw failure }

        val thrown = assertFailsWith<SecurityException> {
            MjpegSessionAnalytics(factory, attempt).requestConsent(access, coroutineContext.job) { error("Consent failed") }
        }

        assertTrue(observerAttempted)
        assertSame(failure, thrown)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegForegroundAnalyticsTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun pendingForegroundFailureUsesThePlatformClassification() = runTest {
        val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(MjpegStreamingModule().id))
        for ((cause, group) in listOf(
            ForegroundServiceStartNotAllowedException("Blocked") to StartFailGroup.BLOCKED,
            MissingForegroundServiceTypeException("Missing type") to StartFailGroup.FATAL,
        )) {
            val recording = RecordingSessionAnalytics()
            val analytics = MjpegSessionAnalytics(recording, attempt)
            val result = ScreenCaptureAccess.ConsentResult.Granted(object : ScreenCaptureAccess.Grant {})
            assertSame(result, analytics.requestConsent(consentAccess { result }, coroutineContext.job) { true })
            analytics.finishStartupIfPending(MjpegCaptureSession.State.Failure("Startup.foreground", cause))
            assertEquals(listOf("finished", group.name), recording.consentEvents, cause.javaClass.simpleName)
        }
    }

    @Test
    fun foregroundFailureIsClassifiedBeforeConsentUnwindsAndPreservesTheCause() = runTest {
        val access = consentAccess { ScreenCaptureAccess.ConsentResult.Granted(object : ScreenCaptureAccess.Grant {}) }
        val cases = listOf(
            ForegroundServiceStartNotAllowedException("Blocked") to "foreground:BLOCKED",
            MissingForegroundServiceTypeException("Missing type") to "foreground:FATAL",
            SecurityException("Denied") to "foreground:FATAL",
            CancellationException("Stopped") to "aborted",
        )
        for ((failure, expected) in cases) {
            val recording = RecordingSessionAnalytics()
            val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(MjpegStreamingModule().id))
            val analytics = MjpegSessionAnalytics(recording, attempt)
            val thrown = assertFailsWith<Exception> {
                analytics.requestConsent(access, coroutineContext.job) { throw failure }
            }
            assertSame(failure, thrown)
            // The consent wrapper can report the propagated exception too. Tracker deduplication is outside this adapter.
            assertEquals(expected, recording.consentEvents.first())
            assertEquals("finished", recording.consentEvents.last())
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegConsumerAnalyticsTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun mediaEndMapsTheFirstStopReasonOrReportsNoStopSnapshot() = runTest {
        for ((reason, expected) in listOf(
            StopReason.System to "system",
            StopReason.Shutdown to "system",
            StopReason.Error to "error",
            null to null,
        )) {
            val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(MjpegStreamingModule().id))
            val recording = RecordingSessionAnalytics()
            val analytics = MjpegSessionAnalytics(recording, attempt)
            val grant = object : ScreenCaptureAccess.Grant {}
            analytics.requestConsent(consentAccess { ScreenCaptureAccess.ConsentResult.Granted(grant) }, coroutineContext.job) { true }
            analytics.started({ 3 }, 100L)
            if (reason != null) analytics.stopAccepted(reason, 110L) { 2 }
            analytics.mediaStopAttemptFinished(120L)
            assertEquals(RecordingSessionAnalytics.End(expected, if (reason == null) 0 else 2, 120L), recording.ends.single(), reason.toString())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun firstStopFreezesActiveConsumersUntilMediaEnds() = runTest {
        val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(MjpegStreamingModule().id))
        val recording = RecordingSessionAnalytics()
        val analytics = MjpegSessionAnalytics(recording, attempt)
        val grant = object : ScreenCaptureAccess.Grant {}
        analytics.requestConsent(consentAccess { ScreenCaptureAccess.ConsentResult.Granted(grant) }, coroutineContext.job) { true }

        val first = HttpDelivery.ClientInfo(1, "198.51.100.2", 4001, Uuid.random(), HttpDelivery.MediaFormat.Mjpeg, isSlow = false, completedJpegBytes = 0)
        val second = first.copy(id = 2, remotePort = 4002)
        val disconnected = first.copy(id = 3, remotePort = 4003, state = HttpDelivery.ClientInfo.State.Disconnected)
        val info = MutableStateFlow(HttpDelivery.Info(clients = listOf(first, disconnected)))
        val startedAt = SystemClock.elapsedRealtime()
        analytics.started({ info.value.countActiveConsumers() }, startedAt)
        analytics.observeConsumers({ info }, backgroundScope)
        runCurrent()
        assertEquals(1 to startedAt, recording.starts.single())
        assertEquals(listOf(1), recording.consumerCounts)
        info.value = HttpDelivery.Info(clients = listOf(second, disconnected))
        runCurrent()
        assertEquals(listOf(1), recording.consumerCounts, "Changing clients without changing the active count")

        info.value = HttpDelivery.Info(clients = listOf(first, second, disconnected))
        runCurrent()
        assertEquals(listOf(1, 2), recording.consumerCounts)
        info.value = HttpDelivery.Info(clients = listOf(disconnected))
        runCurrent()
        assertEquals(listOf(1, 2, 0), recording.consumerCounts)

        analytics.stopAccepted(StopReason.User, startedAt + 10) { 2 }
        assertEquals(listOf(1, 2, 0, 2), recording.consumerCounts)
        val countsAtStop = recording.consumerCounts.toList()
        info.value = HttpDelivery.Info(clients = listOf(first))
        runCurrent()
        analytics.stopAccepted(StopReason.Error, startedAt + 20) { 1 }
        assertEquals(countsAtStop, recording.consumerCounts)
        assertTrue(recording.ends.isEmpty())
        analytics.mediaStopAttemptFinished(startedAt + 30)
        assertEquals(RecordingSessionAnalytics.End("user", 2, startedAt + 30), recording.ends.single())
    }
}
