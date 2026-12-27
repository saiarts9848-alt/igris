package com.phoneuse.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Direct microphone -> Gemini multimodal transcription fallback for de-Googled ROMs (such as crDroid
 * without Google Play Services / Google App) where Android's [android.speech.SpeechRecognizer] is unavailable.
 *
 * Uses only public [AudioRecord] APIs and rotates through all configured Gemini API keys on HTTP 429 / quota errors.
 * Raw API keys are never placed in URLs or logged.
 */
object GeminiAudioTranscriber {
    const val SAMPLE_RATE = 16_000
    const val DEFAULT_MODEL = "gemini-2.5-flash-lite"
    private const val ENDPOINT_BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val MAX_RECORD_MS = 25_000L
    private const val SILENCE_STOP_MS = 1_300L
    private const val SPEECH_RMS_THRESHOLD = 900.0
    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    /** Wraps 16-bit mono little-endian PCM bytes in a standard 44-byte RIFF/WAVE header. */
    internal fun buildWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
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

    /** Builds the Gemini `generateContent` JSON body for audio transcription. */
    internal fun buildRequestBody(wavBytes: ByteArray): String = buildJsonObject {
        putJsonArray("contents") {
            add(
                buildJsonObject {
                    putJsonArray("parts") {
                        add(
                            buildJsonObject {
                                put(
                                    "text",
                                    "Transcribe the spoken words accurately in plain text only. Output nothing else. If silent or unintelligible, output an empty string.",
                                )
                            },
                        )
                        add(
                            buildJsonObject {
                                putJsonObject("inline_data") {
                                    put("mime_type", "audio/wav")
                                    put("data", Base64.getEncoder().encodeToString(wavBytes))
                                }
                            },
                        )
                    }
                },
            )
        }
        putJsonObject("generationConfig") {
            put("temperature", 0)
        }
    }.toString()

    /** Extracts the transcribed text from a Gemini `generateContent` JSON response. */
    internal fun parseTranscript(body: String): String {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return ""
        val candidates = root["candidates"] as? JsonArray ?: return ""
        val first = candidates.firstOrNull() as? JsonObject ?: return ""
        val content = first["content"] as? JsonObject ?: return ""
        val parts = content["parts"] as? JsonArray ?: return ""
        return parts.mapNotNull { (it as? JsonObject)?.get("text") as? JsonPrimitive }
            .joinToString(" ") { it.contentOrNull.orEmpty() }
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Records mono 16 kHz PCM from the microphone until silence follows speech, [stopSignal] becomes true,
     * [waitSeconds] elapses with no speech, or [MAX_RECORD_MS] is reached. Returns WAV bytes, or null if empty.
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
     * Transcribes [wavBytes] using Gemini, rotating through [apiKeys] on HTTP 429 or quota failures.
     * Never places keys in URLs or error messages.
     */
    suspend fun transcribe(
        http: OkHttpClient,
        apiKeys: List<String>,
        wavBytes: ByteArray,
        model: String = DEFAULT_MODEL,
        baseUrl: String = ENDPOINT_BASE,
    ): String? = withContext(Dispatchers.IO) {
        val keys = apiKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (keys.isEmpty()) return@withContext null
        val payload = buildRequestBody(wavBytes)
        val url = "$baseUrl$model:generateContent"
        for (key in keys) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", key)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val response = try {
                http.newCall(req).execute()
            } catch (_: Exception) {
                continue
            }
            response.use { r ->
                val body = runCatching { r.body.string() }.getOrDefault("")
                if (r.isSuccessful) {
                    val text = parseTranscript(body)
                    return@withContext text.ifBlank { null }
                }
                if (r.code == 429 || body.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                    body.contains("quota exceeded", ignoreCase = true)
                ) {
                    // Rotate to next backup Gemini key.
                } else {
                    return@withContext null
                }
            }
        }
        null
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
