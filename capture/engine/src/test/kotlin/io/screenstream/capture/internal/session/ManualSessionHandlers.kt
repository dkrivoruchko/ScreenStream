package io.screenstream.capture.internal.session

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import io.screenstream.capture.internal.runtime.HandlerThreadPlatform
import io.screenstream.capture.internal.session.SessionHarness.BootstrapFault
import io.screenstream.capture.internal.session.SessionHarness.BootstrapPlatformCall
import io.screenstream.capture.internal.session.SessionHarness.DelayedControlOutcome
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ManualHandlerThreadPlatform(
    private val bootstrapFault: BootstrapFault,
    private val checkSessionConstructed: () -> Unit,
    private val registerHandler: (Handler) -> Unit,
    private val laneLooperToken: Looper? = null,
) : HandlerThreadPlatform {
    val controlThread: HandlerThread by lazy { mockLaneThread() }
    val captureThread: HandlerThread by lazy { mockLaneThread() }
    private val looper: Looper get() = laneLooperToken ?: Looper.getMainLooper()
    private var threadCount = 0
    private var handlerCount = 0
    var onCall: (BootstrapPlatformCall) -> Unit = {}

    class InjectedFault(val point: BootstrapFault, val cause: IllegalStateException?)

    @Volatile
    var injectedFault: InjectedFault? = null
        private set

    private fun throwAt(point: BootstrapFault, message: String): Nothing {
        val cause = IllegalStateException(message)
        injectedFault = InjectedFault(point, cause)
        throw cause
    }

    private fun mockLaneThread(): HandlerThread = mockk<HandlerThread>().also { thread ->
        every { thread.quitSafely() } returns true
    }

    override fun newThread(name: String): HandlerThread {
        checkSessionConstructed()
        return when (threadCount++) {
            0 -> controlThread.also { onCall(BootstrapPlatformCall.ConstructControlThread) }
            1 -> captureThread.also { onCall(BootstrapPlatformCall.ConstructCaptureThread) }
            else -> throw AssertionError("Unexpected HandlerThread request: $name")
        }
    }

    override fun start(thread: HandlerThread) {
        checkSessionConstructed()
        assertTrue(thread === controlThread || thread === captureThread, "Started an unknown thread")
        val control = thread === controlThread
        onCall(if (control) BootstrapPlatformCall.StartControlThread else BootstrapPlatformCall.StartCaptureThread)
        val failure = if (control) BootstrapFault.ControlThreadStartThrows else BootstrapFault.CaptureThreadStartThrows
        if (bootstrapFault == failure) {
            val lane = if (control) "Control" else "Capture"
            throwAt(failure, "Injected $lane HandlerThread start failure")
        }
    }

    override fun awaitLooper(thread: HandlerThread): Looper? {
        checkSessionConstructed()
        assertTrue(thread === controlThread || thread === captureThread, "Requested the Looper of an unknown thread")
        onCall(if (thread === controlThread) BootstrapPlatformCall.AwaitControlLooper else BootstrapPlatformCall.AwaitCaptureLooper)
        val missingLooper = if (thread === controlThread) {
            BootstrapFault.ControlLooperReturnsNull
        } else {
            BootstrapFault.CaptureLooperReturnsNull
        }
        if (bootstrapFault == missingLooper) {
            injectedFault = InjectedFault(missingLooper, cause = null)
            return null
        }
        return looper
    }

    override fun newHandler(looper: Looper): Handler {
        checkSessionConstructed()
        assertSame(this.looper, looper, "Unexpected Handler Looper")
        val failure = when (handlerCount) {
            0 -> {
                onCall(BootstrapPlatformCall.ConstructControlHandler)
                BootstrapFault.ControlHandlerConstructionThrows
            }

            1 -> {
                onCall(BootstrapPlatformCall.ConstructCaptureHandler)
                BootstrapFault.CaptureHandlerConstructionThrows
            }

            2 -> {
                onCall(BootstrapPlatformCall.ConstructProjectionCallbackHandler)
                BootstrapFault.ProjectionCallbackHandlerConstructionThrows
            }

            else -> throw AssertionError("Unexpected Handler request")
        }
        if (bootstrapFault == failure) {
            val owner = when (handlerCount) {
                0 -> "Control"
                1 -> "Capture"
                else -> "projection-callback"
            }
            throwAt(failure, "Injected $owner Handler construction failure")
        }
        handlerCount += 1
        // A lane that stops before graph construction only hands these identities back to Bootstrap.
        val handler = if (laneLooperToken != null) mockk<Handler>() else Handler(looper)
        if (handlerCount <= 2) registerHandler(handler)
        return handler
    }
}

