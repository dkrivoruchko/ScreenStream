package info.dvkr.screenstream.webrtc.internal

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.window.layout.WindowMetricsCalculator
import info.dvkr.screenstream.webrtc.R
import io.screenstream.shared.logging.Logger
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.AudioRecordDataCallback
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.min

internal class WebRtcProjection(private val serviceContext: Context, private val ownerHandler: Handler, private val log: Logger) : AudioRecordDataCallback {

    private companion object {
        private var webRtcInitialized = false

        // WebRTC forbids reinitialization while a factory from an earlier controller is still alive.
        @Synchronized
        private fun initializeWebRtc(applicationContext: Context) {
            if (webRtcInitialized) return
            val options = PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
            PeerConnectionFactory.initialize(options)
            webRtcInitialized = true
        }

        @JvmStatic
        private val audioMediaConstraints = MediaConstraints().apply {
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            optional.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            optional.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
        }
    }

    private enum class AudioCodec { OPUS }
    private enum class VideoCodec(val priority: Int) { VP8(1), VP9(2), H265(3), H264(4); }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val rootEglBase: EglBase
    private val audioDeviceModule: JavaAudioDeviceModule
    internal val peerConnectionFactory: PeerConnectionFactory
    internal val videoCodecs: List<RtpCapabilities.CodecCapability>
    internal val audioCodecs: List<RtpCapabilities.CodecCapability>

    private val lock = Any()

    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var deviceAudioMute: Boolean = true

    // One callback at a time owns both the recorder and its PCM buffer, including during creation and recovery.
    private class DeviceAudioCapture(val projection: MediaProjection, val isAllowed: () -> Boolean) {
        var record: AudioRecord? = null
        var buffer: ByteBuffer? = null
        var recoveryUsed = false
        var busy = false
        var stopWaiter: CountDownLatch? = null
        var releaseFailure: Throwable? = null
    }

    @Volatile
    private var deviceAudioCapture: DeviceAudioCapture? = null
    private var unsupportedDeviceAudioMixLogged: Boolean = false
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null

    internal var localMediaSteam: LocalMediaSteam? = null
    internal var isStopped: Boolean = true
    internal var isRunning: Boolean = false

    init {
        checkOwnerThread()
        log.d("WebRtcProjection.init")

        val applicationContext = serviceContext.applicationContext
        initializeWebRtc(applicationContext)

        val egl = EglBase.create()
        var audioModule: JavaAudioDeviceModule? = null
        var factory: PeerConnectionFactory? = null
        try {
            audioModule = JavaAudioDeviceModule.builder(applicationContext)
                .setAudioRecordDataCallback(this)
                .createAudioDeviceModule()
            factory = PeerConnectionFactory.builder()
                .setOptions(PeerConnectionFactory.Options())
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
                .setAudioDeviceModule(audioModule)
                .createPeerConnectionFactory()

            val hardwareSupportedCodecs = HardwareVideoEncoderFactory(egl.eglBaseContext, true, true)
                .supportedCodecs.map { it.name }
            videoCodecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
                .codecs.filter { it.isSupportedVideo() }.sortedByDescending { it.priority(it.name in hardwareSupportedCodecs) }
            audioCodecs = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO)
                .codecs.filter { it.isSupportedAudio() }

            rootEglBase = egl
            audioDeviceModule = audioModule
            peerConnectionFactory = factory
        } catch (cause: Throwable) {
            fun rollback(action: () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    if (failure !== cause) runCatching { cause.addSuppressed(failure) }
                }
            }

