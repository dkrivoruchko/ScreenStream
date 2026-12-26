package info.dvkr.screenstream.rtsp.internal.audio

import android.Manifest
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import info.dvkr.screenstream.rtsp.internal.MasterClock
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class AudioCapture(
    private val log: Logger,
    private val audioParams: AudioSource.Params,
    private val dispatcher: CoroutineDispatcher,
    private val onAudioFrame: (AudioSource.Frame) -> Unit,
    private val onCaptureError: (Throwable) -> Unit,
) {
    private var recording: Recording? = null
    private var scope: CoroutineScope? = null
    private var _isMuted: Boolean = false

    @get:Synchronized
    @set:Synchronized
    var micVolume: Float = 1.0f
        set(value) {
            field = value.coerceIn(0f, 2f)
        }

    @Synchronized
    fun isRunning(): Boolean = scope != null

    @Synchronized
    fun isMuted(): Boolean = _isMuted

    @Synchronized
    fun mute() {
        _isMuted = true
    }

    @Synchronized
    fun unMute() {
        _isMuted = false
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun checkIfConfigurationSupported(audioSource: Int = MediaRecorder.AudioSource.DEFAULT) {
        val channelConfig = if (audioParams.isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBufferSize = AudioRecord.getMinBufferSize(audioParams.sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)

        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            throw IllegalArgumentException("Invalid audio parameters (sample rate or channel not supported).")
        }

        var testRecord: AudioRecord? = null
        try {
            testRecord = AudioRecord(audioSource, audioParams.sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT, minBufferSize)
            if (testRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalArgumentException("Failed to initialize AudioRecord with given parameters.")
            }
        } finally {
            testRecord?.release()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun checkIfConfigurationSupported(config: AudioPlaybackCaptureConfiguration) {
        val bufferSizeInBytes = audioParams.calculateBufferSizeInBytes()
        var testRecord: AudioRecord? = null
        try {
            testRecord = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(audioParams.sampleRate)
                        .setChannelMask(if (audioParams.isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSizeInBytes)
                .build()
            if (testRecord.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalArgumentException("Failed to initialize AudioRecord for internal capture.")
            }
        } finally {
            testRecord?.release()
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(audioSource: Int) = startCapture { owner -> createAndStart(audioSource, owner) }

    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(config: AudioPlaybackCaptureConfiguration) = startCapture { owner -> createAndStart(config, owner) }

    @Synchronized
    private fun startCapture(create: (CoroutineScope) -> Recording) {
        try {
            check(scope == null) { "Audio capture is already running." }
            val owner = CoroutineScope(Job() + dispatcher)
            scope = owner
            val initial = create(owner)
            owner.launch { readAudioLoop(initial) { create(owner) } }
        } catch (cause: Exception) {
            stop()
            log.w("AudioCapture.start", "Audio capture start failed", cause)
            onCaptureError(cause)
        }
    }

    @Synchronized
    fun stop() {
        scope?.cancel()
        scope = null
        val current = recording
        recording = null
        current?.release()
    }

    private suspend fun readAudioLoop(
        initial: Recording,
        recreateRecord: () -> Recording
    ) = runCatching {
        var current = initial
        var pcmByteBuffer = ByteBuffer.allocateDirect(current.bufferSizeInBytes).order(ByteOrder.nativeOrder())
        var shortBuffer = pcmByteBuffer.asShortBuffer()
        var retryAttempted = false

        while (currentCoroutineContext().isActive) {
            if (!isRunning()) break
            pcmByteBuffer.clear()
            val size = current.record.read(pcmByteBuffer, current.bufferSizeInBytes, AudioRecord.READ_BLOCKING)
            when {
                size > 0 -> {
                    if (size % 2 != 0) {
                        log.w("AudioCapture.readAudioLoop", "Read size is not even ($size), skipping frame.")
                        continue
                    }

                    if (isMuted()) {
                        onAudioFrame(AudioSource.Frame(ByteArray(size), size, MasterClock.relativeTimeUs()))
                        continue
                    }

                    if (micVolume != 1.0f) {
                        val sampleCount = size / 2
                        shortBuffer.clear()
                        shortBuffer.limit(sampleCount)
                        for (i in 0 until sampleCount) {
                            val sample = shortBuffer.get(i)
                            val scaled = (sample * micVolume).toInt()
                            shortBuffer.put(
                                i,
                                when {
                                    scaled > Short.MAX_VALUE -> Short.MAX_VALUE
                                    scaled < Short.MIN_VALUE -> Short.MIN_VALUE
                                    else -> scaled.toShort()
                                }
                            )
                        }
                    }

                    val frameBuffer = ByteArray(size)
                    pcmByteBuffer.position(0)
                    pcmByteBuffer.get(frameBuffer, 0, size)
                    onAudioFrame(AudioSource.Frame(frameBuffer, size, MasterClock.relativeTimeUs()))
                }

                size < 0 -> {
                    val active = synchronized(this) {
                        recording === current && current.record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    }
                    if (!active) {
                        log.i("AudioCapture.readAudioLoop", "Ignoring read error during teardown (code=$size).")
                        break
                    }
                    if (size == AudioRecord.ERROR_BAD_VALUE && !retryAttempted) {
                        retryAttempted = true
                        log.w("AudioCapture.readAudioLoop", "ERROR_BAD_VALUE. Recreating AudioRecord and retrying once.")

                        synchronized(this) {
                            if (recording !== current) return@runCatching
                            recording = null
                        }
                        current.release()
                        currentCoroutineContext().ensureActive()
                        current = recreateRecord()
                        pcmByteBuffer = ByteBuffer.allocateDirect(current.bufferSizeInBytes).order(ByteOrder.nativeOrder())
                        shortBuffer = pcmByteBuffer.asShortBuffer()

                        log.i("AudioCapture.readAudioLoop", "AudioRecord recreated. Continuing.")
                        continue
                    }
                    val error = when (size) {
                        AudioRecord.ERROR_DEAD_OBJECT -> IllegalStateException("AudioRecord is dead (ERROR_DEAD_OBJECT).")
                        AudioRecord.ERROR_INVALID_OPERATION -> IllegalStateException("AudioRecord read failed (ERROR_INVALID_OPERATION).")
                        AudioRecord.ERROR_BAD_VALUE -> IllegalArgumentException("AudioRecord read failed (ERROR_BAD_VALUE).")
                        AudioRecord.ERROR -> IllegalStateException("AudioRecord read failed (ERROR).")
                        else -> IllegalStateException("AudioRecord read failed (code=$size).")
                    }
                    log.w("AudioCapture.readAudioLoop", "AudioRecord read failed", error)
                    onCaptureError(error)
                    break
                }
            }
        }
    }.onFailure { cause ->
        if (cause is CancellationException) throw cause
        currentCoroutineContext().ensureActive()
        log.w("AudioCapture.readAudioLoop", "Audio read failed", cause)
        onCaptureError(cause)
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun createAndStart(audioSource: Int, owner: CoroutineScope): Recording {
        val bufferSizeInBytes = audioParams.calculateBufferSizeInBytes()
        val record = AudioRecord(
            audioSource,
            audioParams.sampleRate,
            if (audioParams.isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSizeInBytes
        )
        return startRecording(owner, record, bufferSizeInBytes, "Failed to initialize AudioRecord with given parameters.")
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun createAndStart(config: AudioPlaybackCaptureConfiguration, owner: CoroutineScope): Recording {
        val bufferSizeInBytes = audioParams.calculateBufferSizeInBytes()
        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(audioParams.sampleRate)
                    .setChannelMask(if (audioParams.isStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSizeInBytes)
            .build()

        return startRecording(owner, record, bufferSizeInBytes, "Failed to initialize AudioRecord for internal capture.")
    }

    private fun startRecording(owner: CoroutineScope, record: AudioRecord, bufferSizeInBytes: Int, initializationError: String): Recording {
        val candidate = Recording(record, bufferSizeInBytes)
        var transferred = false
        var startFailure: Throwable? = null
        try {
            owner.ensureActive()
            require(record.state == AudioRecord.STATE_INITIALIZED) { initializationError }
            candidate.initializeAudioEffects(audioParams)

            // Stop can finish and another capture can start while the replacement is being built.
            synchronized(this) {
                if (scope !== owner || !owner.isActive) throw CancellationException("Audio capture stopped")
                record.startRecording()
                require(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "Failed to start recording AudioRecord with given parameters."
                }
                recording = candidate
                transferred = true
            }
            return candidate
        } catch (cause: Throwable) {
            startFailure = cause
            throw cause
        } finally {
            if (!transferred) candidate.release(startFailure)
        }
    }

    private class Recording(val record: AudioRecord, val bufferSizeInBytes: Int) {
        private val effects = mutableListOf<AudioEffect>()

        fun initializeAudioEffects(params: AudioSource.Params) {
            val sessionId = record.audioSessionId
            fun enable(effect: AudioEffect?) {
                if (effect == null) return
                effects += effect
                effect.enabled = true
            }
            try {
                if (params.echoCanceler && AcousticEchoCanceler.isAvailable()) enable(AcousticEchoCanceler.create(sessionId))
                if (params.noiseSuppressor && NoiseSuppressor.isAvailable()) enable(NoiseSuppressor.create(sessionId))
                if (params.autoGainControl && AutomaticGainControl.isAvailable()) enable(AutomaticGainControl.create(sessionId))
            } catch (cause: Throwable) {
                throw IllegalArgumentException("Failed to initialize audio effects.", cause)
            }
        }

        fun release(primaryFailure: Throwable? = null) {
            var failure = primaryFailure
            fun cleanup(action: () -> Unit) {
                runCatching(action).onFailure { cause ->
                    val previous = failure
                    if (previous == null) failure = cause
                    else if (previous !== cause) previous.addSuppressed(cause)
                }
            }

            runCatching { if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop() }
            cleanup { record.release() }
            effects.forEach { effect ->
                cleanup { effect.enabled = false }
                cleanup { effect.release() }
            }
            if (primaryFailure == null) failure?.let { throw it }
        }
    }
}
