package io.screenstream.capture.internal.metrics

import android.app.Application
import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchAttemptKind
import io.screenstream.capture.testutil.DispatchOutcome
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class BuiltInCaptureMetricsPlatformDisplayTest {
    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun selectedDisplayUsesItsApiBandAndRefreshesDensityOnTheSameEpoch() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val platform = fixture.platform
            val observer = RecordingObserver()
            val usesWindowContext = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val legacyDensityContexts = ArrayList<Context>()
            var legacyDensityDpi = 160
            if (!usesWindowContext) {
                // On API 30 the shadow does not update density for a retained Display object. Supply a new
                // selected-display context at the platform read boundary, independently of the legacy size input.
                platform.displayContextOverride = { application, display ->
                    assertSame(fixture.application, application)
                    assertSame(fixture.display, display)
                    val configuration = Configuration().apply { densityDpi = legacyDensityDpi }
                    val configuredResources = mockk<Resources> { every { this@mockk.configuration } returns configuration }
                    object : ContextWrapper(application.createDisplayContext(display)) {
                        override fun getResources(): Resources = configuredResources
                    }.also(legacyDensityContexts::add)
                }
            }
            platform.realSizeOverride = { Point(640, 480) }
            platform.maximumBoundsOverride = { Rect(0, 0, 480, 320) }
            platform.registrationAssertion = { handler ->
                assertSame(Looper.getMainLooper(), handler.looper)
                assertTrue(platform.routeEvents().isEmpty())
            }

            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = if (usesWindowContext) CaptureMetrics(480, 320, 160) else CaptureMetrics(640, 480, 160)
                assertEquals(listOf(initial), observer.changes())
                val originalCallback = platform.registeredContextCallback
                val originalContext = platform.registeredWindowContext

                platform.realSizeOverride = { Point(800, 600) }
                platform.maximumBoundsOverride = { Rect(0, 0, 600, 400) }
                if (usesWindowContext) {
                    ShadowDisplayManager.changeDisplay(fixture.displayId, DENSITY_CHANGED_QUALIFIERS)
                } else {
                    legacyDensityDpi = 240
                }
                platform.triggerChanged(fixture.displayId)
                enterOne(dispatcher)

                val changed = if (usesWindowContext) CaptureMetrics(600, 400, 240) else CaptureMetrics(800, 600, 240)
                assertEquals(listOf(initial, changed), observer.changes())
                assertTrue(observer.failures().isEmpty())
                assertTrue(platform.routeDisplays().all { it === fixture.display })

                val routes = platform.routeEvents()
                if (usesWindowContext) {
                    assertFalse(ROUTE_REAL_SIZE in routes)
                    assertContains(routes, ROUTE_MAXIMUM_BOUNDS)
                    assertTrue(routes.indexOf(ROUTE_CONTEXT_CALLBACK_REGISTER) < routes.indexOf(ROUTE_MAXIMUM_BOUNDS))
                    assertEquals(1, platform.contextCallbackRegisterCount.get())
                    assertSame(checkNotNull(originalCallback), platform.registeredContextCallback)
                    assertSame(checkNotNull(originalContext), platform.registeredWindowContext)
                } else {
                    assertFalse(ROUTE_API_31_WINDOW_CONTEXT in routes)
                    assertFalse(ROUTE_CONTEXT_CALLBACK_REGISTER in routes)
                    assertFalse(ROUTE_MAXIMUM_BOUNDS in routes)
                    assertEquals(2, legacyDensityContexts.size)
                    assertNotSame(legacyDensityContexts.first(), legacyDensityContexts.last())
                }
            }
            assertSame(platform.registeredListener, platform.unregisteredListener)
            assertEquals(1, platform.unregisterCount.get())
            assertEquals(if (usesWindowContext) 1 else 0, platform.contextCallbackUnregisterCount.get())
            if (usesWindowContext) {
                assertSame(platform.registeredContextCallback, platform.unregisteredContextCallback)
                assertSame(platform.registeredWindowContext, platform.unregisteredWindowContext)
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun registrationFailureIsContainedButInitialDispatchFailureEscapes() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val registrationFailure = IllegalStateException("registration failed")
            fixture.platform.registrationFailure = registrationFailure

            val handle = fixture.source.subscribe(observer)

            assertEquals(listOf(registrationFailure), observer.failures())
            assertTrue(observer.changes().isEmpty())
            assertTrue(fixture.platform.routeEvents().isEmpty())
            assertTrue(dispatcher.submissions().isEmpty())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            fixture.platform.triggerChanged(fixture.displayId)
            assertTrue(dispatcher.submissions().isEmpty())
            handle.close()
            assertEquals(1, fixture.platform.unregisterCount.get())
        }

        assertInitialDispatchFailure(DispatchOutcome.Reject, expectedFailure = null)
        assertInitialDispatchFailure(
            DispatchOutcome.Throw(IllegalArgumentException("initial dispatch failed")),
            expectedFailure = IllegalArgumentException::class.java,
        )
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun refreshDispatchFailureClosesAndFencesListener() {
        assertRefreshSubmissionFailure(DispatchOutcome.Reject, expectedFailure = null)
        val dispatchFailure = IllegalArgumentException("refresh dispatch failed")
        assertRefreshSubmissionFailure(DispatchOutcome.Throw(dispatchFailure), expectedFailure = dispatchFailure)
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun firstEnteredReadFailurePublishesFailureAndFencesListener() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val readFailure = IllegalStateException("maximum bounds failed")
            fixture.platform.maximumBoundsFailure = readFailure

            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                assertSame(readFailure, observer.failures().single())
                assertTrue(observer.changes().isEmpty())
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)

                fixture.platform.triggerChanged(fixture.displayId)
                assertEquals(0, dispatcher.pendingCount())
                assertTrue(observer.changes().isEmpty())
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun invalidationDuringRefreshCreatesSuccessorEpoch() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            fixture.platform.maximumBoundsHook = {
                fixture.platform.maximumBoundsHook = null
                readEntered.countDown()
                check(allowReadReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "entered Metrics read was not released"
                }
            }
            val handle = fixture.source.subscribe(observer)
            val initialTask = dispatcher.enterNext() ?: error("initial Metrics task was not retained")
            val entered = readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            try {
                assertTrue(entered)
                ShadowDisplayManager.removeDisplay(fixture.displayId)
                fixture.platform.triggerRemoved(fixture.displayId)
            } finally {
                allowReadReturn.countDown()
            }
            initialTask.awaitSuccessfulCompletion()

            assertTrue(observer.changes().isEmpty())
            assertTrue(observer.failures().isEmpty())
            assertEquals(2, dispatcher.submissions().size)
            assertEquals(1, dispatcher.pendingCount())
            assertEquals(1, fixture.platform.api31WindowContextCount())

            enterOne(dispatcher)

            assertEquals(1, observer.changes().size)
            assertNull(observer.changes().single())
            assertEquals(3, dispatcher.submissions().size)
            assertEquals(1, dispatcher.pendingCount())
            assertEquals(1, fixture.platform.api31WindowContextCount())

            enterOne(dispatcher)

            assertEquals(listOf(null), observer.changes())
            assertEquals(3, dispatcher.submissions().size)
            assertEquals(0, dispatcher.pendingCount())
            assertEquals(1, fixture.platform.api31WindowContextCount())
            assertEquals(0, fixture.platform.unregisterCount.get())
            handle.close()
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun windowContextConfigurationRefreshesCachedEpochWithoutDisplayEvent() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val handle = fixture.source.subscribe(observer)

            enterOne(dispatcher)
            val initial = checkNotNull(observer.changes().single())
            val callback = checkNotNull(fixture.platform.registeredContextCallback)
            val windowContext = checkNotNull(fixture.platform.registeredWindowContext)
            assertEquals(CaptureMetrics(640, 480, initial.densityDpi), initial)
            assertEquals(1, fixture.platform.contextCallbackRegisterCount.get())

            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
            fixture.platform.triggerContextConfigurationChanged(callback)
            assertEquals(1, dispatcher.pendingCount())
            enterOne(dispatcher)

            assertEquals(
                listOf(initial, CaptureMetrics(800, 600, initial.densityDpi)),
                observer.changes(),
            )
            assertSame(callback, fixture.platform.registeredContextCallback)
            assertSame(windowContext, fixture.platform.registeredWindowContext)
            assertEquals(1, fixture.platform.api31WindowContextCount())
            assertEquals(1, fixture.platform.contextCallbackRegisterCount.get())
            assertTrue(observer.failures().isEmpty())
            handle.close()
            assertEquals(listOf(callback), fixture.platform.unregisteredContextCallbacks())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun sameDisplayChangedDuringReadSuppressesObsoleteTupleAndPublishesExactSuccessor() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()

            fun setReadBounds(read: () -> Rect) {
                fixture.platform.maximumBoundsOverride = read
                fixture.platform.realSizeOverride = {
                    val bounds = read()
                    Point(bounds.width(), bounds.height())
                }
            }

            setReadBounds { Rect(0, 0, 640, 480) }
            val handle = fixture.source.subscribe(observer)
            enterOne(dispatcher)
            val initial = checkNotNull(observer.changes().single())
            assertEquals(CaptureMetrics(640, 480, initial.densityDpi), initial)

            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            setReadBounds {
                readEntered.countDown()
                check(allowReadReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "entered same-display Metrics read was not released"
                }
                Rect(0, 0, 700, 500)
            }
            fixture.platform.triggerChanged(fixture.displayId)
            val heldTask = dispatcher.enterNext() ?: error("changed Metrics task was not retained")
            try {
                assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                setReadBounds { Rect(0, 0, 900, 700) }
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowReadReturn.countDown()
            }
            heldTask.awaitSuccessfulCompletion()

            assertEquals(listOf(initial), observer.changes())
            assertEquals(1, dispatcher.pendingCount())
            enterOne(dispatcher)
            assertEquals(
                listOf(initial, CaptureMetrics(900, 700, initial.densityDpi)),
                observer.changes(),
            )
            assertFalse(observer.changes().contains(CaptureMetrics(700, 500, initial.densityDpi)))
            val expectedCallbackCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 1 else 0
            assertEquals(expectedCallbackCount, fixture.platform.contextCallbackRegisterCount.get())
            assertTrue(observer.failures().isEmpty())
            handle.close()
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun replacedAndClosedEpochCallbacksHaveNoAuthorityAndSettleExactIdentityOnce() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val handle = fixture.source.subscribe(observer)
            enterOne(dispatcher)
            val initial = checkNotNull(observer.changes().single())
            val oldCallback = checkNotNull(fixture.platform.registeredContextCallback)
            val oldContext = checkNotNull(fixture.platform.registeredWindowContext)

            val unavailable = listOf(initial, null)
            fixture.platform.getDisplayOverride = { displayManager, id ->
                assertEquals(unavailable, observer.changes())
                displayManager.getDisplay(id)
            }
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }

            // Unregister starts after the worker claims the invalidation, before it can publish unavailable.
            val unregisterEntered = CountDownLatch(1)
            val allowUnregisterReturn = CountDownLatch(1)
            fixture.platform.contextCallbackUnregisterHook = {
                unregisterEntered.countDown()
                check(allowUnregisterReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "entered context callback unregistration was not released"
                }
            }
            fixture.platform.triggerRemoved(fixture.displayId)
            fixture.platform.triggerAdded(fixture.displayId)
            val invalidationTask = dispatcher.enterNext() ?: error("epoch invalidation task was not retained")
            try {
                assertTrue(unregisterEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                // A callback already selected for delivery can return while unregistration is blocked.
                fixture.platform.triggerContextConfigurationChanged(oldCallback)
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowUnregisterReturn.countDown()
            }
            invalidationTask.awaitSuccessfulCompletion()
            fixture.platform.contextCallbackUnregisterHook = null
            assertEquals(unavailable, observer.changes())
            assertSame(oldContext, fixture.platform.unregisteredWindowContext)
            assertSame(oldCallback, fixture.platform.unregisteredContextCallback)

            val recoveryReadEntered = CountDownLatch(1)
            val allowRecoveryReadReturn = CountDownLatch(1)
            fixture.platform.maximumBoundsHook = {
                recoveryReadEntered.countDown()
                check(allowRecoveryReadReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "entered recovery Metrics read was not released"
                }
            }
            val recoveryTask = dispatcher.enterNext() ?: error("recovery Metrics task was not retained")
            try {
                assertTrue(recoveryReadEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                // The successor has claimed the earlier Changed. Only the retired callback arrives during this read.
                fixture.platform.triggerContextConfigurationChanged(oldCallback)
            } finally {
                allowRecoveryReadReturn.countDown()
            }
            recoveryTask.awaitSuccessfulCompletion()
            fixture.platform.maximumBoundsHook = null
            fixture.platform.getDisplayOverride = null
            assertEquals(listOf(initial, null, CaptureMetrics(800, 600, initial.densityDpi)), observer.changes())
            val currentCallback = checkNotNull(fixture.platform.registeredContextCallback)
            val currentContext = checkNotNull(fixture.platform.registeredWindowContext)
            assertNotSame(oldCallback, currentCallback)
            assertNotSame(oldContext, currentContext)
            assertEquals(listOf(oldCallback), fixture.platform.unregisteredContextCallbacks())

            val submissionsAfterReplacement = dispatcher.submissions().size
            fixture.platform.triggerContextConfigurationChanged(oldCallback)
            assertEquals(submissionsAfterReplacement, dispatcher.submissions().size)
            fixture.platform.triggerContextConfigurationChanged(currentCallback)
            assertEquals(1, dispatcher.pendingCount())
            enterOne(dispatcher)

            handle.close()
            assertSame(currentContext, fixture.platform.unregisteredWindowContext)
            assertSame(currentCallback, fixture.platform.unregisteredContextCallback)
            assertEquals(listOf(oldCallback, currentCallback), fixture.platform.unregisteredContextCallbacks())
            val submissionsAfterClose = dispatcher.submissions().size
            fixture.platform.triggerContextConfigurationChanged(currentCallback)
            assertEquals(submissionsAfterClose, dispatcher.submissions().size)
            handle.close()
            assertEquals(listOf(oldCallback, currentCallback), fixture.platform.unregisteredContextCallbacks())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertTrue(observer.failures().isEmpty())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun selectionValidationLossPublishesUnavailableBeforeRecoveryDespiteConcurrentDisplayChange() {
        assertEarlyValidationLossPublishesUnavailableBeforeRecovery { fixture ->
            fixture.platform.getDisplayOverride = { _, _ -> null }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun preReadValidationLossPublishesUnavailableBeforeRecoveryDespiteConcurrentDisplayChange() {
        assertEarlyValidationLossPublishesUnavailableBeforeRecovery { fixture ->
            val associatedId = ShadowDisplayManager.addDisplay(REPLACEMENT_DISPLAY_QUALIFIERS)
            val associatedDisplay = checkNotNull(fixture.displayManager.getDisplay(associatedId))
            fixture.platform.displayIdOverride = { display ->
                if (display === associatedDisplay) fixture.displayId else display.displayId
            }
            fixture.platform.getDisplayOverride = { _, _ ->
                // Selection already checked the fixed target; this valid separate association lets that check finish.
                // The next attempt to use the original read target observes its invalidity.
                fixture.platform.isValidOverride = { display -> display === associatedDisplay }
                associatedDisplay
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun postReadValidationLossPublishesUnavailableBeforeRecoveryDespiteConcurrentDisplayChange() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val displayValid = AtomicBoolean(true)
            fixture.platform.isValidOverride = { displayValid.get() }
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = checkNotNull(observer.changes().single())
                val unavailable = listOf(initial, null)
                val retiredCallback = checkNotNull(fixture.platform.registeredContextCallback)
                val unregisterEntered = CountDownLatch(1)
                val allowUnregisterReturn = CountDownLatch(1)

                // An ordinary Changed starts the read. Its positive bounds lose validation before publication.
                fixture.platform.maximumBoundsOverride = {
                    displayValid.set(false)
                    Rect(0, 0, 700, 500)
                }
                fixture.platform.contextCallbackUnregisterHook = {
                    unregisterEntered.countDown()
                    check(allowUnregisterReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        "entered context callback unregistration was not released"
                    }
                }
                fixture.platform.triggerChanged(fixture.displayId)
                val lostEpochTask = dispatcher.enterNext() ?: error("display change task was not retained")
                try {
                    assertTrue(unregisterEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    fixture.platform.getDisplayOverride = { displayManager, id ->
                        assertEquals(unavailable, observer.changes())
                        displayManager.getDisplay(id)
                    }
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    displayValid.set(true)
                    // Only a matching Changed arrives during retirement. No Remove or Add supplies invalidation.
                    fixture.platform.triggerChanged(fixture.displayId)
                } finally {
                    allowUnregisterReturn.countDown()
                }
                lostEpochTask.awaitSuccessfulCompletion()
                fixture.platform.contextCallbackUnregisterHook = null

                assertEquals(listOf(retiredCallback), fixture.platform.unregisteredContextCallbacks())
                assertEquals(unavailable, observer.changes())
                enterOne(dispatcher)
                assertEquals(listOf(initial, null, CaptureMetrics(800, 600, initial.densityDpi)), observer.changes())
                assertTrue(fixture.platform.routeDisplays().all { it === fixture.display })
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun pendingChangeSuppressesInvalidGeometryButPreservesObservedDisplayLoss() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = checkNotNull(observer.changes().single())
                val initialCallback = checkNotNull(fixture.platform.registeredContextCallback)

                fixture.platform.maximumBoundsOverride = {
                    fixture.platform.triggerChanged(fixture.displayId)
                    Rect()
                }
                fixture.platform.triggerChanged(fixture.displayId)
                enterOne(dispatcher)
                assertEquals(listOf(initial), observer.changes())
                assertTrue(fixture.platform.unregisteredContextCallbacks().isEmpty())

                // The first validity query after bounds reports a brief loss. Later queries already see recovery.
                val invalidOnNextCheck = AtomicBoolean()
                fixture.platform.isValidOverride = { !invalidOnNextCheck.getAndSet(false) }
                fixture.platform.maximumBoundsOverride = {
                    invalidOnNextCheck.set(true)
                    fixture.platform.triggerChanged(fixture.displayId)
                    Rect(0, 0, 700, 500)
                }
                enterOne(dispatcher)
                assertEquals(listOf(initial, null), observer.changes())
                assertEquals(listOf(initialCallback), fixture.platform.unregisteredContextCallbacks())

                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                enterOne(dispatcher)
                assertEquals(listOf(initial, null, CaptureMetrics(800, 600, initial.densityDpi)), observer.changes())
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun closeDuringWindowContextRegistrationSettlesLateReturnAndFencesPublication() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val registrationEntered = CountDownLatch(1)
            val allowRegistrationReturn = CountDownLatch(1)
            fixture.platform.contextCallbackRegistrationHook = {
                registrationEntered.countDown()
                check(allowRegistrationReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "WindowContext callback registration was not released"
                }
            }
            fixture.source.subscribe(observer).use { handle ->
                val initialTask = checkNotNull(dispatcher.enterNext())
                val callback = try {
                    assertTrue(registrationEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    val exact = checkNotNull(fixture.platform.registeredContextCallback)
                    handle.close()
                    assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
                    assertEquals(1, fixture.platform.unregisterCount.get())
                    assertTrue(fixture.platform.unregisteredContextCallbacks().isEmpty())
                    exact
                } finally {
                    allowRegistrationReturn.countDown()
                    initialTask.awaitSuccessfulCompletion()
                }

                val platform = fixture.platform
                assertEquals(listOf(callback), platform.unregisteredContextCallbacks())
                assertSame(platform.registeredWindowContext, platform.unregisteredWindowContext)
                platform.triggerContextConfigurationChanged(callback)
                assertEquals(0, dispatcher.pendingCount())
                assertTrue(observer.changes().isEmpty())
                assertTrue(observer.failures().isEmpty())
            }
            assertEquals(1, fixture.platform.contextCallbackUnregisterCount.get())
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun windowContextRegistrationFailureUnregistersBothExactRegistrations() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val registrationFailure = IllegalStateException("WindowContext callback registration failed")
            fixture.platform.contextCallbackRegistrationFailure = registrationFailure
            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                assertSame(registrationFailure, observer.failures().single())
                assertTrue(observer.changes().isEmpty())
                assertFalse(ROUTE_MAXIMUM_BOUNDS in fixture.platform.routeEvents())
            }

            val platform = fixture.platform
            assertEquals(listOf(checkNotNull(platform.registeredContextCallback)), platform.unregisteredContextCallbacks())
            assertSame(platform.registeredWindowContext, platform.unregisteredWindowContext)
            assertSame(platform.registeredListener, platform.unregisteredListener)
            assertEquals(1, platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun contextCallbackCleanupFailureDoesNotSkipDisplayListenerCleanup() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)
            enterOne(dispatcher)
            val cleanupFailure = IllegalStateException("context callback cleanup failed")
            fixture.platform.contextCallbackUnregisterFailure = cleanupFailure

            assertSame(cleanupFailure, assertFailsWith(cleanupFailure::class) { handle.close() })
            assertEquals(1, fixture.platform.contextCallbackUnregisterCount.get())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            assertSame(cleanupFailure, assertFailsWith(cleanupFailure::class) { handle.close() })
            assertEquals(1, fixture.platform.contextCallbackUnregisterCount.get())
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
    fun fixedDisplayRecoversOnMatchingAddAndKeepsItsOriginalReadTarget() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val retainedDisplayId = ShadowDisplayManager.addDisplay(DISPLAY_QUALIFIERS)
        val retainedDisplay = checkNotNull(displayManager.getDisplay(retainedDisplayId))
        val replacementDisplayId = ShadowDisplayManager.addDisplay(REPLACEMENT_DISPLAY_QUALIFIERS)
        val replacementDisplay = checkNotNull(displayManager.getDisplay(replacementDisplayId))
        assertNotSame(retainedDisplay, replacementDisplay)

        val retainedValid = AtomicBoolean(true)
        val associatedDisplay = AtomicReference(retainedDisplay)
        val platform = RecordingPlatform().apply {
            displayIdOverride = { display ->
                if (display === replacementDisplay) retainedDisplayId else AndroidBuiltInCaptureMetricsPlatform.displayId(display)
            }
            isValidOverride = { display ->
                if (display === retainedDisplay) retainedValid.get() else AndroidBuiltInCaptureMetricsPlatform.isValid(display)
            }
            getDisplayOverride = { _, displayId ->
                if (displayId == retainedDisplayId) associatedDisplay.get() else null
            }
        }

        ControlledNonInlineDispatcher().use { dispatcher ->
            val observer = RecordingObserver()
            val source = BuiltInCaptureMetricsSource.forFixedDisplay(
                context = application,
                display = retainedDisplay,
                workerDispatcher = dispatcher,
                platform = platform,
            )
            val handle = source.subscribe(observer)

            enterOne(dispatcher)
            assertEquals(listOf(CaptureMetrics(640, 480, 160)), observer.changes())

            retainedValid.set(false)
            platform.triggerRemoved(retainedDisplayId)
            enterOne(dispatcher)
            enterOne(dispatcher)
            assertEquals(listOf(CaptureMetrics(640, 480, 160), null), observer.changes())

            retainedValid.set(true)
            associatedDisplay.set(replacementDisplay)
            val submissionsBeforeAdds = dispatcher.submissions().size
            platform.triggerAdded(replacementDisplayId)
            assertEquals(submissionsBeforeAdds, dispatcher.submissions().size)
            assertEquals(listOf(CaptureMetrics(640, 480, 160), null), observer.changes())

            platform.triggerAdded(retainedDisplayId)
            enterOne(dispatcher)
            enterOne(dispatcher)

            assertEquals(
                listOf(CaptureMetrics(640, 480, 160), null, CaptureMetrics(640, 480, 160)),
                observer.changes(),
            )
            assertTrue(platform.routeDisplays().all { it === retainedDisplay })
            assertTrue(observer.failures().isEmpty())
            handle.close()
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
    fun defaultDisplayUsesReplacementObjectWithSameLogicalId() {
        val application: Application = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val original = checkNotNull(manager.getDisplay(Display.DEFAULT_DISPLAY))
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val replacementId = ShadowDisplayManager.addDisplay(REPLACEMENT_DISPLAY_QUALIFIERS)
        val replacement = checkNotNull(manager.getDisplay(replacementId))
        val selected = AtomicReference(original)
        val platform = RecordingPlatform().apply {
            displayIdOverride = { display -> if (display === replacement) Display.DEFAULT_DISPLAY else display.displayId }
            getDisplayOverride = { _, id -> if (id == Display.DEFAULT_DISPLAY) selected.get() else null }
        }

        ControlledNonInlineDispatcher().use { dispatcher ->
            val observer = RecordingObserver()
            val source = BuiltInCaptureMetricsSource.forDefaultDisplay(application, dispatcher, platform)
            source.subscribe(observer).use {
                enterOne(dispatcher)
                assertEquals(listOf(CaptureMetrics(640, 480, 160)), observer.changes())

                selected.set(replacement)
                platform.triggerChanged(Display.DEFAULT_DISPLAY)
                enterOne(dispatcher)

                assertEquals(
                    listOf(CaptureMetrics(640, 480, 160), CaptureMetrics(480, 360, 240)),
                    observer.changes(),
                )
                assertSame(replacement, platform.routeDisplays().last())
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun automaticCleanupAndCallerCloseShareOneUnregisterFailure() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)
            enterOne(dispatcher)
            val initial = observer.changes().single()
            val readFailure = IllegalStateException("refresh read failed")
            val unregisterFailure = IllegalArgumentException("unregister failed")
            val unregisterEntered = CountDownLatch(1)
            val allowUnregisterReturn = CountDownLatch(1)
            val closeCompleted = CountDownLatch(1)
            val callerFailure = AtomicReference<Throwable?>()
            var caller: Thread? = null
            fixture.platform.maximumBoundsFailure = readFailure
            fixture.platform.unregisterFailure = unregisterFailure
            fixture.platform.unregisterHook = {
                unregisterEntered.countDown()
                check(allowUnregisterReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Listener unregistration was not released"
                }
            }

            fixture.platform.triggerChanged(fixture.displayId)
            val refresh = checkNotNull(dispatcher.enterNext())
            try {
                assertTrue(unregisterEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val closeStarted = CountDownLatch(1)
                caller = startCloseThread(
                    name = "Metrics-Caller-Close",
                    handle = handle,
                    started = closeStarted,
                    completed = closeCompleted,
                    failure = callerFailure,
                )
                assertTrue(closeStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowUnregisterReturn.countDown()
                caller?.let(::joinBounded)
                refresh.awaitSuccessfulCompletion()
            }

            assertEquals(0L, closeCompleted.count)
            assertSame(unregisterFailure, callerFailure.get())
            assertSame(unregisterFailure, assertFailsWith(unregisterFailure::class) { handle.close() })
            assertSame(readFailure, observer.failures().single())
            assertEquals(listOf(initial), observer.changes())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            fixture.platform.triggerChanged(fixture.displayId)
            assertEquals(0, dispatcher.pendingCount())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun callerCloseDoesNotWaitForObserver() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val callbackEntered = CountDownLatch(1)
            val allowCallbackReturn = CountDownLatch(1)
            val observer = RecordingObserver().apply {
                metricsHook = {
                    callbackEntered.countDown()
                    check(allowCallbackReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        "observer callback was not released"
                    }
                }
            }
            val handle = fixture.source.subscribe(observer)
            val initialTask = dispatcher.enterNext() ?: error("initial task was not retained")
            assertTrue(callbackEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val closeCompleted = CountDownLatch(1)
            val closeFailure = AtomicReference<Throwable?>()
            val closeThread = startCloseThread(
                name = "Metrics-Nonwaiting-Close",
                handle = handle,
                started = null,
                completed = closeCompleted,
                failure = closeFailure,
            )

            try {
                assertTrue(closeCompleted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowCallbackReturn.countDown()
                joinBounded(closeThread)
                initialTask.awaitSuccessfulCompletion()
            }
            assertNull(closeFailure.get())
            assertEquals(1, observer.changes().size)
            assertTrue(observer.failures().isEmpty())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertEquals(1, dispatcher.submissions().size)
            assertEquals(0, dispatcher.pendingCount())
            handle.close()
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-01
    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun defaultDisplayCreatesIndependentObservationPerMetricsOwner() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val platform = RecordingPlatform()
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
        var previousListener: DisplayManager.DisplayListener? = null

        ControlledNonInlineDispatcher(DispatchOutcome.Reject).use { publicDispatcher ->
            val source = BuiltInCaptureMetricsSource.forDefaultDisplay(
                context = application,
                workerDispatcher = publicDispatcher,
                platform = platform,
            )

            repeat(2) { ownerIndex ->
                ControlledNonInlineDispatcher(threadName = "Metrics-Owner-$ownerIndex").use { ownerDispatcher ->
                    val controlRequests = AtomicInteger()
                    val owner = SessionMetricsOwner(
                        workerDispatcher = ownerDispatcher,
                        sourceSelection = SessionMetricsSourceSelection.DefaultDisplay(source),
                        requestControlTurn = controlRequests::incrementAndGet,
                    )
                    val initial = owner.readSnapshot()

                    try {
                        owner.requestAttachment()
                        assertEquals(1, ownerDispatcher.pendingCount())
                        assertEquals(ownerIndex, platform.registerCount.get())
                        enterOne(ownerDispatcher)

                        val adopted = owner.readSnapshot()
                        assertNotSame(initial, adopted)
                        assertEquals(CaptureMetrics(640, 480, 160), adopted.metrics)
                        assertEquals(MetricsAttachmentLifecycle.Live, adopted.lifecycle)
                        assertTrue(adopted.hasAdoptedHandle)
                        assertTrue(adopted.isReady())
                        assertEquals(ownerIndex + 1, platform.registerCount.get())
                        assertEquals(ownerIndex, platform.unregisterCount.get())
                        assertTrue(publicDispatcher.submissions().isEmpty())
                        val listener = checkNotNull(platform.registeredListener)
                        previousListener?.let { assertNotSame(it, listener) }
                        previousListener = listener
                        assertEquals(1, ownerDispatcher.pendingCount())

                        owner.retire()

                        val retired = owner.readSnapshot()
                        assertEquals(MetricsAttachmentLifecycle.Retired, retired.lifecycle)
                        assertTrue(retired.hasAdoptedHandle)
                        assertFalse(retired.isReady())
                        assertEquals(ownerIndex, platform.unregisterCount.get())
                        assertEquals(1, ownerDispatcher.pendingCount())
                        val closeTask = ownerDispatcher.enterNext() ?: error("owner close task was not retained")
                        closeTask.awaitSuccessfulCompletion()

                        assertEquals(ownerIndex + 1, platform.unregisterCount.get())
                        assertSame(listener, platform.unregisteredListener)
                        assertSame(closeTask.enteredThread, platform.unregisterThread)
                        assertEquals(0, controlRequests.get())
                        assertEquals(2, ownerDispatcher.submissions().size)
                        assertEquals(0, ownerDispatcher.pendingCount())

                        val settled = owner.readSnapshot()
                        owner.retire()
                        listener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                        assertSame(settled, owner.readSnapshot())
                        assertEquals(0, controlRequests.get())
                        assertEquals(ownerIndex + 1, platform.unregisterCount.get())
                    } finally {
                        owner.retire()
                        while (ownerDispatcher.pendingCount() > 0) enterOne(ownerDispatcher)
                    }
                }
            }

            assertEquals(2, platform.registerCount.get())
            assertEquals(2, platform.unregisterCount.get())
            assertTrue(publicDispatcher.submissions().isEmpty())
        }
    }

    // Verification: MET-01
    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun explicitBuiltInSourceUsesItsPublicSubscriptionFailureBoundary() {
        val dispatchFailure = IllegalArgumentException("public refresh dispatch failed")
        ControlledNonInlineDispatcher(DispatchOutcome.Throw(dispatchFailure)).use { publicDispatcher ->
            ControlledNonInlineDispatcher().use { ownerDispatcher ->
                val fixture = Fixture(publicDispatcher)
                lateinit var owner: SessionMetricsOwner
                val offered = ArrayList<MetricsSnapshot>()
                owner = SessionMetricsOwner(
                    workerDispatcher = ownerDispatcher,
                    sourceSelection = SessionMetricsSourceSelection.Explicit(fixture.source),
                    requestControlTurn = { offered += owner.readSnapshot() },
                )

                owner.requestAttachment()
                enterOne(ownerDispatcher)
                enterOne(ownerDispatcher)

                val failed = offered.single()
                assertSame(dispatchFailure, failed.failure)
                assertFalse(failed.hasAdoptedHandle)
                assertFalse(failed.isReady())
                val platform = fixture.platform
                assertTrue(platform.routeEvents().isEmpty())
                assertSame(platform.registeredListener, platform.unregisteredListener)
                assertEquals(1, platform.unregisterCount.get())
                owner.retire()
                assertEquals(0, ownerDispatcher.pendingCount())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun acceptedInitialDispatchCloseFencesLateEntry() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)

            try {
                assertEquals(listOf(DispatchAttemptKind.Accepted), dispatcher.submissions().map { it.kind })
                assertEquals(1, dispatcher.pendingCount())
                assertEquals(1, fixture.platform.registerCount.get())
                assertEquals(0, fixture.platform.unregisterCount.get())
                assertTrue(fixture.platform.routeEvents().isEmpty())
                assertTrue(observer.changes().isEmpty())
                assertTrue(observer.failures().isEmpty())
                assertEquals(0, observer.completionCount())

                val closeStarted = CountDownLatch(1)
                val closeCompleted = CountDownLatch(1)
                val closeFailure = AtomicReference<Throwable?>()
                val closeThread = startCloseThread(
                    name = "Metrics-Accepted-Initial-Caller-Close",
                    handle = handle,
                    started = closeStarted,
                    completed = closeCompleted,
                    failure = closeFailure,
                )
                assertTrue(closeStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertTrue(closeCompleted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                joinBounded(closeThread)

                assertNull(closeFailure.get())
                assertSame(closeThread, fixture.platform.unregisterThread)
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
                assertEquals(1, dispatcher.pendingCount())
                assertEquals(1, dispatcher.submissions().size)
                assertTrue(fixture.platform.routeEvents().isEmpty())
                assertTrue(observer.changes().isEmpty())
                assertTrue(observer.failures().isEmpty())
                assertEquals(0, observer.completionCount())

                fixture.platform.triggerChanged(fixture.displayId)
                handle.close()
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertEquals(1, dispatcher.pendingCount())
                assertEquals(1, dispatcher.submissions().size)

                val initialTask = dispatcher.enterNext() ?: error("accepted initial task was not retained")
                initialTask.awaitSuccessfulCompletion()

                assertEquals(0, dispatcher.pendingCount())
                assertEquals(1, dispatcher.submissions().size)
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertTrue(fixture.platform.routeEvents().isEmpty())
                assertTrue(observer.changes().isEmpty())
                assertTrue(observer.failures().isEmpty())
                assertEquals(0, observer.completionCount())
                handle.close()
                assertEquals(1, fixture.platform.unregisterCount.get())
            } finally {
                handle.close()
                while (dispatcher.pendingCount() > 0) enterOne(dispatcher)
            }
        }
    }

    private fun assertEarlyValidationLossPublishesUnavailableBeforeRecovery(loseSelection: (Fixture) -> Unit) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = checkNotNull(observer.changes().single())
                val retiredCallback = checkNotNull(fixture.platform.registeredContextCallback)
                val routeCount = fixture.platform.routeEvents().size

                loseSelection(fixture)
                fixture.platform.contextCallbackUnregisterHook = {
                    fixture.platform.contextCallbackUnregisterHook = null
                    fixture.platform.getDisplayOverride = null
                    fixture.platform.isValidOverride = null
                    fixture.platform.displayIdOverride = null
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    // The matching Changed makes refresh pending before retirement can publish unavailable.
                    fixture.platform.triggerChanged(fixture.displayId)
                }

                fixture.platform.triggerChanged(fixture.displayId)
                enterOne(dispatcher)

                assertEquals(listOf(initial, null), observer.changes())
                assertEquals(listOf(retiredCallback), fixture.platform.unregisteredContextCallbacks())
                val invalidTurnGeometryReads = fixture.platform.routeEvents().drop(routeCount).filter {
                    (it == ROUTE_MAXIMUM_BOUNDS) || (it == ROUTE_DISPLAY_CONTEXT)
                }
                assertEquals(emptyList(), invalidTurnGeometryReads, "Invalid turn read geometry")

                enterOne(dispatcher)

                val recovered = CaptureMetrics(800, 600, initial.densityDpi)
                assertEquals(listOf(initial, null, recovered), observer.changes())
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    private fun assertInitialDispatchFailure(
        outcome: DispatchOutcome,
        expectedFailure: Class<out Exception>?,
    ) {
        ControlledNonInlineDispatcher(outcome).use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()

            fixture.platform.registrationAssertion = { fixture.platform.triggerChanged(fixture.displayId) }
            val cleanupFailure = IllegalStateException("listener unregister failed after dispatch refusal")
            if (outcome is DispatchOutcome.Throw) fixture.platform.unregisterFailure = cleanupFailure

            val actual = assertFailsWith<Exception> { fixture.source.subscribe(observer) }

            if (expectedFailure == null) {
                assertIs<IllegalStateException>(actual)
            } else {
                assertTrue(expectedFailure.isInstance(actual))
                val exact = assertIs<DispatchOutcome.Throw>(outcome).failure
                assertSame(exact, actual)
                assertSame(cleanupFailure, actual.suppressed.single())
            }
            assertTrue(observer.changes().isEmpty())
            assertTrue(observer.failures().isEmpty())
            assertTrue(fixture.platform.routeEvents().isEmpty())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            assertEquals(1, dispatcher.submissions().size)
            fixture.platform.triggerChanged(fixture.displayId)
            assertEquals(1, dispatcher.submissions().size)
            assertEquals(0, dispatcher.pendingCount())
        }
    }

    private fun assertRefreshSubmissionFailure(
        outcome: DispatchOutcome,
        expectedFailure: Throwable?,
    ) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)
            enterOne(dispatcher)
            val routeBeforeFailure = fixture.platform.routeEvents()
            dispatcher.enqueue(outcome)

            fixture.platform.triggerChanged(fixture.displayId)

            val failures = observer.failures()
            assertEquals(1, failures.size)
            if (expectedFailure == null) {
                assertIs<IllegalStateException>(failures.single())
            } else {
                assertSame(expectedFailure, failures.single())
            }
            assertEquals(1, observer.changes().size)
            assertEquals(routeBeforeFailure, fixture.platform.routeEvents())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            val expectedKind = if (outcome === DispatchOutcome.Reject) {
                DispatchAttemptKind.Rejected
            } else {
                DispatchAttemptKind.Thrown
            }
            assertEquals(
                listOf(DispatchAttemptKind.Accepted, expectedKind),
                dispatcher.submissions().map { it.kind },
            )
            fixture.platform.triggerChanged(fixture.displayId)
            assertEquals(2, dispatcher.submissions().size)
            assertEquals(0, dispatcher.pendingCount())
            handle.close()
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    private fun startCloseThread(
        name: String,
        handle: AutoCloseable,
        started: CountDownLatch?,
        completed: CountDownLatch,
        failure: AtomicReference<Throwable?>,
    ): Thread = Thread(
        {
            started?.countDown()
            try {
                handle.close()
            } catch (cause: Throwable) {
                failure.set(cause)
            } finally {
                completed.countDown()
            }
        },
        name,
    ).apply {
        isDaemon = true
        start()
    }

    private fun joinBounded(thread: Thread) {
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        assertFalse(thread.isAlive)
    }

    private fun enterOne(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.enterNext() ?: error("expected an accepted built-in Metrics task")
        task.awaitSuccessfulCompletion()
    }

    private class Fixture(dispatcher: ControlledNonInlineDispatcher) {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager: DisplayManager =
            checkNotNull(application.getSystemService(DisplayManager::class.java))
        val displayId: Int = ShadowDisplayManager.addDisplay(DISPLAY_QUALIFIERS)
        val display: Display = checkNotNull(displayManager.getDisplay(displayId))
        val platform = RecordingPlatform()
        val source: BuiltInCaptureMetricsSource = BuiltInCaptureMetricsSource.forFixedDisplay(
            context = application,
            display = display,
            workerDispatcher = dispatcher,
            platform = platform,
        )
    }

    private class RecordingObserver : CaptureMetricsSource.Observer {
        private val gate = Any()
        private val recordedChanges = ArrayList<CaptureMetrics?>()
        private val recordedFailures = ArrayList<Throwable>()
        private var completions = 0

        @Volatile
        var metricsHook: ((CaptureMetrics?) -> Unit)? = null

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            metricsHook?.invoke(metrics)
            synchronized(gate) {
                recordedChanges += metrics
            }
        }

        override fun onComplete() {
            synchronized(gate) { completions++ }
        }

        override fun onFailure(cause: Throwable) {
            synchronized(gate) {
                recordedFailures += cause
            }
        }

        fun changes(): List<CaptureMetrics?> = synchronized(gate) { recordedChanges.toList() }

        fun failures(): List<Throwable> = synchronized(gate) { recordedFailures.toList() }

        fun completionCount(): Int = synchronized(gate) { completions }
    }

    private class RecordingPlatform : BuiltInCaptureMetricsPlatform {
        private val delegate = AndroidBuiltInCaptureMetricsPlatform
        private val routeGate = Any()
        private val recordedRouteEvents = ArrayList<String>()
        private val recordedRouteDisplays = ArrayList<Display>()
        private val recordedApi31WindowContexts = ArrayList<Context>()
        private val recordedUnregisteredContextCallbacks = ArrayList<ComponentCallbacks>()

        @Volatile
        private var resolvedWindowManager: Pair<Context, WindowManager>? = null

        val returnedMainHandler: Handler = Handler(Looper.getMainLooper())
        val registerCount = AtomicInteger()
        val unregisterCount = AtomicInteger()
        val contextCallbackRegisterCount = AtomicInteger()
        val contextCallbackUnregisterCount = AtomicInteger()

        @Volatile
        var registeredListener: DisplayManager.DisplayListener? = null

        @Volatile
        var unregisteredListener: DisplayManager.DisplayListener? = null

        @Volatile
        var unregisterThread: Thread? = null

        @Volatile
        var registeredWindowContext: Context? = null

        @Volatile
        var registeredContextCallback: ComponentCallbacks? = null

        @Volatile
        var unregisteredWindowContext: Context? = null

        @Volatile
        var unregisteredContextCallback: ComponentCallbacks? = null

        @Volatile
        var registrationFailure: Exception? = null

        @Volatile
        var unregisterFailure: Exception? = null

        @Volatile
        var maximumBoundsFailure: Exception? = null

        @Volatile
        var maximumBoundsOverride: (() -> Rect)? = null

        @Volatile
        var realSizeOverride: (() -> Point)? = null

        @Volatile
        var displayContextOverride: ((Context, Display) -> Context)? = null

        @Volatile
        var registrationAssertion: ((Handler) -> Unit)? = null

        @Volatile
        var unregisterHook: (() -> Unit)? = null

        @Volatile
        var maximumBoundsHook: (() -> Unit)? = null

        @Volatile
        var contextCallbackRegistrationHook: (() -> Unit)? = null

        @Volatile
        var contextCallbackRegistrationFailure: Exception? = null

        @Volatile
        var contextCallbackUnregisterHook: (() -> Unit)? = null

        @Volatile
        var contextCallbackUnregisterFailure: Exception? = null

        @Volatile
        var displayIdOverride: ((Display) -> Int)? = null

        @Volatile
        var isValidOverride: ((Display) -> Boolean)? = null

        @Volatile
        var getDisplayOverride: ((DisplayManager, Int) -> Display?)? = null

        override val sdkInt: Int
            get() = Build.VERSION.SDK_INT

        override fun mainHandler(): Handler = returnedMainHandler

        override fun displayId(display: Display): Int =
            displayIdOverride?.invoke(display) ?: delegate.displayId(display)

        override fun isValid(display: Display): Boolean =
            isValidOverride?.invoke(display) ?: delegate.isValid(display)

        override fun getDisplay(displayManager: DisplayManager, displayId: Int): Display? {
            val lookup = getDisplayOverride ?: return delegate.getDisplay(displayManager, displayId)
            return lookup(displayManager, displayId)
        }

        override fun registerDisplayListener(
            displayManager: DisplayManager,
            listener: DisplayManager.DisplayListener,
            handler: Handler,
        ) {
            registerCount.incrementAndGet()
            registeredListener = listener
            registrationAssertion?.invoke(handler)
            registrationFailure?.let { throw it }
        }

        override fun unregisterDisplayListener(
            displayManager: DisplayManager,
            listener: DisplayManager.DisplayListener,
        ) {
            unregisterCount.incrementAndGet()
            unregisteredListener = listener
            unregisterThread = Thread.currentThread()
            unregisterHook?.invoke()
            unregisterFailure?.let { throw it }
        }

        override fun createDisplayContext(applicationContext: Context, display: Display): Context {
            recordRoute(ROUTE_DISPLAY_CONTEXT, display)
            return displayContextOverride?.invoke(applicationContext, display)
                ?: delegate.createDisplayContext(applicationContext, display)
        }

        override fun createApi31WindowContext(applicationContext: Context, display: Display): Context {
            recordRoute(ROUTE_API_31_WINDOW_CONTEXT, display)
            return delegate.createApi31WindowContext(applicationContext, display).also { context ->
                synchronized(routeGate) {
                    recordedApi31WindowContexts += context
                }
            }
        }

        override fun registerWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
            recordRoute(ROUTE_CONTEXT_CALLBACK_REGISTER)
            contextCallbackRegisterCount.incrementAndGet()
            registeredWindowContext = windowContext
            registeredContextCallback = callback
            contextCallbackRegistrationHook?.invoke()
            contextCallbackRegistrationFailure?.let { throw it }
        }

        override fun unregisterWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
            contextCallbackUnregisterCount.incrementAndGet()
            unregisteredWindowContext = windowContext
            unregisteredContextCallback = callback
            synchronized(routeGate) {
                recordedUnregisteredContextCallbacks += callback
            }
            contextCallbackUnregisterHook?.invoke()
            contextCallbackUnregisterFailure?.let { throw it }
        }

        override fun windowManager(windowContext: Context): WindowManager {
            recordRoute(ROUTE_WINDOW_MANAGER)
            return delegate.windowManager(windowContext).also { manager ->
                resolvedWindowManager = windowContext to manager
            }
        }

        override fun maximumWindowBounds(windowManager: WindowManager): Rect {
            recordRoute(ROUTE_MAXIMUM_BOUNDS)
            val (context, manager) = checkNotNull(resolvedWindowManager)
            assertSame(registeredWindowContext, context)
            assertSame(manager, windowManager)
            maximumBoundsHook?.invoke()
            maximumBoundsFailure?.let { throw it }
            maximumBoundsOverride?.let { return it() }
            return delegate.maximumWindowBounds(windowManager)
        }

        override fun getRealSize(display: Display, point: Point) {
            recordRoute(ROUTE_REAL_SIZE, display)
            val overridden = realSizeOverride?.invoke()
            if (overridden != null) {
                point.set(overridden.x, overridden.y)
            } else {
                delegate.getRealSize(display, point)
            }
        }

        fun triggerChanged(displayId: Int) {
            checkNotNull(registeredListener).onDisplayChanged(displayId)
        }

        fun triggerAdded(displayId: Int) {
            checkNotNull(registeredListener).onDisplayAdded(displayId)
        }

        fun triggerRemoved(displayId: Int) {
            checkNotNull(registeredListener).onDisplayRemoved(displayId)
        }

        fun triggerContextConfigurationChanged(callback: ComponentCallbacks? = registeredContextCallback) {
            checkNotNull(callback).onConfigurationChanged(Configuration())
        }

        fun routeEvents(): List<String> = synchronized(routeGate) { recordedRouteEvents.toList() }

        fun routeDisplays(): List<Display> = synchronized(routeGate) { recordedRouteDisplays.toList() }

        fun api31WindowContextCount(): Int = synchronized(routeGate) { recordedApi31WindowContexts.size }

        fun unregisteredContextCallbacks(): List<ComponentCallbacks> =
            synchronized(routeGate) { recordedUnregisteredContextCallbacks.toList() }

        private fun recordRoute(name: String, display: Display? = null) {
            synchronized(routeGate) {
                recordedRouteEvents += name
                display?.let { recordedRouteDisplays += it }
            }
        }
    }

    private companion object {
        const val DISPLAY_QUALIFIERS = "w640dp-h480dp-mdpi"
        const val DENSITY_CHANGED_QUALIFIERS = "w640dp-h480dp-hdpi"
        const val REPLACEMENT_DISPLAY_QUALIFIERS = "w320dp-h240dp-hdpi"
        const val ROUTE_REAL_SIZE = "getRealSize"
        const val ROUTE_DISPLAY_CONTEXT = "createDisplayContext"
        const val ROUTE_API_31_WINDOW_CONTEXT = "createApi31WindowContext"
        const val ROUTE_CONTEXT_CALLBACK_REGISTER = "registerWindowContextCallback"
        const val ROUTE_WINDOW_MANAGER = "windowManager"
        const val ROUTE_MAXIMUM_BOUNDS = "maximumWindowBounds"
        const val TIMEOUT_SECONDS = 5L
    }
}
