package io.screenstream.core.compose

import android.app.Activity
import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ProjectionManagerShadow
import io.screenstream.core.capture.ScreenCaptureAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ScreenCaptureConsentLauncherTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    private val fixture = ConsentHostFixture()

    @get:Rule
    val compose = fixture.compose

    @get:Rule
    val temporaryFolder = fixture.temporaryFolder

    @After
    fun tearDown() = fixture.close()

    @Test
    @Config(shadows = [ProjectionManagerShadow::class])
    fun submittedRequestSurvivesActualRecreationAndRestoredRegistryDeliversOnce(): Unit = with(fixture) {
        val settingsDispatcher = CountingSettingsDispatcher()
        createSettings(educationCompleted = true, dispatcher = settingsDispatcher)
        launchHost()
        val original = submittedRequest()
        val dispatchesAfterSubmission = settingsDispatcher.count
        var originalActivity: WeakReference<Activity>? = null
        var requestCode = 0
        val requestKey = checkNotNull(access.currentRequest.value).key
        checkNotNull(scenario).onActivity { activity ->
            originalActivity = WeakReference(activity)
            val launch = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals("test.screen.capture", launch.intent.action)
            requestCode = launch.requestCode
            assertNull(shadowOf(activity).nextStartedActivityForResult)
        }
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.waitForIdle()
        assertFalse(original.result.isCompleted)
        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        checkNotNull(scenario).recreate()
        compose.waitForIdle()
        assertEquals(dispatchesAfterSubmission, settingsDispatcher.count)
        val restoredRequest = checkNotNull(access.currentRequest.value)
        assertEquals(requestKey, restoredRequest.key)
        assertTrue(restoredRequest.submitted)
        assertEquals(listOf(original.attempt to false), submissions)
        assertFalse(original.result.isCompleted)
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.waitForIdle()
        checkNotNull(scenario).onActivity { recreated ->
            assertFalse(checkNotNull(originalActivity).refersTo(recreated))
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            assertTrue(recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("consent")))
        }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(original))
        assertEquals(1, original.preparationCount.get())
        assertEquals(Lifecycle.State.STARTED, checkNotNull(scenario).state)
        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()

        val newer = submittedRequest()
        var newerRequestCode = 0
        checkNotNull(scenario).onActivity { recreated ->
            newerRequestCode = checkNotNull(shadowOf(recreated).nextStartedActivityForResult).requestCode
            recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("stale"))
        }
        compose.waitForIdle()
        assertFalse(newer.result.isCompleted)
        assertEquals(0, newer.preparationCount.get())
        assertEquals(1, original.preparationCount.get())
        checkNotNull(scenario).onActivity { recreated ->
            assertTrue(recreated.activityResultRegistry.dispatchResult(newerRequestCode, Activity.RESULT_CANCELED, null))
        }
        assertReason(newer, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun recreatedRegistryKeepsSuccessUntilHostRegisters(): Unit = with(fixture) {
        createSettings(educationCompleted = true)
        var originalActivity: WeakReference<Activity>? = null
        val mountRecreatedHost = mutableStateOf(false)
        launchHost { activity ->
            (originalActivity?.refersTo(checkNotNull(activity)) ?: true) || mountRecreatedHost.value
        }
        val pending = submittedRequest()
        val requestKey = checkNotNull(access.currentRequest.value).key
        val activityScenario = checkNotNull(scenario)
        var requestCode = 0
        activityScenario.onActivity { activity ->
            originalActivity = WeakReference(activity)
            requestCode = checkNotNull(shadowOf(activity).nextStartedActivityForResult).requestCode
            assertNull(shadowOf(activity).nextStartedActivityForResult)
        }

        activityScenario.recreate()
        compose.waitForIdle()
        activityScenario.onActivity { recreated ->
            assertFalse(checkNotNull(originalActivity).refersTo(recreated))
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            assertTrue(recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("consent")))
        }
        compose.waitForIdle()
        val restoredRequest = checkNotNull(access.currentRequest.value)
        assertEquals(requestKey, restoredRequest.key)
        assertTrue(restoredRequest.submitted)
        assertFalse(pending.result.isCompleted)
        assertEquals(0, pending.preparationCount.get())

        compose.runOnIdle { mountRecreatedHost.value = true }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(pending))
        assertEquals(1, pending.preparationCount.get())
        assertNull(access.currentRequest.value)
        activityScenario.onActivity { recreated ->
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("duplicate"))
        }
        compose.waitForIdle()
        assertNull(access.currentRequest.value)
        assertEquals(1, pending.preparationCount.get())
    }

    @Test
    fun recreatedActivityCanDeliverOriginalDenialWithoutForegroundPreparation(): Unit = with(fixture) {
        createSettings(educationCompleted = true)
        launchHost()
        val pending = submittedRequest()
        var requestCode = 0
        checkNotNull(scenario).onActivity { requestCode = checkNotNull(shadowOf(it).nextStartedActivityForResult).requestCode }
        checkNotNull(scenario).recreate()
        compose.waitForIdle()
        assertFalse(pending.result.isCompleted)
        checkNotNull(scenario).onActivity {
            assertNull(shadowOf(it).nextStartedActivityForResult)
            assertTrue(it.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_CANCELED, null))
        }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun finishingSubmittingActivityReportsHostUnavailable(): Unit = with(fixture) {
        assertFinishingOwnerReportsHostUnavailable(recreate = false)
    }

    @Test
    fun finishingRecreatedLaunchOwnerReportsHostUnavailable(): Unit = with(fixture) {
        assertFinishingOwnerReportsHostUnavailable(recreate = true)
    }

    @Test
    fun differentRegistryDisablesFinishingHookAndAttemptCancellationClearsRequest(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = true)
        launchHost(registry)
        val pending = submittedRequest()
        assertEquals(1, registry.launchRequestCodes.size)
        checkNotNull(scenario).onActivity {
            it.finish()
            assertTrue(it.isFinishing)
        }
        checkNotNull(scenario).moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertEquals(Lifecycle.State.DESTROYED, checkNotNull(scenario).state)
        assertFalse(pending.result.isCompleted)
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        compose.runOnIdle { pending.job.cancel() }
        compose.waitForIdle()
        assertCancelled(pending)
        assertNull(access.currentRequest.value)
        // The launcher callback was disposed. ConsentRequestTest checks stale keys directly at the coordinator.
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_OK, Intent("late"))) }
        assertEquals(0, pending.preparationCount.get())
    }

    @Test
    fun launcherFailureKeepsOriginalCauseAndLaterRequestCanSucceed(): Unit = with(fixture) {
        val failure = IllegalStateException("Fixture launch failure")
        val registry = RecordingConsentRegistry().apply { launchAction = { throw failure } }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val failed = request()
        val thrown = assertFailsWith<ConsentLaunchException> { awaitOutcome(failed) }
        assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it === failure }, "Original launch failure missing")
        assertNull(access.currentRequest.value)
        assertEquals(0, failed.preparationCount.get())
        compose.runOnIdle { registry.launchAction = null }
        val later = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(later))
        assertEquals(1, later.preparationCount.get())
    }

    @Test
    fun synchronousLauncherFailureAfterCancellationKeepsCancellationAndAllowsSuccessor(): Unit = with(fixture) {
        val attemptJob = SupervisorJob(scope.coroutineContext[Job])
        var requestClearedOnCancellation = false
        val registry = RecordingConsentRegistry().apply {
            launchAction = {
                attemptJob.cancel()
                requestClearedOnCancellation = access.currentRequest.value == null
                throw IllegalStateException("Fixture launch failure after cancellation")
            }
        }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val cancelled = request(attemptJob)
        assertCancelled(cancelled)
        assertTrue(requestClearedOnCancellation)
        assertEquals(1, registry.launchRequestCodes.size)
        assertEquals(0, cancelled.preparationCount.get())

        compose.runOnIdle { registry.launchAction = null }
        val successor = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(successor))
        assertEquals(1, successor.preparationCount.get())
    }

    @Test
    fun synchronousLauncherFailureAfterResultKeepsResultAndAllowsSuccessor(): Unit = with(fixture) {
        var replyAccepted = false
        var requestClearedOnReply = false
        val registry = RecordingConsentRegistry().apply {
            launchAction = {
                replyAccepted = reply(0, Activity.RESULT_OK, Intent("first consent"))
                requestClearedOnReply = access.currentRequest.value == null
                throw IllegalStateException("Fixture launch failure after result")
            }
        }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val first = request()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(first))
        assertTrue(replyAccepted)
        assertTrue(requestClearedOnReply)
        assertEquals(1, registry.launchRequestCodes.size)
        assertEquals(1, first.preparationCount.get())

        compose.runOnIdle { registry.launchAction = null }
        val successor = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("second consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(successor))
        assertEquals(1, successor.preparationCount.get())
    }

    @Test
    fun lateSuccessForCancelledAttemptCannotPrepareItsSuccessor(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = true)
        launchHost(registry)
        val first = submittedRequest()
        val firstKey = checkNotNull(access.currentRequest.value).key
        // Replace the request before Compose can render the intermediate idle state.
        val next = compose.runOnIdle {
            first.job.cancel()
            val replacement = startRequestOnMain()
            assertNotEquals(firstKey, checkNotNull(access.currentRequest.value).key)
            replacement
        }
        assertCancelled(first)
        awaitSubmission(next)
        val nextKey = checkNotNull(access.currentRequest.value).key
        assertEquals(2, registry.launchRequestCodes.size)
        assertNotEquals(registry.launchRequestCodes[0], registry.launchRequestCodes[1])
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_OK, Intent("late"))) }
        compose.waitForIdle()
        assertTrue(next.result.isActive)
        val current = checkNotNull(access.currentRequest.value)
        assertEquals(nextKey, current.key)
        assertTrue(current.submitted)
        assertEquals(0, first.preparationCount.get())
        assertEquals(0, next.preparationCount.get())
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("new"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(next))
        assertEquals(1, next.preparationCount.get())
    }

    @Test
    fun finishingBeforeRestoredLauncherMountsLeavesTheRequestPending(): Unit = with(fixture) {
        createSettings(educationCompleted = true)
        var original: WeakReference<Activity>? = null
        launchHost { activity -> original?.refersTo(checkNotNull(activity)) ?: true }
        val pending = submittedRequest()
        val owner = checkNotNull(scenario)
        owner.onActivity {
            original = WeakReference(it)
            checkNotNull(shadowOf(it).nextStartedActivityForResult)
        }
        owner.recreate()
        compose.waitForIdle()
        owner.onActivity {
            assertFalse(checkNotNull(original).refersTo(it))
            assertNull(shadowOf(it).nextStartedActivityForResult)
            it.finish()
            assertTrue(it.isFinishing)
        }
        owner.moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertFalse(pending.result.isCompleted)
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        compose.runOnIdle { pending.job.cancel() }
        compose.waitForIdle()
        assertCancelled(pending)
        assertNull(access.currentRequest.value)
        assertEquals(0, pending.preparationCount.get())
    }

    @Test
    fun observingHostReadsEducationOnlyAfterRegainingSelection(): Unit = with(fixture) {
        val settingsDispatcher = CountingSettingsDispatcher()
        createSettings(educationCompleted = true, dispatcher = settingsDispatcher)
        val registry = RecordingConsentRegistry()
        launchHost(registry)
        val otherHost = Any()
        compose.runOnIdle { access.onHostResumed(otherHost) }
        val pending = request()
        assertFalse(pending.result.isCompleted)
        assertEquals(0, settingsDispatcher.count)
        assertTrue(submissions.isEmpty())
        assertTrue(registry.launchRequestCodes.isEmpty())

        compose.runOnIdle { access.onHostInactive(otherHost) }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        val successor = submittedRequest()
        assertTrue(settingsDispatcher.count > 0)
        assertEquals(1, registry.launchRequestCodes.size)
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun finishingAnObservingActivityPreservesAnotherHostsSubmittedRequest(): Unit = with(fixture) {
        createSettings(educationCompleted = true)
        launchHost()
        val otherHost = Any()
        compose.runOnIdle { access.onHostResumed(otherHost) }
        val pending = request()
        val key = checkNotNull(access.currentRequest.value).key
        compose.runOnIdle { checkNotNull(access.submit(key, otherHost, false)) }
        compose.waitForIdle()
        val owner = checkNotNull(scenario)
        owner.onActivity {
            assertNull(shadowOf(it).nextStartedActivityForResult)
            it.finish()
            assertTrue(it.isFinishing)
        }
        owner.moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertFalse(pending.result.isCompleted)
        assertEquals(key, checkNotNull(access.currentRequest.value).key)
        compose.runOnIdle {
            access.onHostInactive(otherHost)
            access.deliverActivityResult(key, ActivityResult(Activity.RESULT_OK, Intent("other")))
        }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(pending))
        assertEquals(1, pending.preparationCount.get())
    }

    @Test
    fun launcherCancellationReachesCallerAndReleasesTheRequest(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        registry.launchAction = { throw CancellationException("cancelled launcher") }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val cancelled = request()
        assertFailsWith<CancellationException> { awaitOutcome(cancelled) }
        assertEquals(1, registry.launchRequestCodes.size)
        assertEquals(0, cancelled.preparationCount.get())
        assertNull(access.currentRequest.value)
        registry.launchAction = null
        val next = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("new"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(next))
        assertEquals(1, next.preparationCount.get())
    }

    private class CountingSettingsDispatcher : CoroutineDispatcher() {
        private val dispatches = AtomicInteger()
        val count: Int get() = dispatches.get()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            Dispatchers.IO.dispatch(context, block)
        }
    }

    private fun ConsentHostFixture.assertFinishingOwnerReportsHostUnavailable(recreate: Boolean) {
        createSettings(educationCompleted = true)
        launchHost()
        val pending = submittedRequest()
        checkNotNull(scenario).onActivity { assertTrue(shadowOf(it).nextStartedActivityForResult != null) }
        if (recreate) {
            checkNotNull(scenario).recreate()
            compose.waitForIdle()
            assertFalse(pending.result.isCompleted)
            checkNotNull(scenario).onActivity { assertNull(shadowOf(it).nextStartedActivityForResult) }
        }
        checkNotNull(scenario).onActivity {
            it.finish()
            assertTrue(it.isFinishing)
        }
        checkNotNull(scenario).moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertEquals(Lifecycle.State.DESTROYED, checkNotNull(scenario).state)
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }
}
