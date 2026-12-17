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
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import io.screenstream.core.R
import io.screenstream.core.capture.ConsentRequestObserver
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccessImpl
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.settings.CoreSettingsTestContext
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.core.settings.readCoreSettings
import io.screenstream.core.settings.seedCoreSettings
import kotlinx.coroutines.CancellationException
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
import org.junit.rules.TemporaryFolder
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class ConsentHostFixture {
    val compose = createEmptyComposeRule()
    val temporaryFolder = TemporaryFolder()
    val application: Application get() = RuntimeEnvironment.getApplication()
    val mounted = mutableStateOf(true)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var settings: StreamingSettingsStore
    lateinit var settingsContext: CoreSettingsTestContext
    var scenario: ActivityScenario<CoreComposeTestActivity>? = null
    val continueText: String get() = application.getString(R.string.core_continue)
    val educationTitle: String get() = application.getString(R.string.core_screen_capture_permission_required_title)

    val submissions = mutableListOf<Pair<StreamingModule.CaptureAttemptId, Boolean>>()
    var onSubmission: () -> Unit = {}
    val access by lazy {
        ScreenCaptureAccessImpl(application, object : ConsentRequestObserver {
            override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) = Unit

            override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) {
                submissions.add(attempt to educationAccepted)
                onSubmission()
            }
        })
    }

    fun close() {
        try {
            scope.cancel()
            scenario?.close()
        } finally {
            CoreComposeTestActivity.content = null
        }
    }

    fun createSettings(
        educationCompleted: Boolean? = false,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        settingsContext = CoreSettingsTestContext(application, temporaryFolder.newFolder())
        if (educationCompleted != null) {
            runBlocking { seedCoreSettings(settingsContext, """{"screenCaptureEducationCompleted":$educationCompleted}""") }
        }
        settings = StreamingSettingsStore(settingsContext, dispatcher)
    }

    fun launchHost(registry: RecordingConsentRegistry? = null, shouldMount: (Activity?) -> Boolean = { true }) {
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

    data class ConsentAttemptHandle(
        val attempt: StreamingModule.CaptureAttemptId,
        val job: CompletableJob,
        val result: Deferred<Result<ScreenCaptureAccess.ConsentResult>>,
        val preparationCount: AtomicInteger,
    )

    fun request(job: CompletableJob = SupervisorJob(scope.coroutineContext[Job])): ConsentAttemptHandle {
        val pending = compose.runOnIdle { startRequestOnMain(job) }
        compose.waitForIdle()
        return pending
    }

    fun startRequestOnMain(job: CompletableJob = SupervisorJob(scope.coroutineContext[Job])): ConsentAttemptHandle {
        val preparationCount = AtomicInteger()
        val attempt = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("compose-test")))
        val result = CoroutineScope(job + Dispatchers.Main.immediate).async {
            runCatching {
                access.requestConsent(attempt, job) {
                    preparationCount.incrementAndGet()
                    true
                }
            }
        }
        return ConsentAttemptHandle(attempt, job, result, preparationCount)
    }

    fun submittedRequest(): ConsentAttemptHandle = request().also { awaitSubmission(it) }

    fun awaitSubmission(pending: ConsentAttemptHandle, pumpSettings: () -> Unit = {}) {
        compose.waitUntil("consent submission", 5_000) {
            pumpSettings()
            access.currentRequest.value?.submitted == true || pending.result.isCompleted
        }
        compose.waitForIdle()
        assertFalse(pending.result.isCompleted)
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        assertEquals(listOf(pending.attempt to false), submissions.filter { (attempt, _) -> attempt == pending.attempt })
    }

    fun awaitEducation(pumpSettings: () -> Unit = {}) {
        compose.waitUntil("capture education appears", 5_000) {
            pumpSettings()
            compose.onAllNodesWithText(educationTitle).fetchSemanticsNodes().isNotEmpty()
        }
    }

    fun awaitOutcome(pending: ConsentAttemptHandle): ScreenCaptureAccess.ConsentResult {
        compose.waitForIdle()
        compose.waitUntil("consent request to complete", 5_000) { pending.result.isCompleted }
        return runBlocking { pending.result.await().getOrThrow() }
    }

    fun assertCancelled(pending: ConsentAttemptHandle) {
        compose.waitUntil("attempt cancellation", 5_000) { pending.result.isCompleted }
        assertTrue(pending.result.isCancelled)
        assertFailsWith<CancellationException> { runBlocking { pending.result.await() } }
    }

    fun assertReason(pending: ConsentAttemptHandle, reason: ScreenCaptureAccess.NoGrantReason) {
        assertEquals(ScreenCaptureAccess.ConsentResult.NotGranted(reason), awaitOutcome(pending))
        assertTrue(pending.job.isActive)
        assertEquals(if (reason == ScreenCaptureAccess.NoGrantReason.ForegroundRejected) 1 else 0, pending.preparationCount.get())
        assertNull(access.currentRequest.value)
    }

    fun assertEducationUnchanged(registry: RecordingConsentRegistry, pump: () -> Unit) {
        compose.onNodeWithText(educationTitle).assertDoesNotExist()
        assertEquals(0, registry.launchRequestCodes.size)
        assertTrue(submissions.isEmpty())
        awaitPendingSettingsEdits(pump)
        assertFalse(runBlocking { readCoreSettings(settingsContext).screenCaptureEducationCompleted })
    }

    /** Join earlier admitted DataStore edits without blocking the Compose dispatcher. */
    fun awaitPendingSettingsEdits(pump: () -> Unit) {
        val write = scope.async(Dispatchers.Default) { settings.updateData { this } }
        compose.waitUntil("previous settings edits to settle", 5_000) {
            pump()
            write.isCompleted
        }
        runBlocking { write.await() }
    }
}

internal class RecordingConsentRegistry : ActivityResultRegistry(), ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    val launchRequestCodes = mutableListOf<Int>()
    var launchAction: (() -> Unit)? = null

    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
        launchRequestCodes.add(requestCode)
        launchAction?.invoke()
    }

    fun reply(index: Int, resultCode: Int, data: Intent? = null): Boolean =
        dispatchResult(launchRequestCodes[index], resultCode, data)
}
