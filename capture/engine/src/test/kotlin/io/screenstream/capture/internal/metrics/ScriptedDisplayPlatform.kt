package io.screenstream.capture.internal.metrics

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertSame

internal class ScriptedDisplayPlatform(
    override val sdkInt: Int = AndroidDisplayMetricsPlatform.sdkInt,
    private val listenerHandler: Handler? = null,
) : DisplayMetricsPlatform by AndroidDisplayMetricsPlatform {
    private val delegate = AndroidDisplayMetricsPlatform
    private val historyGate = Any()
    private val displaysByWindowContext = IdentityHashMap<Context, Display>()
    private val displaysByWindowManager = IdentityHashMap<WindowManager, Display>()

    internal class ListenerRegistration(val manager: DisplayManager, val callback: DisplayManager.DisplayListener)
    internal class WindowRegistration(val context: Context, val callback: ComponentCallbacks)

    val listenerRegistrations = CopyOnWriteArrayList<ListenerRegistration>()
    val windowRegistrations = CopyOnWriteArrayList<WindowRegistration>()
    val listenerUnregisterAttempts = CopyOnWriteArrayList<ListenerRegistration>()
    val windowUnregisterAttempts = CopyOnWriteArrayList<WindowRegistration>()
    val removedListeners = CopyOnWriteArrayList<ListenerRegistration>()
    val removedWindows = CopyOnWriteArrayList<WindowRegistration>()
    val lastRegisteredListener get() = listenerRegistrations.lastOrNull()?.callback
    val lastRegisteredWindowCallback get() = windowRegistrations.lastOrNull()?.callback
    val lastRegisteredWindowContext get() = windowRegistrations.lastOrNull()?.context
    val lastWindowUnregisterAttempt get() = windowUnregisterAttempts.lastOrNull()?.callback
    val lastUnregisterContext get() = windowUnregisterAttempts.lastOrNull()?.context

    @Volatile
    var listenerRegistrationFailure: Exception? = null

    @Volatile
    var listenerUnregisterFailure: Exception? = null

    @Volatile
    var maximumBoundsFailure: Exception? = null

    @Volatile
    var maximumBoundsOverride: (() -> Rect)? = null

    @Volatile
    var maximumBoundsForDisplay: ((Display) -> Rect)? = null

    @Volatile
    var realMetricsOverride: ((Display, DisplayMetrics) -> Unit)? = null

    @Volatile
    var onListenerRegistration: (() -> Unit)? = null

    @Volatile
    var onWindowContextCreated: (() -> Unit)? = null

    @Volatile
    var onListenerUnregister: (() -> Unit)? = null

    @Volatile
    var onBoundsRead: (() -> Unit)? = null

    @Volatile
    var onWindowCallbackRegistration: (() -> Unit)? = null

    @Volatile
    var contextCallbackRegistrationFailure: Exception? = null

    @Volatile
    var onWindowCallbackUnregister: (() -> Unit)? = null

    @Volatile
    var contextCallbackUnregisterFailure: Exception? = null

    @Volatile
    var displayIdOverride: ((Display) -> Int)? = null

    @Volatile
    var isValidOverride: ((Display) -> Boolean)? = null

    @Volatile
    var getDisplayOverride: ((DisplayManager, Int) -> Display?)? = null

    override fun mainHandler(): Handler = listenerHandler ?: delegate.mainHandler()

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
        listenerRegistrations += ListenerRegistration(displayManager, listener)
        onListenerRegistration?.invoke()
        listenerRegistrationFailure?.let { throw it }
    }

    override fun unregisterDisplayListener(
        displayManager: DisplayManager,
        listener: DisplayManager.DisplayListener,
    ) {
        val removal = ListenerRegistration(displayManager, listener)
        listenerUnregisterAttempts += removal
        onListenerUnregister?.invoke()
        listenerUnregisterFailure?.let { throw it }
        removedListeners += removal
    }

    @Volatile
    var displayContextOverride: (() -> Context)? = null

    override fun createDisplayContext(applicationContext: Context, display: Display): Context {
        return displayContextOverride?.invoke() ?: delegate.createDisplayContext(applicationContext, display)
    }

    override fun createApplicationWindowContext(applicationContext: Context, display: Display): Context {
        val context = delegate.createApplicationWindowContext(applicationContext, display)
        synchronized(historyGate) {
            displaysByWindowContext[context] = display
        }
        onWindowContextCreated?.invoke()
        return context
    }

    override fun registerWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
        windowRegistrations += WindowRegistration(windowContext, callback)
        onWindowCallbackRegistration?.invoke()
        contextCallbackRegistrationFailure?.let { throw it }
    }

    override fun unregisterWindowContextCallback(windowContext: Context, callback: ComponentCallbacks) {
        val removal = WindowRegistration(windowContext, callback)
        windowUnregisterAttempts += removal
        onWindowCallbackUnregister?.invoke()
        contextCallbackUnregisterFailure?.let { throw it }
        removedWindows += removal
    }

    override fun windowManager(windowContext: Context): WindowManager {
        val manager = delegate.windowManager(windowContext)
        synchronized(historyGate) {
            displaysByWindowManager[manager] = displaysByWindowContext.getValue(windowContext)
        }
        return manager
    }

    override fun maximumWindowBounds(windowManager: WindowManager): Rect {
        onBoundsRead?.invoke()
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
        checkNotNull(lastRegisteredListener).onDisplayChanged(displayId)
    }

    fun triggerAdded(displayId: Int) {
        checkNotNull(lastRegisteredListener).onDisplayAdded(displayId)
    }

    fun triggerRemoved(displayId: Int) {
        checkNotNull(lastRegisteredListener).onDisplayRemoved(displayId)
    }

    fun triggerContextConfigurationChanged(callback: ComponentCallbacks? = lastRegisteredWindowCallback) {
        checkNotNull(callback).onConfigurationChanged(Configuration())
    }

    fun assertListenerUnregisterAttempt() {
        val registration = listenerRegistrations.single()
        val attempt = listenerUnregisterAttempts.single()
        assertSame(registration.manager, attempt.manager)
        assertSame(registration.callback, attempt.callback)
    }

    fun assertListenerRemovedOnce() {
        assertListenerUnregisterAttempt()
        val registration = listenerRegistrations.single()
        val removed = removedListeners.single()
        assertSame(registration.manager, removed.manager)
        assertSame(registration.callback, removed.callback)
    }

    fun assertBothRegistrationsRemovedOnce() {
        assertExactUnregisterAttempts()
        assertListenerRemovedOnce()
        val registration = windowRegistrations.single()
        val removed = removedWindows.single()
        assertSame(registration.context, removed.context)
        assertSame(registration.callback, removed.callback)
    }

    fun assertExactUnregisterAttempts() {
        assertListenerUnregisterAttempt()
        val window = windowRegistrations.single()
        assertSame(window.context, windowUnregisterAttempts.single().context)
        assertSame(window.callback, windowUnregisterAttempts.single().callback)
    }

    fun listenerUnregisterCallbacks() = listenerUnregisterAttempts.map { it.callback }

    fun windowUnregisterCallbacks() = windowUnregisterAttempts.map { it.callback }
}
