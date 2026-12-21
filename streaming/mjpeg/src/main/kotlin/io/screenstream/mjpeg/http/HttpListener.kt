package io.screenstream.mjpeg.http

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * One physical bind attempt. The socket owner must call [stopAndAwaitCleanup] even if startup fails
 * or the plan changes before startup. [requestStop] only requests cancellation.
 */
internal interface HttpListener {
    val host: String
    val port: Int

    suspend fun startListening()

    /** Waits for the started listener to end without requesting a stop. */
    suspend fun awaitTermination()

    /** Requests cancellation without waiting, including while the listener is still binding. */
    fun requestStop()

    /** Requests a stop and waits for listener work. Call from a non-cancellable context. A throw leaves cleanup unconfirmed. */
    suspend fun stopAndAwaitCleanup()
}

/**
 * One CIO engine per physical bind attempt, isolating failures between addresses. The socket owner
 * retains it through cleanup before creating another engine for the same scoped IP and port.
 */
internal class CioHttpListener(
    parentJob: Job,
    override val host: String,
    override val port: Int,
    configureApplication: Application.(HttpListener) -> Unit,
) : HttpListener {
    private val engineJob = SupervisorJob(parentJob)

    private val ktorServer = try {
        embeddedServer(
            factory = CIO,
            rootConfig = serverConfig {
                // Nonempty watch paths make Ktor create a WatchService during shutdown even without auto-reload.
                watchPaths = emptyList()
                parentCoroutineContext = engineJob + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> }
                module {
                    install(HttpRequestLifecycle) { cancelCallOnClose = true }
                    configureApplication(this@CioHttpListener)
                }
            },
            configure = {
                connector {
                    this.host = this@CioHttpListener.host
                    this.port = this@CioHttpListener.port
                }
                reuseAddress = false
            },
        )
    } catch (cause: Throwable) {
        // The socket owner cannot clean up a listener whose construction failed.
        engineJob.cancel()
        throw cause
    }

    override suspend fun startListening() {
        ktorServer.startSuspend(wait = false)
    }

    override suspend fun awaitTermination() {
        // CIO 3.6.3 reuses serverJob and raises ServerReady again before joining it.
        ktorServer.engine.startSuspend(wait = true)
    }

    override fun requestStop() {
        engineJob.cancel()
    }

    override suspend fun stopAndAwaitCleanup() {
        requestStop()
        try {
            engineJob.join()
        } finally {
            ktorServer.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 0)
        }
    }
}
