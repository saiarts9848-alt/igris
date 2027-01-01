package com.phoneuse.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import java.util.Base64

/**
 * Built-in voice output fallback for de-Googled / no-TTS-engine devices (e.g. crDroid without GMS or Pico/eSpeak).
 *
 * Streams 24 kHz 16-bit mono PCM directly from Gemini TTS using the user's configured Gemini API key(s)
 * and plays it through Android's native [AudioTrack] — requiring zero external TTS apps.
 */
object GeminiSpeechPlayer {
    private const val TAG = "GeminiSpeechPlayer"
    const val SAMPLE_RATE = 24_000
    const val INTERACTIONS_MODEL = "gemini-3.8-flash-tts"
    const val GENERATE_CONTENT_MODEL = "gemini-2.5-flash-preview-tts"
    private const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
    private const val GENERATE_CONTENT_BASE = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val DEFAULT_VOICE = "Kore"
    private const val MAX_CHARS = 1_500

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeTrack: AudioTrack? = null

    /** Trims long text cleanly at a sentence boundary so TTS synthesis stays fast and within quota. */
    internal fun prepareText(raw: String): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.length <= MAX_CHARS) return clean
        val slice = clean.substring(0, MAX_CHARS)
        val end = slice.lastIndexOfAny(charArrayOf('.', '!', '?', '。'))
        return if (end >= MAX_CHARS / 2) slice.substring(0, end + 1) else slice.trimEnd() + "…"
    }

    internal fun buildInteractionsRequestBody(text: String, voice: String = DEFAULT_VOICE): String = buildJsonObject {
        put("model", INTERACTIONS_MODEL)
        putJsonArray("input") {
            add(
                buildJsonObject {
                    put("type", "user_input")
                    putJsonArray("content") {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", text)
                            },
                        )
                    }
                },
            )
        }
        putJsonObject("response_format") {
            put("type", "audio")
            put("mime_type", "audio/l16")
            put("sample_rate", SAMPLE_RATE)
        }
        putJsonObject("generation_config") {
            putJsonArray("speech_config") {
                add(buildJsonObject { put("voice", voice) })
            }
        }
        put("stream", true)
    }.toString()

    internal fun buildGenerateContentRequestBody(text: String, voice: String = DEFAULT_VOICE): String = buildJsonObject {
        putJsonArray("contents") {
            add(
                buildJsonObject {
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", text) })
                    }
                },
            )
        }
        putJsonObject("generationConfig") {
            putJsonArray("responseModalities") { add(JsonPrimitive("AUDIO")) }
            putJsonObject("speechConfig") {
                putJsonObject("voiceConfig") {
                    putJsonObject("prebuiltVoiceConfig") {
                        put("voiceName", voice)
                    }
                }
            }
        }
    }.toString()

    /** Parses a single SSE `data:` JSON line from `/v1beta/interactions` and returns decoded PCM bytes if audio. */
    internal fun parseInteractionsSseAudio(dataJson: String): ByteArray? {
        val root = runCatching { json.parseToJsonElement(dataJson).jsonObject }.getOrNull() ?: return null
        val eventType = (root["event_type"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (eventType != "step.delta") return null
        val delta = root["delta"] as? JsonObject ?: return null
        val type = (delta["type"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (type != "audio") return null
        val b64 = (delta["data"] as? JsonPrimitive)?.contentOrNull ?: return null
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
    }

    /** Parses base64 PCM bytes from a `generateContent` JSON response. */
    internal fun parseGenerateContentAudio(body: String): ByteArray? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val candidates = root["candidates"] as? JsonArray ?: return null
        val first = candidates.firstOrNull() as? JsonObject ?: return null
        val content = first["content"] as? JsonObject ?: return null
        val parts = content["parts"] as? JsonArray ?: return null
        for (part in parts) {
            val obj = part as? JsonObject ?: continue
            val inline = (obj["inlineData"] ?: obj["inline_data"]) as? JsonObject ?: continue
            val b64 = (inline["data"] as? JsonPrimitive)?.contentOrNull ?: continue
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    fun speak(
        http: OkHttpClient,
        keysProvider: suspend () -> List<String>,
        text: String,
        onSpeakingChanged: (Boolean) -> Unit,
    ) {
        val prepared = prepareText(text)
        if (prepared.isBlank()) return
        stop(onSpeakingChanged)
        activeJob = scope.launch {
            try {
                val keys = runCatching { keysProvider() }.getOrDefault(emptyList())
                if (keys.isEmpty()) {
                    Log.w(TAG, "No Gemini API key configured for built-in voice output")
                    return@launch
                }
                for (key in keys) {
                    ensureActive()
                    val result = tryInteractionsStream(http, key, prepared, onSpeakingChanged)
                    if (result == AttemptResult.OK) return@launch
                    if (result == AttemptResult.MODEL_UNSUPPORTED) {
                        val gcResult = tryGenerateContent(http, key, prepared, onSpeakingChanged)
                        if (gcResult == AttemptResult.OK) return@launch
                        if (gcResult != AttemptResult.RETRY_NEXT_KEY) return@launch
                    } else if (result != AttemptResult.RETRY_NEXT_KEY) {
                        return@launch
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Gemini TTS playback failed: ${e.javaClass.simpleName}")
            } finally {
                onSpeakingChanged(false)
            }
        }
    }

    fun stop(onSpeakingChanged: ((Boolean) -> Unit)? = null) {
        activeJob?.cancel()
        activeJob = null
        releaseTrack()
        onSpeakingChanged?.invoke(false)
    }

    private enum class AttemptResult { OK, RETRY_NEXT_KEY, MODEL_UNSUPPORTED, FAILED }

    private suspend fun tryInteractionsStream(
        http: OkHttpClient,
        apiKey: String,
        text: String,
        onSpeakingChanged: (Boolean) -> Unit,
    ): AttemptResult = withContext(Dispatchers.IO) {
        val body = buildInteractionsRequestBody(text).toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
            .url(INTERACTIONS_URL)
            .header("x-goog-api-key", apiKey)
            .post(body)
            .build()
        var track: AudioTrack? = null
        try {
            http.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 403 || resp.code == 401) return@withContext AttemptResult.RETRY_NEXT_KEY
                if (resp.code == 400 || resp.code == 404) return@withContext AttemptResult.MODEL_UNSUPPORTED
                if (!resp.isSuccessful) return@withContext AttemptResult.FAILED

                val reader = resp.body?.charStream()?.buffered() ?: return@withContext AttemptResult.FAILED
                var anyAudio = false
                while (true) {
                    ensureActive()
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val pcm = parseInteractionsSseAudio(payload) ?: continue
                    if (pcm.isEmpty()) continue
                    if (track == null) {
                        track = createAudioTrack()
                        activeTrack = track
                        track.play()
                        onSpeakingChanged(true)
                    }
                    track.write(pcm, 0, pcm.size)
                    anyAudio = true
                }
                if (anyAudio) AttemptResult.OK else AttemptResult.FAILED
            }
        } finally {
            track?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
                if (activeTrack === it) activeTrack = null
            }
        }
    }

    private suspend fun tryGenerateContent(
        http: OkHttpClient,
        apiKey: String,
        text: String,
        onSpeakingChanged: (Boolean) -> Unit,
    ): AttemptResult = withContext(Dispatchers.IO) {
        val url = "$GENERATE_CONTENT_BASE$GENERATE_CONTENT_MODEL:generateContent"
        val body = buildGenerateContentRequestBody(text).toRequestBody(JSON_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(body)
            .build()
        var track: AudioTrack? = null
        try {
            http.newCall(req).execute().use { resp ->
                if (resp.code == 429 || resp.code == 403 || resp.code == 401) return@withContext AttemptResult.RETRY_NEXT_KEY
                if (!resp.isSuccessful) return@withContext AttemptResult.FAILED
                val respBody = resp.body?.string().orEmpty()
                val pcm = parseGenerateContentAudio(respBody) ?: return@withContext AttemptResult.FAILED
                track = createAudioTrack()
                activeTrack = track
                track.play()
                onSpeakingChanged(true)
                var offset = 0
                val chunkSize = 4096
                while (offset < pcm.size) {
                    ensureActive()
                    val len = minOf(chunkSize, pcm.size - offset)
                    track.write(pcm, offset, len)
                    offset += len
                }
                AttemptResult.OK
            }
        } finally {
            track?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
                if (activeTrack === it) activeTrack = null
            }
        }
    }

    private fun createAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun releaseTrack() {
        val t = activeTrack
        activeTrack = null
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.stop() }
            runCatching { t.release() }
        }
    }
}
