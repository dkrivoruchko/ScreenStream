package io.screenstream.mjpeg

import io.screenstream.shared.logging.Logger
import org.junit.rules.ExternalResource
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

private object SilentMjpegLogger : Logger {
    override fun log(level: Logger.Level, tag: String, msg: String, cause: Throwable?) = Unit
}

private val silentMjpegLoggerModule = module {
    factory<Logger> { SilentMjpegLogger }
}

internal class MjpegTestKoin(configure: KoinApplication.() -> Unit = {}) : AutoCloseable {
    lateinit var koin: Koin
        private set

    init {
        try {
            startKoin {
                // Global registration precedes module loading. JUnit skips after() if before() fails.
                this@MjpegTestKoin.koin = this.koin
                modules(silentMjpegLoggerModule)
                configure()
            }
        } catch (failure: Throwable) {
            runCatching { close() }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    override fun close() {
        if (::koin.isInitialized && GlobalContext.getOrNull() === koin) stopKoin()
    }
}

internal class MjpegKoinTestRule : ExternalResource() {
    private lateinit var graph: MjpegTestKoin

    override fun before() {
        graph = MjpegTestKoin()
    }

    override fun after() = graph.close()
}

internal suspend fun <T> withMjpegTestKoin(block: suspend () -> T): T = MjpegTestKoin().use { block() }

/** Retain the first failure while still releasing every independently acquired owner. */
internal class MjpegTestFailures(private var failure: Throwable? = null) {
    suspend fun attempt(action: suspend () -> Unit) {
        try {
            action()
        } catch (cause: Throwable) {
            val primary = failure
            if (primary == null) failure = cause
            else if (cause !== primary) primary.addSuppressed(cause)
        }
    }

    fun rethrow() {
        failure?.let { throw it }
    }
}
