package io.screenstream.capture.internal.metrics

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.DispatchAttempt
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import java.lang.AutoCloseable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Public subscriptions register the display listener before dispatching the first refresh. On initial dispatch,
 * reentrant entry takes precedence over rejection or a thrown [Exception]. Each closes admission and holds the
 * scheduling claim through a cleanup attempt. If cleanup returns, subscription throws [IllegalStateException] on
 * rejection or reentry, or rethrows the dispatch [Exception], with any distinct cleanup [Exception] suppressed.
 * The observation reports registration, refresh, and later ordinary dispatch failures while admission is open.
 * Dispatcher contract violations escape dispatch. A non-[Exception] thrown by the dispatcher's submission call closes
 * admission, skips cleanup, and escapes unchanged. Initial submission then leaves the listener registered
 * without returning a handle. A handle returned before a later submission failure can still be closed.
 * [MetricsAttachment] retains its prepared observation before starting registration and reading on its own turn.
 *
 * Refresh signals coalesce. The refresh that claims epoch invalidation or detects display loss reports unavailable
 * before reassociation, even with another refresh pending. Reads recheck epoch identity and display validity.
 * A pending refresh can suppress an ordinary sample at observer callback admission.
 *
 * Close fences observer-call admission. A call already admitted can start or finish after close returns. Caller close
 * and automatic cleanup share one recorded outcome. A non-[Exception] escaping window callback removal during
 * close skips display-listener removal and is rethrown on subsequent closes. Otherwise a concurrent close can
 * wait for the single display-listener unregister attempt. A worker registering or removing a window callback
 * can finish after close returns. The registering worker settles any deferred unregister. A late [Exception]
 * goes unreported and a non-[Exception] escapes on that worker. Neither changes the recorded close outcome.
 */
