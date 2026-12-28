package com.phoneuse.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.sqrt

/** Mono PCM16. Short non-blocking reads/writes keep cancellation independent of the audio driver. */
internal class LiveAudio {
    private val output = Channel<ByteArray>(Channel.UNLIMITED)
    private val bargeInLock = Any()

    @Volatile private var generation = 0
    @Volatile var activelyPlaying = false
        internal set
    @Volatile var bargeInMuted = false
        private set
    @Volatile var audioTurnOpen = false
        private set
    private var speechFrames = 0
    private var smoothedLevel = 0f

    fun enqueue(pcm: ByteArray) {
        synchronized(bargeInLock) {
            if (bargeInMuted) return
            audioTurnOpen = true
        }
        output.trySend(pcm)
    }

    fun interrupt() {
        while (output.tryReceive().isSuccess) { /* discard queued speech */ }
        generation++
        activelyPlaying = false
        synchronized(bargeInLock) {
            speechFrames = 0
        }
    }

    /** Clears any client-side barge-in mute and audio-turn state (e.g. on pause, resume, or `goAway` reconnect). */
    fun resetBargeIn() {
        synchronized(bargeInLock) {
            audioTurnOpen = false
            bargeInMuted = false
            speechFrames = 0
        }
    }

    /** Clears client barge-in mute once the server acknowledges the interruption or finishes its turn. */
    fun onServerTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) {
        if (interrupted) interrupt()
        if (interrupted || turnComplete || generationComplete) {
            resetBargeIn()
        }
    }

    /**
     * Evaluates a 16 kHz PCM16 LE mic frame for smoothed level (`0f..1f`) and dual barge-in while [activelyPlaying].
     * Two consecutive frames with RMS >= [BARGE_IN_RMS_THRESHOLD] trigger [interrupt] + [onSpeechBargeIn], and set
     * [bargeInMuted] only while a server audio turn is actively streaming ([audioTurnOpen]) so a playback-tail
     * barge-in after `turnComplete` never mutes the next server response.
     */
    internal fun processMicFrame(pcm16Le: ByteArray, length: Int = pcm16Le.size, onSpeechBargeIn: () -> Unit = {}): Float {
        val rms = computeRms(pcm16Le, length)
        smoothedLevel = maxOf(smoothedLevel * 0.85f, sqrt(rms / 4000.0).toFloat().coerceIn(0f, 1f))
        var triggered = false
        synchronized(bargeInLock) {
            if (activelyPlaying && !bargeInMuted && rms >= BARGE_IN_RMS_THRESHOLD) {
                if (++speechFrames >= BARGE_IN_CONSECUTIVE_FRAMES) {
                    if (audioTurnOpen) bargeInMuted = true
                    speechFrames = 0
                    triggered = true
                }
            } else {
                speechFrames = 0
            }
        }
        if (triggered) {
            interrupt()
            onSpeechBargeIn()
        }
        return smoothedLevel
    }

    @SuppressLint("MissingPermission") // Checked by the microphone foreground service.
    suspend fun record(
        onLevel: (Float) -> Unit = {},
        onSpeechBargeIn: () -> Unit = {},
        send: (ByteArray) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val input = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE_IN,
            input,
            encoding,
            maxOf(CHUNK_BYTES * 2, AudioRecord.getMinBufferSize(SAMPLE_RATE_IN, input, encoding)),
        )
        var echo: AcousticEchoCanceler? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(recorder.audioSessionId)
                echo?.enabled = true
            }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val buffer = ByteArray(CHUNK_BYTES)
            var filled = 0
            var vadHangover = 0
            while (isActive) {
                val n = recorder.read(buffer, filled, CHUNK_BYTES - filled, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                if (n > 0) {
                    filled += n
                    if (filled >= CHUNK_BYTES) {
                        val frame = buffer.copyOf(CHUNK_BYTES)
                        filled = 0
                        onLevel(processMicFrame(frame, frame.size, onSpeechBargeIn))
                        val rms = computeRms(frame, frame.size)
                        if (rms >= VAD_RMS_THRESHOLD) {
                            vadHangover = VAD_HANGOVER_FRAMES
                            send(frame)
                        } else if (vadHangover > 0) {
                            vadHangover--
                            send(frame)
                        }
                        continue
                    }
                }
                delay(20)
            }
            if (filled > 0) {
                val tail = buffer.copyOf(filled)
                onLevel(processMicFrame(tail, tail.size, onSpeechBargeIn))
                if (computeRms(tail, tail.size) >= VAD_RMS_THRESHOLD || vadHangover > 0) {
                    send(tail)
                }
            }
        } finally {
            smoothedLevel = 0f
            synchronized(bargeInLock) { speechFrames = 0 }
            onLevel(0f)
            echo?.release()
            recorder.release()
        }
    }

    suspend fun playback() = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_OUT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(
                maxOf(9600, AudioTrack.getMinBufferSize(SAMPLE_RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)),
            )
            .build()
        try {
            var playing = generation
            var lastAudioAt = 0L
            track.play()
            while (isActive) {
                if (playing != generation) {
                    track.pause()
                    track.flush()
                    track.play()
                    playing = generation
                    activelyPlaying = false
                }
                val pcm = output.tryReceive().getOrNull()
                if (pcm == null) {
                    if (activelyPlaying && System.currentTimeMillis() - lastAudioAt > PLAY_TAIL_MS) {
                        activelyPlaying = false
                    }
                    delay(10)
                    continue
                }
                activelyPlaying = true
                lastAudioAt = System.currentTimeMillis()
                var offset = 0
                while (isActive && offset < pcm.size && playing == generation) {
                    val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0)
                    offset += n
                    if (n == 0) delay(8) else lastAudioAt = System.currentTimeMillis()
                }
            }
        } finally {
            activelyPlaying = false
            track.release()
        }
    }

    companion object {
        const val SAMPLE_RATE_IN = 16_000
        const val SAMPLE_RATE_OUT = 24_000
        /** 100 ms of 16 kHz mono 16-bit PCM = 3200 bytes. */
        const val CHUNK_BYTES = 3_200
        const val BARGE_IN_RMS_THRESHOLD = 1_200.0
        const val BARGE_IN_CONSECUTIVE_FRAMES = 2
        const val VAD_RMS_THRESHOLD = 450.0
        const val VAD_HANGOVER_FRAMES = 5
        private const val PLAY_TAIL_MS = 300L

        internal fun computeRms(pcm16Le: ByteArray, length: Int = pcm16Le.size): Double {
            val end = minOf(length, pcm16Le.size)
            var sum = 0.0
            var count = 0
            var i = 0
            while (i + 1 < end) {
                val lo = pcm16Le[i].toInt() and 0xFF
                val hi = pcm16Le[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toDouble()
                sum += sample * sample
                count++
                i += 2
            }
            return if (count == 0) 0.0 else sqrt(sum / count)
        }
    }
}
