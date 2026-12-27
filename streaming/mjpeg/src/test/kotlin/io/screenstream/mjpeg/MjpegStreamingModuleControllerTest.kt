package io.screenstream.mjpeg

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.readSavedSettingsJson
import io.screenstream.mjpeg.settings.seedSettings
import io.screenstream.mjpeg.ui.UiController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowArscAssetManager14
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegStreamingModuleControllerTest : ControllerHostTest() {
    @Test
    fun repeatedStartActivatesHttpAndDiscoveryOnce() = withHost {
        http.initialConfiguration.awaitResult()
        controller.startModule()
        controller.startModule()
        settingsTurn()
        assertEquals(1, http.startCount.get())
        assertEquals(1, monitor.startCount.get())
        assertTrue(http.registrations.isEmpty())
    }

    @Test
    fun shutdownBeforeStartSkipsActivation() = directController { controller, _, http, monitor ->
        assertEquals(UiController.State(controller.instanceId, UiController.Action.Busy, isDiscovering = true), controller.state.value)
        controller.requestModuleShutdown()
        controller.startModule()
        http.stopEntered.awaitResult()
        assertFalse(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun revokedAdmissionPreventsActivation() = directController { controller, handle, http, monitor ->
        handle.revokeAdmission()
        controller.startModule()
        http.stopEntered.awaitResult()
        assertFalse(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun throwingStopRequestStillStartsCleanupWithoutAWaiter() = directController { controller, _, http, monitor ->
        val failure = IllegalStateException("HTTP stop request failed")
        http.requestStopFailure = failure
        assertSame(failure, assertFailsWith<IllegalStateException> { controller.requestModuleShutdown() })
        // awaitCleanup() would itself start the lazy cleanup.
        http.stopSettled.awaitResult()
        assertFalse(monitor.closeEntered.isCompleted)
    }

    @Test
    fun idleHeartbeatUsesUptimeAndStopsWhenAdmissionCloses() = directController(expectedReports = 3) { controller, handle, http, monitor ->
        controller.startModule()
        http.initialConfiguration.awaitResult()
        val initial = handle.reports.single()
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
        monitor.publish(snapshot(wifi))
        http.plans.awaitValue { it.lastOrNull()?.addresses == listOf(wifi) }
        val id = http.publishServer()
        controller.state.awaitValue { it.addressServers.singleOrNull()?.serverId == id }
        assertEquals(listOf(initial), handle.reports)

        // Leave the queue quiet across two deadlines, even if a startup refresh is still in flight.
        repeat(2) { index ->
            ShadowSystemClock.advanceBy(Duration.ofMillis(1000))
            handle.awaitReportCount(index + 2)
            assertEquals(index + 2, handle.reports.size)
            assertEquals(initial.copy(heartbeatAtUptimeMillis = initial.heartbeatAtUptimeMillis + (index + 1) * 1000L), handle.reports.last())
        }
        handle.revokeAdmission()
        http.stopEntered.awaitResult()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun directController(
        expectedReports: Int = 0,
        block: suspend (MjpegStreamingModuleController, RecordingManagerHandle, ControlledHttpDelivery, ControlledAddressMonitor) -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            withMjpegTestKoin {
                val handle = RecordingManagerHandle()
                val http = ControlledHttpDelivery()
                val monitor = ControlledAddressMonitor()
                val failures = MjpegTestFailures()
                val service = Robolectric.buildService(MjpegStreamingModuleService::class.java).create()
                var controller: MjpegStreamingModuleController? = null
                failures.attempt {
                    val created = MjpegStreamingModuleController(
                        handle, service.get(), lazyOf(createSettings(defaults())), ControlledCaptureAccess(), http,
                        DiscardingSessionAnalyticsFactory, monitorFactory = { _, filter -> monitor.create(filter) },
                    )
                    controller = created
                    block(created, handle, http, monitor)
                }
                controller?.let { owner ->
                    failures.attempt { owner.requestModuleShutdown() }
                    failures.attempt { awaitServiceStop(service.get()) }
                }
                failures.attempt { service.destroy() }
                controller?.let { owner ->
                    failures.attempt { assertTrue(withTimeout(10.seconds) { owner.awaitCleanup() }) }
                    failures.attempt {
                        assertEquals(expectedReports, handle.reports.size)
                        assertFalse(handle.failed.isCompleted)
                    }
                }
                failures.rethrow()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun discoveryFailureSurvivesCloseAndFailsCleanup() = withHost(cleanupExpected = false) {
        http.initialConfiguration.awaitResult()
        monitor.failDiscovery()
        awaitFailure()
        monitor.closeSettled.awaitResult()
        assertTrue(monitor.state.value.isClosed)
    }

    @Test
    fun unexpectedMonitorCloseEndsModuleDespiteSuccessfulCleanup() = withHost {
        http.initialConfiguration.awaitResult()
        monitor.endDiscovery()
        awaitFailure()
    }

    @Test
    fun fatalDeliveryCanStillCleanUpSuccessfully() = withHost {
        http.initialConfiguration.awaitResult()
        http.info.value = HttpDelivery.Info(fatalCause = IllegalStateException("Delivery stopped"))
        awaitFailure()
    }

    @Test
    fun rejectedInitialConfigurationClosesModule() = withHost(http = ControlledHttpDelivery().apply { acceptConfiguration = false }) {
        awaitFailure()
        assertEquals(1, http.startCount.get())
        assertNull(http.configuration.value)
    }

    @Test
    fun rejectedUpdateClosesModule() = withHost {
        val initial = http.initialConfiguration.awaitResult()
        http.acceptConfiguration = false
        settings.updateData { copy(web = web.copy(title = "Rejected")) }
        awaitFailure()
        assertEquals(initial, http.configuration.value)
    }

    @Test
    fun listenerPlanFailureClosesModule() = withHost {
        awaitListener()
        http.onPlan = { error("Plan failed") }
        settings.updateData { copy(network = network.copy(filter = vpnOnly)) }
        awaitFailure()
    }

    @Test
    @Config(shadows = [MissingMjpegLogoShadow::class])
    fun missingLogoClosesStartedDiscoveryBeforeHttpActivation() = withHost {
        awaitFailure()
        monitor.closeSettled.awaitResult()
        assertTrue(MissingMjpegLogoShadow.attempted.get())
        assertTrue(monitor.started.value)
        assertEquals(0, http.startCount.get())
    }

    @Test
    fun openingStoreFailurePreventsActivation() {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val denied = AtomicBoolean()
        val accessed = CompletableDeferred<Unit>()
        val restricted = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File {
                if (denied.get()) {
                    accessed.complete(Unit)
                    throw SecurityException("Settings unavailable")
                }
                return context.filesDir
            }
        }
        val data = defaults().copy(access = AccessSettings(pinEnabled = true, pin = SecretValue("123456")))
        runBlocking { seedSettings(context, Json.encodeToString(data)) }
        val settings = MjpegSettings(restricted)
        denied.set(true)
        withHost(settings = settings) {
            accessed.awaitResult()
            awaitFailure()
            assertEquals(0, http.startCount.get())
            assertFalse(monitor.started.value)
            assertEquals(data.access, Json.decodeFromString<MjpegSettings.Data>(readSavedSettingsJson(context)).access)
        }
    }
}

@Implements(value = AssetManager::class, minSdk = 34, maxSdk = 34)
internal class MissingMjpegLogoShadow : ShadowArscAssetManager14() {
    companion object {
        val attempted = AtomicBoolean()
    }

    @RealObject
    private lateinit var assetManager: AssetManager

    @Implementation
    protected fun open(fileName: String, accessMode: Int): InputStream {
        if (fileName == "mjpeg/screenstream-logo.jpg") {
            attempted.set(true)
            throw FileNotFoundException(fileName)
        }
        return Shadow.directlyOn(
            assetManager, AssetManager::class.java, "open",
            ClassParameter.from(String::class.java, fileName),
            ClassParameter.from(Int::class.javaPrimitiveType!!, accessMode),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class MjpegControllerShutdownTest : ControllerHostTest() {
    private suspend fun MjpegServiceTestHost.assertCleanupWaitsFor(
        owner: String,
        expected: Boolean = true,
        release: () -> Unit,
    ) = coroutineScope {
        val releasing = AtomicBoolean()
        // Observe completion on the resuming thread so a queued Main continuation cannot hide an early return.
        val result = async(Dispatchers.Unconfined) {
            val success = controller.awaitCleanup()
            assertTrue(releasing.get(), "Cleanup returned while holding $owner")
            success
        }
        try {
            // The other owners have settled. Cancelling this second waiter must leave the first one pending.
            val other = async(start = CoroutineStart.UNDISPATCHED) { controller.awaitCleanup() }
            assertNull(withTimeoutOrNull(250.milliseconds) { other.await() }, "Cleanup skipped $owner")
            assertFalse(other.isCompleted, "Cleanup skipped $owner")
            other.cancelAndJoin()
            assertTrue(other.isCancelled)
            assertFalse(result.isCompleted, "Cancelling one waiter released $owner")
        } finally {
            releasing.set(true)
            release()
        }
        assertEquals(expected, result.awaitResult())
    }

    @Test
    fun shutdownWaitsForEnteredHttpStart() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val http = ControlledHttpDelivery(onStart = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
        })
        withHost(http = http) {
            try {
                entered.awaitResult()
                assertTrue(http.plans.value.isEmpty())
                controller.requestModuleShutdown()
                assertTrue(http.closed)
                awaitNonCaptureCleanup()
                assertCleanupWaitsFor("HTTP start") { release.complete(Unit) }
                assertNull(http.configuration.value)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun shutdownWaitsForAdmittedPinWrite() {
        val context = IsolatedSettingsContext(RuntimeEnvironment.getApplication(), temporaryFolder.newFolder())
        val original = SecretValue("000007")
        val data = defaults().copy(access = AccessSettings(true, AccessSettings.PinPolicy.NewOnModuleStart, original))
        runBlocking { seedSettings(context, Json.encodeToString(data)) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                entered.complete(Unit)
                release.invokeOnCompletion { Dispatchers.IO.dispatch(context, block) }
            }
        }
        withHost(settings = MjpegSettings(context, dispatcher)) {
            try {
                entered.awaitResult()
                controller.requestModuleShutdown()
                awaitNonCaptureCleanup()
                assertCleanupWaitsFor("PIN write") { release.complete(Unit) }
                val saved = Json.decodeFromString<MjpegSettings.Data>(readSavedSettingsJson(context))
                assertTrue(saved.access.pinEnabled && saved.access.pin != null && saved.access.pin != original)
                assertEquals(0, http.startCount.get())
                assertFalse(monitor.started.value)
            } finally {
                release.complete(Unit)
            }
        }
    }

    private suspend fun MjpegServiceTestHost.awaitNonCaptureCleanup() {
        http.stopSettled.awaitResult()
        if (monitor.started.value) monitor.closeSettled.awaitResult()
        awaitStopRequested()
        destroy()
    }

    @Test
    fun cancelledWaiterDoesNotAbandonHttpCleanup() = holdOwner(Owner.Http)

    @Test
    fun cleanupWaitsForMonitor() = holdOwner(Owner.Monitor)

    @Test
    fun cleanupWaitsForOriginalServiceDestruction() = holdOwner(Owner.Service)

    @Test
    fun httpFailureStillWaitsForMonitor() = holdOwner(Owner.Monitor, failing = Owner.Http)

    @Test
    fun monitorFailureStillWaitsForHttp() = holdOwner(Owner.Http, failing = Owner.Monitor)

    private enum class Owner { Http, Monitor, Service }

    private fun holdOwner(held: Owner, failing: Owner? = null) {
        val http = ControlledHttpDelivery(holdStop = held == Owner.Http)
        val monitor = ControlledAddressMonitor(holdClose = held == Owner.Monitor)
        if (failing == Owner.Http) http.stopFailure = IllegalStateException("HTTP cleanup failed")
        if (failing == Owner.Monitor) monitor.closeFailure = IllegalStateException("Monitor cleanup failed")
        withHost(http = http, monitor = monitor, cleanupExpected = failing == null) {
            http.initialConfiguration.awaitResult()
            controller.requestModuleShutdown()
            http.stopEntered.awaitResult()
            monitor.closeEntered.awaitResult()
            if (held != Owner.Http) http.stopSettled.awaitResult()
            if (held != Owner.Monitor) monitor.closeSettled.awaitResult()
            awaitStopRequested()
            if (held != Owner.Service) destroy()
            assertCleanupWaitsFor(held.name, expected = failing == null) {
                when (held) {
                    Owner.Http -> http.allowStopToReturn.complete(Unit)
                    Owner.Monitor -> monitor.allowCloseToReturn.complete(Unit)
                    Owner.Service -> destroy()
                }
            }
        }
    }
}
