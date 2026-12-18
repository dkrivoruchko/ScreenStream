package io.screenstream.mjpeg.http

import android.os.SystemClock
import io.ktor.server.application.ApplicationStopped
import io.screenstream.mjpeg.MjpegTestFailures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.net.BindException
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class ControlledHttpListener(
    parentJob: Job,
    override val host: String,
    override val port: Int,
) : HttpListener {
    private val engineJob = SupervisorJob(parentJob)
    val startEntered = CompletableDeferred<Unit>()
    val cleanupEntered = CompletableDeferred<Unit>()
    val cleanupFinished = CompletableDeferred<Unit>()
    val ended = CompletableDeferred<Unit>()
    var cleanupFinishedAtElapsedRealtimeMillis = 0L
        private set
    var startGate: CompletableDeferred<Unit>? = null
    var cleanupGate: CompletableDeferred<Unit>? = null
    var startFailure: Throwable? = null
    var stopFailure: Throwable? = null
    var cleanupFailure: Throwable? = null

    @Volatile
    var terminationFailure: Throwable? = null

    override suspend fun startListening() {
        startEntered.complete(Unit)
        startGate?.await()
        startFailure?.let { throw it }
    }

    override suspend fun awaitTermination() {
        ended.await()
        terminationFailure?.let { throw it }
    }

    override fun requestStop() {
        ended.complete(Unit)
        engineJob.cancel()
        stopFailure?.let { throw it }
    }

    override suspend fun stopAndAwaitCleanup() {
        ended.complete(Unit)
        engineJob.cancel()
        cleanupEntered.complete(Unit)
        engineJob.join()
        cleanupGate?.await()
        cleanupFailure?.let { throw it }
        cleanupFinishedAtElapsedRealtimeMillis = SystemClock.elapsedRealtime()
        cleanupFinished.complete(Unit)
    }
}

/** Identity for route and request tests. No port or CIO engine is needed for these calls. */
internal class UnstartedHttpListenerFixture(host: String = "127.0.0.1", port: Int = 8080) {
    private val parent = Job()
    val listener: HttpListener = ControlledHttpListener(parent, host, port)

    suspend fun close() {
        withContext(NonCancellable) {
            listener.stopAndAwaitCleanup()
            parent.complete()
            withTimeout(5.seconds) { parent.join() }
        }
    }
}

internal class HttpListenerTest {
    @Test(timeout = 45_000)
    fun neverStartedEngineReleasesItsParentAndLeavesPortAvailable() = checkRetirement()

    @Test(timeout = 45_000)
    fun stoppingAListeningEngineAllowsParentCompletionAndPortReuse() = checkRetirement { listener ->
        withTimeout(15.seconds) { listener.startListening() }
        assertFailsWith<BindException> { loopbackSocket(listener.port, reuse = false).close() }
    }

    @Test(timeout = 45_000)
    fun stopBeforeStartCancelsTheLateBindAndStillDisposesTheApplication() = checkRetirement { listener ->
        listener.requestStop()
        // Keep the timeout outside the observed result so it cannot count as engine cancellation.
        val failure = withTimeout(15.seconds) {
            withContext(Dispatchers.IO) { runCatching { listener.startListening() }.exceptionOrNull() }
        }
        assertIs<CancellationException>(failure)
        loopbackSocket(listener.port, reuse = false).close()
    }

    private fun checkRetirement(start: (suspend (HttpListener) -> Unit)? = null) = runBlocking {
        val port = unusedLoopbackPort()
        val parent = Job()
        val applicationStopped = CompletableDeferred<Unit>()
        val listener = CioHttpListener(parent, "127.0.0.1", port) {
            monitor.subscribe(ApplicationStopped) { applicationStopped.complete(Unit) }
        }
        try {
            val failures = MjpegTestFailures()
            failures.attempt { start?.invoke(listener) }
            failures.attempt {
                withContext(NonCancellable) { withTimeout(15.seconds) { listener.stopAndAwaitCleanup() } }
            }
            failures.rethrow()
            if (start != null) assertTrue(applicationStopped.isCompleted, "Ktor application was not disposed during cleanup")
            // Cancelling the parent first could mask a leaked engine job.
            parent.complete()
            withTimeout(5.seconds) { parent.join() }
            assertFalse(parent.isCancelled)
            loopbackSocket(port, reuse = false).close()
        } finally {
            withContext(NonCancellable) {
                listener.requestStop()
                withTimeout(5.seconds) { parent.cancelAndJoin() }
            }
        }
    }
}
