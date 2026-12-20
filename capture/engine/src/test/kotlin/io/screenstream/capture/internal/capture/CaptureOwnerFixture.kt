package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.HandlerTaskPoster
import org.robolectric.Shadows.shadowOf
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Use inside EglSentinelRule. A real thread is needed only for blocked platform calls. */
internal class CaptureOwnerFixture(
    val initialPlan: CapturePlan = capturePlan(4, 4),
    val replacementPlan: CapturePlan = capturePlan(6, 4, outputWidthPx = 4),
    private val useRealCaptureThread: Boolean = false,
    spyOnOwner: Boolean = false,
    platformSdkInt: Int = Build.VERSION.SDK_INT,
    readbackClock: ElapsedRealtimeClock = ElapsedRealtimeClock { 17L },
) : AutoCloseable {
    val projection: MediaProjection = mockk()
    val factPort = RecordingCaptureFacts()
    val retirementEvents = mutableListOf<RetirementEvent>()
    val projectionStopCompletion = ProjectionStopCompletion()
    val projectionPlatform = CaptureOwnerProjectionPlatform(projection, retirementEvents)
    val targetPlatform = CaptureOwnerTargetPlatform(retirementEvents)
    val egl = CaptureOwnerEglPlatform(retirementEvents)
    val gles = CaptureOwnerGlesPlatform()
    val initialSurface get() = targetPlatform.initial.surface
    val candidateSurface get() = targetPlatform.candidate.surface
    val initialSurfaceTexture get() = targetPlatform.initial.texture
    val candidateSurfaceTexture get() = targetPlatform.candidate.texture
    var nextPost: ((Handler, Runnable) -> Boolean)? = null
    var quitFailure: Exception? = null

    private val captureThread = if (useRealCaptureThread) {
        HandlerThread("BlockedCaptureTest")
    } else {
        mockk<HandlerThread>().also { thread ->
            every { thread.quitSafely() } answers {
                retirementEvents += RetirementEvent.QuitRequested
                quitFailure?.let { throw it }
                true
            }
        }
    }
    private val poster = object : HandlerTaskPoster by AndroidCaptureRuntime.handlerTaskPoster {
        override fun post(handler: Handler, task: Runnable): Boolean {
            val submit = nextPost
            nextPost = null
            return submit?.invoke(handler, task) ?: handler.post(task)
        }
    }
    private val handler: Handler
    val owner: CaptureOwner

    init {
        try {
            if (useRealCaptureThread) captureThread.start()
            handler = Handler(if (useRealCaptureThread) captureThread.looper else Looper.getMainLooper())
            owner = CaptureOwner(
                captureThread = captureThread,
                captureHandler = handler,
                projectionCallbackHandler = Handler(Looper.getMainLooper()),
                handlerTaskPoster = poster,
                factPort = factPort,
                readbackClock = readbackClock,
                platformSdkInt = platformSdkInt,
                projectionPlatform = projectionPlatform,
                eglPlatform = egl,
                glesPlatform = gles,
                targetPlatform = targetPlatform,
                projectionStopCompletion = projectionStopCompletion,
            ).let { if (spyOnOwner) spyk(it) else it }
        } catch (failure: Throwable) {
            stopThreadAndRethrow(failure)
        }
    }

    fun open(): CaptureOpenResult.Opened {
        val adopted = owner.adoptProjection(projection)
        val result = assertIs<CaptureOpenResult.Opened>(postAndEnterOpen())
        assertSame(initialPlan, result.plan)
        assertSame(adopted, result.projectionIdentity)
        assertSame(initialSurface, projectionPlatform.initialAttachment)
        return result
    }

    fun postAndEnterOpen(): CaptureOpenResult {
        assertPostAccepted(owner.postOpen(initialPlan))
        drain()
        return factPort.openResults.single()
    }

    fun applyPlan(plan: CapturePlan): CaptureApplyResult {
        val prior = factPort.applyResults.size
        assertPostAccepted(owner.postApply(plan))
        drain()
        val result = factPort.applyResults.drop(prior).single()
        if (result is CaptureApplyResult.Applied) assertSame(plan, result.plan)
        return result
    }

    fun read(
        plan: CapturePlan,
        source: CaptureSourceIdentity,
        carrier: ByteBuffer,
        onReturn: (CaptureReadResult) -> Unit = {},
    ): CaptureReadResult {
        val results = mutableListOf<CaptureReadResult>()
        assertPostAccepted(owner.postRead(plan, source, carrier) { result ->
            results += result
            onReturn(result)
        })
        drain()
        return results.single()
    }

    fun deliverSourceFrame(texture: SurfaceTexture = initialSurfaceTexture, callbackTexture: SurfaceTexture = texture) {
        val registration = targetPlatform.registrationFor(texture)
        check(registration.handler.post { registration.listener.onFrameAvailable(callbackTexture) })
        drain(registration.handler)
    }

    fun drain() = drain(handler)

    private fun drain(queue: Handler) {
        if (queue.looper === Looper.getMainLooper()) {
            shadowOf(queue.looper).idle()
        } else {
            val settled = CountDownLatch(1)
            check(queue.post { settled.countDown() })
            check(settled.await(5, TimeUnit.SECONDS)) { "Capture commands did not return" }
        }
    }

    fun retire() {
        owner.requestRetirement()
        if (useRealCaptureThread) {
            captureThread.join(5_000)
            check(!captureThread.isAlive) { "Capture thread still running after retirement" }
        } else {
            drain()
        }
    }

    override fun close() {
        try {
            retire()
        } catch (failure: Throwable) {
            stopThreadAndRethrow(failure)
        }
    }

    private fun stopThreadAndRethrow(failure: Throwable): Nothing {
        if (useRealCaptureThread && captureThread.isAlive) {
            fun suppress(cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            runCatching { captureThread.quitSafely() }.onFailure(::suppress)
            runCatching {
                captureThread.join(5_000)
                check(!captureThread.isAlive) { "Unable to stop test thread" }
            }.onFailure(::suppress)
        }
        throw failure
    }

    fun assertQuitNotRequested() = assertFalse(RetirementEvent.QuitRequested in retirementEvents)

    fun assertQuitRequestedOnce() = assertEquals(1, retirementEvents.count { it == RetirementEvent.QuitRequested })

    fun assertProjectionRetiredOnce() {
        val projection = listOf(RetirementEvent.ProjectionStopped, RetirementEvent.Unregistered)
        assertEquals(projection, retirementEvents.filter { it in projection })
        assertEquals(1, projectionPlatform.stopCount)
        assertEquals(1, projectionPlatform.unregisterAttempts)
    }

    fun assertTargetRetiredAfterListenerFence() {
        val target = listOf(RetirementEvent.ListenerCleared, RetirementEvent.SurfaceReleased, RetirementEvent.TextureReleased)
        assertEquals(target, retirementEvents.filter { it in target })
        assertEquals(listOf(initialSurface), targetPlatform.releasedSurfaces)
        assertEquals(listOf(initialSurfaceTexture), targetPlatform.releasedSurfaceTextures)
    }

    fun assertEglRetired() {
        val eglActions = setOf(
            RetirementEvent.Unbound, RetirementEvent.ContextDestroyed, RetirementEvent.PbufferDestroyed,
            RetirementEvent.InitializationReleased, RetirementEvent.ThreadReleased,
        )
        val events = retirementEvents.filter { it in eglActions }
        assertEquals(eglActions, events.toSet())
        assertEquals(eglActions.size, events.size)

        assertRetirementOrder(RetirementEvent.Unbound, RetirementEvent.ContextDestroyed)
        assertRetirementOrder(RetirementEvent.Unbound, RetirementEvent.PbufferDestroyed)
        assertRetirementOrder(RetirementEvent.ContextDestroyed, RetirementEvent.InitializationReleased)
        assertRetirementOrder(RetirementEvent.PbufferDestroyed, RetirementEvent.InitializationReleased)
        assertRetirementOrder(RetirementEvent.TextureReleased, RetirementEvent.InitializationReleased)
        assertRetirementOrder(RetirementEvent.InitializationReleased, RetirementEvent.ThreadReleased)
    }

    private fun assertRetirementOrder(first: RetirementEvent, second: RetirementEvent) {
        val firstIndex = retirementEvents.lastIndexOf(first)
        val secondIndex = retirementEvents.indexOf(second)
        assertTrue(firstIndex >= 0 && firstIndex < secondIndex, "Expected $first before $second in $retirementEvents")
    }

    fun assertOldTargetStillReadable(source: CaptureSourceIdentity) {
        deliverSourceFrame()
        assertSame(source, factPort.sourceIdentities.single())
        val carrier = sentinelCarrier(initialPlan.rgbaLayout.byteCount)
        assertIs<CaptureReadResult.Filled>(read(initialPlan, source, carrier))
        assertEquals(listOf(initialSurfaceTexture), targetPlatform.latchAttempts)
        assertEquals(1, gles.readbackAttempts)
        assertReadback(initialPlan, carrier)
        assertTrue(factPort.captureFailures.isEmpty())
    }
}

internal enum class RetirementEvent(val isEgl: Boolean = false) {
    QuitRequested,
    ProjectionStopped,
    Unregistered,
    ListenerCleared,
    SurfaceReleased,
    TextureReleased,
    DisplayDetached,
    DisplayReleaseAttempted,
    DisplayReleased,
    Unbound(true),
    ContextDestroyed(true),
    PbufferDestroyed(true),
    InitializationReleased(true),
    ThreadReleased(true),
}

internal data class CaptureResizeFact(val projection: CaptureProjectionIdentity, val widthPx: Int, val heightPx: Int)

internal class RecordingCaptureFacts : SessionCaptureFactPort {
    val openResults = mutableListOf<CaptureOpenResult>()
    val applyResults = mutableListOf<CaptureApplyResult>()
    val sourceIdentities = mutableListOf<CaptureSourceIdentity>()
    val captureFailures = mutableListOf<Exception>()
    val projectionStops = mutableListOf<CaptureProjectionIdentity>()
    val contentResizes = mutableListOf<CaptureResizeFact>()
    val visibility = mutableListOf<Pair<CaptureProjectionIdentity, Boolean>>()
    var onOpenResult: ((CaptureOpenResult) -> Unit)? = null
    var onApplyResult: ((CaptureApplyResult) -> Unit)? = null
    var onFailure: ((Exception) -> Unit)? = null

    override fun onOpenReturned(result: CaptureOpenResult) {
        openResults += result
        onOpenResult?.invoke(result)
    }

    override fun onApplyReturned(result: CaptureApplyResult) {
        applyResults += result
        onApplyResult?.invoke(result)
    }

    override fun onSourceAvailable(sourceIdentity: CaptureSourceIdentity) {
        sourceIdentities += sourceIdentity
    }

    override fun onProjectionStopped(projectionIdentity: CaptureProjectionIdentity) {
        projectionStops += projectionIdentity
    }

    override fun onCapturedContentResize(projectionIdentity: CaptureProjectionIdentity, widthPx: Int, heightPx: Int) {
        contentResizes += CaptureResizeFact(projectionIdentity, widthPx, heightPx)
    }

    override fun onCapturedContentVisibilityChanged(projectionIdentity: CaptureProjectionIdentity, isVisible: Boolean) {
        visibility += projectionIdentity to isVisible
    }

    override fun onCaptureNotificationException(failure: Exception) {
        captureFailures += failure
        onFailure?.invoke(failure)
    }
}
