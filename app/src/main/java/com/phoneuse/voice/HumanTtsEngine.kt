package com.phoneuse.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.util.Log
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ReadAloud
import com.phoneuse.app.VoiceEngineMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * Human-like neural TTS & cloned-voice playback engine.
 *
 * Supports:
 * - [VoiceEngineMode.GEMINI_HUMAN]: Gemini 2.5 Flash TTS (`gemini-2.5-flash-preview-tts`) using the user's Gemini key
 * - [VoiceEngineMode.ELEVENLABS_CLONE]: ElevenLabs (`eleven_flash_v2_5`) with any cloned voice_id
 * - [VoiceEngineMode.CUSTOM_CLONE_SERVER]: Any self-hosted voice-cloning server (XTTS-v2, F5-TTS, CosyVoice, OpenAI-compatible)
 * - [VoiceEngineMode.SYSTEM_TTS]: Android system TextToSpeech (also used as automatic offline fallback)
 */
object HumanTtsEngine {
    private const val TAG = "HumanTtsEngine"
    private const val GEMINI_TTS_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent"
    private const val MAX_SPOKEN_CHARS = 450

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activePlayer: MediaPlayer? = null

    fun speak(
        context: Context,
        rawText: String,
        onFallbackSystemTts: (String) -> Unit,
    ) {
        val plain = ReadAloud.plain(rawText).take(MAX_SPOKEN_CHARS).trim()
        if (plain.isBlank()) return
        stop()
        val appContext = context.applicationContext
        val job = scope.launch {
            _speaking.value = true
            try {
                val settings = AppGraph.settings
                val http = AppGraph.http
                val mode = settings.voiceEngineMode.first()
                if (mode == VoiceEngineMode.SYSTEM_TTS) {
                    _speaking.value = false
                    withContext(Dispatchers.Main) { onFallbackSystemTts(plain) }
                    return@launch
                }
                val ok = when (mode) {
                    VoiceEngineMode.GEMINI_HUMAN -> {
                        val keys = settings.geminiKeys()
                        val voice = settings.geminiVoiceName.first()
                        speakGemini(http, keys, voice, plain)
                    }
                    VoiceEngineMode.ELEVENLABS_CLONE -> {
                        val key = settings.elevenLabsApiKey.first()
                        val voiceId = settings.clonedVoiceId.first()
                        speakElevenLabs(http, key, voiceId, plain)
                    }
                    VoiceEngineMode.CUSTOM_CLONE_SERVER -> {
                        val url = settings.customTtsUrl.first()
                        val activeId = settings.clonedVoiceId.first()
                        val voices = VoiceCloner.parseClonedVoices(settings.clonedVoicesJson.first())
                        val sample = voices.firstOrNull { it.id == activeId }?.samplePath
                            ?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
                        speakCustomServer(appContext, http, url, activeId, sample, plain)
                    }
                    VoiceEngineMode.SYSTEM_TTS -> false
                }
                if (!ok) {
                    _speaking.value = false
                    withContext(Dispatchers.Main) { onFallbackSystemTts(plain) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Human TTS failed (${e.message}), falling back to system TTS")
                _speaking.value = false
                withContext(Dispatchers.Main) { onFallbackSystemTts(plain) }
            } finally {
                if (activeJob === coroutineContext[Job]) {
                    _speaking.value = false
                }
            }
        }
        activeJob = job
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.release()
        }
        activeTrack = null
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        activePlayer = null
        _speaking.value = false
    }

    private fun speakGemini(http: OkHttpClient, keys: List<String>, voiceName: String, text: String): Boolean {
        if (keys.isEmpty()) return false
        val bodyJson = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") {
                        addJsonObject { put("text", text) }
                    }
                }
            }
            putJsonObject("generationConfig") {
                putJsonArray("responseModalities") { add("AUDIO") }
                putJsonObject("speechConfig") {
                    putJsonObject("voiceConfig") {
                        putJsonObject("prebuiltVoiceConfig") {
                            put("voiceName", voiceName)
                        }
                    }
                }
            }
        }.toString()

        for (key in keys) {
            val req = Request.Builder()
                .url(GEMINI_TTS_URL)
                .header("x-goog-api-key", key)
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "Gemini TTS HTTP ${resp.code}")
                        return@use
                    }
                    val raw = resp.body?.string().orEmpty()
                    val pcm = extractGeminiPcm(raw) ?: return@use
                    playPcm16(pcm, sampleRate = 24_000)
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gemini TTS key attempt failed: ${e.message}")
            }
        }
        return false
    }

    internal fun extractGeminiPcm(responseJson: String): ByteArray? = runCatching {
        val root = json.parseToJsonElement(responseJson).jsonObject
        val parts = root["candidates"]?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
            ?: return null
        for (part in parts) {
            val data = part.jsonObject["inlineData"]?.jsonObject?.get("data")?.jsonPrimitive?.content
            if (!data.isNullOrBlank()) {
                return Base64.getDecoder().decode(data)
            }
        }
        null
    }.getOrNull()

    private fun speakElevenLabs(http: OkHttpClient, apiKey: String, voiceId: String, text: String): Boolean {
        val cleanKey = apiKey.trim()
        val cleanVoice = voiceId.trim()
        if (cleanKey.isEmpty() || cleanVoice.isEmpty()) return false
        val bodyJson = buildJsonObject {
            put("text", text)
            put("model_id", "eleven_flash_v2_5")
            putJsonObject("voice_settings") {
                put("stability", 0.45)
                put("similarity_boost", 0.85)
                put("style", 0.25)
                put("use_speaker_boost", true)
            }
        }.toString()

        val req = Request.Builder()
            .url("https://api.elevenlabs.io/v1/text-to-speech/$cleanVoice?output_format=pcm_24000")
            .header("xi-api-key", cleanKey)
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "ElevenLabs TTS HTTP ${resp.code}")
                return false
            }
            val pcm = resp.body?.bytes() ?: return false
            if (pcm.isEmpty()) return false
            playPcm16(pcm, sampleRate = 24_000)
            return true
        }
    }

    private fun speakCustomServer(
        context: Context,
        http: OkHttpClient,
        serverUrl: String,
        voiceId: String,
        sampleFile: File?,
        text: String,
    ): Boolean {
        val url = serverUrl.trim()
        if (url.isEmpty()) return false
        val reqBuilder = Request.Builder().url(url)
        if (sampleFile != null) {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("text", text)
                .addFormDataPart("input", text)
                .addFormDataPart("voice", voiceId.ifBlank { "cloned" })
                .addFormDataPart("speaker_wav", sampleFile.name, sampleFile.asRequestBody("audio/wav".toMediaType()))
                .build()
            reqBuilder.post(body)
        } else {
            val bodyJson = buildJsonObject {
                put("text", text)
                put("input", text)
                put("voice", voiceId.ifBlank { "default" })
                put("response_format", "wav")
            }.toString()
            reqBuilder.post(bodyJson.toRequestBody("application/json".toMediaType()))
        }

        http.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "Custom TTS HTTP ${resp.code}")
                return false
            }
            val bytes = resp.body?.bytes() ?: return false
            if (bytes.isEmpty()) return false
            val wavInfo = parseWavHeader(bytes)
            if (wavInfo != null) {
                val (sampleRate, pcmOffset) = wavInfo
                playPcm16(bytes.copyOfRange(pcmOffset, bytes.size), sampleRate = sampleRate)
                return true
            }
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("pcm")) {
                playPcm16(bytes, sampleRate = 24_000)
                return true
            }
            playEncodedFile(context, bytes)
            return true
        }
    }

    /** Returns `(sampleRate, dataOffset)` if [bytes] starts with a valid RIFF WAVE header, else null. */
    internal fun parseWavHeader(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 44) return null
        val riff = String(bytes, 0, 4, Charsets.US_ASCII)
        val wave = String(bytes, 8, 4, Charsets.US_ASCII)
        if (riff != "RIFF" || wave != "WAVE") return null
        val sampleRate = ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (sampleRate !in 8_000..96_000) return null
        // Scan for "data" subchunk
        var offset = 12
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "data") return sampleRate to (offset + 8)
            if (size < 0) break
            offset += 8 + size + (size and 1)
        }
        return sampleRate to 44
    }

    private fun playPcm16(pcm: ByteArray, sampleRate: Int) {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, 8192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        activeTrack = track
        try {
            track.play()
            var offset = 0
            while (offset < pcm.size && activeTrack === track) {
                val chunk = minOf(4096, pcm.size - offset)
                val written = track.write(pcm, offset, chunk)
                if (written <= 0) break
                offset += written
            }
            track.stop()
        } finally {
            runCatching { track.release() }
            if (activeTrack === track) activeTrack = null
        }
    }

    private fun playEncodedFile(context: Context, bytes: ByteArray) {
        val tmp = File.createTempFile("igris_tts_", ".audio", context.cacheDir)
        try {
            tmp.writeBytes(bytes)
            val latch = java.util.concurrent.CountDownLatch(1)
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setDataSource(tmp.absolutePath)
                setOnCompletionListener { latch.countDown() }
                setOnErrorListener { _, _, _ -> latch.countDown(); true }
                prepare()
                start()
            }
            activePlayer = player
            latch.await()
        } finally {
            runCatching { activePlayer?.release() }
            activePlayer = null
            tmp.delete()
        }
    }
}