            rollback { factory?.dispose() }
            rollback { audioModule?.release() }
            rollback { egl.release() }
            throw cause
        }
    }

    private fun RtpCapabilities.CodecCapability.isSupportedVideo(): Boolean = VideoCodec.entries.any { it.name == name.uppercase() }
    private fun RtpCapabilities.CodecCapability.isSupportedAudio(): Boolean = AudioCodec.entries.any { it.name == name.uppercase() }
    private fun RtpCapabilities.CodecCapability.priority(isHardwareSupported: Boolean): Int =
        VideoCodec.entries.first { it.name == name.uppercase() }.let { if (isHardwareSupported) it.priority + 10 else it.priority }

    internal fun setMicrophoneMute(mute: Boolean) {
        log.d("WebRtcProjection.setMicrophoneMute", "$mute")
        audioDeviceModule.setMicrophoneMute(mute)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    internal fun setDeviceAudioMute(mute: Boolean) = synchronized(lock) {
        log.d("WebRtcProjection.setDeviceAudioMute", "$mute")
        deviceAudioMute = mute
        if (!mute) deviceAudioCapture?.recoveryUsed = false
    }

    /**
     * Invoked after an audio sample is recorded. Can be used to manipulate
     * the ByteBuffer before it's fed into WebRTC. Currently the audio in the
     * ByteBuffer is always PCM 16bit and the buffer sample size is ~10ms.
     *
     * @param audioFormat format in android.media.AudioFormat
     */
    override fun onAudioDataRecorded(audioFormat: Int, channelCount: Int, sampleRate: Int, audioBuffer: ByteBuffer) {
        val capture = deviceAudioCapture ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || deviceAudioMute) return
        if (!isDeviceAudioMixFormatSupported(audioFormat, channelCount, audioBuffer)) return

        synchronized(lock) {
            if (isRunning && !isStopped && mediaProjection == null) {
                log.i("WebRtcProjection.onAudioDataRecorded", "MediaProjection is null. Ignoring device-audio mix.")
                return
            }
            if (capture.busy || !capture.canMix()) return
            capture.busy = true
        }
        try {
            val record = capture.record ?: capture.startRecord(audioFormat, sampleRate) ?: return
            val buffer = capture.obtainDeviceAudioBuffer(audioBuffer.capacity())
            if (!synchronized(lock) { capture.canMix() }) return
            val readBytes = try {
                record.read(buffer, buffer.capacity(), AudioRecord.READ_NON_BLOCKING)
            } catch (cause: Throwable) {
                capture.recoverOrDisableDeviceAudio(record, "AudioRecord.read failed.", cause)
                return
            }
            if (readBytes <= 0) {
                if (readBytes < 0) capture.recoverOrDisableDeviceAudio(record, "AudioRecord.read failed: $readBytes.")
                return
            }
            synchronized(lock) {
                if (!capture.canMix()) return
                mixPcm16InPlace(audioBuffer, buffer, readBytes)
                audioBuffer.position(audioBuffer.limit())
                capture.recoveryUsed = false
            }
        } finally {
            synchronized(lock) {
                capture.busy = false
                capture.stopWaiter?.countDown()
            }
        }
    }

    private fun DeviceAudioCapture.isCurrent(): Boolean =
        deviceAudioCapture === this && mediaProjection === projection && isRunning && !isStopped && isAllowed()

    private fun DeviceAudioCapture.canMix(): Boolean = !deviceAudioMute && isCurrent()

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun DeviceAudioCapture.startRecord(audioFormat: Int, sampleRate: Int): AudioRecord? {
        if (!synchronized(lock) { canMix() }) return null
        val created = createAudioRecord(audioFormat, sampleRate) ?: run {
            recoverOrDisableDeviceAudio(null, "Cannot create AudioRecord for projection.")
            return null
        }
        if (synchronized(lock) { canMix() }) {
            try {
                created.startRecording()
            } catch (cause: Throwable) {
                recoverOrDisableDeviceAudio(created, "AudioRecord start failed.", cause)
                return null
            }
            synchronized(lock) {
                if (canMix()) {
                    record = created
                    return created
                }
            }
        }
        releaseRecord(created)
        return null
    }

    internal fun start(
        streamId: StreamId,
        mediaProjection: MediaProjection,
        onCaptureFatal: (Throwable) -> Unit,
        onRollbackFailed: () -> Unit,
        isDeviceAudioAllowed: () -> Boolean,
        isStartupStillValid: () -> Boolean
    ): Boolean {
        checkOwnerThread()
        synchronized(lock) {
            log.d("WebRtcProjection.start")
            check(screenCapturer == null && videoSource == null && audioSource == null && localMediaSteam == null) {
                "Previous capture resources have not been released"
            }

            var newVideoSource: VideoSource? = null
            var newAudioSource: AudioSource? = null
            var newHelper: SurfaceTextureHelper? = null
            var newCapturer: ScreenCapturerAndroid? = null
            var newVideoTrack: VideoTrack? = null
            var newAudioTrack: AudioTrack? = null
            var ownershipTransferred = false
            var startupFailure: Throwable? = null
            try {
                val videoSource = peerConnectionFactory.createVideoSource(true)
                newVideoSource = videoSource
                val audioSource = peerConnectionFactory.createAudioSource(audioMediaConstraints)
                newAudioSource = audioSource
                val helper = checkNotNull(SurfaceTextureHelper.create("ScreenStreamSurfaceTexture", rootEglBase.eglBaseContext)) {
                    "Cannot create SurfaceTextureHelper"
                }
                newHelper = helper
                val capturer = ScreenCapturerAndroid(
                    helper,
                    object : MediaProjection.Callback() {
                        override fun onStop() {
                            log.i("WebRtcProjection.MediaProjection.Callback", "onStop")
                            synchronized(lock) {
                                if (this@WebRtcProjection.mediaProjection === mediaProjection) isStopped = true
                            }
                        }

                        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                            log.v("WebRtcProjection.MediaProjection.Callback", "onCapturedContentVisibilityChanged: $isVisible")
                        }

                        override fun onCapturedContentResize(width: Int, height: Int) {
                            log.v("WebRtcProjection.MediaProjection.Callback", "onCapturedContentResize: width:$width, height:$height")
                            synchronized(lock) {
                                if (this@WebRtcProjection.mediaProjection === mediaProjection) changeCaptureFormat(width, height)
                            }
                        }
                    },
                    callbackHandler = ownerHandler,
                    onCaptureFatal = onCaptureFatal,
                    log = log
                )
                newCapturer = capturer
                newHelper = null

                val screeSize = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(serviceContext).bounds
                val captureStarted = capturer.startCapture(
                    mediaProjection, screeSize.width(), screeSize.height(), videoSource.capturerObserver, isStartupStillValid
                )
                if (!captureStarted) {
                    log.i("WebRtcProjection.start", "Capture start failed. Stopping projection.")
                    return false
                }

                val mediaStreamId = MediaStreamId.create(streamId)
                val videoTrack = peerConnectionFactory.createVideoTrack("VideoTrack@$mediaStreamId", videoSource)
                newVideoTrack = videoTrack
                val audioTrack = peerConnectionFactory.createAudioTrack("AudioTrack@$mediaStreamId", audioSource)
                newAudioTrack = audioTrack
                val mediaStream = LocalMediaSteam(mediaStreamId, videoTrack, audioTrack)
                log.d("WebRtcProjection.start", "Media stream created")
                if (!isStartupStillValid()) {
                    log.i("WebRtcProjection.start", "Startup invalidated after capture start.")
                    return false
                }

                val capture = DeviceAudioCapture(mediaProjection, isDeviceAudioAllowed)
                this.mediaProjection = mediaProjection
                this.videoSource = videoSource
                this.audioSource = audioSource
                screenCapturer = capturer
                localMediaSteam = mediaStream
                isStopped = false
                isRunning = true
                deviceAudioCapture = capture
                ownershipTransferred = true
                return true
            } catch (cause: Throwable) {
                startupFailure = cause
                throw cause
            } finally {
                if (!ownershipTransferred) {
                    try {
                        releaseMediaResources(
                            capturer = newCapturer,
                            helper = newHelper,
                            videoTrack = newVideoTrack,
                            audioTrack = newAudioTrack,
                            videoSource = newVideoSource,
                            audioSource = newAudioSource
                        )
                    } catch (cleanupFailure: Throwable) {
                        // A later stop only sees resources that were transferred to this instance.
                        onRollbackFailed()
                        val cause = startupFailure
                        if (cause == null) throw cleanupFailure
                        if (cause !== cleanupFailure) runCatching { cause.addSuppressed(cleanupFailure) }
                    }
                }
            }
        }
    }

    internal fun markCaptureFailed() {
        checkOwnerThread()
        synchronized(lock) { isStopped = true }
    }

    internal fun changeCaptureFormat(width: Int, height: Int) {
        checkOwnerThread()
        synchronized(lock) {
            if (isStopped || isRunning.not()) {
                log.i("WebRtcProjection.changeCaptureFormat", "Ignoring: isStopped=$isStopped, isRunning=$isRunning")
                return
            }
            if (width <= 0 || height <= 0) {
                log.e(
                    "WebRtcProjection.changeCaptureFormat",
                    "Invalid size: $width x $height. Ignoring.",
                    IllegalArgumentException("Invalid capture size: $width x $height")
                )
                return
            }
            log.d("WebRtcProjection.changeCaptureFormat", "width:$width, height:$height")
            screenCapturer?.changeCaptureFormat(width, height)
        }
    }

    internal fun forceKeyFrame() {
        checkOwnerThread()
        synchronized(lock) {
            if (isStopped || isRunning.not()) {
                log.i("WebRtcProjection.forceKeyFrame", "Ignoring: isStopped=$isStopped, isRunning=$isRunning")
                return
            }
            log.d("WebRtcProjection.forceKeyFrame")
            screenCapturer?.apply {
                val screeSize = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(serviceContext).bounds
                changeCaptureFormat(screeSize.width() - 1, screeSize.height() - 1)
                changeCaptureFormat(screeSize.width(), screeSize.height())
            }
        }
    }

    internal fun stop() {
        checkOwnerThread()
        log.d("WebRtcProjection.stop")

        val capture = synchronized(lock) {
            isStopped = true
            isRunning = false
            mediaProjection = null
            deviceAudioCapture.also {
                deviceAudioCapture = null
                if (it?.busy == true) it.stopWaiter = CountDownLatch(1)
            }
        }
        // The callback may still be building, reading or releasing. Never wait or dispose under its lock.
        capture?.stopWaiter?.let { ThreadUtils.awaitUninterruptibly(it) }
        val audioRecord = capture?.record
        capture?.record = null
        val capturer = screenCapturer
        val mediaStream = localMediaSteam
        val videoSource = videoSource
        val audioSource = audioSource
        screenCapturer = null
        localMediaSteam = null
        this.videoSource = null
        this.audioSource = null

        val cleanup = WebRtcCleanup(capture?.releaseFailure)
        cleanup.attempt {
            releaseMediaResources(
                capturer = capturer,
                helper = null,
                videoTrack = mediaStream?.videoTrack,
                audioTrack = mediaStream?.audioTrack,
                videoSource = videoSource,
                audioSource = audioSource
            )
        }
        cleanup.attempt { audioRecord?.release() }
        cleanup.throwIfFailed()
    }

    // Releases one live or staged pipeline on the owner thread.
    private fun releaseMediaResources(
        capturer: ScreenCapturerAndroid?,
        helper: SurfaceTextureHelper?,
        videoTrack: VideoTrack?,
        audioTrack: AudioTrack?,
        videoSource: VideoSource?,
        audioSource: AudioSource?
    ) {
        val cleanup = WebRtcCleanup()
        cleanup.attempt { capturer?.dispose() }
        if (helper != null) {
            cleanup.attempt {
                var helperFailure: Throwable? = null
                ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
                    try {
                        helper.dispose()
                    } catch (cause: Throwable) {
                        helperFailure = cause
                    }
                }
                helperFailure?.let { throw it }
            }
        }
        cleanup.attempt { videoTrack?.dispose() }
        cleanup.attempt { audioTrack?.dispose() }
        cleanup.attempt { audioSource?.dispose() }
        if (capturer == null || capturer.isFrameDeliveryStopped) {
            cleanup.attempt { videoSource?.dispose() }
        } else {
            // Keep the native source alive while a helper callback might still reach its observer.
            screenCapturer = capturer
            this.videoSource = videoSource
            isStopped = true
            isRunning = false
            cleanup.attempt { error("Capture frame delivery did not stop; native video source retained") }
        }
        cleanup.throwIfFailed()
    }

    internal fun destroy() {
        checkOwnerThread()
        log.d("WebRtcProjection.destroy")
        val cleanup = WebRtcCleanup()
        // stopStream normally stopped the pipeline already. Never retry a retained live video source.
        if (isRunning) cleanup.attempt { stop() }
        cleanup.attempt { peerConnectionFactory.dispose() }
        cleanup.attempt { rootEglBase.release() }
        cleanup.attempt { audioDeviceModule.release() }
        cleanup.throwIfFailed()
    }

    private fun checkOwnerThread() {
        check(Looper.myLooper() === ownerHandler.looper) { "Capture lifecycle must run on the owner thread" }
    }

    @SuppressLint("MissingPermission")
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun DeviceAudioCapture.createAudioRecord(audioFormat: Int, sampleRate: Int): AudioRecord? {
        val format = AudioFormat.Builder()
            .setEncoding(audioFormat)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val record = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(playbackConfig)
                .build()
        }.onFailure { e -> log.e("WebRtcProjection.createAudioRecord", "Cannot create AudioRecord", e) }.getOrNull() ?: return null

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            log.w("WebRtcProjection.createAudioRecord", "AudioRecord not initialized.")
            releaseRecord(record)
            return null
        }

        return record
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun isDeviceAudioMixFormatSupported(audioFormat: Int, channelCount: Int, audioBuffer: ByteBuffer): Boolean {
        val supported = audioFormat == AudioFormat.ENCODING_PCM_16BIT && channelCount == 1 && audioBuffer.isDirect
        if (supported) return true

        synchronized(lock) {
            if (unsupportedDeviceAudioMixLogged) return false
            unsupportedDeviceAudioMixLogged = true
        }
        log.w(
            "WebRtcProjection.onAudioDataRecorded",
            "Device-audio mix requires direct PCM16 mono buffer. " + "format=$audioFormat, channelCount=$channelCount, isDirect=${audioBuffer.isDirect}.",
        )
        return false
    }

    private fun DeviceAudioCapture.releaseRecord(record: AudioRecord): Result<Unit> =
        runCatching { record.release() }.onFailure { if (releaseFailure == null) releaseFailure = it }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun DeviceAudioCapture.recoverOrDisableDeviceAudio(failed: AudioRecord?, message: String, cause: Throwable? = null) {
        if (failed != null) {
            synchronized(lock) {
                if (record === failed) {
                    // Stop owns the installed recorder once this capture is detached.
                    if (!isCurrent()) return
                    record = null
                }
            }
            releaseRecord(failed).onFailure {
                log.w("WebRtcProjection.onAudioDataRecorded", "AudioRecord.release failed", it)
            }
        }
        val shouldRetry = synchronized(lock) {
            if (!canMix()) return
            if (recoveryUsed) {
                setDeviceAudioMute(true)
                false
            } else {
                recoveryUsed = true
                true
            }
        }
        if (shouldRetry) {
            val details = cause?.message?.let { " Cause: $it" } ?: ""
            log.w("WebRtcProjection.onAudioDataRecorded", "$message Retrying AudioRecord recreation once.$details")
            return
        }

        if (cause == null) log.w("WebRtcProjection.onAudioDataRecorded", "$message Disabling device audio.", IllegalStateException(message))
        else log.w("WebRtcProjection.onAudioDataRecorded", "$message Disabling device audio.", cause)
        mainHandler.post {
            if (!synchronized(lock) { isCurrent() && deviceAudioMute && recoveryUsed }) return@post
            Toast.makeText(serviceContext, R.string.webrtc_stream_audio_capture_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun DeviceAudioCapture.obtainDeviceAudioBuffer(capacity: Int): ByteBuffer {
        val previous = buffer
        val reusable = if (previous != null && previous.capacity() >= capacity) {
            previous
        } else {
            ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder()).also { buffer = it }
        }
        reusable.clear()
        reusable.limit(capacity)
        return reusable
    }

    private fun mixPcm16InPlace(micBuffer: ByteBuffer, deviceBuffer: ByteBuffer, bytesToMix: Int) {
        val bytes = min(bytesToMix, min(micBuffer.limit(), deviceBuffer.limit())) and 0xFFFE
        if (bytes <= 0) return

        micBuffer.order(ByteOrder.LITTLE_ENDIAN)
        deviceBuffer.order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until bytes step 2) {
            val mixed = (micBuffer.getShort(index).toInt() + deviceBuffer.getShort(index).toInt())
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            micBuffer.putShort(index, mixed.toShort())
        }
    }
}

/** Run independent release steps even after a failure. Only throw once all steps have been attempted. */
internal class WebRtcCleanup(private var failure: Throwable? = null) {
    internal inline fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (cause: Throwable) {
            val firstFailure = failure
            if (firstFailure == null) failure = cause
            else if (firstFailure !== cause) runCatching { firstFailure.addSuppressed(cause) }
        }
    }

    internal fun throwIfFailed() {
        failure?.let { throw it }
    }
}
