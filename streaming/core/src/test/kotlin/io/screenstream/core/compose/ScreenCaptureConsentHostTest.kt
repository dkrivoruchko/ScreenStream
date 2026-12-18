package io.screenstream.core.compose

import android.app.Activity
import android.content.Intent
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.R
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.settings.readCoreSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ScreenCaptureConsentHostTest {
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
    @Config(qualifiers = "+w480dp-h280dp-land")
    fun longEducationMessageScrollsWithoutMovingTheActions(): Unit = with(fixture) {
        withLargeDialogFont {
            checkEducationDismissal {
                compose.checkDialogScroll(
                    message = application.getString(R.string.core_screen_capture_permission_education_message),
                    title = educationTitle,
                    confirm = continueText,
                    dismiss = application.getString(R.string.core_cancel),
                )
                compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick()
            }
        }
    }

    @Test
    fun educationCancelDoesNotLaunchPrepareOrSave() {
        fixture.checkEducationDismissal { compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick() }
    }

    @Test
    fun backDismissalDoesNotLaunchPrepareOrSave() {
        fixture.checkEducationDismissal { Espresso.pressBack() }
    }

    private fun ConsentHostFixture.checkEducationDismissal(dismiss: ConsentHostFixture.() -> Unit) {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        dismiss()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        settingsScheduler.runCurrent()
        assertEducationUnchanged(registry) { settingsScheduler.runCurrent() }
    }

    @Test
    fun educationAcceptanceLaunchesOnceAndIsSavedDespiteAndroidDenial(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        var submissionsAtLaunch = emptyList<Boolean>()
        registry.launchAction = { submissionsAtLaunch = submissions.map { (_, educationAccepted) -> educationAccepted } }
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launchRequestCodes.size)
        assertEquals(listOf(true), submissionsAtLaunch)
        assertEquals(listOf(pending.attempt to true), submissions)
        assertFalse(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        compose.onNodeWithText(continueText).assertDoesNotExist()
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
        settingsScheduler.runCurrent()
        awaitPendingSettingsEdits { settingsScheduler.runCurrent() }
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })

        val next = request()
        awaitSubmission(next) { settingsScheduler.runCurrent() }
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(2, registry.launchRequestCodes.size)
        assertEquals(listOf(true, false), submissionsAtLaunch)
        compose.runOnIdle { assertTrue(registry.reply(1, Activity.RESULT_CANCELED)) }
        assertReason(next, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun savedEducationSkipsDialogAndSuccessfulResultPreparesOnce(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = true)
        launchHost(registry)
        val pending = submittedRequest()
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(1, registry.launchRequestCodes.size)
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_OK, Intent("consent"))) }
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(awaitOutcome(pending))
        assertNull(access.currentRequest.value)
        assertEquals(1, pending.preparationCount.get())
    }

    @Test
    fun educationWriteFailureStillLaunchesAndEducationReturnsForLaterRequest(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        val preferences = settingsContext.preferencesDataStoreFile("streaming_settings")
        val originalBytes = preferences.readBytes()
        val blockingDirectory = File(preferences.path + ".tmp").apply { check(mkdir()) }
        launchHost(registry)
        val first = request()
        awaitEducation { settingsScheduler.runCurrent() }
        assertTrue(blockingDirectory.isDirectory)
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launchRequestCodes.size)
        // DataStore deletes its empty scratch directory after opening it for writing fails.
        compose.waitUntil("the failed write removes the scratch directory", 5_000) {
            settingsScheduler.runCurrent()
            !blockingDirectory.exists()
        }
        awaitPendingSettingsEdits { settingsScheduler.runCurrent() }
        assertContentEquals(originalBytes, preferences.readBytes())
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(first, ScreenCaptureAccess.NoGrantReason.Declined)

        val later = request()
        awaitEducation { settingsScheduler.runCurrent() }
        assertEquals(1, registry.launchRequestCodes.size)
        compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick()
        assertReason(later, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEquals(0, first.preparationCount.get())
    }

    @Test
    fun admittedEducationSaveContinuesAfterHostDisposal(): Unit = with(fixture) {
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        val registry = RecordingConsentRegistry()
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertEquals(1, registry.launchRequestCodes.size)
        assertFalse(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        compose.runOnIdle { mounted.value = false }
        compose.waitForIdle()

        // Enqueue the admitted save before starting the no-op edit that joins it.
        compose.runOnIdle { settingsScheduler.runCurrent() }
        awaitPendingSettingsEdits { settingsScheduler.runCurrent() }
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        assertEquals(1, registry.launchRequestCodes.size)
        assertEquals(0, pending.preparationCount.get())
    }

    @Test
    fun removingHostWhileSettingsReadIsQueuedPreventsLaunch(): Unit = with(fixture) {
        val scheduler = TestCoroutineScheduler()
        val queued = AtomicBoolean()
        val dispatcher = StandardTestDispatcher(scheduler)
        createSettings(educationCompleted = true, dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatcher.dispatch(context, block)
                queued.set(true)
            }
        })
        val registry = RecordingConsentRegistry()
        launchHost(registry)
        val pending = request()
        compose.waitUntil("settings read queued", 5_000) { queued.get() }
        assertTrue(submissions.isEmpty())
        assertFalse(pending.result.isCompleted)
        compose.runOnIdle { mounted.value = false }
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        scheduler.runCurrent()
        compose.waitForIdle()
        assertEquals(0, registry.launchRequestCodes.size)
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(0, pending.preparationCount.get())

        compose.runOnIdle { mounted.value = true }
        val successor = request()
        awaitSubmission(successor) { scheduler.runCurrent() }
        assertEquals(1, registry.launchRequestCodes.size)
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun educationReadFailureSettlesTheMatchingRequestAndAllowsRetry(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        val failure = IllegalStateException("supplied settings read failure")
        createSettings(educationCompleted = true)
        settingsContext.filesDirFailure = { failure }
        launchHost(registry)
        val failed = request()
        compose.waitUntil("consent request to fail after the settings read", 5_000) { failed.result.isCompleted }
        val error = assertIs<IllegalStateException>(runBlocking { failed.result.await().exceptionOrNull() })
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it === failure })
        assertNull(access.currentRequest.value)
        assertTrue(registry.launchRequestCodes.isEmpty())
        assertTrue(submissions.isEmpty())
        assertEquals(0, failed.preparationCount.get())
        compose.onNodeWithText(educationTitle).assertDoesNotExist()

        settingsContext.filesDirFailure = null
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        val retry = submittedRequest()
        assertEquals(1, registry.launchRequestCodes.size)
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(retry, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun failedReadFromACancelledRequestLeavesItsSuccessorIntact(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        val readEntered = AtomicBoolean(false)
        val finishRead = CountDownLatch(1)
        val readReleased = AtomicBoolean(false)
        createSettings(educationCompleted = true)
        settingsContext.filesDirFailure = {
            readEntered.set(true)
            check(finishRead.await(5, TimeUnit.SECONDS)) { "Timed out waiting to finish the supplied read" }
            readReleased.set(true)
            IllegalStateException("supplied settings read failure")
        }
        launchHost(registry)
        try {
            val old = request()
            compose.waitUntil("settings read entered", 5_000) { readEntered.get() }
            compose.runOnIdle { old.job.cancel() }
            assertCancelled(old)
            assertNull(access.currentRequest.value)
            assertTrue(registry.launchRequestCodes.isEmpty())

            settingsContext.filesDirFailure = null
            val successor = request()
            assertFalse(successor.result.isCompleted)
            assertFalse(readReleased.get())
            finishRead.countDown()
            compose.waitUntil("cancelled read passed the release gate", 5_000) { readReleased.get() }
            awaitSubmission(successor)
            assertEquals(1, registry.launchRequestCodes.size)
            compose.onNodeWithText(educationTitle).assertDoesNotExist()
            compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
            assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
            assertEquals(0, old.preparationCount.get())
        } finally {
            finishRead.countDown()
        }
    }

    @Test
    fun actualActivityPauseClosesUnsubmittedRequestAndResumeAdmitsAnother(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        createSettings()
        launchHost(registry)
        val first = request()
        awaitEducation()
        checkNotNull(scenario).moveToState(Lifecycle.State.STARTED)
        assertReason(first, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(0, registry.launchRequestCodes.size)

        checkNotNull(scenario).moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        val resumed = request()
        awaitEducation()
        compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick()
        assertReason(resumed, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
    }

    @Test
    fun disposingHostRemovesEligibilityAndRemountAdmitsAnotherRequest(): Unit = with(fixture) {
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
        compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick()
        assertReason(replacement, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertEquals(0, registry.launchRequestCodes.size)
    }

    @Test
    fun missingSettingsOfferEducation(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        createSettings(educationCompleted = null)
        launchHost(registry)
        val pending = request()
        awaitEducation()
        compose.onNodeWithText(application.getString(R.string.core_cancel)).performClick()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertTrue(submissions.isEmpty())
        assertTrue(registry.launchRequestCodes.isEmpty())
    }

    @Test
    fun cancellingOnConsentSubmissionSkipsLaunchButSavesEducation(): Unit = with(fixture) {
        val registry = RecordingConsentRegistry()
        val settingsScheduler = TestCoroutineScheduler()
        createSettings(dispatcher = StandardTestDispatcher(settingsScheduler))
        launchHost(registry)
        val pending = request()
        awaitEducation { settingsScheduler.runCurrent() }
        onSubmission = { pending.job.cancel() }
        compose.onNodeWithText(continueText).performClick()
        compose.waitForIdle()
        assertCancelled(pending)
        assertEquals(listOf(pending.attempt to true), submissions)
        assertNull(access.currentRequest.value)
        assertEquals(0, pending.preparationCount.get())
        assertTrue(registry.launchRequestCodes.isEmpty())
        settingsScheduler.runCurrent()
        awaitPendingSettingsEdits { settingsScheduler.runCurrent() }
        assertTrue(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
        onSubmission = {}
        val successor = request()
        awaitSubmission(successor) { settingsScheduler.runCurrent() }
        assertEquals(1, registry.launchRequestCodes.size)
        compose.runOnIdle { assertTrue(registry.reply(0, Activity.RESULT_CANCELED)) }
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }
}
