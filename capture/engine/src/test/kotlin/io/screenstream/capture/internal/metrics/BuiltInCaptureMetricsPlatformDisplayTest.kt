package io.screenstream.capture.internal.metrics

import android.app.Application
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchOutcome
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import java.lang.management.ManagementFactory
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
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
    fun selectedDisplayPublishesItsApiBandMetricsAndRefreshesDensity() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val usesWindowContext = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val fixture = Fixture(dispatcher, useDefaultDisplay = !usesWindowContext)
            val platform = fixture.platform
            val observer = RecordingObserver()
            val applicationDensity = fixture.application.resources.configuration.densityDpi
            val otherDisplay = CaptureMetrics(300, 200, 320)
            setLegacySamples(fixture, listOf(CaptureMetrics(640, 480, applicationDensity)), otherDisplay)
            platform.maximumBoundsForDisplay = { display ->
                if (display === fixture.display) Rect(0, 0, 480, 320) else Rect(0, 0, 300, 200)
            }

            fixture.source.subscribe(observer).use {
                drain(dispatcher)
                val initial = if (usesWindowContext) {
                    CaptureMetrics(480, 320, 160)
                } else {
                    CaptureMetrics(640, 480, applicationDensity)
                }
                assertEquals(listOf(initial), observer.changes())

                val changedSamples = if (usesWindowContext) {
                    platform.maximumBoundsForDisplay = { display ->
                        if (display === fixture.display) Rect(0, 0, 600, 400) else Rect(0, 0, 300, 200)
                    }
                    ShadowDisplayManager.changeDisplay(fixture.displayId, DENSITY_CHANGED_QUALIFIERS)
                    listOf(CaptureMetrics(600, 400, 240))
                } else {
                    val samples = listOf(
                        CaptureMetrics(720, 520, applicationDensity + 80),
                        CaptureMetrics(960, 680, applicationDensity + 96),
                    )
                    setLegacySamples(fixture, samples, otherDisplay)
                    samples
                }
                platform.triggerChanged(fixture.displayId)
                drain(dispatcher)

                val changes = observer.changes()
                assertEquals(listOf(initial), changes.dropLast(1))
                val changed = assertIs<CaptureMetrics>(changes.last())
                assertTrue(changed in changedSamples, "Expected one complete selected-display sample: $changes")
                assertTrue(observer.failures().isEmpty())

                if (!usesWindowContext) {
                    // The application configuration must remain a distinct input from the refreshed display sample.
                    check(initial.densityDpi == fixture.application.resources.configuration.densityDpi)
                }
            }
            assertSame(platform.registeredListener, platform.unregisteredListener)
            assertEquals(1, platform.unregisterCount.get())
            if (usesWindowContext) {
                val callback = checkNotNull(platform.registeredContextCallback)
                assertEquals(1, platform.unregisteredContextCallbacks().count { it === callback })
                assertSame(callback, platform.unregisteredContextCallback)
                assertSame(platform.registeredWindowContext, platform.unregisteredWindowContext)
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun displayChangeDuringFirstReadPublishesTheNewTuple() {
        assertChangeDuringFirstRead { it.platform.triggerChanged(it.displayId) }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun contextChangeDuringFirstReadPublishesTheNewTuple() {
        assertChangeDuringFirstRead { it.platform.triggerContextConfigurationChanged() }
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

            fixture.source.subscribe(observer).use {
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)

                assertEquals(listOf(registrationFailure), observer.failures())
                assertTrue(observer.changes().isEmpty())
                assertEquals(0, observer.completionCount())
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
        }

        assertInitialDispatchFailure(DispatchOutcome.Reject)
        assertInitialDispatchFailure(DispatchOutcome.Throw(IllegalArgumentException("initial dispatch failed")))
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun initialReentrantDispatchEscapesSubscribeAfterExactCleanup() {
        val dispatchFailure = IllegalArgumentException("reentrant dispatcher then threw")
        val outcomes = listOf(DispatchOutcome.Accept, DispatchOutcome.Reject, DispatchOutcome.Throw(dispatchFailure))
        for (outcome in outcomes) {
            var reenterNext = true
            ControlledNonInlineDispatcher(afterOutcomeSelected = { task ->
                if (reenterNext) {
                    reenterNext = false
                    task.run()
                }
            }).use { dispatcher ->
                val fixture = Fixture(dispatcher)
                val observer = RecordingObserver()
                val cleanupFailure = IllegalStateException("listener unregister failed")
                fixture.platform.unregisterFailure = cleanupFailure
                dispatcher.enqueue(outcome)

                val failure = assertFailsWith<IllegalStateException> { fixture.source.subscribe(observer) }

                assertSame(cleanupFailure, failure.suppressed.single())
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertNoCallbacks(observer)
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun laterReentrantDispatchEscapesWithoutObserverNotification() {
        var reenterNext = false
        ControlledNonInlineDispatcher(afterOutcomeSelected = { task ->
            if (reenterNext) {
                reenterNext = false
                task.run()
            }
        }).use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

            fixture.source.subscribe(observer).use {
                drain(dispatcher)
                val initial = assertIs<CaptureMetrics>(observer.changes().single())
                reenterNext = true

                assertFailsWith<IllegalStateException> { fixture.platform.triggerChanged(fixture.displayId) }
                drain(dispatcher)

                assertEquals(initial, observer.changes().first())
                assertTrue(observer.failures().isEmpty())
                assertEquals(0, observer.completionCount())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun fatalInitialDispatchWakesEarlyWorkerAndFencesUnpublishedSubscription() {
        val preservedSuppressed = IllegalStateException("preexisting diagnostic")
        val dispatchFailure = AssertionError("initial dispatch failed after handing off the wrapper").apply {
            addSuppressed(preservedSuppressed)
        }
        val wrapperFailure = AtomicReference<Throwable?>()
        val wrapper = AtomicReference<Thread>()
        ControlledNonInlineDispatcher(afterOutcomeSelected = startWrapper@{ task ->
            if (wrapper.get() != null) return@startWrapper
            val worker = Thread({
                try {
                    task.run()
                } catch (failure: Throwable) {
                    wrapperFailure.set(failure)
                }
            }, "Metrics-Unaccepted-Initial-Wrapper").apply { isDaemon = true }
            wrapper.set(worker)
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            while (worker.state != Thread.State.WAITING) {
                check(worker.isAlive && (System.nanoTime() < deadline)) { "Wrapper did not await dispatch acceptance" }
                Thread.yield()
            }
        }).use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            dispatcher.enqueue(DispatchOutcome.Throw(dispatchFailure))

            assertSame(dispatchFailure, assertFailsWith<AssertionError> { fixture.source.subscribe(observer) })
            joinBounded(checkNotNull(wrapper.get()))
            fixture.platform.triggerChanged(fixture.displayId)
            drain(dispatcher)

            assertSame(preservedSuppressed, dispatchFailure.suppressed.single())
            assertNull(wrapperFailure.get())
            assertNoCallbacks(observer)
        }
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
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun fatalRefreshDispatchFencesObservationAndKeepsCloseWithReturnedHandle() {
        val dispatchFailure = AssertionError("refresh dispatch failed")
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                drain(dispatcher)
                val initial = assertIs<CaptureMetrics>(observer.changes().single())
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                val listener = checkNotNull(fixture.platform.registeredListener)
                val callback = checkNotNull(fixture.platform.registeredContextCallback)
                val context = checkNotNull(fixture.platform.registeredWindowContext)
                dispatcher.enqueue(DispatchOutcome.Throw(dispatchFailure))

                assertSame(dispatchFailure, assertFailsWith<AssertionError> {
                    fixture.platform.triggerChanged(fixture.displayId)
                })
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)

                assertEquals(listOf(initial), observer.changes())
                assertTrue(observer.failures().isEmpty())
                assertEquals(0, observer.completionCount())
                handle.close()
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(listener, fixture.platform.unregisteredListener)
                assertEquals(listOf(callback), fixture.platform.unregisteredContextCallbacks())
                assertSame(context, fixture.platform.unregisteredWindowContext)
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertEquals(1, fixture.platform.contextCallbackUnregisterCount.get())
        }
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

                fixture.platform.maximumBoundsFailure = null
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertTrue(observer.changes().isEmpty())
                assertSame(readFailure, observer.failures().single())
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun invalidationDuringRefreshPublishesUnavailableBeforeRecovery() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val displayAvailable = AtomicBoolean(true)
            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            fixture.platform.isValidOverride = { displayAvailable.get() }
            fixture.platform.getDisplayOverride = { manager, id ->
                if (displayAvailable.get()) manager.getDisplay(id) else null
            }
            fixture.platform.maximumBoundsOverride = {
                readEntered.countDown()
                check(allowReadReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Held metrics read was not released"
                }
                Rect(0, 0, 640, 480)
            }
            fixture.source.subscribe(observer).use {
                val initialTask = checkNotNull(dispatcher.enterNext())
                val retiredCallback = try {
                    assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    val callback = checkNotNull(fixture.platform.registeredContextCallback)
                    displayAvailable.set(false)
                    fixture.platform.triggerRemoved(fixture.displayId)
                    callback
                } finally {
                    allowReadReturn.countDown()
                    initialTask.awaitSuccessfulCompletion()
                }

                drain(dispatcher)
                assertEquals(listOf<CaptureMetrics?>(null), observer.changes())
                assertEquals(listOf(retiredCallback), fixture.platform.unregisteredContextCallbacks())
                assertEquals(0, fixture.platform.unregisterCount.get())

                displayAvailable.set(true)
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                fixture.platform.triggerAdded(fixture.displayId)
                drain(dispatcher)

                assertEquals(listOf(null, CaptureMetrics(800, 600, 160)), observer.changes())
                assertTrue(observer.failures().isEmpty())
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun windowContextConfigurationRefreshesMetricsWithoutDisplayEvent() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val handle = fixture.source.subscribe(observer)

            enterOne(dispatcher)
            val initial = checkNotNull(observer.changes().single())
            val callback = checkNotNull(fixture.platform.registeredContextCallback)
            assertEquals(CaptureMetrics(640, 480, initial.densityDpi), initial)

            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
            fixture.platform.triggerContextConfigurationChanged(callback)
            drain(dispatcher)

            assertEquals(
                listOf(initial, CaptureMetrics(800, 600, initial.densityDpi)),
                observer.changes(),
            )
            assertTrue(observer.failures().isEmpty())
            handle.close()
            assertEquals(1, fixture.platform.unregisteredContextCallbacks().count { it === callback })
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
                fixture.platform.realMetricsOverride = { _, metrics ->
                    val bounds = read()
                    metrics.widthPixels = bounds.width()
                    metrics.heightPixels = bounds.height()
                    metrics.densityDpi = 160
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
            drain(dispatcher)
            assertEquals(
                listOf(initial, CaptureMetrics(900, 700, initial.densityDpi)),
                observer.changes(),
            )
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
            assertEquals(listOf(initial, null, CaptureMetrics(800, 600, initial.densityDpi)), observer.changes())
            val currentCallback = checkNotNull(fixture.platform.registeredContextCallback)
            val currentContext = checkNotNull(fixture.platform.registeredWindowContext)
            assertEquals(listOf(oldCallback), fixture.platform.unregisteredContextCallbacks())

            val beforeNewChange = observer.changes()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 920, 680) }
            fixture.platform.triggerContextConfigurationChanged(oldCallback)
            drain(dispatcher)
            assertEquals(beforeNewChange, observer.changes())

            fixture.platform.triggerContextConfigurationChanged(currentCallback)
            drain(dispatcher)
            val afterNewChange = beforeNewChange + CaptureMetrics(920, 680, initial.densityDpi)
            assertEquals(afterNewChange, observer.changes())

            handle.close()
            assertSame(currentContext, fixture.platform.unregisteredWindowContext)
            assertSame(currentCallback, fixture.platform.unregisteredContextCallback)
            assertEquals(listOf(oldCallback, currentCallback), fixture.platform.unregisteredContextCallbacks())
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 1040, 760) }
            fixture.platform.triggerContextConfigurationChanged(currentCallback)
            drain(dispatcher)
            assertEquals(afterNewChange, observer.changes())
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
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = checkNotNull(observer.changes().single())
                val retiredCallback = checkNotNull(fixture.platform.registeredContextCallback)
                fixture.platform.getDisplayOverride = { _, _ -> null }
                fixture.platform.contextCallbackUnregisterHook = {
                    fixture.platform.contextCallbackUnregisterHook = null
                    fixture.platform.getDisplayOverride = null
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    // The matching Changed makes refresh pending before retirement can publish unavailable.
                    fixture.platform.triggerChanged(fixture.displayId)
                }

                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)

                val recovered = CaptureMetrics(800, 600, initial.densityDpi)
                assertEquals(listOf(initial, null, recovered), observer.changes())
                assertEquals(listOf(retiredCallback), fixture.platform.unregisteredContextCallbacks())
                assertTrue(observer.failures().isEmpty())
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
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    displayValid.set(true)
                    // Only a matching Changed arrives during retirement. No Remove or Add supplies invalidation.
                    fixture.platform.triggerChanged(fixture.displayId)
                } finally {
                    allowUnregisterReturn.countDown()
                }
                lostEpochTask.awaitSuccessfulCompletion()
                fixture.platform.contextCallbackUnregisterHook = null

                drain(dispatcher)
                assertEquals(listOf(retiredCallback), fixture.platform.unregisteredContextCallbacks())
                assertEquals(listOf(initial, null, CaptureMetrics(800, 600, initial.densityDpi)), observer.changes())
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R])
    fun legacySnapshotIsDiscardedWhenDisplayLosesValidityDuringRead() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val displayValid = AtomicBoolean(true)
            fixture.platform.isValidOverride = { displayValid.get() }

            fixture.source.subscribe(observer).use {
                enterOne(dispatcher)
                val initial = checkNotNull(observer.changes().single())
                fixture.platform.realMetricsOverride = { _, metrics ->
                    metrics.widthPixels = 800
                    metrics.heightPixels = 600
                    metrics.densityDpi = 240
                    displayValid.set(false)
                }
                fixture.platform.triggerChanged(fixture.displayId)
                enterOne(dispatcher)
                assertEquals(listOf(initial, null), observer.changes())

                displayValid.set(true)
                fixture.platform.realMetricsOverride = { _, metrics ->
                    metrics.widthPixels = 1024
                    metrics.heightPixels = 768
                    metrics.densityDpi = 320
                }
                enterOne(dispatcher)
                assertEquals(listOf(initial, null, CaptureMetrics(1024, 768, 320)), observer.changes())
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
                    fixture.platform.contextCallbackUnregisterFailure =
                        IllegalStateException("deferred unregister failed")
                    exact
                } finally {
                    allowRegistrationReturn.countDown()
                    initialTask.awaitSuccessfulCompletion()
                }

                val platform = fixture.platform
                assertEquals(listOf(callback), platform.unregisteredContextCallbacks())
                assertSame(platform.registeredWindowContext, platform.unregisteredWindowContext)
                platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                platform.triggerContextConfigurationChanged(callback)
                drain(dispatcher)
                handle.close()
                assertNoCallbacks(observer)
            }
            assertEquals(1, fixture.platform.contextCallbackUnregisterCount.get())
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun closeDuringDisplayValidationFencesPublicationAndCallbackRegistration() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val validationEntered = CountDownLatch(1)
            val allowValidationReturn = CountDownLatch(1)
            fixture.platform.getDisplayOverride = { manager, id ->
                validationEntered.countDown()
                check(allowValidationReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Display validation was not released"
                }
                manager.getDisplay(id)
            }

            fixture.source.subscribe(observer).use { handle ->
                val initialTask = checkNotNull(dispatcher.enterNext())
                try {
                    assertTrue(validationEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    handle.close()
                } finally {
                    allowValidationReturn.countDown()
                    initialTask.awaitSuccessfulCompletion()
                }

                assertNull(fixture.platform.registeredContextCallback)
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertNoCallbacks(observer)
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun closeDuringWindowContextCreationFencesPublicationAndCallbackRegistration() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val contextCreated = CountDownLatch(1)
            val allowCreationReturn = CountDownLatch(1)
            fixture.platform.windowContextCreatedHook = {
                contextCreated.countDown()
                check(allowCreationReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "WindowContext creation was not released"
                }
            }
            fixture.source.subscribe(observer).use { handle ->
                val initial = checkNotNull(dispatcher.enterNext())
                try {
                    assertTrue(contextCreated.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    handle.close()
                } finally {
                    allowCreationReturn.countDown()
                    initial.awaitSuccessfulCompletion()
                }

                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertNoCallbacks(observer)
                assertNull(fixture.platform.registeredContextCallback)
                assertTrue(fixture.platform.unregisteredContextCallbacks().isEmpty())
                assertEquals(1, fixture.platform.unregisterCount.get())
                assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            }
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
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertSame(registrationFailure, observer.failures().single())
                assertTrue(observer.changes().isEmpty())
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
            drain(dispatcher)
            assertEquals(listOf(CaptureMetrics(640, 480, 160), null), observer.changes())

            retainedValid.set(true)
            associatedDisplay.set(replacementDisplay)
            platform.triggerAdded(replacementDisplayId)
            drain(dispatcher)
            assertEquals(listOf(CaptureMetrics(640, 480, 160), null), observer.changes())

            platform.triggerAdded(retainedDisplayId)
            drain(dispatcher)

            assertEquals(
                listOf(CaptureMetrics(640, 480, 160), null, CaptureMetrics(640, 480, 160)),
                observer.changes(),
            )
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
                val closeThread = startCloseThread(
                    name = "Metrics-Caller-Close",
                    handle = handle,
                    failure = callerFailure,
                )
                caller = closeThread
                awaitMonitorContention(closeThread, checkNotNull(refresh.enteredThread))
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowUnregisterReturn.countDown()
                caller?.let(::joinBounded)
                refresh.awaitSuccessfulCompletion()
            }

            assertSame(unregisterFailure, callerFailure.get())
            assertSame(unregisterFailure, assertFailsWith(unregisterFailure::class) { handle.close() })
            assertSame(readFailure, observer.failures().single())
            assertEquals(listOf(initial), observer.changes())
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            fixture.platform.maximumBoundsFailure = null
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.triggerChanged(fixture.displayId)
            drain(dispatcher)
            assertEquals(listOf(initial), observer.changes())
            assertSame(readFailure, observer.failures().single())
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun fatalUnregisterSharesCloseFailureAndWaitingDrainReleasesWithoutRethrow() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)
            val unregisterFailure = AssertionError("display listener unregistration failed")
            val unregisterEntered = CountDownLatch(1)
            val allowUnregisterThrow = CountDownLatch(1)
            fixture.platform.unregisterHook = {
                unregisterEntered.countDown()
                check(allowUnregisterThrow.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Listener unregistration was not released"
                }
                throw unregisterFailure
            }

            val callerFailure = AtomicReference<Throwable?>()
            val caller = startCloseThread(
                name = "Metrics-Fatal-Caller-Close",
                handle = handle,
                failure = callerFailure,
            )
            val drain = try {
                assertTrue(unregisterEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val task = checkNotNull(dispatcher.enterNext())
                assertTrue(task.awaitEntered())
                val worker = checkNotNull(task.enteredThread)
                awaitMonitorContention(worker, caller)
                task
            } finally {
                allowUnregisterThrow.countDown()
                joinBounded(caller)
            }

            assertSame(unregisterFailure, callerFailure.get())
            drain.awaitSuccessfulCompletion()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.triggerChanged(fixture.displayId)
            drain(dispatcher)
            assertSame(unregisterFailure, assertFailsWith<AssertionError> { handle.close() })

            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
            assertNoCallbacks(observer)
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S])
    fun fatalUnregisterEscapesDrainThatOwnsCleanupAndIsRecordedForClose() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val handle = fixture.source.subscribe(observer)
            val refreshFailure = IllegalStateException("metrics refresh failed")
            val unregisterFailure = AssertionError("display listener unregistration failed")
            fixture.platform.maximumBoundsFailure = refreshFailure
            fixture.platform.unregisterHook = { throw unregisterFailure }

            val drain = checkNotNull(dispatcher.enterNext())
            assertSame(unregisterFailure, drain.awaitCompletion())
            assertSame(unregisterFailure, assertFailsWith<AssertionError> { handle.close() })
            fixture.platform.maximumBoundsFailure = null
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.triggerChanged(fixture.displayId)
            drain(dispatcher)

            assertEquals(listOf(refreshFailure), observer.failures())
            assertTrue(observer.changes().isEmpty())
            assertEquals(1, fixture.platform.unregisterCount.get())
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
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            val closeCompleted = CountDownLatch(1)
            val closeFailure = AtomicReference<Throwable?>()
            val closeThread = startCloseThread(
                name = "Metrics-Nonwaiting-Close",
                handle = handle,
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
            drain(dispatcher)
            assertEquals(1, observer.changes().size)
            assertTrue(observer.failures().isEmpty())
            assertEquals(1, fixture.platform.unregisterCount.get())
            handle.close()
            assertEquals(1, fixture.platform.unregisterCount.get())
        }
    }

    // Verification: MET-01
    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun retiringOneDefaultDisplayOwnerLeavesTheOtherOwnerLive() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val platform = RecordingPlatform()
        platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

        ControlledNonInlineDispatcher(DispatchOutcome.Reject).use { publicDispatcher ->
            val source = BuiltInCaptureMetricsSource.forDefaultDisplay(
                context = application,
                workerDispatcher = publicDispatcher,
                platform = platform,
            )
            val selection = SessionMetricsSourceSelection.DefaultDisplay(source)

            ControlledNonInlineDispatcher().use { firstDispatcher ->
                ControlledNonInlineDispatcher().use { secondDispatcher ->
                    lateinit var first: SessionMetricsOwner
                    lateinit var second: SessionMetricsOwner
                    val firstReports = ArrayList<CaptureMetrics?>()
                    val secondReports = ArrayList<CaptureMetrics?>()
                    first = SessionMetricsOwner(
                        firstDispatcher,
                        selection,
                        requestControlTurn = { firstReports += first.readSnapshot().metrics },
                    )
                    second = SessionMetricsOwner(
                        secondDispatcher,
                        selection,
                        requestControlTurn = { secondReports += second.readSnapshot().metrics },
                    )
                    val initialMetrics = CaptureMetrics(640, 480, 160)
                    val changedMetrics = CaptureMetrics(900, 600, 160)

                    try {
                        first.requestAttachment()
                        drain(firstDispatcher)
                        val firstReady = first.readSnapshot()
                        assertEquals(initialMetrics, firstReady.metrics)
                        assertTrue(firstReady.isReady())
                        assertNull(firstReady.failure)
                        val firstListener = checkNotNull(platform.registeredListener)

                        second.requestAttachment()
                        drain(secondDispatcher)
                        val secondReady = second.readSnapshot()
                        assertEquals(initialMetrics, secondReady.metrics)
                        assertTrue(secondReady.isReady())
                        assertNull(secondReady.failure)
                        val secondListener = checkNotNull(platform.registeredListener)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), firstReports)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), secondReports)

                        first.retire()
                        assertFalse(first.readSnapshot().isReady())
                        drain(firstDispatcher)
                        assertEquals(listOf(firstListener), platform.unregisteredListeners())

                        val settledMetrics = first.readSnapshot().metrics
                        first.retire()
                        platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                        firstListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                        secondListener.onDisplayChanged(Display.DEFAULT_DISPLAY)
                        drain(firstDispatcher)
                        drain(secondDispatcher)
                        val retired = first.readSnapshot()
                        assertEquals(settledMetrics, retired.metrics)
                        assertFalse(retired.isReady())
                        assertNull(retired.failure)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics), firstReports)
                        assertEquals(listOf<CaptureMetrics?>(initialMetrics, changedMetrics), secondReports)
                        val survivor = second.readSnapshot()
                        assertEquals(changedMetrics, survivor.metrics)
                        assertTrue(survivor.isReady())
                        assertNull(survivor.failure)

                        second.retire()
                        drain(secondDispatcher)
                        assertEquals(listOf(firstListener, secondListener), platform.unregisteredListeners())
                    } finally {
                        first.retire()
                        second.retire()
                        drain(firstDispatcher)
                        drain(secondDispatcher)
                    }
                }
            }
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
                drain(ownerDispatcher)

                val failed = offered.single()
                assertSame(dispatchFailure, failed.failure)
                assertNull(failed.metrics)
                assertFalse(failed.isReady())
                val platform = fixture.platform
                val listener = checkNotNull(platform.registeredListener)
                assertEquals(listOf(listener), platform.unregisteredListeners())
                platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                platform.triggerChanged(fixture.displayId)
                drain(publicDispatcher)
                drain(ownerDispatcher)
                assertSame(dispatchFailure, offered.single().failure)
                owner.retire()
                drain(ownerDispatcher)
                assertEquals(listOf(listener), platform.unregisteredListeners())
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
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }

            fixture.source.subscribe(observer).use { handle ->
                assertNoCallbacks(observer)
                val closeCompleted = CountDownLatch(1)
                val closeFailure = AtomicReference<Throwable?>()
                val closeThread = startCloseThread(
                    name = "Metrics-Accepted-Initial-Caller-Close",
                    handle = handle,
                    failure = closeFailure,
                    completed = closeCompleted,
                )
                try {
                    assertTrue(closeCompleted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    assertNull(closeFailure.get())
                    assertEquals(1, fixture.platform.unregisterCount.get())
                    assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
                } finally {
                    // Release the accepted work even on failure, then join any close still in progress.
                    try {
                        enterOne(dispatcher)
                        drain(dispatcher)
                    } finally {
                        joinBounded(closeThread)
                    }
                }

                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)
                assertNoCallbacks(observer)
                handle.close()
                assertEquals(1, fixture.platform.unregisterCount.get())
            }
        }
    }

    private fun assertInitialDispatchFailure(outcome: DispatchOutcome) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.registrationHook = { fixture.platform.triggerChanged(fixture.displayId) }
            fixture.platform.unregisterHook = { fixture.platform.triggerChanged(fixture.displayId) }
            val cleanupFailure = IllegalStateException("listener unregister failed after dispatch refusal")
            if (outcome is DispatchOutcome.Throw) fixture.platform.unregisterFailure = cleanupFailure
            dispatcher.enqueue(outcome)

            val actual = assertFailsWith<Exception> { fixture.source.subscribe(observer) }

            if (outcome is DispatchOutcome.Throw) {
                assertSame(outcome.failure, actual)
                assertSame(cleanupFailure, actual.suppressed.single())
            } else {
                assertIs<IllegalStateException>(actual)
            }
            fixture.platform.triggerChanged(fixture.displayId)
            drain(dispatcher)
            assertNoCallbacks(observer)
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
        }
    }

    private fun assertRefreshSubmissionFailure(outcome: DispatchOutcome, expectedFailure: Throwable?) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                drain(dispatcher)
                val initial = assertIs<CaptureMetrics>(observer.changes().single())
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                dispatcher.enqueue(outcome)

                fixture.platform.triggerChanged(fixture.displayId)
                fixture.platform.triggerChanged(fixture.displayId)
                drain(dispatcher)

                val failure = observer.failures().single()
                if (expectedFailure == null) {
                    assertIs<IllegalStateException>(failure)
                } else {
                    assertSame(expectedFailure, failure)
                }
                assertEquals(listOf(initial), observer.changes())
                assertEquals(0, observer.completionCount())
            }
            assertEquals(1, fixture.platform.unregisterCount.get())
            assertSame(fixture.platform.registeredListener, fixture.platform.unregisteredListener)
        }
    }

    private fun assertChangeDuringFirstRead(notifyChange: (Fixture) -> Unit) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = Fixture(dispatcher)
            val observer = RecordingObserver()
            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            val beforeChange = CaptureMetrics(640, 480, 160)
            val afterChange = CaptureMetrics(900, 600, 160)

            fun holdFirstRead() {
                readEntered.countDown()
                check(allowReadReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "First metrics read was not released"
                }
            }

            fixture.platform.maximumBoundsOverride = {
                holdFirstRead()
                Rect(0, 0, beforeChange.widthPx, beforeChange.heightPx)
            }
            fixture.platform.realMetricsOverride = { _, metrics ->
                holdFirstRead()
                metrics.setTuple(beforeChange)
            }

            fixture.source.subscribe(observer).use {
                val initial = checkNotNull(dispatcher.enterNext())
                try {
                    assertTrue(readEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, afterChange.widthPx, afterChange.heightPx) }
                    fixture.platform.realMetricsOverride = { _, metrics -> metrics.setTuple(afterChange) }
                    notifyChange(fixture)
                } finally {
                    allowReadReturn.countDown()
                    initial.awaitSuccessfulCompletion()
                }

                drain(dispatcher)
                assertEquals(listOf(afterChange), observer.changes())
                assertTrue(observer.failures().isEmpty())
            }
        }
    }

    private fun setLegacySamples(fixture: Fixture, samples: List<CaptureMetrics>, otherDisplay: CaptureMetrics) {
        // A refresh may make more than one framework call. The fixture makes mixed-generation tuples distinguishable.
        var sampleIndex = 0
        fixture.platform.realMetricsOverride = { display, metrics ->
            val sample = if (display === fixture.display) samples[sampleIndex++ % samples.size] else otherDisplay
            metrics.setTuple(sample)
        }
    }

    private fun DisplayMetrics.setTuple(metrics: CaptureMetrics) {
        widthPixels = metrics.widthPx
        heightPixels = metrics.heightPx
        densityDpi = metrics.densityDpi
    }

    private fun assertNoCallbacks(observer: RecordingObserver) {
        assertTrue(observer.changes().isEmpty())
        assertTrue(observer.failures().isEmpty())
        assertEquals(0, observer.completionCount())
    }

    private fun startCloseThread(
        name: String,
        handle: AutoCloseable,
        failure: AtomicReference<Throwable?>,
        completed: CountDownLatch? = null,
    ): Thread = Thread(
        {
            try {
                handle.close()
            } catch (cause: Throwable) {
                failure.set(cause)
            } finally {
                completed?.countDown()
            }
        },
        name,
    ).apply {
        isDaemon = true
        start()
    }

    private fun awaitMonitorContention(waiter: Thread, owner: Thread) {
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (true) {
            val info = threads.getThreadInfo(waiter.id, 0)
            if (info?.threadState == Thread.State.BLOCKED && info.lockOwnerId == owner.id) return
            check(waiter.isAlive && (System.nanoTime() - deadline < 0L)) {
                "Contender did not block on the held cleanup lock"
            }
            Thread.yield()
        }
    }

    private fun joinBounded(thread: Thread) {
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        assertFalse(thread.isAlive)
    }

    private fun enterOne(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.enterNext() ?: error("expected an accepted built-in Metrics task")
        task.awaitSuccessfulCompletion()
    }

    private fun drain(dispatcher: ControlledNonInlineDispatcher) {
        repeat(16) {
            val task = dispatcher.enterNext() ?: return
            task.awaitSuccessfulCompletion()
        }
        check(dispatcher.pendingCount() == 0) { "Metrics work did not drain" }
    }

    private class Fixture(dispatcher: ControlledNonInlineDispatcher, useDefaultDisplay: Boolean = false) {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager: DisplayManager =
            checkNotNull(application.getSystemService(DisplayManager::class.java))
        val displayId: Int = if (useDefaultDisplay) {
            Display.DEFAULT_DISPLAY
        } else {
            ShadowDisplayManager.addDisplay(DISPLAY_QUALIFIERS)
        }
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
        private val historyGate = Any()
        private val displaysByWindowContext = IdentityHashMap<Context, Display>()
        private val displaysByWindowManager = IdentityHashMap<WindowManager, Display>()
        private val recordedUnregisteredListeners = ArrayList<DisplayManager.DisplayListener>()
        private val recordedUnregisteredContextCallbacks = ArrayList<ComponentCallbacks>()

        private val mainHandler = Handler(Looper.getMainLooper())
        val unregisterCount = AtomicInteger()
        val contextCallbackUnregisterCount = AtomicInteger()

        @Volatile
        var registeredListener: DisplayManager.DisplayListener? = null

        @Volatile
        var unregisteredListener: DisplayManager.DisplayListener? = null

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
        var maximumBoundsForDisplay: ((Display) -> Rect)? = null

        @Volatile
        var realMetricsOverride: ((Display, DisplayMetrics) -> Unit)? = null

        @Volatile
        var registrationHook: (() -> Unit)? = null

        @Volatile
        var windowContextCreatedHook: (() -> Unit)? = null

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

        override fun mainHandler(): Handler = mainHandler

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
            registeredListener = listener
            registrationHook?.invoke()
            registrationFailure?.let { throw it }
        }

        override fun unregisterDisplayListener(
            displayManager: DisplayManager,
            listener: DisplayManager.DisplayListener,
        ) {
            unregisterCount.incrementAndGet()
            unregisteredListener = listener
            synchronized(historyGate) {
                recordedUnregisteredListeners += listener
            }
            unregisterHook?.invoke()
            unregisterFailure?.let { throw it }
        }

        override fun createDisplayContext(applicationContext: Context, display: Display): Context =
            delegate.createDisplayContext(applicationContext, display)

        override fun createApi31WindowContext(applicationContext: Context, display: Display): Context {
            val context = delegate.createApi31WindowContext(applicationContext, display)
            synchronized(historyGate) {
                displaysByWindowContext[context] = display
            }
            windowContextCreatedHook?.invoke()
            return context
        }

        override fun registerWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
            registeredWindowContext = windowContext
            registeredContextCallback = callback
            contextCallbackRegistrationHook?.invoke()
            contextCallbackRegistrationFailure?.let { throw it }
        }

        override fun unregisterWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
            contextCallbackUnregisterCount.incrementAndGet()
            unregisteredWindowContext = windowContext
            unregisteredContextCallback = callback
            synchronized(historyGate) {
                recordedUnregisteredContextCallbacks += callback
            }
            contextCallbackUnregisterHook?.invoke()
            contextCallbackUnregisterFailure?.let { throw it }
        }

        override fun windowManager(windowContext: Context): WindowManager {
            val manager = delegate.windowManager(windowContext)
            synchronized(historyGate) {
                displaysByWindowManager[manager] = displaysByWindowContext.getValue(windowContext)
            }
            return manager
        }

        override fun maximumWindowBounds(windowManager: WindowManager): Rect {
            maximumBoundsHook?.invoke()
            maximumBoundsFailure?.let { throw it }
            maximumBoundsOverride?.let { return it() }
            maximumBoundsForDisplay?.let { bounds ->
                val display = synchronized(historyGate) { displaysByWindowManager.getValue(windowManager) }
                return bounds(display)
            }
            return delegate.maximumWindowBounds(windowManager)
        }

        override fun getRealMetrics(display: Display, outMetrics: DisplayMetrics) {
            val readOverride = realMetricsOverride
            if (readOverride != null) {
                readOverride(display, outMetrics)
            } else {
                delegate.getRealMetrics(display, outMetrics)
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

        fun unregisteredListeners(): List<DisplayManager.DisplayListener> =
            synchronized(historyGate) { recordedUnregisteredListeners.toList() }

        fun unregisteredContextCallbacks(): List<ComponentCallbacks> =
            synchronized(historyGate) { recordedUnregisteredContextCallbacks.toList() }
    }

    private companion object {
        const val DISPLAY_QUALIFIERS = "w640dp-h480dp-mdpi"
        const val DENSITY_CHANGED_QUALIFIERS = "w640dp-h480dp-hdpi"
        const val REPLACEMENT_DISPLAY_QUALIFIERS = "w320dp-h240dp-hdpi"
        const val TIMEOUT_SECONDS = 5L
    }
}
