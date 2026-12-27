package com.phoneuse.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Direct microphone -> Groq Whisper (`whisper-large-v3-turbo`) transcription engine.
 *
 * Uses public [AudioRecord] APIs at 16 kHz mono 16-bit PCM with a ~1.2s VAD silence tail so
 * mid-sentence pauses are preserved. Raw API keys are sent strictly in the `Authorization: Bearer`
 * header and are never placed in URLs or logged.
 */
object GroqWhisperTranscriber {
    const val SAMPLE_RATE = 16_000
    const val MODEL = "whisper-large-v3-turbo"
    const val ENDPOINT = "https://api.groq.com/openai/v1/audio/transcriptions"
    const val SILENCE_STOP_MS = 1_200L
    const val MAX_RECORD_MS = 30_000L
    const val SPEECH_RMS_THRESHOLD = 900.0

    private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    /** Wraps 16-bit mono little-endian PCM bytes in a standard 44-byte RIFF/WAVE header. */
    fun buildWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val byteRate = sampleRate * 2
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // Mono
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(2) // Block align
        header.putShort(16) // Bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)
        return ByteArray(44 + pcm.size).also { out ->
            header.array().copyInto(out, 0)
            pcm.copyInto(out, 44)
        }
    }

    /** Extracts and normalizes the `"text"` field from a Groq Whisper JSON response. */
    internal fun parseTranscript(body: String): String {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return ""
        val text = (root["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return text.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Records 16 kHz mono 16-bit PCM from the microphone until ~1.2s of silence follows speech,
     * [stopSignal] becomes true, [waitSeconds] elapses without speech, or [MAX_RECORD_MS] is reached.
     * Returns WAV bytes, or null if no speech was heard or the capture is too short (< 3200 bytes).
     */
    @SuppressLint("MissingPermission")
    suspend fun recordWav(
        stopSignal: AtomicBoolean,
        waitSeconds: Int = 6,
        onLevel: (Float) -> Unit = {},
    ): ByteArray? = withContext(Dispatchers.IO) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return@withContext null
        val bufferSize = maxOf(minBuf * 2, SAMPLE_RATE / 5 * 2) // >= 200 ms buffer
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (_: RuntimeException) {
            return@withContext null
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return@withContext null
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        var heardSpeech = false
        val startMs = System.currentTimeMillis()
        var lastSpeechMs = startMs
        val maxWaitMs = waitSeconds.coerceIn(3, 15) * 1_000L
        try {
            recorder.startRecording()
            while (!stopSignal.get()) {
                currentCoroutineContext().ensureActive()
                val read = recorder.read(buf, 0, buf.size)
                if (read < 0) break
                val now = System.currentTimeMillis()
                if (read > 0) {
                    out.write(buf, 0, read)
                    val rms = computeRms(buf, read)
                    onLevel((rms / 4500.0).toFloat().coerceIn(0f, 1f))
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        heardSpeech = true
                        lastSpeechMs = now
                    }
                }
                if (now - startMs >= MAX_RECORD_MS) break
                if (!heardSpeech && now - startMs >= maxWaitMs) break
                if (heardSpeech && now - lastSpeechMs >= SILENCE_STOP_MS) break
            }
        } finally {
            try { recorder.stop() } catch (_: RuntimeException) {}
            recorder.release()
        }
        if (!heardSpeech || out.size() < 3200) null else buildWav(out.toByteArray(), SAMPLE_RATE)
    }

    /**
     * Transcribes [wavBytes] using Groq's OpenAI-compatible audio transcriptions endpoint.
     * Sends [apiKey] only in `Authorization: Bearer` header; returns null on blank/HTTP error/exception.
     */
    suspend fun transcribe(
        http: OkHttpClient,
        apiKey: String,
        wavBytes: ByteArray,
        languageTag: String? = null,
        endpointUrl: String = ENDPOINT,
    ): String? = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isBlank() || wavBytes.isEmpty()) return@withContext null
        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", MODEL)
            .addFormDataPart("file", "audio.wav", wavBytes.toRequestBody(WAV_MEDIA_TYPE))
            .addFormDataPart("response_format", "json")
        val lang = languageTag?.trim()?.lowercase()?.takeIf { it == "ko" || it == "en" }
        if (lang != null) {
            bodyBuilder.addFormDataPart("language", lang)
        }
        val req = Request.Builder()
            .url(endpointUrl)
            .header("Authorization", "Bearer $key")
            .post(bodyBuilder.build())
            .build()
        currentCoroutineContext().ensureActive()
        val response = try {
            http.newCall(req).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        }
        response.use { r ->
            if (!r.isSuccessful) return@withContext null
            val body = runCatching { r.body.string() }.getOrDefault("")
            parseTranscript(body).ifBlank { null }
        }
    }

    private fun computeRms(pcm: ByteArray, length: Int): Double {
        val samples = length / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            sum += sample * sample
            i += 2
        }
        return sqrt(sum / samples)
    }
}
