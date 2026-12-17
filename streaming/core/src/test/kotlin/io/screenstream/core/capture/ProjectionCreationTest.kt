package io.screenstream.core.capture

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import androidx.activity.result.ActivityResult
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.CancellationException
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPausedSystemClock
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ProjectionManagerShadow::class])
internal class ProjectionCreationTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val fixture = CaptureTestFixture()

    @Test
    fun onlyTheIssuingCoordinatorCanConsumeAnActiveGrant(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val requestKey = key()
        assertNotNull(access.submit(requestKey, host, educationAccepted = false))
        val data = Intent().putExtra("consent", "original")
        access.deliverActivityResult(requestKey, ActivityResult(Activity.RESULT_OK, data))
        data.putExtra("consent", "changed")
        scheduler.runCurrent()
        val valid = grant(pending)
        assertTrue(pending.result.isCompleted)
        assertTrue(pending.job.isActive)

        val foreign = coordinator()
        assertProjectionRejected(valid, coordinator = foreign)
        assertProjectionRejected(object : ScreenCaptureAccess.Grant {})
        assertEquals(0, platform.projectionRequests)
        consumeGrantAndFinishCreation(pending)
        assertEquals(listOf("original"), platform.consentMarkers)
        assertProjectionRejected(valid)
        pending.job.cancel()
        assertFailsWith<CancellationException> { createProjectionOnWorker(valid) }
        val unused = requestGrantedAttempt()
        val cancelled = grant(unused)
        unused.job.cancel()
        assertProjectionRejected(cancelled, coordinator = foreign)
        assertFailsWith<CancellationException> { createProjectionOnWorker(cancelled) }
        assertEquals(1, platform.projectionRequests)
    }

    private fun CaptureTestFixture.assertProjectionRejected(
        grant: ScreenCaptureAccess.Grant,
        coordinator: ScreenCaptureAccess = access,
    ) {
        val failure = assertFailsWith<IllegalStateException> { createProjectionOnWorker(grant, coordinator = coordinator) }
        assertFalse(failure is CancellationException, "Expected a technical rejection, got $failure")
    }

    @Test
    fun successfulCreationGuardsHandoff(): Unit = with(fixture) {
        checkGuardUntilFinish { grant ->
            assertSame(platform.projection, createProjectionOnWorker(grant))
        }
    }

    @Test
    fun platformFailureGuardsRollback(): Unit = with(fixture) {
        checkGuardUntilFinish { grant ->
            val failure = SecurityException("platform")
            platform.acquire = { throw failure }
            assertSame(failure, assertFailsWith<SecurityException> { createProjectionOnWorker(grant) })
        }
    }

    @Test
    fun nullProjectionConsumesGrantAndGuardsRollback(): Unit = with(fixture) {
        checkGuardUntilFinish { grant ->
            platform.acquire = { null }
            assertProjectionRejected(grant)
        }
    }

    private fun CaptureTestFixture.checkGuardUntilFinish(create: (ScreenCaptureAccess.Grant) -> Unit) {
        access.onHostResumed(host)
        val first = requestGrantedAttempt("first")
        val second = requestGrantedAttempt("second")
        val originalGrant = grant(first)
        val secondGrant = grant(second)
        create(originalGrant)
        assertProjectionRejected(originalGrant)
        assertProjectionRejected(secondGrant)
        assertEquals(listOf("first"), platform.consentMarkers)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)

        access.finishProjectionCreation(StreamingModule.CaptureAttemptId(first.attempt.instanceId))
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(first.attempt.copy(instanceId = second.attempt.instanceId))
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(first.attempt.copy(instanceId = first.attempt.instanceId.copy()))
        platform.acquire = { platform.projection }
        // Checking the original grant only while busy would mask a missing consumption check.
        assertProjectionRejected(originalGrant)
        assertEquals(1, platform.projectionRequests)
        assertSame(platform.projection, createProjectionOnWorker(secondGrant))
        assertEquals(listOf("first", "second"), platform.consentMarkers)
        access.finishProjectionCreation(first.attempt)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(second.attempt)
        access.finishProjectionCreation(second.attempt)
        requestGrantedAttempt()
    }

    @Test
    fun cancelledAttemptRetainsSuccessfulInFlightProjectionAndGuardUntilMatchingFinish(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        submitAndDeliverOkResult()
        val grant = grant(pending)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        platform.acquire = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Platform call was not released" }
            platform.projection
        }
        try {
            val result = submitProjection { access.createProjection(grant) }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "Acquisition did not enter")
            pending.job.cancel()
            assertTrue(pending.job.isCancelled)
            access.finishProjectionCreation(attempt())
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            release.countDown()
            assertSame(platform.projection, awaitProjection(result))
            assertEquals(1, platform.projectionRequests)
            access.finishProjectionCreation(attempt())
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            requestGrantedAttempt()
        } finally {
            release.countDown()
        }
    }

    @Test
    @Config(sdk = [33])
    fun retryWindowRunsFromCompletedPreparationToCreationEntry(): Unit = with(fixture) {
        access.onHostResumed(host)
        for (age in listOf(0L, 1500L)) {
            val pending = request {
                ShadowSystemClock.advanceBy(Duration.ofMillis(2000))
                true
            }
            submitAndDeliverOkResult("consent at $age")
            ShadowSystemClock.advanceBy(Duration.ofMillis(age))
            val callsBefore = platform.projectionRequests
            var deniedAt = -1L
            platform.acquire = {
                if (platform.projectionRequests == callsBefore + 1) {
                    ShadowSystemClock.advanceBy(Duration.ofMillis(2000))
                    deniedAt = SystemClock.uptimeMillis()
                    throw SecurityException("first acquisition")
                }
                assertEquals(100L, SystemClock.uptimeMillis() - deniedAt, "age=$age")
                platform.projection
            }
            assertSame(platform.projection, createProjectionOnWorker(grant(pending), true))
            assertEquals(callsBefore + 2, platform.projectionRequests, "age=$age")
            assertEquals(List(2) { "consent at $age" }, platform.consentMarkers.drop(callsBefore))
            access.finishProjectionCreation(pending.attempt)
        }
    }

    @Test
    @Config(sdk = [33])
    fun legacyAcquisitionDoesNotRetryWithoutOptInOrAfterTheWindow(): Unit = with(fixture) {
        access.onHostResumed(host)
        for (retry in listOf(false, true)) {
            val pending = request()
            submitAndDeliverOkResult()
            if (retry) ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1501))
            val uptime = SystemClock.uptimeMillis()
            val before = platform.projectionRequests
            val failure = SecurityException("no retry")
            platform.acquire = { throw failure }
            assertSame(failure, assertFailsWith<SecurityException> {
                createProjectionOnWorker(grant(pending), retryAfterRecentForegroundPreparation = retry)
            })
            assertEquals(before + 1, platform.projectionRequests)
            assertEquals(uptime, SystemClock.uptimeMillis())
            access.finishProjectionCreation(pending.attempt)
        }
    }

    @Test
    @Config(sdk = [34])
    fun modernOptedInAcquisitionDoesNotRetryInsideLegacyWindow(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        submitAndDeliverOkResult()
        val before = SystemClock.uptimeMillis()
        val denied = SecurityException("modern")
        platform.acquire = { throw denied }
        assertSame(denied, assertFailsWith<SecurityException> { createProjectionOnWorker(grant(pending), true) })
        assertEquals(before, SystemClock.uptimeMillis())
        assertEquals(1, platform.projectionRequests)
        access.finishProjectionCreation(pending.attempt)
    }

    @Test
    @Config(sdk = [33])
    fun cancellingAttemptOnFirstLegacyFailurePreventsRetry(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        submitAndDeliverOkResult()
        val before = SystemClock.uptimeMillis()
        platform.acquire = {
            pending.job.cancel()
            throw SecurityException("cancel")
        }
        assertFailsWith<CancellationException> { createProjectionOnWorker(grant(pending), true) }
        assertEquals(1, platform.projectionRequests)
        assertEquals(before, SystemClock.uptimeMillis())
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(pending.attempt)
    }

    @Test
    @Config(sdk = [33], shadows = [RetryClockShadow::class])
    fun legacyRetryFailurePropagatesAfterTwoCallsAndRetainsGuard(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        submitAndDeliverOkResult("retry consent")
        val grant = grant(pending)
        val first = SecurityException("first acquisition")
        val second = SecurityException("retry acquisition")
        platform.acquire = { throw if (platform.projectionRequests == 1) first else second }
        val sleepEntered = CountDownLatch(1)
        val releaseSleep = CountDownLatch(1)
        val before = SystemClock.uptimeMillis()
        try {
            val result = submitProjection {
                RetryClockShadow.beforeSleep.set {
                    sleepEntered.countDown()
                    check(releaseSleep.await(5, TimeUnit.SECONDS)) { "Retry sleep was not released" }
                }
                try {
                    access.createProjection(grant, retryAfterRecentForegroundPreparation = true)
                } finally {
                    RetryClockShadow.beforeSleep.remove()
                }
            }
            assertTrue(sleepEntered.await(5, TimeUnit.SECONDS), "Acquisition did not enter the retry delay")
            assertEquals(1, platform.projectionRequests)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)

            releaseSleep.countDown()
            assertSame(second, assertFailsWith<SecurityException> { awaitProjection(result) })
            assertEquals(2, platform.projectionRequests)
            assertEquals(listOf("retry consent", "retry consent"), platform.consentMarkers)
            assertEquals(100L, SystemClock.uptimeMillis() - before)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            requestGrantedAttempt()
        } finally {
            releaseSleep.countDown()
        }
    }

    @Test
    fun pendingConsentRejectsAcquisitionWithoutConsumingTheOutstandingGrant(): Unit = with(fixture) {
        access.onHostResumed(host)
        val granted = request()
        submitAndDeliverOkResult()
        val originalGrant = grant(granted)
        val pending = request()
        val pendingKey = key()
        assertProjectionRejected(originalGrant)
        assertEquals(0, platform.projectionRequests)
        assertEquals(pendingKey, key())
        assertTrue(access.canSubmit(pendingKey, host))
        assertFalse(pending.result.isCompleted)
        pending.job.cancel()
        scheduler.runCurrent()
        assertSame(platform.projection, createProjectionOnWorker(originalGrant))
        access.finishProjectionCreation(granted.attempt)
    }

    @Test
    fun freshForegroundPreparationBlocksConsentAndAcquisitionWithoutConsumingTheOlderGrant(): Unit = with(fixture) {
        access.onHostResumed(host)
        val older = request()
        submitAndDeliverOkResult("older")
        val olderGrant = grant(older)
        val preparing = request {
            assertNull(access.currentRequest.value)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            assertProjectionRejected(olderGrant)
            assertEquals(0, platform.projectionRequests)
            true
        }

        submitAndDeliverOkResult("fresh")
        grant(preparing)
        assertSame(platform.projection, createProjectionOnWorker(olderGrant))
        access.finishProjectionCreation(older.attempt)
        assertEquals(listOf("older"), platform.consentMarkers)
    }

    @Test
    @Config(sdk = [33])
    fun retryIsOptInAndOnlyHandlesSecurityFailures(): Unit = with(fixture) {
        access.onHostResumed(host)
        val defaultAttempt = requestGrantedAttempt("default")
        val failure = SecurityException("default flag")
        val before = SystemClock.uptimeMillis()
        platform.acquire = { throw failure }
        val result = submitProjection { access.createProjection(grant(defaultAttempt)) }
        assertSame(failure, assertFailsWith<SecurityException> { awaitProjection(result) })
        access.finishProjectionCreation(defaultAttempt.attempt)

        val optedInAttempt = requestGrantedAttempt("opted in")
        val other = IllegalArgumentException("platform error")
        platform.acquire = { throw other }
        assertSame(other, assertFailsWith<IllegalArgumentException> { createProjectionOnWorker(grant(optedInAttempt), true) })
        assertEquals(listOf("default", "opted in"), platform.consentMarkers)
        assertEquals(before, SystemClock.uptimeMillis())
        access.finishProjectionCreation(optedInAttempt.attempt)
    }

    @Test
    @Config(sdk = [33], shadows = [RetryClockShadow::class])
    fun cancelledAttemptDuringRetrySkipsSecondCall(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = requestGrantedAttempt()
        val before = SystemClock.uptimeMillis()
        platform.acquire = { throw SecurityException("first acquisition") }
        val result = submitProjection {
            RetryClockShadow.beforeSleep.set {
                pending.job.cancel()
                access.finishProjectionCreation(pending.attempt)
            }
            try {
                access.createProjection(grant(pending), retryAfterRecentForegroundPreparation = true)
            } finally {
                RetryClockShadow.beforeSleep.remove()
            }
        }
        assertFailsWith<CancellationException> { awaitProjection(result) }
        assertEquals(100L, SystemClock.uptimeMillis() - before)
        assertEquals(1, platform.projectionRequests)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(pending.attempt)
        requestGrantedAttempt()
    }

    @Implements(value = SystemClock::class, isInAndroidSdk = false)
    class RetryClockShadow : ShadowPausedSystemClock() {
        companion object {
            val beforeSleep = ThreadLocal<() -> Unit>()

            @JvmStatic
            @Implementation(methodName = "sleep")
            fun pauseBeforeAdvancing(millis: Long) {
                beforeSleep.get()?.invoke()
                advanceBy(Duration.ofMillis(millis))
            }
        }
    }
}
