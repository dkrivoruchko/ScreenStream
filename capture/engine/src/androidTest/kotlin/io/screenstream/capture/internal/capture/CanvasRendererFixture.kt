package io.screenstream.capture.internal.capture

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals

/**
 * Owns real Canvas input and GLES readback for the serial raw-pixel tests. The caller posts the target-size image
 * through Canvas. The frame listener schedules readback on the capture thread, which also owns graphics setup and
 * retirement. Pixel comparison stays with the test and uses the precision selected by the actual renderer.
 */
internal class CanvasRendererFixture(
    private val eglPlatform: EglPlatform = AndroidEglPlatform,
    private val targetPlatform: TargetPlatform = AndroidTargetPlatform,
) : TargetOwner.FrameSignalSink, CaptureCallbackBoundary, AutoCloseable {
    private val captureThread = HandlerThread("sce-img01-renderer").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private val pendingTicket = AtomicReference<ReadTicket?>()
    private val closeRequested = AtomicBoolean(false)
    // Written on the capture lane and published as a snapshot with the completed Readback.
    private var latchedImage: LatchedImage? = null

    @Volatile
    private var quitRequestOutcome: Result<Unit>? = null
    private var cleanupWithoutWaiter: AwaitableCommand<Unit>? = null

    fun render(
        plan: CapturePlan,
        targetImage: RawPixelOracle.TargetImage,
        caseName: String,
        carrier: ByteBuffer = ByteBuffer.allocateDirect(plan.rgbaCarrierByteCount),
        canvasFillColor: Int? = null,
        onReadback: (Readback) -> Unit = {},
    ): Readback = withResources(plan, caseName) { resources ->
        renderFrame(resources, targetImage, caseName, carrier, canvasFillColor).also(onReadback)
    }

    fun renderSequence(
        plans: List<CapturePlan>,
        targetImage: RawPixelOracle.TargetImage,
        caseName: String,
    ): List<Readback> {
        val initial = plans.first()
        require(plans.all { plan ->
            val sameTargetSize = plan.minimumTargetWidthPx == initial.minimumTargetWidthPx &&
                    plan.minimumTargetHeightPx == initial.minimumTargetHeightPx
            val sameOutputSize = plan.outputWidthPx == initial.outputWidthPx && plan.outputHeightPx == initial.outputHeightPx
            sameTargetSize && sameOutputSize
        }) { "$caseName: a same-Target sequence requires constant Target and output dimensions" }
        return withResources(initial, caseName) { resources ->
            plans.mapIndexed { index, plan ->
                val frameName = "$caseName frame ${index + 1}"
                if (index != 0) {
                    val apply = AwaitableCommand("$frameName apply") {
                        resources.eglOwner.checkTargetAndOutputLimits(plan)
                        resources.renderer.applyAfterPreflight(plan)
                    }
                    check(captureHandler.post(apply)) { "$frameName: apply post was rejected" }
                    apply.await()
                }
                renderFrame(resources, targetImage, frameName, ByteBuffer.allocateDirect(plan.rgbaCarrierByteCount))
            }
        }
    }

    private fun renderFrame(
        resources: OpenedResources,
        targetImage: RawPixelOracle.TargetImage,
        caseName: String,
        carrier: ByteBuffer,
        canvasFillColor: Int? = null,
    ): Readback {
        reportPrecision(caseName, resources.precision, selectedOutcome = "selected/attempted")
        val ticket = ReadTicket(caseName) {
            latchedImage = null
            resources.renderer.readFrameInto(carrier)
            checkNotNull(latchedImage) { "$caseName: the read produced no acquired image metadata" }
        }
        check(pendingTicket.compareAndSet(null, ticket)) { "$caseName: another frame ticket is pending" }
        postTargetImage(resources.target.producerSurface, targetImage, ticket, canvasFillColor)
        val acquired = ticket.await()
        reportPrecision(caseName, resources.precision, selectedOutcome = "exercised")
        return Readback(carrier, resources.precision, acquired.transform, acquired.timestampNanos)
    }

    private fun <T> withResources(
        plan: CapturePlan,
        caseName: String,
        block: (OpenedResources) -> T,
    ): T {
        check(!closeRequested.get())
        val resources = acquireResources(plan, caseName)
        var primaryFailure: Throwable? = null
        try {
            return block(resources)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                closeResources(resources, caseName)
            } catch (cleanupFailure: Throwable) {
                val primary = primaryFailure
                if (primary != null) {
                    primary.addSuppressed(cleanupFailure)
                } else {
                    throw cleanupFailure
                }
            }
        }
    }

    override fun onFrameSignal(availability: SourceAvailability) {
        val ticket = pendingTicket.getAndSet(null) ?: return
        val accepted = try {
            captureHandler.post { ticket.read() }
        } catch (failure: Throwable) {
            ticket.fail(failure)
            return
        }
        if (!accepted) ticket.fail(AssertionError("${ticket.caseName}: readback post was rejected"))
    }

    override fun onCallbackException(identity: CaptureCallbackIdentity, failure: Exception) {
        pendingTicket.getAndSet(null)?.fail(failure)
    }

    /**
     * Posts the quit request after the serial caller has left [render]. [close] waits for thread exit, then checks
     * the request outcome and any pending cleanup result.
     */
    fun requestClose() {
        if (!closeRequested.compareAndSet(false, true)) return
        pendingTicket.getAndSet(null)?.fail(AssertionError("renderer harness closed with a pending frame ticket"))
        // The serial caller posts this behind any accepted fence. That fence can still enqueue its immediate
        // disposal turn, which quitSafely will drain even when this marker runs first.
        check(
            captureHandler.post {
                quitRequestOutcome = runCatching {
                    check(captureThread.quitSafely()) { "Capture HandlerThread rejected quitSafely" }
                }
            },
        ) { "Capture HandlerThread rejected the shutdown marker" }
    }

    override fun close() {
        requestClose()
        awaitClosed()
    }

    fun awaitClosed() {
        try {
            captureThread.join(TIMEOUT_MILLIS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        }
        if (captureThread.isAlive) {
            throw AssertionError(
                "Capture HandlerThread did not terminate within $TIMEOUT_MILLIS ms", quitRequestOutcome?.exceptionOrNull()
            )
        }
        checkNotNull(quitRequestOutcome) { "Capture HandlerThread exited before its shutdown marker ran" }.getOrThrow()
        val cleanup = cleanupWithoutWaiter
        cleanupWithoutWaiter = null
        cleanup?.claimOutcome()?.getOrThrow()
    }

    private fun openResources(plan: CapturePlan): OpenedResources {
        val eglOwner = EglOwner(egl = eglPlatform)
        var targetOwner: TargetOwner? = null
        var renderer: GLRenderer? = null
        try {
            val precision = eglOwner.open()
            val openedTarget = TargetOwner(
                captureHandler = captureHandler,
                eglOwner = eglOwner,
                frameSignalSink = this,
                callbackBoundary = this,
                expectedProjectionToken = ProjectionOwner.Token(),
                platformSdkInt = Build.VERSION.SDK_INT,
                platform = object : TargetPlatform by targetPlatform {
                    override fun getTransformMatrix(surfaceTexture: SurfaceTexture, destination: FloatArray) {
                        targetPlatform.getTransformMatrix(surfaceTexture, destination)
                        latchedImage = LatchedImage(destination.copyOf(), surfaceTexture.timestamp)
                    }
                },
            )
            targetOwner = openedTarget
            openedTarget.open(plan)
            openedTarget.installListener()
            val openedRenderer = GLRenderer(
                eglOwner = eglOwner,
                targetOwner = openedTarget,
                precision = precision,
                readbackClock = { 0L },
                platformSdkInt = Build.VERSION.SDK_INT,
            )
            renderer = openedRenderer
            openedRenderer.open(plan)
            return OpenedResources(eglOwner, openedTarget, openedRenderer, precision)
        } catch (failure: Throwable) {
            val cleanup = retireOnCaptureThread(eglOwner, targetOwner, renderer)
            cleanup.addTo(failure)
            throw failure
        }
    }

    private fun postTargetImage(
        surface: Surface,
        targetImage: RawPixelOracle.TargetImage,
        ticket: ReadTicket,
        canvasFillColor: Int?,
    ) {
        val bitmap = if (canvasFillColor == null) {
            Bitmap.createBitmap(targetImage.widthPx, targetImage.heightPx, Bitmap.Config.ARGB_8888).apply {
                density = Bitmap.DENSITY_NONE
                setPixels(
                    targetImage.copyTopDownArgbPixels(),
                    0,
                    targetImage.widthPx,
                    0,
                    0,
                    targetImage.widthPx,
                    targetImage.heightPx,
                )
            }
        } else {
            null
        }
        var primaryFailure: Throwable? = null
        var canvasLocked = false
        var unlockAndPostAttempted = false
        var canvas: android.graphics.Canvas? = null
        try {
            canvas = surface.lockCanvas(null)
            canvasLocked = true
            assertEquals(targetImage.widthPx, canvas.width, "${ticket.caseName}: Canvas width")
            assertEquals(targetImage.heightPx, canvas.height, "${ticket.caseName}: Canvas height")
            if (canvasFillColor != null) {
                canvas.drawColor(canvasFillColor, PorterDuff.Mode.SRC)
            } else {
                val paint = Paint().apply {
                    isAntiAlias = false
                    isDither = false
                    isFilterBitmap = false
                }
                canvas.drawBitmap(checkNotNull(bitmap), 0f, 0f, paint)
            }
            unlockAndPostAttempted = true
            surface.unlockCanvasAndPost(canvas)
            canvasLocked = false
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            if (canvasLocked && !unlockAndPostAttempted) {
                try {
                    surface.unlockCanvasAndPost(checkNotNull(canvas))
                } catch (unlockFailure: Throwable) {
                    val primary = primaryFailure
                    if (primary != null) primary.addSuppressed(unlockFailure) else throw unlockFailure
                }
            }
            bitmap?.recycle()
            if (primaryFailure != null) {
                pendingTicket.compareAndSet(ticket, null)
                ticket.fail(primaryFailure)
            }
        }
    }

    private fun closeResources(resources: OpenedResources, caseName: String) {
        val completion = AwaitableCommand<Unit>("$caseName cleanup")
        val fenceAccepted = captureHandler.post {
            val listenerRemoval = try {
                resources.target.fenceAndRemoveListener()
            } catch (failure: Throwable) {
                TargetOwner.ListenerRemovalOutcome(proof = null, failure = failure)
            }
            pendingTicket.getAndSet(null)?.fail(AssertionError("$caseName: source did not settle before listener fence"))
            val disposeAccepted = try {
                captureHandler.post {
                    try {
                        val report = retireOnCaptureThread(
                            eglOwner = resources.eglOwner,
                            targetOwner = resources.target,
                            renderer = resources.renderer,
                            listenerRemoval = listenerRemoval,
                        )
                        report.throwIfAny("$caseName: owner cleanup was not exact")
                        completion.succeed(Unit)
                    } catch (failure: Throwable) {
                        completion.fail(failure)
                    }
                }
            } catch (failure: Throwable) {
                completion.fail(failure)
                false
            }
            if (!disposeAccepted) completion.fail(AssertionError("$caseName: cleanup tail post was rejected"))
        }
        if (!fenceAccepted) completion.fail(AssertionError("$caseName: listener-fence post was rejected"))
        val outcome = try {
            completion.awaitOutcome()
        } catch (failure: Throwable) {
            cleanupWithoutWaiter = completion
            throw failure
        }
        outcome.getOrThrow()
    }

    private fun retireOnCaptureThread(
        eglOwner: EglOwner,
        targetOwner: TargetOwner?,
        renderer: GLRenderer?,
        listenerRemoval: TargetOwner.ListenerRemovalOutcome? = null,
    ): FailureReport {
        val failures = FailureReport()
        val removal = listenerRemoval ?: targetOwner?.let { target ->
            try {
                target.fenceAndRemoveListener()
            } catch (failure: Throwable) {
                failures.add(failure)
                null
            }
        }
        failures.add(removal?.failure)

        val rendererOutcome = renderer?.let { owner ->
            try {
                owner.close()
            } catch (failure: Throwable) {
                failures.add(failure)
                null
            }
        }
        failures.add(rendererOutcome?.cleanupFailure)

        val targetOutcome = targetOwner?.let { owner ->
            try {
                owner.releaseKnownUnattached(removal?.proof)
            } catch (failure: Throwable) {
                failures.add(failure)
                null
            }
        }
        failures.add(targetOutcome?.cleanupFailure)
        if (targetOwner?.blocksEglInitializationRelease == true) {
            failures.add(CapturePhysicalException("Target still blocks EGL teardown"))
        }

        val rendererRetired = (renderer == null) || ((rendererOutcome != null) && (rendererOutcome.residue == null))
        val healthyPrerequisites = (targetOwner?.blocksEglInitializationRelease != true) && rendererRetired
        val eglOutcome = if (healthyPrerequisites || !eglOwner.isHealthy) {
            try {
                eglOwner.close(
                    allowInitializationRelease = targetOwner?.blocksEglInitializationRelease != true,
                )
            } catch (failure: Throwable) {
                failures.add(failure)
                null
            }
        } else {
            failures.add(CapturePhysicalException("Healthy EGL teardown prerequisites remain unproved"))
            null
        }
        failures.add(eglOutcome?.cleanupFailure)
        failures.add(eglOutcome?.residue)

        val namespaceProof = eglOutcome?.namespaceDestroyedProof
        val rendererGlNamesRetired = (namespaceProof != null) && (renderer != null) && renderer.retireGLNamesAfterContextDestroyed(namespaceProof)
        val targetOesTextureNameRetired =
            (namespaceProof != null) && (targetOwner != null) && targetOwner.retireOesTextureNameAfterContextDestroyed(namespaceProof)
        if (!rendererGlNamesRetired) failures.add(rendererOutcome?.residue)
        if (!targetOesTextureNameRetired) failures.add(targetOutcome?.residue)
        return failures
    }

    private fun acquireResources(plan: CapturePlan, caseName: String): OpenedResources {
        val setup = AwaitableCommand("$caseName setup") { openResources(plan) }
        if (!captureHandler.post(setup)) throw AssertionError("$caseName setup post was rejected")

        val outcome = try {
            setup.awaitOutcome()
        } catch (failure: Throwable) {
            // The same handler orders this after setup, including when setup finished as the wait failed.
            val cleanup = AwaitableCommand("$caseName abandoned setup cleanup") {
                setup.claimOutcome().fold(
                    onSuccess = { resources ->
                        retireOnCaptureThread(resources.eglOwner, resources.target, resources.renderer)
                            .throwIfAny("$caseName: setup retirement failed")
                    },
                    onFailure = failure::addSuppressed,
                )
            }
            cleanupWithoutWaiter = cleanup
            try {
                check(captureHandler.post(cleanup)) { "$caseName abandoned setup cleanup post was rejected" }
            } catch (cleanupFailure: Throwable) {
                cleanup.fail(cleanupFailure)
            }
            throw failure
        }
        return outcome.getOrThrow()
    }

    private fun reportPrecision(
        caseName: String,
        precision: EglOwner.FragmentPrecision,
        selectedOutcome: String,
    ) {
        val selectedBranch: String
        val unselectedBranch: String
        when (precision) {
            EglOwner.FragmentPrecision.High -> {
                selectedBranch = "highp"
                unselectedBranch = "mediump"
            }

            EglOwner.FragmentPrecision.Medium -> {
                selectedBranch = "mediump"
                unselectedBranch = "highp"
            }
        }
        Log.i(
            PRECISION_LOG_TAG,
            "case=$caseName, naturalFragmentPrecision=$selectedBranch, " +
                    "$selectedBranch=$selectedOutcome, $unselectedBranch=unexercised",
        )
    }


    private class LatchedImage(val transform: FloatArray, val timestampNanos: Long)

    private class ReadTicket(val caseName: String, read: () -> LatchedImage) {
        private val completion = AwaitableCommand("$caseName readback", read)

        fun read() = completion.run()

        fun fail(failure: Throwable) {
            completion.fail(failure)
        }

        fun await(): LatchedImage = completion.await()
    }

    /**
     * A one-shot command result. A waiter interruption leaves an accepted capture-thread turn live. Cleanup
     * can claim the result in a later capture turn or after joining the thread.
     */
    private class AwaitableCommand<T>(
        private val name: String,
        private val action: (() -> T)? = null,
    ) : Runnable {
        private sealed interface Outcome<out T> {
            class Value<T>(val value: T) : Outcome<T>
            class Failed(val failure: Throwable) : Outcome<Nothing>
            data object Claimed : Outcome<Nothing>
        }

        private val completion = CountDownLatch(1)
        private val outcome = AtomicReference<Outcome<T>?>()

        override fun run() {
            val command = checkNotNull(action)
            try {
                succeed(command())
            } catch (failure: Throwable) {
                fail(failure)
            }
        }

        fun succeed(value: T) {
            if (outcome.compareAndSet(null, Outcome.Value(value))) completion.countDown()
        }

        fun fail(failure: Throwable) {
            if (outcome.compareAndSet(null, Outcome.Failed(failure))) completion.countDown()
        }

        fun await(): T = awaitOutcome().getOrThrow()

        fun awaitOutcome(): Result<T> {
            if (!completion.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw AssertionError("$name did not settle within $TIMEOUT_MILLIS ms")
            }
            return claimOutcome()
        }

        fun claimOutcome(): Result<T> =
            when (val settled = outcome.getAndSet(Outcome.Claimed)) {
                is Outcome.Value -> Result.success(settled.value)
                is Outcome.Failed -> Result.failure(settled.failure)
                null, Outcome.Claimed -> error("$name has no unclaimed outcome")
            }
    }

    private class FailureReport {
        private val failures = mutableListOf<Throwable>()

        fun add(failure: Throwable?) {
            if ((failure != null) && failures.none { it === failure }) failures += failure
        }

        fun addTo(primary: Throwable) {
            for (failure in failures) primary.addSuppressed(failure)
        }

        fun throwIfAny(message: String) {
            if (failures.isEmpty()) return
            val assertion = AssertionError(message)
            for (failure in failures) assertion.addSuppressed(failure)
            throw assertion
        }
    }

    private class OpenedResources(
        val eglOwner: EglOwner,
        val target: TargetOwner,
        val renderer: GLRenderer,
        val precision: EglOwner.FragmentPrecision,
    )

    internal class Readback(
        val carrier: ByteBuffer,
        val precision: EglOwner.FragmentPrecision,
        val transform: FloatArray,
        val acquiredTimestampNanos: Long,
    )

    private companion object {
        private const val TIMEOUT_MILLIS = 30_000L
        private const val PRECISION_LOG_TAG = "GLRendererRawPixel"
    }
}
