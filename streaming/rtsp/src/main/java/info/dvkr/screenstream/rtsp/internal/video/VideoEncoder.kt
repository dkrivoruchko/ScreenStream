package info.dvkr.screenstream.rtsp.internal.video

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import info.dvkr.screenstream.rtsp.internal.Codec
import info.dvkr.screenstream.rtsp.internal.EncoderUtils.resolveH264ProfileLevel
import info.dvkr.screenstream.rtsp.internal.MasterClock
import info.dvkr.screenstream.rtsp.internal.MediaFrame
import info.dvkr.screenstream.rtsp.internal.VideoCodecInfo
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.Av1Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.H264Packet
import info.dvkr.screenstream.rtsp.internal.rtsp.packets.H265Packet
import info.dvkr.screenstream.rtsp.internal.stripAnnexBStartCode
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal class VideoEncoder(
    private val log: Logger,
    private val codecInfo: VideoCodecInfo,
    private val onVideoInfo: (codec: MediaCodec, sps: ByteArray, pps: ByteArray?, vps: ByteArray?) -> Unit,
    private val onVideoFrame: (MediaFrame.VideoFrame) -> Unit,
    private val onFps: (Int) -> Unit,
    private val onError: (Failure) -> Unit,
) {
    private enum class State { IDLE, PREPARED, RUNNING, STOPPED }

    internal data class Failure(
        val cause: Throwable,
        val stage: String,
        val codec: String,
        val mime: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
        val sourceCodec: MediaCodec?,
        val cleanupFailed: Boolean = false,
    )

    private data class StopSnapshot(
        val eglRenderer: EglRenderer?,
        val videoEncoder: MediaCodec?,
        val stopCodec: Boolean,
        val handler: Handler?,
        val handlerThread: HandlerThread?
    )

    private val fpsCalculator = FpsCalculator { framesPerSecond ->
        onFps.invoke(framesPerSecond)
    }

    private val encoderLock = Any()
    private var currentState = State.IDLE
        set(value) {
            field = value
            log.v("VideoEncoder.currentState", "State changed to: $value")
        }

    private var videoEncoder: MediaCodec? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var eglRenderer: EglRenderer? = null
    private var isCodecConfigSent: Boolean = false
    private var lastBitrate: Int? = null
    private var preparedFps: Int = 0
    private var codecIsTerminal: Boolean = false
    private var acceptingCallbacks: Boolean = false
    private val adjustedBufferInfo = MediaCodec.BufferInfo()

    internal var width: Int = 0
        private set

    internal var height: Int = 0
        private set

    internal val inputSurfaceTexture: SurfaceTexture?
        get() = eglRenderer?.inputSurfaceTexture

    internal fun prepare(
        width: Int,
        height: Int,
        fps: Int,
        bitRate: Int,
        h264Profile: RtspSettings.Values.H264Profile = RtspSettings.Values.H264Profile.AUTO
    ): Result<Unit> {
        synchronized(encoderLock) { check(currentState == State.IDLE) }
        var stage = "prepare"
        var cleanupFailed = false
        fun recordCleanupFailure(cause: Throwable, failure: Throwable) {
            cleanupFailed = true
            if (failure !== cause) cause.addSuppressed(failure)
        }

        return runCatching {
            synchronized(encoderLock) {
                this.width = width
                this.height = height
                preparedFps = fps
                lastBitrate = bitRate
                codecIsTerminal = false
                require(width % 2 == 0 && height % 2 == 0) { "Width and height must be even. Received: $width x $height" }
                require(fps > 0) { "FPS must be > 0. Received: $fps" }

                val callbackThread = HandlerThread("VideoEncoderHandler", Process.THREAD_PRIORITY_DISPLAY)
                handlerThread = callbackThread
                callbackThread.start()
                val callbackHandler = Handler(callbackThread.looper)
                handler = callbackHandler

                val profileLevel = if (codecInfo.codec == Codec.Video.H264) {
                    codecInfo.capabilities.resolveH264ProfileLevel(profile = h264Profile, width = width, height = height, fps = fps, bitRate = bitRate)
                } else {
                    null
                }
                fun createCandidate(format: MediaFormat): MediaCodec {
                    stage = "configure"
                    val candidate = MediaCodec.createByCodecName(codecInfo.name)
                    try {
                        stage = "setCallback"
                        candidate.setCallback(createCodecCallback(), callbackHandler)
                        stage = "configure"
                        candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        return candidate
                    } catch (cause: Throwable) {
                        runCatching { candidate.release() }.onFailure { recordCleanupFailure(cause, it) }
                        throw cause
                    }
                }

                val encoder = try {
                    createCandidate(createFormat(width = width, height = height, fps = fps, bitRate = bitRate, profileLevel = profileLevel))
                } catch (cause: Throwable) {
                    if (profileLevel == null || stage == "setCallback" || cleanupFailed) throw cause
                    log.w("VideoEncoder.prepare", "MediaCodec failed to configure with H.264 profile $h264Profile. Retrying with AUTO profile.", cause)
                    try {
                        createCandidate(createFormat(width = width, height = height, fps = fps, bitRate = bitRate))
                    } catch (retryCause: Throwable) {
                        if (retryCause !== cause) retryCause.addSuppressed(cause)
                        throw retryCause
                    }
                }
                videoEncoder = encoder

                stage = "createInputSurface"
                val surface = encoder.createInputSurface()
                stage = "eglInit"
                val renderer = try {
                    EglRenderer(log, width, height, surface) { cause ->
                        synchronized(encoderLock) {
                            if (!isCodecActive(encoder)) return@synchronized false
                            reportFailure("eglRender", cause, encoder)
                            true
                        }
                    }
                } catch (cause: Throwable) {
                    runCatching { surface.release() }.onFailure { recordCleanupFailure(cause, it) }
                    throw cause
                }
                eglRenderer = renderer
                renderer.initialize()
                renderer.setFps(fps)
                currentState = State.PREPARED
            }
        }.onFailure { cause ->
            runCatching { stopInternal(force = true, logTag = "prepareCleanup") }
                .onFailure { recordCleanupFailure(cause, it) }
            reportFailure(stage, cause, sourceCodec = null, bitrate = bitRate, cleanupFailed = cleanupFailed)
        }
    }

    private fun createFormat(
        width: Int,
        height: Int,
        fps: Int,
        bitRate: Int,
        profileLevel: MediaCodecInfo.CodecProfileLevel? = null,
    ): MediaFormat = MediaFormat.createVideoFormat(codecInfo.codec.mimeType, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 0)
        setInteger(MediaFormat.KEY_PRIORITY, 1)
        profileLevel?.let {
            setInteger(MediaFormat.KEY_PROFILE, it.profile)
            setInteger(MediaFormat.KEY_LEVEL, it.level)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            if (codecInfo.isCBRModeSupported) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        )
    }

    internal fun start(): Unit = synchronized(encoderLock) {
        log.v("VideoEncoder.start")
        if (currentState != State.PREPARED) {
            log.w("VideoEncoder.start", "Cannot start unless state is PREPARED. Current: $currentState")
            return
        }
        isCodecConfigSent = false
        try {
            checkNotNull(videoEncoder).start()
            currentState = State.RUNNING
            acceptingCallbacks = true
            checkNotNull(eglRenderer).startAsync()
        } catch (cause: Throwable) {
            reportFailure("start", cause, sourceCodec = null)
            throw cause
        }

        log.v("VideoEncoder.start", "Done")
    }

    internal fun stop() {
        log.v("VideoEncoder.stop")
        if (stopInternal(force = false, logTag = "stopInternal").not()) return
        log.v("VideoEncoder.stop", "Done")
    }

    internal fun closeFrameAdmission() = synchronized(encoderLock) {
        acceptingCallbacks = false
    }

    private fun stopInternal(force: Boolean, logTag: String): Boolean {
        val snapshot = synchronized(encoderLock) {
            if (!force && (currentState == State.IDLE || currentState == State.STOPPED)) {
                log.w("VideoEncoder.stop", "Cannot stop unless state is PREPARED or RUNNING. Current: $currentState")
                return@synchronized null
            }

            val stopCodec = currentState == State.RUNNING
            acceptingCallbacks = false
            currentState = State.STOPPED
            isCodecConfigSent = false
            lastBitrate = null

            StopSnapshot(eglRenderer, videoEncoder, stopCodec, handler, handlerThread).also {
                eglRenderer = null
                handler = null
                handlerThread = null
            }
        } ?: return false

        val completion = CompletableFuture<Unit>()
        fun finishStop(rendererFailure: Throwable?) {
            val result = runCatching {
                val codecFailure = runCatching { releaseCodec(snapshot, logTag) }.exceptionOrNull()
                if (rendererFailure != null) {
                    log.w("VideoEncoder.$logTag", "Renderer stop failed", rendererFailure)
                    if (codecFailure != null && rendererFailure !== codecFailure) rendererFailure.addSuppressed(codecFailure)
                    throw rendererFailure
                }
                codecFailure?.let { throw it }
            }
            try {
                synchronized(encoderLock) { currentState = State.IDLE }
            } finally {
                result.fold(completion::complete, completion::completeExceptionally)
            }
        }
        val rendererCleanup = snapshot.eglRenderer?.stop() ?: CompletableFuture.completedFuture(Unit)
        rendererCleanup.whenCompleteAsync({ _, failure -> finishStop(failure) }, Dispatchers.IO.asExecutor())

        // Timing out does not cancel the renderer or the codec release chained to it.
        try {
            completion.get(3000, TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
        return true
    }

    private fun releaseCodec(snapshot: StopSnapshot, logTag: String) {
        var failure: Throwable? = null
        fun release(action: () -> Unit) {
            runCatching(action).onFailure { cause ->
                val previous = failure
                if (previous == null) failure = cause
                else if (previous !== cause) previous.addSuppressed(cause)
            }
        }

        snapshot.videoEncoder?.let { encoder ->
            val stopCodec = synchronized(encoderLock) {
                videoEncoder = null
                snapshot.stopCodec && !codecIsTerminal
            }
            if (stopCodec) release {
                runCatching { encoder.stop() }
                    .onFailure { log.w("VideoEncoder.$logTag", "Codec stop failed", it) }
                    .getOrThrow()
            }
            release {
                runCatching { encoder.release() }
                    .onFailure { log.w("VideoEncoder.$logTag", "Codec release failed", it) }
                    .getOrThrow()
            }
        }

        release { snapshot.handler?.removeCallbacksAndMessages(null) }

        snapshot.handlerThread?.apply {
            release { quitSafely() }
            release {
                runCatching { join(250) }
                    .onFailure { log.w("VideoEncoder.$logTag", "handlerThread.join() interrupted", it) }
                    .getOrThrow()
            }
            if (isAlive) {
                log.w("VideoEncoder.$logTag", "handlerThread.join() took too long, forcing a shutdown")
                release { quit() }
                release {
                    runCatching { join(250) }
                        .onFailure { log.w("VideoEncoder.$logTag", "handlerThread forced join interrupted", it) }
                        .getOrThrow()
                }
                if (isAlive) {
                    log.w("VideoEncoder.$logTag", "Worker still alive after forced shutdown: name=$name, state=$state")
                    release { error("Video encoder callback thread did not stop") }
                }
            }
        }
        failure?.let { throw it }
    }

    internal fun setBitrate(newBitrate: Int): Unit = synchronized(encoderLock) {
        if (currentState != State.RUNNING) {
            log.w("VideoEncoder.setBitrate", "Ignoring setBitrate($newBitrate); not in RUNNING state.")
            return
        }
        if (codecIsTerminal) return
        if (newBitrate <= 0) {
            log.w("VideoEncoder.setBitrate", "Ignoring non-positive bitrate: $newBitrate")
            return
        }
        val bitrateRange = codecInfo.capabilities.videoCapabilities?.bitrateRange
        val bitrate = bitrateRange?.let { newBitrate.coerceIn(it.lower, it.upper) } ?: newBitrate
        if (bitrate != newBitrate) {
            log.w("VideoEncoder.setBitrate", "Clamped bitrate $newBitrate -> $bitrate")
        }
        if (lastBitrate == bitrate) return
        runCatching {
            videoEncoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate) })
        }.onSuccess {
            lastBitrate = bitrate
        }.onFailure {
            log.w("VideoEncoder.setBitrate", "Error while updating bitrate; codec in invalid state.", it)
        }
    }

    internal fun requestKeyFrame(): Unit = synchronized(encoderLock) {
        if (currentState != State.RUNNING) {
            log.w("VideoEncoder.requestKeyFrame", "Ignoring; encoder not RUNNING (state=$currentState)")
            return
        }
        if (codecIsTerminal) return
        runCatching {
            val bundle = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            videoEncoder?.setParameters(bundle)
            log.v("VideoEncoder.requestKeyFrame", "Sync frame requested")
        }.onFailure {
            log.w("VideoEncoder.requestKeyFrame", "Keyframe request failed", it)
        }
    }

    // The service must still accept the first error after the codec becomes terminal.
    internal fun isCurrentCodec(codec: MediaCodec): Boolean = synchronized(encoderLock) {
        codec === videoEncoder
    }

    internal fun isCodecActive(codec: MediaCodec): Boolean = synchronized(encoderLock) {
        codec === videoEncoder && acceptingCallbacks && !codecIsTerminal
    }

    private fun reportFailure(
        stage: String,
        cause: Throwable,
        sourceCodec: MediaCodec?,
        bitrate: Int = checkNotNull(lastBitrate),
        cleanupFailed: Boolean = false,
    ) {
        if (sourceCodec != null && cause is MediaCodec.CodecException) markTerminalIfNeeded(cause)
        onError(Failure(cause, stage, codecInfo.name, codecInfo.codec.mimeType, width, height, preparedFps, bitrate, sourceCodec, cleanupFailed))
    }

    private fun markTerminalIfNeeded(cause: MediaCodec.CodecException) {
        if (cause.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED || (!cause.isRecoverable && !cause.isTransient)) {
            codecIsTerminal = true
        }
    }

    private fun createCodecCallback(): MediaCodec.Callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // No-op: We use a Surface input (EGL). No direct input buffers needed.
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            var released = false
            fun releaseBuffer() {
                if (released) return
                released = true
                releaseOutputBufferSafely(codec, index)
            }

            runCatching {
                synchronized(encoderLock) {
                    if (!isCodecActive(codec)) {
                        // The live codec may need its outstanding buffers back to unblock the final EGL swap.
                        if (codec === videoEncoder && !codecIsTerminal) releaseBuffer()
                        return
                    }
                    if (info.size == 0) {
                        releaseBuffer()
                        return
                    }

                    val outputBuffer = codec.getOutputBuffer(index) ?: run {
                        releaseBuffer()
                        return
                    }

                    outputBuffer.position(info.offset)
                    outputBuffer.limit(info.offset + info.size)

                    val adjustedInfo = adjustedBufferInfo.apply {
                        val forcedPtsUs = MasterClock.relativeTimeUs()
                        set(info.offset, info.size, forcedPtsUs, info.flags)
                    }

                    val flags = adjustedInfo.flags
                    val isKeyFrame = flags.hasFlag(MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    if (flags.hasFlag(MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                        if (!isCodecConfigSent) {
                            outputBuffer.duplicate().extractCodecConfig(adjustedInfo)?.let { (sps, pps, vps) ->
                                onVideoInfo(codec, sps.stripAnnexBStartCode(), pps?.stripAnnexBStartCode(), vps?.stripAnnexBStartCode())
                                isCodecConfigSent = true
                            }
                        }
                        releaseBuffer()
                        return
                    }

                    if (flags.hasFlag(MediaCodec.BUFFER_FLAG_END_OF_STREAM)) {
                        releaseBuffer()
                        return
                    }

                    if (!isCodecConfigSent && isKeyFrame) {
                        outputBuffer.duplicate().extractCodecConfig(adjustedInfo)?.let { (sps, pps, vps) ->
                            onVideoInfo(codec, sps.stripAnnexBStartCode(), pps?.stripAnnexBStartCode(), vps?.stripAnnexBStartCode())
                            isCodecConfigSent = true
                        }
                    }

                    fpsCalculator.recordFrame()

                    val videoFrame = MediaFrame.VideoFrame(
                        data = outputBuffer,
                        info = MediaFrame.Info(
                            offset = adjustedInfo.offset,
                            size = adjustedInfo.size,
                            timestamp = adjustedInfo.presentationTimeUs,
                            isKeyFrame = isKeyFrame
                        ),
                        releaseCallback = ::releaseBuffer
                    )
                    // The RTSP delivery path copies codec-owned bytes synchronously.
                    try {
                        onVideoFrame(videoFrame)
                    } finally {
                        releaseBuffer()
                    }
                }
            }.onFailure { cause ->
                synchronized(encoderLock) {
                    if (!isCodecActive(codec)) {
                        log.v(
                            "VideoEncoder.CodecCallback.onOutputBufferAvailable",
                            "Ignoring stale codec callback failure"
                        )
                        return@onFailure
                    }

                    log.w("VideoEncoder.CodecCallback.onOutputBufferAvailable", "Codec callback failed")
                    releaseBuffer()
                    if (isCodecActive(codec)) {
                        reportFailure("outputCallback", cause, codec)
                    } else {
                        log.v(
                            "VideoEncoder.CodecCallback.onOutputBufferAvailable",
                            "Ignoring callback failure after stop/reconfigure"
                        )
                    }
                }
            }
        }

        override fun onError(codec: MediaCodec, cause: MediaCodec.CodecException): Unit = synchronized(encoderLock) {
            if (!isCodecActive(codec)) {
                if (codec === videoEncoder) markTerminalIfNeeded(cause)
                log.v("VideoEncoder.CodecCallback.onError", "Ignoring stale codec error")
                return
            }
            log.w("VideoEncoder.CodecCallback.onError", "Codec callback failed")
            reportFailure("codecCallback", cause, codec)
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat): Unit = synchronized(encoderLock) {
            if (!isCodecActive(codec) || isCodecConfigSent) return
            format.extractCodecConfigFromFormat()?.let { (sps, pps, vps) ->
                onVideoInfo(codec, sps.stripAnnexBStartCode(), pps?.stripAnnexBStartCode(), vps?.stripAnnexBStartCode())
                isCodecConfigSent = true
            }
        }
    }

    private fun Int.hasFlag(flag: Int) = (this and flag) != 0

    private fun releaseOutputBufferSafely(codec: MediaCodec, index: Int) {
        runCatching { codec.releaseOutputBuffer(index, false) }
    }

    private fun ByteBuffer.extractCodecConfig(bufferInfo: MediaCodec.BufferInfo): Triple<ByteArray, ByteArray?, ByteArray?>? =
        when (codecInfo.codec) {
            is Codec.Video.H264 -> H264Packet.extractSpsPps(this)?.let { (sps, pps) ->
                Triple(sps, pps, null)
            }

            is Codec.Video.H265 -> H265Packet.extractSpsPpsVps(this)?.let { (sps, pps, vps) ->
                Triple(sps, pps, vps)
            }

            is Codec.Video.AV1 -> Av1Packet.extractObuSeq(log, this, bufferInfo)?.let { seqHeader ->
                Triple(seqHeader, null, null)
            }
        }

    private fun MediaFormat.extractCodecConfigFromFormat(): Triple<ByteArray, ByteArray?, ByteArray?>? =
        when (codecInfo.codec) {
            is Codec.Video.H264 -> {
                val spsBuf = getByteBuffer("csd-0") ?: return null
                val ppsBuf = getByteBuffer("csd-1")
                val sps = spsBuf.toRawNalOrAnnexBFirstNal()
                val pps = ppsBuf?.toRawNalOrAnnexBFirstNal()
                sps?.let { Triple(it, pps, null) }
            }

            is Codec.Video.H265 -> {
                val csd0 = getByteBuffer("csd-0") ?: return null
                // Try as Annex-B first
                H265Packet.extractSpsPpsVps(csd0)?.let { (sps, pps, vps) -> Triple(sps, pps, vps) } ?: run {
                    // If not Annex-B, try convert HVCC to Annex-B and re-parse
                    val converted = convertLengthPrefixedToAnnexB(csd0)
                    converted?.let { H265Packet.extractSpsPpsVps(it) }?.let { (sps, pps, vps) -> Triple(sps, pps, vps) }
                }
            }

            is Codec.Video.AV1 -> getByteBuffer("csd-0")?.takeIf { it.remaining() >= 4 }?.let { av1Csd ->
                Triple(av1Csd.toByteArray(), null, null)
            }
        }

    private fun ByteBuffer.toRawNalOrAnnexBFirstNal(): ByteArray? {
        val dup = duplicate()
        if (dup.remaining() < 1) return null
        // Annex-B: return bytes between first and (optional) next start code
        if (dup.remaining() >= 4 && dup.get(0) == 0.toByte() && dup.get(1) == 0.toByte() &&
            ((dup.get(2) == 1.toByte()) || (dup.get(2) == 0.toByte() && dup.get(3) == 1.toByte()))
        ) {
            // Skip first start code
            val startSize = if (dup.get(2) == 1.toByte()) 3 else 4
            dup.position(startSize)
            val tail = dup.slice()
            // Find next start code to limit NAL payload
            val arr = ByteArray(tail.remaining())
            tail.get(arr)
            var end = arr.size
            for (i in 0 until arr.size - 3) {
                if (arr[i] == 0.toByte() && arr[i + 1] == 0.toByte() &&
                    (arr[i + 2] == 1.toByte() || (i + 3 < arr.size && arr[i + 2] == 0.toByte() && arr[i + 3] == 1.toByte()))
                ) {
                    end = i; break
                }
            }
            return arr.copyOfRange(0, end)
        }
        // AVCC: read length field (4 or 2 bytes) and return that many bytes
        if (dup.remaining() >= 2) {
            val lengthFieldBytes = if (dup.remaining() >= 4) 4 else 2
            var len = 0
            repeat(lengthFieldBytes) { i -> len = (len shl 8) or (dup.get(i).toInt() and 0xFF) }
            if (len > 0 && len <= dup.remaining() - lengthFieldBytes) {
                val out = ByteArray(len)
                dup.position(lengthFieldBytes)
                dup.get(out)
                return out
            }
        }
        return null
    }

    private fun convertLengthPrefixedToAnnexB(src: ByteBuffer): ByteBuffer? {
        val dup = src.duplicate()
        if (dup.remaining() < 4) return null
        fun tryConvert(n: Int): ByteBuffer? {
            val t = dup.duplicate()
            var remain = t.remaining()
            var cnt = 0
            while (remain >= n) {
                var len = 0
                repeat(n) { len = (len shl 8) or (t.get().toInt() and 0xFF) }
                if (len <= 0 || len > t.remaining()) return null
                t.position(t.position() + len)
                remain = t.remaining(); cnt++
            }
            if (remain != 0 || cnt == 0) return null
            val inSize = dup.remaining()
            val outSize = inSize - cnt * n + cnt * 4
            val out = ByteArray(outSize)
            val s2 = dup.duplicate()
            var dst = 0
            while (s2.remaining() >= n) {
                var len = 0
                repeat(n) { len = (len shl 8) or (s2.get().toInt() and 0xFF) }
                if (len <= 0 || len > s2.remaining()) return null
                out[dst++] = 0; out[dst++] = 0; out[dst++] = 0; out[dst++] = 1
                s2.get(out, dst, len); dst += len
            }
            return ByteBuffer.wrap(out, 0, dst)
        }
        return tryConvert(4) ?: tryConvert(2)
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val duplicateBuffer = duplicate()
        val bytes = ByteArray(duplicateBuffer.remaining())
        duplicateBuffer.get(bytes)
        return bytes
    }
}
