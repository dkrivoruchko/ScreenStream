package io.screenstream.vnc

import android.content.Context
import android.content.ContextWrapper
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.settings.VncSettings
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import org.koin.plugin.module.dsl.modules
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncKoinModuleTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun openingsShareSettingsButEachControllerStopsOnlyItsOwnService() = runBlocking {
        val directory = files.newFolder()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
        }
        val hostBindings = module {
            single<Context> { context }
            single<ScreenCaptureAccess> { mockk<ScreenCaptureAccess>() }
        }
        val controllers = mutableListOf<VncStreamingModuleController>()
        try {
            val graph = startKoin {
                modules(vncHostBindings())
                modules(hostBindings)
                modules(VncKoinModule::class)
            }.koin
            val mode = graph.get<StreamingModule>()
            assertSame(mode, graph.get<StreamingModule>())
            assertEquals(VncStreamingModuleService::class.java, mode.serviceClass)
            assertSame(graph.get<VncSettings>(), graph.get<VncSettings>())

            fun open(service: VncStreamingModuleService): VncStreamingModuleController {
                every { service.closeForegroundAdmission() } just runs
                coEvery { service.stopAndAwaitDestruction() } returns true
                val manager: StreamingModule.Controller.ManagerHandle = VncTestManager()
                val controller = graph.get<VncStreamingModuleController> { parametersOf(manager, service) }
                controllers.add(controller)
                assertEquals(manager.instanceId, controller.instanceId)
                assertEquals(mode.id, controller.instanceId.moduleId)
                return controller
            }

            val firstService = mockk<VncStreamingModuleService>()
            val secondService = mockk<VncStreamingModuleService>()
            val first = open(firstService)
            val second = open(secondService)
            assertNotSame(first, second)
            first.requestModuleShutdown()
            assertTrue(withTimeout(5.seconds) { first.awaitCleanup() })
            coVerify(exactly = 1) { firstService.stopAndAwaitDestruction() }
            coVerify(exactly = 0) { secondService.stopAndAwaitDestruction() }
            second.requestModuleShutdown()
            assertTrue(withTimeout(5.seconds) { second.awaitCleanup() })
            coVerify(exactly = 1) { secondService.stopAndAwaitDestruction() }
        } finally {
            try {
                controllers.forEach { it.requestModuleShutdown() }
                withTimeout(5.seconds) { controllers.forEach { it.awaitCleanup() } }
            } finally {
                stopKoin()
            }
        }
    }
}