internal class ManualHandlerTaskPoster(
    private val delayedControlOutcome: DelayedControlOutcome,
) : HandlerTaskPoster {
    private class DelayedPost(val task: Runnable, val delayMillis: Long)

    private val gate = Any()
    private val controlTasks = ArrayDeque<Runnable>()
    private val captureTasks = ArrayDeque<Runnable>()
    private val delayedControlTasks = ArrayDeque<DelayedPost>()
    private var controlHandler: Handler? = null
    private var captureHandler: Handler? = null
    private var firstControlPostAttempted = false
    private var firstControlPost: ((Runnable) -> Boolean)? = null
    private var beforeNextControlPost: (() -> Unit)? = null
    private var beforeNextCapturePost: (() -> Unit)? = null
    private var afterNextAcceptedControlPost: (() -> Unit)? = null
    private var afterNextControlCallbackRemoval: (() -> Unit)? = null

    fun registerHandler(handler: Handler) = synchronized(gate) {
        when {
            controlHandler == null -> controlHandler = handler
            captureHandler == null -> captureHandler = handler
            else -> throw AssertionError("Unexpected Handler registration")
        }
    }

    private var nextControlPostOutcome: DispatchOutcome = DispatchOutcome.Accept
    private var nextCapturePostOutcome: DispatchOutcome = DispatchOutcome.Accept

    fun setNextControlPostOutcome(outcome: DispatchOutcome) = synchronized(gate) {
        nextControlPostOutcome = outcome
    }

    fun setNextCapturePostOutcome(outcome: DispatchOutcome) = synchronized(gate) {
        nextCapturePostOutcome = outcome
    }

    fun scriptFirstControlPost(action: (Runnable) -> Boolean) = synchronized(gate) {
        check(!firstControlPostAttempted && firstControlPost == null)
        firstControlPost = action
    }

    override fun post(handler: Handler, task: Runnable): Boolean {
        if (synchronized(gate) { handler === captureHandler }) return postCapture(task)
        val script = synchronized(gate) {
            assertSame(controlHandler, handler, "Task was posted to an unknown Handler")
            if (firstControlPostAttempted) null else {
                firstControlPostAttempted = true
                firstControlPost.also { firstControlPost = null }
            }
        }
        if (script != null) return script(task)

        // A held submission must allow another driver to enter previously posted work.
        val before = synchronized(gate) { beforeNextControlPost.also { beforeNextControlPost = null } }
        before?.invoke()
        val after = synchronized(gate) {
            val outcome = nextControlPostOutcome
            nextControlPostOutcome = DispatchOutcome.Accept
            when (outcome) {
                DispatchOutcome.Accept -> Unit
                DispatchOutcome.Reject -> return false
                is DispatchOutcome.Throw -> throw outcome.failure
            }
            controlTasks.addLast(task)
            afterNextAcceptedControlPost.also { afterNextAcceptedControlPost = null }
        }
        after?.invoke()
        return true
    }

    private fun postCapture(task: Runnable): Boolean {
        val beforePost = synchronized(gate) {
            beforeNextCapturePost.also { beforeNextCapturePost = null }
        }
        beforePost?.invoke()
        return synchronized(gate) {
            val outcome = nextCapturePostOutcome
            nextCapturePostOutcome = DispatchOutcome.Accept
            when (outcome) {
                DispatchOutcome.Accept -> Unit
                DispatchOutcome.Reject -> return@synchronized false
                is DispatchOutcome.Throw -> throw outcome.failure
            }
            captureTasks.addLast(task)
            true
        }
    }

    override fun postDelayed(handler: Handler, task: Runnable, delayMillis: Long): Boolean = synchronized(gate) {
        if (handler !== controlHandler) {
            throw AssertionError("Delayed task was posted to an unknown Handler")
        }
        when (delayedControlOutcome) {
            DelayedControlOutcome.FailFast -> throw AssertionError("Handler delayed post was not expected")
            DelayedControlOutcome.Accept -> {
                delayedControlTasks.addLast(DelayedPost(task, delayMillis))
                true
            }

            DelayedControlOutcome.Reject -> false
            is DelayedControlOutcome.Throw -> throw delayedControlOutcome.failure
        }
    }

    override fun removeCallbacks(handler: Handler, task: Runnable) {
        val afterRemoval = synchronized(gate) {
            assertSame(controlHandler, handler, "Callback removal requires the Control Handler")
            controlTasks.removeAll { it === task }
            delayedControlTasks.removeAll { it.task === task }
            afterNextControlCallbackRemoval.also { afterNextControlCallbackRemoval = null }
        }
        afterRemoval?.invoke()
    }

    fun enterNextControl(): Boolean = takeNext(controlTasks)?.let {
        it.run()
        true
    } ?: false

    fun enterNextCapture(): Boolean = takeNext(captureTasks)?.let {
        it.run()
        true
    } ?: false

    fun pendingControlDelaysMillis(): List<Long> = synchronized(gate) { delayedControlTasks.map { it.delayMillis } }

    private fun claimNextDelayedControl(): Runnable? = synchronized(gate) { delayedControlTasks.removeFirstOrNull()?.task }

    fun enterNextDelayedControl(): Boolean = claimNextDelayedControl()?.let {
        it.run()
        true
    } ?: false

    fun claimNextCapture(): Runnable? = takeNext(captureTasks)

    fun runBeforeNextControlPost(action: () -> Unit) = synchronized(gate) {
        check(beforeNextControlPost == null) { "A before-Control-post action is already armed" }
        beforeNextControlPost = action
    }

    fun runBeforeNextCapturePost(action: () -> Unit) = synchronized(gate) {
        check(beforeNextCapturePost == null) { "A before-Capture-post action is already armed" }
        beforeNextCapturePost = action
    }

    fun runAfterNextAcceptedControlPost(action: () -> Unit) = synchronized(gate) {
        check(afterNextAcceptedControlPost == null)
        afterNextAcceptedControlPost = action
    }

    fun runAfterNextControlCallbackRemoval(action: () -> Unit) = synchronized(gate) {
        check(afterNextControlCallbackRemoval == null) { "An after-Control-callback-removal action is already armed" }
        afterNextControlCallbackRemoval = action
    }

    fun pendingCaptureCount(): Int = synchronized(gate) { captureTasks.size }

    fun hasImmediateWork(): Boolean = synchronized(gate) { controlTasks.isNotEmpty() || captureTasks.isNotEmpty() }

    private fun takeNext(tasks: ArrayDeque<Runnable>): Runnable? = synchronized(gate) {
        tasks.removeFirstOrNull()
    }
}
