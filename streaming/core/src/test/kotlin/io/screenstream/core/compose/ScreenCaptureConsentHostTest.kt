package io.screenstream.core.compose

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.R
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ConsentRequestObserver
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccessImpl
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.settings.CoreSettingsTestContext
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.readCoreSettings
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ScreenCaptureConsentHostTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val application: Application get() = RuntimeEnvironment.getApplication()
    private val mounted = mutableStateOf(true)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val attempts = mutableListOf<CompletableJob>()
    private lateinit var access: ScreenCaptureAccessImpl
    private lateinit var settings: StreamingSettingsStore
    private lateinit var settingsContext: CoreSettingsTestContext
    private var scenario: ActivityScenario<CoreComposeTestActivity>? = null
    private val continueText: String get() = application.getString(R.string.core_continue)
    private val educationTitle: String get() = application.getString(R.string.core_screen_capture_permission_required_title)

    @Before
    fun setUp() {
        access = ScreenCaptureAccessImpl(application, object : ConsentRequestObserver {
            override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) = Unit
            override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) = Unit
        })
    }

    @After
    fun tearDown() {
        attempts.forEach { it.cancel() }
        scope.cancel()
        scenario?.close()
        CoreComposeTestActivity.content = null
    }

    // Cases: CORE-UI-01
    @Test
    fun educationCancelDoesNotLaunchPrepareOrSave() {
        val registry = RecordingConsentRegistry()
        createSettings()
        launchHost(registry)
        val pending = request()
        awaitEducation()
        compose.onNodeWithText(application.getString(android.R.string.cancel)).performClick()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEducationUnchanged(registry, pending)
    }

    // Cases: CORE-UI-01
    @Test
    fun backDismissalDoesNotLaunchPrepareOrSave() {
        val registry = RecordingConsentRegistry()
        createSettings()
        launchHost(registry)
        val pending = request()
        awaitEducation()
        Espresso.pressBack()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEducationUnchanged(registry, pending)
    }

    // Cases: CORE-UI-02, CORE-UI-03
    @Test
    fun educationAcceptanceLaunchesOnceAndIsSavedDespiteAndroidDenial() {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launches.size)
        compose.onNodeWithText(continueText).assertDoesNotExist()
        compose.runOnIdle { registry.reply(0, Activity.RESULT_CANCELED) }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
        assertEquals(0, pending.preparations.get())
        settingsScheduler.runCurrent()
        assertTrue(awaitSettingsWrite { settingsScheduler.runCurrent() }.isSuccess)
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })

        val next = request()
        awaitSubmission(next) { settingsScheduler.runCurrent() }
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(2, registry.launches.size)
        compose.runOnIdle { registry.reply(1, Activity.RESULT_CANCELED) }
        assertReason(next, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-UI-03
    @Test
    fun savedEducationSkipsDialogAndSuccessfulResultPreparesOnce() {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = true)
        launchHost(registry)
        val pending = submittedRequest()
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(1, registry.launches.size)
        compose.runOnIdle { registry.reply(0, Activity.RESULT_OK, Intent("consent")) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(pending))
        assertEquals(1, pending.preparations.get())
        compose.runOnIdle { registry.reply(0, Activity.RESULT_OK, Intent("duplicate")) }
        assertEquals(1, pending.preparations.get())
    }

    // Cases: CORE-UI-04
    @Test
    fun educationWriteFailureStillLaunchesAndEducationReturnsForLaterRequest() {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        val preferences = settingsContext.preferencesDataStoreFile("streaming_settings")
        val saved = preferences.readBytes()
        val blockedTemporaryFile = File(preferences.path + ".tmp").apply { check(mkdir()) }
        launchHost(registry)
        val first = request()
        awaitEducation { settingsScheduler.runCurrent() }
        assertTrue(blockedTemporaryFile.isDirectory)
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launches.size)
        // DataStore deletes its empty scratch directory after opening it for writing fails.
        compose.waitUntil("the failed write removes the scratch directory", 5_000) {
            settingsScheduler.runCurrent()
            !blockedTemporaryFile.exists()
        }
        assertTrue(awaitSettingsWrite { settingsScheduler.runCurrent() }.isSuccess)
        assertContentEquals(saved, preferences.readBytes())
        compose.runOnIdle { registry.reply(0, Activity.RESULT_CANCELED) }
        assertReason(first, ScreenCaptureAccess.NoGrantReason.Declined)

        val later = request()
        awaitEducation { settingsScheduler.runCurrent() }
        assertEquals(1, registry.launches.size)
        compose.onNodeWithText(application.getString(android.R.string.cancel)).performClick()
        assertReason(later, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEquals(0, first.preparations.get())
        assertEquals(0, later.preparations.get())
    }

    // Cases: CORE-UI-02
    @Test
    fun admittedEducationSaveContinuesAfterHostDisposal() {
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        val registry = RecordingConsentRegistry()
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launches.size)
        assertFalse(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()

        // Enqueue the admitted save before starting the no-op edit that joins it.
        compose.runOnIdle { settingsScheduler.runCurrent() }
        assertTrue(awaitSettingsWrite { settingsScheduler.runCurrent() }.isSuccess)
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        assertEquals(1, registry.launches.size)
        assertEquals(0, pending.preparations.get())
    }

    // Cases: CORE-UI-05
    @Test
    fun removedHostCannotLaunchAfterSettingsReadIsReleased() {
        val scheduler = TestCoroutineScheduler()
        createSettings(educationCompleted = true, dispatcher = StandardTestDispatcher(scheduler))
        val registry = RecordingConsentRegistry()
        launchHost(registry)
        val pending = request()
        assertFalse(pending.result.isCompleted)
        compose.runOnIdle { mounted.value = false }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        scheduler.runCurrent()
        compose.waitForIdle()
        assertEquals(0, registry.launches.size)
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(0, pending.preparations.get())
    }

    // Cases: CORE-UI-14
    @Test
    fun educationReadFailureSettlesTheMatchingRequestAndAllowsRetry() {
        val registry = RecordingConsentRegistry()
        val failure = IllegalStateException("supplied settings read failure")
        createSettings(educationCompleted = true)
        settingsContext.filesDirFailure = { failure }
        launchHost(registry)
        val failed = request()
        compose.waitUntil(5_000) { failed.result.isCompleted }
        val error = assertIs<IllegalStateException>(runBlocking { failed.result.await().exceptionOrNull() })
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        assertNull(access.currentRequest.value)
        assertTrue(registry.launches.isEmpty())
        assertEquals(0, failed.preparations.get())
        compose.onNodeWithText(educationTitle).assertDoesNotExist()

        settingsContext.filesDirFailure = null
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        val retry = submittedRequest()
        assertEquals(1, registry.launches.size)
        compose.runOnIdle { registry.reply(0, Activity.RESULT_CANCELED) }
        assertReason(retry, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-UI-14
    @Test
    fun failedReadFromACancelledRequestLeavesItsSuccessorIntact() {
        val registry = RecordingConsentRegistry()
        val readEntered = AtomicBoolean(false)
        val finishRead = CountDownLatch(1)
        createSettings(educationCompleted = true)
        settingsContext.filesDirFailure = {
            readEntered.set(true)
            check(finishRead.await(5, TimeUnit.SECONDS)) { "Timed out waiting to finish the supplied read" }
            IllegalStateException("supplied settings read failure")
        }
        launchHost(registry)
        val old = request()
        try {
            compose.waitUntil(5_000) { readEntered.get() }
            compose.runOnIdle { old.job.cancel() }
            compose.waitUntil(5_000) { old.result.isCancelled }
            assertNull(access.currentRequest.value)
            assertTrue(registry.launches.isEmpty())

            settingsContext.filesDirFailure = null
            val successor = request()
            assertFalse(successor.result.isCompleted)
            finishRead.countDown()
            awaitSubmission(successor)
            assertEquals(1, registry.launches.size)
            compose.onNodeWithText(educationTitle).assertDoesNotExist()
            compose.runOnIdle { registry.reply(0, Activity.RESULT_CANCELED) }
            assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
            assertEquals(0, old.preparations.get())
        } finally {
            finishRead.countDown()
        }
    }

    // Cases: CORE-UI-06
    @Test
    fun actualActivityPauseClosesUnsubmittedRequestAndResumeAdmitsAnother() {
        val registry = RecordingConsentRegistry()
        createSettings()
        launchHost(registry)
        val first = request()
        awaitEducation()
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        assertReason(first, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(0, registry.launches.size)

        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        val resumed = request()
        awaitEducation()
        compose.onNodeWithText(application.getString(android.R.string.cancel)).performClick()
        assertReason(resumed, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
    }

    // Cases: CORE-UI-06
    @Test
    fun disposingHostRemovesEligibilityAndRemountAdmitsAnotherRequest() {
        val registry = RecordingConsentRegistry()
        createSettings()
        launchHost(registry)
        val original = request()
        awaitEducation()
        compose.runOnIdle { mounted.value = false }
        assertReason(original, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        compose.runOnIdle { mounted.value = true }
        val replacement = request()
        awaitEducation()
        compose.onNodeWithText(application.getString(android.R.string.cancel)).performClick()
        assertReason(replacement, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEquals(0, registry.launches.size)
    }

    // Cases: CORE-UI-07, CORE-UI-08
    @Test
    fun submittedRequestSurvivesActualRecreationAndRestoredRegistryDeliversOnce() {
        val settingsDispatches = AtomicInteger()
        val settingsDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                settingsDispatches.incrementAndGet()
                Dispatchers.IO.dispatch(context, block)
            }
        }
        createSettings(educationCompleted = true, dispatcher = settingsDispatcher)
        launchHost()
        val original = submittedRequest()
        val dispatchesAfterSubmission = settingsDispatches.get()
        var originalActivity: CoreComposeTestActivity? = null
        var requestCode = 0
        val requestKey = checkNotNull(access.currentRequest.value).key
        checkNotNull(scenario).onActivity { activity ->
            originalActivity = activity
            requestCode = checkNotNull(shadowOf(activity).nextStartedActivityForResult).requestCode
            assertNull(shadowOf(activity).nextStartedActivityForResult)
        }
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.waitForIdle()
        assertFalse(original.result.isCompleted)
        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        checkNotNull(scenario).recreate()
        compose.waitForIdle()
        assertEquals(dispatchesAfterSubmission, settingsDispatches.get())
        val restoredRequest = checkNotNull(access.currentRequest.value)
        assertEquals(requestKey, restoredRequest.key)
        assertTrue(restoredRequest.submitted)
        assertFalse(original.result.isCompleted)
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        compose.waitForIdle()
        checkNotNull(scenario).onActivity { recreated ->
            assertNotSame(originalActivity, recreated)
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            assertTrue(recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("consent")))
        }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(original))
        assertEquals(1, original.preparations.get())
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
        assertEquals(0, newer.preparations.get())
        assertEquals(1, original.preparations.get())
        checkNotNull(scenario).onActivity { recreated ->
            assertTrue(recreated.activityResultRegistry.dispatchResult(newerRequestCode, Activity.RESULT_CANCELED, null))
        }
        assertReason(newer, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-UI-07
    @Test
    fun recreatedRegistryKeepsSuccessUntilHostRegisters() {
        createSettings(educationCompleted = true)
        var originalActivity: CoreComposeTestActivity? = null
        val mountRecreatedHost = mutableStateOf(false)
        launchHost { activity ->
            originalActivity == null || activity === originalActivity || mountRecreatedHost.value
        }
        val pending = submittedRequest()
        val requestKey = checkNotNull(access.currentRequest.value).key
        val activityScenario = checkNotNull(scenario)
        var requestCode = 0
        activityScenario.onActivity { activity ->
            originalActivity = activity
            requestCode = checkNotNull(shadowOf(activity).nextStartedActivityForResult).requestCode
            assertNull(shadowOf(activity).nextStartedActivityForResult)
        }

        activityScenario.recreate()
        compose.waitForIdle()
        activityScenario.onActivity { recreated ->
            assertNotSame(originalActivity, recreated)
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            assertTrue(recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("consent")))
        }
        compose.waitForIdle()
        val restoredRequest = checkNotNull(access.currentRequest.value)
        assertEquals(requestKey, restoredRequest.key)
        assertTrue(restoredRequest.submitted)
        assertFalse(pending.result.isCompleted)
        assertEquals(0, pending.preparations.get())

        compose.runOnIdle { mountRecreatedHost.value = true }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(pending))
        assertEquals(1, pending.preparations.get())
        assertNull(access.currentRequest.value)
        activityScenario.onActivity { recreated ->
            assertNull(shadowOf(recreated).nextStartedActivityForResult)
            recreated.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent("duplicate"))
        }
        compose.waitForIdle()
        assertNull(access.currentRequest.value)
        assertEquals(1, pending.preparations.get())
    }

    // Cases: CORE-UI-07
    @Test
    fun recreatedActivityCanDeliverOriginalDenialWithoutForegroundPreparation() {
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
            it.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
        }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
        assertEquals(0, pending.preparations.get())
    }

    // Cases: CORE-UI-08
    @Test
    fun finishingSubmittingActivitySettlesSubmittedRequest() {
        assertFinishingActivitySettles(recreate = false)
    }

    // Cases: CORE-UI-08
    @Test
    fun finishingRecreatedSubmittingActivitySettlesRestoredRequest() {
        assertFinishingActivitySettles(recreate = true)
    }

    // Cases: CORE-UI-09
    @Test
    fun differentRegistryDisablesFinishingHookAndAttemptCancellationClearsRequest() {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = true)
        launchHost(registry)
        val pending = submittedRequest()
        assertEquals(1, registry.launches.size)
        checkNotNull(scenario).onActivity { it.finish(); assertTrue(it.isFinishing) }
        checkNotNull(scenario).moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertEquals(Lifecycle.State.DESTROYED, checkNotNull(scenario).state)
        assertFalse(pending.result.isCompleted)
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        compose.runOnIdle { pending.job.cancel() }
        compose.waitForIdle()
        assertTrue(pending.result.isCancelled)
        assertNull(access.currentRequest.value)
        // The launcher callback was disposed. CORE-CAP-06 exercises stale keys at the coordinator.
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_OK, Intent("late"))) }
        assertEquals(0, pending.preparations.get())
    }

    // Cases: CORE-UI-10
    @Test
    fun launcherFailureKeepsOriginalCauseAndLaterRequestCanSucceed() {
        val failure = IllegalStateException("Fixture launch failure")
        val registry = RecordingConsentRegistry().apply { launchAction = { throw failure } }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val failed = request()
        compose.waitUntil(5_000) { failed.result.isCompleted }
        val thrown = runBlocking { failed.result.await() }.exceptionOrNull()
        val chain = generateSequence(thrown) { it.cause }.toList()
        assertTrue(chain.any { it is ConsentLaunchException }, "Expected ConsentLaunchException, got $chain")
        assertTrue(
            chain.any { it === failure },
            "Original launch failure missing: $chain"
        )
        assertNull(access.currentRequest.value)
        assertEquals(0, failed.preparations.get())
        compose.runOnIdle { registry.launchAction = null }
        val later = submittedRequest()
        compose.runOnIdle { registry.reply(1, Activity.RESULT_OK, Intent("consent")) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(later))
        assertEquals(1, later.preparations.get())
    }

    // Cases: CORE-UI-10
    @Test
    fun synchronousLauncherFailureAfterCancellationKeepsCancellationAndAllowsSuccessor() {
        val attemptJob = SupervisorJob(scope.coroutineContext[Job])
        val registry = RecordingConsentRegistry().apply {
            launchAction = {
                attemptJob.cancel()
                assertNull(access.currentRequest.value)
                throw IllegalStateException("Fixture launch failure after cancellation")
            }
        }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val cancelled = request(attemptJob)
        awaitSubmission(cancelled)
        assertEquals(1, registry.launches.size)
        assertTrue(cancelled.result.isCancelled)
        assertEquals(0, cancelled.preparations.get())

        compose.runOnIdle { registry.launchAction = null }
        val successor = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(successor))
        assertEquals(1, successor.preparations.get())
    }

    // Cases: CORE-UI-10
    @Test
    fun synchronousLauncherFailureAfterResultKeepsResultAndAllowsSuccessor() {
        val registry = RecordingConsentRegistry().apply {
            launchAction = {
                assertTrue(reply(0, Activity.RESULT_OK, Intent("first consent")))
                assertNull(access.currentRequest.value)
                throw IllegalStateException("Fixture launch failure after result")
            }
        }
        createSettings(educationCompleted = true)
        launchHost(registry)
        val first = request()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(first))
        assertEquals(1, registry.launches.size)
        assertEquals(1, first.preparations.get())

        compose.runOnIdle { registry.launchAction = null }
        val successor = submittedRequest()
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_OK, Intent("second consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(outcome(successor))
        assertEquals(1, successor.preparations.get())
    }

    private fun createSettings(
        educationCompleted: Boolean = false,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        settingsContext = CoreSettingsTestContext(application, temporaryFolder.newFolder())
        runBlocking { seedCoreSettings(settingsContext, """{"screenCaptureEducationCompleted":$educationCompleted}""") }
        settings = StreamingSettingsStore(settingsContext, dispatcher)
    }

    private fun launchHost(registry: RecordingConsentRegistry? = null, shouldMount: (Activity?) -> Boolean = { true }) {
        loadKoinModules(module {
            single { access }
            single { settings }
        })
        scenario = launchCoreComposeHost {
            if (mounted.value && shouldMount(LocalActivity.current)) {
                if (registry == null) ScreenCaptureConsentHost()
                else CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) { ScreenCaptureConsentHost() }
            }
        }
        compose.waitForIdle()
    }

    private data class PendingAttempt(
        val job: CompletableJob,
        val result: Deferred<Result<ScreenCaptureAccess.ConsentResult>>,
        val preparations: AtomicInteger,
    )

    private fun request(job: CompletableJob = SupervisorJob(scope.coroutineContext[Job])): PendingAttempt {
        attempts.add(job)
        val preparations = AtomicInteger()
        val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("compose-test")))
        val result = compose.runOnIdle {
            CoroutineScope(job + Dispatchers.Main.immediate).async {
                runCatching {
                    access.requestConsent(attempt, job) {
                        preparations.incrementAndGet()
                        true
                    }
                }
            }
        }
        compose.waitForIdle()
        return PendingAttempt(job, result, preparations)
    }

    private fun submittedRequest(): PendingAttempt = request().also { awaitSubmission(it) }

    private fun awaitSubmission(pending: PendingAttempt, pumpSettings: () -> Unit = {}) {
        compose.waitUntil("consent request submits or settles", 5_000) {
            pumpSettings()
            access.currentRequest.value?.submitted == true || pending.result.isCompleted
        }
        compose.waitForIdle()
    }

    private fun awaitEducation(pumpSettings: () -> Unit = {}) {
        compose.waitUntil("capture education appears", 5_000) {
            pumpSettings()
            compose.onAllNodesWithText(educationTitle).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun outcome(pending: PendingAttempt): ScreenCaptureAccess.ConsentResult {
        compose.waitForIdle()
        compose.waitUntil(5_000) { pending.result.isCompleted }
        return runBlocking { pending.result.await().getOrThrow() }
    }

    private fun assertReason(pending: PendingAttempt, reason: ScreenCaptureAccess.NoGrantReason) {
        assertEquals(ScreenCaptureAccess.ConsentResult.NotGranted(reason), outcome(pending))
        assertTrue(pending.job.isActive)
        assertNull(access.currentRequest.value)
    }

    private fun assertEducationUnchanged(registry: RecordingConsentRegistry, pending: PendingAttempt) {
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(0, registry.launches.size)
        assertEquals(0, pending.preparations.get())
        assertTrue(awaitSettingsWrite().isSuccess)
        assertFalse(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
    }

    /** Join earlier admitted DataStore edits without blocking the Compose dispatcher. */
    private fun awaitSettingsWrite(pump: () -> Unit = {}): Result<Unit> {
        val write = scope.async(Dispatchers.Default) { runCatching { settings.updateData { this } } }
        compose.waitUntil(5_000) { pump(); write.isCompleted }
        return runBlocking { write.await() }
    }

    private fun assertFinishingActivitySettles(recreate: Boolean) {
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
        checkNotNull(scenario).onActivity { it.finish(); assertTrue(it.isFinishing) }
        checkNotNull(scenario).moveToState(Lifecycle.State.DESTROYED)
        compose.waitForIdle()
        assertEquals(Lifecycle.State.DESTROYED, checkNotNull(scenario).state)
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(0, pending.preparations.get())
    }

    private class RecordingConsentRegistry : ActivityResultRegistry(), ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = this
        val launches = mutableListOf<Int>()
        var launchAction: (() -> Unit)? = null

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            launches.add(requestCode)
            launchAction?.invoke()
        }

        fun reply(index: Int, resultCode: Int, data: Intent? = null): Boolean =
            dispatchResult(launches[index], resultCode, data)
    }
}
