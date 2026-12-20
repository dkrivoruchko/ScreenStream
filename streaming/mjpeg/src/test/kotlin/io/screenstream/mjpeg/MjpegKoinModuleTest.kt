package io.screenstream.mjpeg

import android.content.Context
import android.content.Intent
import io.screenstream.analytics.StreamingSessionAnalyticsFactory
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.networkaddress.NetworkAddressMonitor
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.plugin.module.dsl.modules
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class MjpegKoinModuleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun graphSharesSettingsAndDescriptorButCreatesIndependentDeliveryAndDiscovery() = runBlocking {
        testGraph().use { graph ->
            val koin = graph.koin
            val descriptor = koin.get<StreamingModule>()
            assertSame(descriptor, koin.get<StreamingModule>())
            assertEquals(StreamingModule.Id("MJPEG"), descriptor.id)
            assertEquals(40, descriptor.priority)
            assertEquals(MjpegStreamingModuleService::class.java, descriptor.serviceClass)
            assertSame(koin.get<MjpegSettings>(), koin.get<MjpegSettings>())

            val deliveries = mutableListOf<HttpDelivery>()
            val monitors = mutableListOf<NetworkAddressMonitor>()
            val failures = MjpegTestFailures()
            failures.attempt {
                repeat(2) {
                    deliveries += koin.get<HttpDelivery>()
                    monitors += koin.get<NetworkAddressMonitor>()
                }
                assertNotSame(deliveries.first(), deliveries.last())
                assertNotSame(monitors.first(), monitors.last())
                deliveries.forEach {
                    assertTrue(it.info.value.servers.isEmpty())
                    assertNull(it.appliedToken)
                }
                monitors.forEach { assertEquals(NetworkAddressMonitor.State.NotStarted, it.state.value) }
            }
            deliveries.forEach { failures.attempt { withTimeout(5.seconds) { it.stop() } } }
            monitors.forEach { failures.attempt { withTimeout(5.seconds) { it.close() } } }
            failures.rethrow()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun eachControllerStopsOnlyItsOwnService() = runBlocking {
        Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            testGraph().use { graph ->
                val originalReceivers = screenOffReceivers()
                val first = ControllerOwner()
                val second = ControllerOwner()
                val failures = MjpegTestFailures()
                failures.attempt {
                    first.install(graph.koin)
                    second.install(graph.koin)
                    assertNotEquals(first.handle.instanceId, second.handle.instanceId)
                    assertEquals(originalReceivers, screenOffReceivers())
                }
                first.shutdown(failures)
                failures.attempt {
                    assertFalse(shadowOf(second.service.get()).isStoppedBySelf)
                    second.assertSilent()
                }
                second.shutdown(failures)
                failures.attempt { first.assertSilent() }
                failures.rethrow()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun screenOffReceivers() = shadowOf(RuntimeEnvironment.getApplication())
        .registeredReceivers.filter { it.intentFilter.hasAction(Intent.ACTION_SCREEN_OFF) }.map { it.broadcastReceiver }.toSet()

    private fun testGraph(): MjpegTestKoin {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        return MjpegTestKoin {
            modules(MjpegKoinModule::class)
            modules(module {
                single<Context> { context }
                single<ScreenCaptureAccess> { ControlledCaptureAccess() }
                single<StreamingSessionAnalyticsFactory> { DiscardingSessionAnalyticsFactory }
            })
        }
    }

    private class ControllerOwner {
        val handle = RecordingManagerHandle()
        val service: ServiceController<MjpegStreamingModuleService> = Robolectric.buildService(MjpegStreamingModuleService::class.java)
        private var created = false
        private lateinit var controller: MjpegStreamingModuleController

        fun install(koin: Koin) {
            created = true
            service.create()
            // Koin validates the static parameter types against the controller's @InjectedParam declarations.
            val managerHandle: StreamingModule.Controller.ManagerHandle = handle
            val hostedService: MjpegStreamingModuleService = checkNotNull(service.get())
            controller = koin.get<MjpegStreamingModuleController> { parametersOf(managerHandle, hostedService) }
            assertEquals(koin.get<StreamingModule>().id, controller.instanceId.moduleId)
            assertEquals(handle.instanceId, controller.instanceId)
            assertSilent()
        }

        fun assertSilent() {
            assertTrue(handle.reports.isEmpty())
            assertFalse(handle.failed.isCompleted)
        }

        suspend fun shutdown(failures: MjpegTestFailures) {
            if (!created) return
            if (::controller.isInitialized) failures.attempt {
                controller.requestModuleShutdown()
                awaitServiceStop(service.get())
            }
            failures.attempt { service.destroy() }
            if (::controller.isInitialized) failures.attempt {
                assertTrue(withTimeout(5.seconds) { controller.awaitCleanup() })
                assertSilent()
            }
        }
    }
}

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
