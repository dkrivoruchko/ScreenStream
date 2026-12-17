package io.screenstream.core

import android.content.Context
import android.content.ContextWrapper
import io.screenstream.core.capture.ConsentRequestObserver
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccessImpl
import io.screenstream.core.manager.StreamingModuleManagerImpl
import io.screenstream.core.module.ServiceDescriptor
import io.screenstream.core.module.ServiceNotifications
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModuleNotifications
import io.screenstream.core.settings.StreamingSettingsStore
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.plugin.module.dsl.modules
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class StreamingKoinModuleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun coreBindingsShareProcessInstancesAndSnapshotRegisteredModules() {
        val directory = temporaryFolder.newFolder()
        val filesDirLookups = AtomicInteger()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File {
                filesDirLookups.incrementAndGet()
                return directory
            }
        }
        val higherPriorityModule = object : StreamingModule by ServiceDescriptor {
            override val id = StreamingModule.Id("higher")
            override val priority = 2
        }
        var contextResolved = false
        val hostBindings = module {
            single<Context> {
                contextResolved = true
                context
            }
            factory<Logger> { params ->
                params.get<Any>()
                SilentLogger
            }
            single<ConsentRequestObserver> { NoOpConsentObserver }
            single<StreamingModuleNotifications> { ServiceNotifications() }
            single<StreamingModule>(named("base")) { ServiceDescriptor }
            single<StreamingModule>(named("higher")) { higherPriorityModule }
        }

        // This test owns the global graph, including startup of the annotated Core module.
        try {
            val graph = startKoin {
                modules(hostBindings)
                modules(StreamingKoinModule::class)
            }.koin
            // The settings store is Core's only eager binding that needs Context.
            assertTrue(contextResolved)
            assertEquals(0, filesDirLookups.get())
            val manager = graph.get<StreamingModuleManager>()
            assertSame(manager, graph.get<StreamingModuleManagerImpl>())
            assertSame(graph.get<ScreenCaptureAccess>(), graph.get<ScreenCaptureAccessImpl>())
            val store = graph.get<StreamingSettingsStore>()
            assertSame(store, graph.get<StreamingSettingsStore>())
            assertEquals(0, filesDirLookups.get())
            val expected = listOf(higherPriorityModule, ServiceDescriptor)
            assertEquals(expected, manager.modules)

            val lateModule = object : StreamingModule by ServiceDescriptor {
                override val id = StreamingModule.Id("late")
                override val priority = 3
            }
            loadKoinModules(module { single<StreamingModule>(named("late")) { lateModule } })
            assertSame(lateModule, graph.get<StreamingModule>(named("late")))
            assertEquals(expected, manager.modules)
            assertEquals(StreamingSettingsStore.Data(), runBlocking { withTimeout(5.seconds) { store.read() } })
            assertTrue(filesDirLookups.get() > 0)
        } finally {
            stopKoin()
        }
    }

    private object NoOpConsentObserver : ConsentRequestObserver {
        override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) = Unit
        override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) = Unit
    }
}