internal class DisplayMetricsObservation private constructor(
    private val source: DisplayMetricsSource,
    private val observer: CaptureMetricsSource.Observer,
    private val requestAttachmentRefresh: ((Runnable) -> Unit)?,
    workerDispatcher: NonInlineDispatcher?,
) : AutoCloseable {
    private enum class ListenerState { Prepared, RegistrationAttempted, RegisteredAwaitingInitialDispatch, Registered, Closed, }

    private enum class ContextCallbackState { Prepared, RegistrationAttempted, CloseRequested, Registered, Closed, }

    /**
     * Owns the exact Display, optional cached WindowContext, and that context's callback registration.
     * The callback can mark a refresh only while this epoch is current. An unregister claim survives epoch removal.
     */
    private inner class DisplayEpoch(
        val display: Display,
        val windowContext: Context?,
        val windowManager: WindowManager?,
    ) {
        private val callbackGate = Any()
        private var callbackState = ContextCallbackState.Prepared
        private var unregisterFailure: Exception? = null

        val callback: ComponentCallbacks? = if ((windowContext == null) || (sdkInt < Build.VERSION_CODES.S)) {
            null
        } else {
            object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    requestWindowContextRefresh(this@DisplayEpoch)
                }

                @Suppress("OVERRIDE_DEPRECATION")
                override fun onLowMemory() = Unit
            }
        }

        fun registerCallback() {
            val context = windowContext ?: return
            val exactCallback = callback ?: return
            synchronized(callbackGate) {
                if (callbackState === ContextCallbackState.Closed) return
                check(callbackState === ContextCallbackState.Prepared)
                callbackState = ContextCallbackState.RegistrationAttempted
            }
            val registrationFailure = try {
                source.platform.registerWindowContextCallback(context, exactCallback)
                null
            } catch (failure: Exception) {
                failure
            }
            val mustUnregister = synchronized(callbackGate) {
                if ((registrationFailure != null) || (callbackState === ContextCallbackState.CloseRequested)) {
                    callbackState = ContextCallbackState.Closed
                    true
                } else {
                    check(callbackState === ContextCallbackState.RegistrationAttempted)
                    callbackState = ContextCallbackState.Registered
                    false
                }
            }
            val cleanupFailure = if (mustUnregister) unregisterCallback(context, exactCallback) else null
            if (registrationFailure != null) {
                if ((cleanupFailure != null) && (cleanupFailure !== registrationFailure)) {
                    registrationFailure.addSuppressed(cleanupFailure)
                }
                throw registrationFailure
            }
            cleanupFailure?.let { throw it }
        }

        fun retireCallbackRegistration(): Exception? {
            val context = windowContext ?: return null
            val exactCallback = callback ?: return null
            val mustUnregister = synchronized(callbackGate) {
                when (callbackState) {
                    ContextCallbackState.Prepared -> {
                        callbackState = ContextCallbackState.Closed
                        false
                    }

                    ContextCallbackState.RegistrationAttempted -> {
                        callbackState = ContextCallbackState.CloseRequested
                        false
                    }

                    ContextCallbackState.Registered -> {
                        callbackState = ContextCallbackState.Closed
                        true
                    }

                    ContextCallbackState.CloseRequested,
                    ContextCallbackState.Closed,
                        -> false
                }
            }
            return if (mustUnregister) unregisterCallback(context, exactCallback) else synchronized(callbackGate) {
                unregisterFailure
            }
        }

        private fun unregisterCallback(context: Context, exactCallback: ComponentCallbacks): Exception? {
            val failure = try {
                source.platform.unregisterWindowContextCallback(context, exactCallback)
                null
            } catch (cause: Exception) {
                cause
            }
            synchronized(callbackGate) {
                unregisterFailure = failure
            }
            return failure
        }
    }

    private inner class PublicObservationDispatcher(
        private val delegate: NonInlineDispatcher,
    ) {
        private val currentAttempt = AtomicReference<DispatchAttempt?>()
        private val drain: (DispatchAttempt) -> Unit = ::drainOneTurn

        fun dispatch(initial: Boolean = false) {
            val attempt = DispatchAttempt(drain)
            check(currentAttempt.compareAndSet(null, attempt)) { "Built-in metrics schedule already has an owner" }
            val accepted = try {
                delegate.tryDispatch(attempt)
            } catch (failure: Throwable) {
                val resolved = attempt.resolve(accepted = false)
                handleDispatchFailure(attempt, initial, failure, contractViolation = !resolved)
                return
            }
            val resolved = attempt.resolve(accepted)
            if (!accepted || !resolved) {
                handleDispatchFailure(attempt, initial, cause = null, contractViolation = !resolved)
            }
        }

        private fun handleDispatchFailure(
            attempt: DispatchAttempt,
            initial: Boolean,
            cause: Throwable?,
            contractViolation: Boolean,
        ) {
            val failure = when {
                (cause != null) && (cause !is Exception) -> cause
                contractViolation -> PublicDispatchContractViolation()
                else -> cause ?: IllegalStateException("Built-in metrics dispatch rejected")
            }
            if (failure !is Exception) {
                stopScheduling()
                release(attempt)
                throw failure
            }
            if (initial) {
                try {
                    failPublicSubscriptionStart(failure)
                } finally {
                    release(attempt)
                }
            }
            if (contractViolation) {
                release(attempt)
                throw failure
            }
            containPublicDispatchFailure(failure)
            release(attempt)
        }

        fun release(attempt: DispatchAttempt): Boolean {
            if (!currentAttempt.compareAndSet(attempt, null)) return false
            clearScheduled()
            return true
        }
    }

    private class PublicDispatchContractViolation : IllegalStateException(
        "NonInlineDispatcher invoked a built-in metrics task reentrantly on the calling thread",
    )

    private val publicDispatcher = workerDispatcher?.let(::PublicObservationDispatcher)
    private val started = AtomicBoolean()
    private val closeGate = Any()
    private val closeAttempted = AtomicBoolean()
    private val listenerState = AtomicReference(ListenerState.Prepared)
    private var closeFailure: Throwable? = null
    private val signals = AtomicInteger(OPEN or DIRTY)
    private val sdkInt: Int = source.platform.sdkInt
    private val mainHandler = source.platform.mainHandler()
    private val ownerDrainTask = Runnable { drainOneTurn(publicAttempt = null) }
    private val legacyMetrics = if (sdkInt < Build.VERSION_CODES.S) DisplayMetrics() else null

    private val epochGate = Any()
    private val displayEpoch = AtomicReference<DisplayEpoch?>()
    private var lastReportWasUnavailable = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (displayId == source.selectedDisplayId) requestRefresh(invalidateEpoch = true)
        }

        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == source.selectedDisplayId) requestRefresh(invalidateEpoch = true)
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == source.selectedDisplayId) requestRefresh(invalidateEpoch = false)
        }
    }

    private fun startPublicSubscription() {
        claimStart()
        try {
            registerDisplayListener()
        } catch (failure: Exception) {
            try {
                failObservation(failure)
            } catch (_: Exception) {
                requestClose()
                closeResources(replayCloseFailure = false)
            }
            return
        }
        startInitialPublicDispatch()
    }

    private fun failPublicSubscriptionStart(failure: Exception): Nothing {
        requestClose()
        val cleanupFailure = closeResources(replayCloseFailure = true)
        if ((cleanupFailure != null) && (cleanupFailure !== failure)) {
            failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }

    internal fun startOnAttachmentTurn() {
        claimStart()
        check(requestAttachmentRefresh != null) { "Only a prepared observation can start on the Metrics owner" }
        markDirectDrainScheduled()
        drainOneTurn(publicAttempt = null)
    }

    internal fun closeOnAttachmentTurn(): Exception? {
        check(requestAttachmentRefresh != null) {
            "Only an owner-bound built-in metrics observation may close on the Metrics owner"
        }
        requestClose()
        val failure = closeResources(replayCloseFailure = true)
        clearDisplayEpochAfterClose()
        return failure
    }

    override fun close() {
        requestClose()
        closeResources(replayCloseFailure = true)?.let { throw it }
    }

    private fun claimStart() {
        check(started.compareAndSet(false, true)) { "Built-in metrics observation already started" }
    }

    private fun requestRefresh(invalidateEpoch: Boolean) {
        val requestedSignals = DIRTY or if (invalidateEpoch) EPOCH_INVALIDATED else 0
        if (markRefreshRequested(requestedSignals)) scheduleDrain()
    }

    private fun requestWindowContextRefresh(epoch: DisplayEpoch) {
        // Check epoch identity and mark the refresh under the same gate so a retired callback cannot dirty its successor.
        val admitted = synchronized(epochGate) {
            (displayEpoch.get() === epoch) && markRefreshRequested(DIRTY)
        }
        if (admitted) scheduleDrain()
    }

    private fun markRefreshRequested(requestedSignals: Int): Boolean {
        while (true) {
            val current = signals.get()
            if ((current and OPEN) == 0) return false
            val next = current or requestedSignals
            if ((next == current) || signals.compareAndSet(current, next)) return true
        }
    }

    private fun scheduleDrain() {
        if (!started.get()) return
        val state = listenerState.get()
        if ((state === ListenerState.RegistrationAttempted) || (state === ListenerState.RegisteredAwaitingInitialDispatch)) return
        while (true) {
            val current = signals.get()
            if ((current and (SCHEDULED or SCHEDULING_STOPPED)) != 0) return
            if ((current and (DIRTY or CLOSE_REQUESTED)) == 0) return
            if (!signals.compareAndSet(current, current or SCHEDULED)) continue
            publicDispatcher?.dispatch() ?: dispatchOwnerDrain()
            return
        }
    }

    private fun startInitialPublicDispatch() {
        val dispatcher = checkNotNull(publicDispatcher)
        check(listenerState.get() === ListenerState.RegisteredAwaitingInitialDispatch) {
            "Built-in metrics public registration is not awaiting its initial dispatch"
        }
        claimInitialSchedule()
        val readyToDispatch = listenerState.compareAndSet(ListenerState.RegisteredAwaitingInitialDispatch, ListenerState.Registered)
        check(readyToDispatch) {
            "Built-in metrics public registration was closed before its initial dispatch"
        }
        dispatcher.dispatch(initial = true)
        try {
            scheduleDrain()
        } catch (failure: Exception) {
            failPublicSubscriptionStart(failure)
        }
    }

    private fun claimInitialSchedule() {
        while (true) {
            check(listenerState.get() === ListenerState.RegisteredAwaitingInitialDispatch) {
                "Built-in metrics public registration is not awaiting its initial dispatch"
            }
            val current = signals.get()
            if ((current and (SCHEDULED or SCHEDULING_STOPPED)) != 0) return
            if (signals.compareAndSet(current, current or SCHEDULED)) return
        }
    }

    private fun dispatchOwnerDrain() {
        try {
            checkNotNull(requestAttachmentRefresh).invoke(ownerDrainTask)
        } catch (failure: Exception) {
            clearScheduled()
            throw failure
        }
    }

    private fun releaseScheduled(publicAttempt: DispatchAttempt?): Boolean {
        publicAttempt?.let { return checkNotNull(publicDispatcher).release(it) }
        clearScheduled()
        return true
    }

    private fun markDirectDrainScheduled() {
        while (true) {
            val current = signals.get()
            check((current and (SCHEDULED or SCHEDULING_STOPPED)) == 0) { "Built-in metrics direct drain is not available" }
            if (signals.compareAndSet(current, current or SCHEDULED)) return
        }
    }

    private fun drainOneTurn(publicAttempt: DispatchAttempt?) {
        val turnFailure = try {
            run turn@{
                val entrySignals = signals.get()
                if ((entrySignals and SCHEDULING_STOPPED) != 0) return@turn
                if ((entrySignals and CLOSE_REQUESTED) != 0) {
                    closeResources(replayCloseFailure = false)
                    clearDisplayEpochAfterClose()
                    return@turn
                }
                if (listenerState.get() === ListenerState.Prepared) {
                    try {
                        registerDisplayListener()
                    } catch (failure: Exception) {
                        failObservation(failure)
                        return@turn
                    }
                }
                if ((signals.get() and CLOSE_REQUESTED) != 0) {
                    closeResources(replayCloseFailure = false)
                    return@turn
                }
                val refreshSignals = claimRefreshSignals()
                if (refreshSignals != 0) {
                    try {
                        val epochInvalidationSignal = refreshSignals and EPOCH_INVALIDATED
                        performRefresh(epochInvalidationSignal != 0)
                    } catch (failure: Exception) {
                        failObservation(failure)
                    }
                }
            }
            null
        } catch (failure: Exception) {
            failure
        }
        if (turnFailure != null) {
            requestClose()
            releaseScheduled(publicAttempt)
            try {
                closeResources(replayCloseFailure = false)
            } catch (_: Exception) {
            }
            clearDisplayEpochAfterClose()
        } else if (releaseScheduled(publicAttempt)) {
            clearDisplayEpochAfterClose()
            scheduleDrain()
        }
    }

    private fun registerDisplayListener() {
        check(listenerState.compareAndSet(ListenerState.Prepared, ListenerState.RegistrationAttempted)) {
            "Built-in metrics listener registration is not in the prepared state"
        }
        source.platform.registerDisplayListener(source.displayManager, displayListener, mainHandler)
        val registeredState = if (publicDispatcher == null) {
            ListenerState.Registered
        } else {
            ListenerState.RegisteredAwaitingInitialDispatch
        }
        check(listenerState.compareAndSet(ListenerState.RegistrationAttempted, registeredState)) {
            "Built-in metrics listener registration was closed before it completed"
        }
    }

    private fun claimRefreshSignals(): Int {
        while (true) {
            val current = signals.get()
            if (((current and OPEN) == 0) || ((current and DIRTY) == 0)) return 0
            val next = current and (DIRTY or EPOCH_INVALIDATED).inv()
            if (signals.compareAndSet(current, next)) return current
        }
    }

    private fun performRefresh(epochInvalidated: Boolean) {
        if (epochInvalidated) {
            retireDisplayEpoch()?.let { throw it }
            publish(null, skipIfRefreshPending = false)
            requestRefresh(invalidateEpoch = false)
            return
        }

        val selectedDisplay = source.resolveSelectedDisplay()
        if ((selectedDisplay == null) || !source.isValidForSelection(selectedDisplay)) {
            retireDisplayEpoch()?.let { throw it }
            publish(null, skipIfRefreshPending = false)
            return
        }

        var candidateEpoch = displayEpoch.get()
        if ((candidateEpoch != null) && (candidateEpoch.display !== selectedDisplay)) {
            if (detachDisplayEpoch(candidateEpoch)) {
                candidateEpoch.retireCallbackRegistration()?.let { throw it }
            }
            candidateEpoch = null
        }
        if (candidateEpoch == null) {
            if ((signals.get() and OPEN) == 0) return
            val createdEpoch = createEpoch(selectedDisplay)
            val installed = synchronized(epochGate) {
                ((signals.get() and OPEN) != 0) && displayEpoch.compareAndSet(null, createdEpoch)
            }
            if (!installed) {
                createdEpoch.retireCallbackRegistration()?.let { throw it }
                return
            }
            candidateEpoch = createdEpoch
            createdEpoch.registerCallback()
            if ((displayEpoch.get() !== createdEpoch) || ((signals.get() and OPEN) == 0)) {
                createdEpoch.retireCallbackRegistration()?.let { throw it }
                return
            }
        }
        val readEpoch = candidateEpoch
        val readDisplay = readEpoch.display
        if (!source.isValidForSelection(readDisplay) || !source.platform.isValid(readDisplay)) {
            if (detachDisplayEpoch(readEpoch)) {
                readEpoch.retireCallbackRegistration()?.let { throw it }
            }
            publish(null, skipIfRefreshPending = false)
            requestRefresh(invalidateEpoch = false)
            return
        }

        val metrics = readMetrics(readEpoch)
        val displayValidAfterRead = source.platform.isValid(readDisplay)
        val epochInvalidationPending = (signals.get() and EPOCH_INVALIDATED) != 0
        if (displayEpoch.get() !== readEpoch) return

        // When invalidation is pending, the turn that claims it reports unavailable.
        val displayLost = !epochInvalidationPending && (!displayValidAfterRead || !source.isValidForSelection(readDisplay))
        if (epochInvalidationPending || displayLost) {
            if (detachDisplayEpoch(readEpoch)) {
                readEpoch.retireCallbackRegistration()?.let { throw it }
            }
            if (displayLost) publish(null, skipIfRefreshPending = false)
            requestRefresh(invalidateEpoch = false)
            return
        }
        publish(metrics)
    }

    private fun createEpoch(display: Display): DisplayEpoch {
        if (sdkInt < Build.VERSION_CODES.S) {
            return DisplayEpoch(display, null, null)
        }
        val windowContext = source.platform.createApplicationWindowContext(source.applicationContext, display)
        return DisplayEpoch(
            display = display,
            windowContext = windowContext,
            windowManager = source.platform.windowManager(windowContext),
        )
    }

    private fun readMetrics(readEpoch: DisplayEpoch): CaptureMetrics? {
        val widthPx: Int
        val heightPx: Int
        val densityDpi: Int
        if (legacyMetrics != null) {
            source.platform.getRealMetrics(readEpoch.display, legacyMetrics)
            widthPx = legacyMetrics.widthPixels
            heightPx = legacyMetrics.heightPixels
            densityDpi = legacyMetrics.densityDpi
        } else {
            val bounds = source.platform.maximumWindowBounds(checkNotNull(readEpoch.windowManager))
            widthPx = bounds.width()
            heightPx = bounds.height()
            // Bounds and density can reflect different updates.
            densityDpi = source.platform
                .createDisplayContext(source.applicationContext, readEpoch.display)
                .resources.configuration.densityDpi
        }
        return if ((widthPx > 0) && (heightPx > 0) && (densityDpi > 0)) {
            CaptureMetrics(widthPx, heightPx, densityDpi)
        } else {
            null
        }
    }

    private fun publish(metrics: CaptureMetrics?, skipIfRefreshPending: Boolean = true) {
        if ((metrics == null) && lastReportWasUnavailable) return
        if (!admitObserverCallback(stopAcceptingUpdates = false, skipIfRefreshPending = skipIfRefreshPending)) return
        lastReportWasUnavailable = metrics == null
        try {
            observer.onMetricsChanged(metrics)
        } catch (failure: Exception) {
            releaseObserverCallback()
            throw failure
        }
        releaseObserverCallback()
    }

    private fun failObservation(cause: Exception) {
        if (!admitObserverCallback(stopAcceptingUpdates = true, skipIfRefreshPending = false)) {
            closeResources(replayCloseFailure = false)
            return
        }
        try {
            observer.onFailure(cause)
        } catch (failure: Exception) {
            releaseObserverCallback()
            throw failure
        }
        releaseObserverCallback()
        closeResources(replayCloseFailure = false)
    }

    private fun containPublicDispatchFailure(cause: Exception) {
        val containmentFailure = try {
            failObservation(cause)
            null
        } catch (failure: Exception) {
            failure
        }
        if ((containmentFailure != null) && !closeAttempted.get()) {
            try {
                closeResources(replayCloseFailure = false)
            } catch (_: Exception) {
            }
        }
    }

    private fun admitObserverCallback(stopAcceptingUpdates: Boolean, skipIfRefreshPending: Boolean): Boolean {
        while (true) {
            val current = signals.get()
            if ((current and OBSERVER_CALLBACK_ADMITTED) != 0) return false
            if ((current and OPEN) == 0) return false
            if (skipIfRefreshPending && ((current and (DIRTY or EPOCH_INVALIDATED)) != 0)) return false
            var next = current or OBSERVER_CALLBACK_ADMITTED
            if (stopAcceptingUpdates) {
                next = (next and (OPEN or DIRTY or EPOCH_INVALIDATED).inv()) or CLOSE_REQUESTED
            }
            if (signals.compareAndSet(current, next)) return true
        }
    }

    private fun releaseObserverCallback() {
        while (true) {
            val current = signals.get()
            check((current and OBSERVER_CALLBACK_ADMITTED) != 0)
            if (signals.compareAndSet(current, current and OBSERVER_CALLBACK_ADMITTED.inv())) return
        }
    }

    private fun requestClose() {
        while (true) {
            val current = signals.get()
            if ((current and (CLOSE_REQUESTED or SCHEDULING_STOPPED)) != 0) return
            val next = (current and (OPEN or DIRTY or EPOCH_INVALIDATED).inv()) or CLOSE_REQUESTED
            if (signals.compareAndSet(current, next)) return
        }
    }

    private fun closeResources(replayCloseFailure: Boolean): Exception? {
        synchronized(closeGate) {
            if ((listenerState.get() === ListenerState.Closed) || !closeAttempted.compareAndSet(false, true)) {
                if (!replayCloseFailure) return null
                return when (val failure = closeFailure) {
                    null -> null
                    is Exception -> failure
                    else -> throw failure
                }
            }
            try {
                val failure = unregisterResources()
                closeFailure = failure
                return failure
            } catch (failure: Throwable) {
                closeFailure = failure
                throw failure
            } finally {
                listenerState.set(ListenerState.Closed)
                stopScheduling()
            }
        }
    }

    private fun unregisterResources(): Exception? {
        val state = listenerState.get()
        val mustUnregisterListener = (state === ListenerState.RegistrationAttempted) ||
                (state === ListenerState.RegisteredAwaitingInitialDispatch) ||
                (state === ListenerState.Registered)
        val callbackFailure = retireDisplayEpoch()
        val listenerFailure = try {
            if (mustUnregisterListener) {
                source.platform.unregisterDisplayListener(source.displayManager, displayListener)
            }
            null
        } catch (cause: Exception) {
            cause
        }
        if ((callbackFailure != null) && (listenerFailure != null) &&
            (callbackFailure !== listenerFailure)
        ) {
            callbackFailure.addSuppressed(listenerFailure)
        }
        return callbackFailure ?: listenerFailure
    }

    private fun detachDisplayEpoch(expectedEpoch: DisplayEpoch): Boolean = synchronized(epochGate) {
        displayEpoch.compareAndSet(expectedEpoch, null)
    }

    private fun retireDisplayEpoch(): Exception? {
        val retiredEpoch = synchronized(epochGate) { displayEpoch.getAndSet(null) }
        return retiredEpoch?.retireCallbackRegistration()
    }

    private fun clearDisplayEpochAfterClose() {
        if (listenerState.get() === ListenerState.Closed) {
            synchronized(epochGate) { displayEpoch.set(null) }
        }
    }

    private fun stopScheduling() {
        while (true) {
            val current = signals.get()
            val next = (current and (OPEN or DIRTY or EPOCH_INVALIDATED).inv()) or CLOSE_REQUESTED or SCHEDULING_STOPPED
            if (signals.compareAndSet(current, next)) return
        }
    }

    private fun clearScheduled() {
        while (true) {
            val current = signals.get()
            if ((current and SCHEDULED) == 0) return
            if (signals.compareAndSet(current, current and SCHEDULED.inv())) return
        }
    }

    internal companion object {
        private const val OPEN = 1
        private const val DIRTY = 1 shl 1
        private const val EPOCH_INVALIDATED = 1 shl 2
        private const val SCHEDULED = 1 shl 3
        private const val CLOSE_REQUESTED = 1 shl 4
        private const val SCHEDULING_STOPPED = 1 shl 5
        private const val OBSERVER_CALLBACK_ADMITTED = 1 shl 6

        internal fun subscribe(
            source: DisplayMetricsSource,
            observer: CaptureMetricsSource.Observer,
            workerDispatcher: NonInlineDispatcher,
        ): AutoCloseable {
            val observation = DisplayMetricsObservation(
                source = source,
                observer = observer,
                requestAttachmentRefresh = null,
                workerDispatcher = workerDispatcher,
            )
            observation.startPublicSubscription()
            return observation
        }

        /** The attachment must retain this observation before calling [startOnAttachmentTurn]. */
        internal fun prepareForAttachment(
            source: DisplayMetricsSource,
            observer: CaptureMetricsSource.Observer,
            requestAttachmentRefresh: (Runnable) -> Unit,
        ): DisplayMetricsObservation = DisplayMetricsObservation(
            source = source,
            observer = observer,
            requestAttachmentRefresh = requestAttachmentRefresh,
            workerDispatcher = null,
        )
    }
}
