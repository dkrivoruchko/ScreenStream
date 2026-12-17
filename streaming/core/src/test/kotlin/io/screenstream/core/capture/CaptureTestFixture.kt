package io.screenstream.core.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Looper
import androidx.activity.result.ActivityResult
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class CaptureTestFixture : ExternalResource() {
    val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val projectionWorker: ExecutorService = Executors.newSingleThreadExecutor()
    val host = Any()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    lateinit var access: ScreenCaptureAccessImpl
    lateinit var platform: ProjectionManagerShadow

    override fun before() {
        access = coordinator()
        platform = Shadow.extract(context.getSystemService(MediaProjectionManager::class.java))
        Dispatchers.setMain(dispatcher)
    }

    override fun after() {
        try {
            projectionWorker.shutdownNow()
            assertTrue(projectionWorker.awaitTermination(5, TimeUnit.SECONDS), "Projection worker did not terminate")
        } finally {
            try {
                scope.cancel()
                scheduler.runCurrent()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    fun createProjectionOnWorker(
        grant: ScreenCaptureAccess.Grant,
        retryAfterRecentForegroundPreparation: Boolean = false,
        coordinator: ScreenCaptureAccess = access,
    ): MediaProjection = awaitProjection(submitProjection {
        coordinator.createProjection(grant, retryAfterRecentForegroundPreparation)
    })

    fun submitProjection(acquire: () -> MediaProjection): Future<MediaProjection> =
        projectionWorker.submit<MediaProjection> {
            assertTrue(Thread.currentThread() !== Looper.getMainLooper().thread, "Projection acquisition ran on Main")
            acquire()
        }

    fun awaitProjection(result: Future<MediaProjection>): MediaProjection = try {
        result.get(5, TimeUnit.SECONDS)
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    } catch (timeout: TimeoutException) {
        result.cancel(true)
        throw AssertionError("Projection worker did not complete within 5 seconds", timeout)
    }

    val observer = RecordingConsentObserver()

    fun coordinator(observer: ConsentRequestObserver = this.observer) = ScreenCaptureAccessImpl(context, observer)

    fun attempt(mode: String = "test"): StreamingModule.CaptureAttemptId =
        StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id(mode)))

    fun request(
        coordinator: ScreenCaptureAccess = access,
        job: Job = Job(scope.coroutineContext[Job]),
        attempt: StreamingModule.CaptureAttemptId = attempt(),
        onReturn: () -> Unit = {},
        prepare: () -> Boolean = { true },
    ): ConsentAttemptHandle {
        val preparationThreads = mutableListOf<Thread>()
        val result = CoroutineScope(scope.coroutineContext + job).async {
            coordinator.requestConsent(attempt, job) {
                preparationThreads.add(Thread.currentThread())
                prepare()
            }.also { onReturn() }
        }
        scheduler.runCurrent()
        return ConsentAttemptHandle(attempt, job, result, preparationThreads)
    }

    fun requestWithoutHost(): ConsentAttemptHandle {
        access.onHostInactive(host)
        return request()
    }

    fun key(): String = checkNotNull(access.currentRequest.value).key

    fun submitAndDeliverOkResult(marker: String = "value") {
        val key = key()
        assertEquals("test.screen.capture", assertNotNull(access.submit(key, host, educationAccepted = false)).action)
        assertEquals(key, this.key())
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        access.deliverActivityResult(key, success(marker))
        scheduler.runCurrent()
    }

    fun success(marker: String = "value"): ActivityResult = ActivityResult(Activity.RESULT_OK, Intent().putExtra("consent", marker))

    fun assertReason(pending: ConsentAttemptHandle, reason: ScreenCaptureAccess.NoGrantReason) {
        assertEquals(ScreenCaptureAccess.ConsentResult.NotGranted(reason), pending.result.getCompleted())
        assertEquals(if (reason == ScreenCaptureAccess.NoGrantReason.ForegroundRejected) 1 else 0, pending.preparationThreads.size)
    }

    fun grant(pending: ConsentAttemptHandle): ScreenCaptureAccess.Grant =
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(pending.result.getCompleted()).grant

    inline fun <reified T : Throwable> assertFailure(pending: ConsentAttemptHandle): T =
        assertIs<T>(pending.result.getCompletionExceptionOrNull())

    fun requestGrantedAttempt(marker: String = "value"): ConsentAttemptHandle {
        val pending = request()
        submitAndDeliverOkResult(marker)
        grant(pending)
        return pending
    }

    fun consumeGrantAndFinishCreation(
        pending: ConsentAttemptHandle,
        expectedProjection: MediaProjection = platform.projection,
    ): ScreenCaptureAccess.Grant {
        val issuedGrant = grant(pending)
        assertSame(expectedProjection, createProjectionOnWorker(issuedGrant))
        access.finishProjectionCreation(pending.attempt)
        return issuedGrant
    }

    fun assertCancelled(pending: ConsentAttemptHandle) {
        scheduler.runCurrent()
        assertTrue(pending.result.isCancelled)
        assertFailure<CancellationException>(pending)
    }
}

internal data class ConsentAttemptHandle(
    val attempt: StreamingModule.CaptureAttemptId,
    val job: Job,
    val result: Deferred<ScreenCaptureAccess.ConsentResult>,
    val preparationThreads: List<Thread>,
)

internal class RecordingConsentObserver : ConsentRequestObserver {
    data class Event(
        val attempt: StreamingModule.CaptureAttemptId,
        val educationAccepted: Boolean?,
        val thread: Thread = Thread.currentThread(),
    )

    val events = mutableListOf<Event>()
    var onSubmitted: () -> Unit = {}
    var onSavedConsentTaken: () -> Unit = {}

    override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) {
        events.add(Event(attempt, educationAccepted))
        onSubmitted()
    }

    override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) {
        events.add(Event(attempt, null))
        onSavedConsentTaken()
    }
}

@Implements(MediaProjectionManager::class)
internal class ProjectionManagerShadow {
    val projection: MediaProjection = Shadow.newInstanceOf(MediaProjection::class.java)
    var intentRequests = 0
    var projectionRequests = 0
    val consentMarkers = mutableListOf<String>()
    var intentFailure: RuntimeException? = null
    var acquire: () -> MediaProjection? = { projection }

    @Implementation
    fun createScreenCaptureIntent(): Intent {
        intentRequests++
        intentFailure?.let { throw it }
        return Intent("test.screen.capture")
    }

    @Implementation
    fun getMediaProjection(resultCode: Int, data: Intent): MediaProjection? {
        projectionRequests++
        assertEquals(Activity.RESULT_OK, resultCode)
        consentMarkers.add(assertNotNull(data.getStringExtra("consent")))
        return acquire()
    }
}
