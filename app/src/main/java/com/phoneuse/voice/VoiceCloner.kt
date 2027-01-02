package com.phoneuse.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@Serializable
data class ClonedVoice(
    val id: String,
    val name: String,
    val engine: String,
    val samplePath: String = "",
)

/**
 * Manages recording/importing voice samples and cloning them via ElevenLabs Instant Voice Cloning
 * or storing local reference samples for custom voice-cloning model servers (XTTS-v2, F5-TTS, CosyVoice, etc.).
 */
object VoiceCloner {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseClonedVoices(raw: String): List<ClonedVoice> =
        runCatching { json.decodeFromString<List<ClonedVoice>>(raw) }.getOrDefault(emptyList())

    fun encodeClonedVoices(list: List<ClonedVoice>): String =
        json.encodeToString(list)

    fun voicesDir(context: Context): File =
        File(context.filesDir, "cloned_voices").apply { mkdirs() }

    /** Imports any audio file (.wav, .mp3, .m4a, .ogg) from a content URI into app storage. */
    suspend fun importSample(context: Context, uri: Uri, name: String): File = withContext(Dispatchers.IO) {
        val safe = name.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "voice" }
        val ext = context.contentResolver.getType(uri)?.let { mime ->
            when {
                mime.contains("wav") -> "wav"
                mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
                mime.contains("mp4") || mime.contains("m4a") -> "m4a"
                mime.contains("ogg") -> "ogg"
                else -> "wav"
            }
        } ?: "wav"
        val dest = File(voicesDir(context), "${safe}_${System.currentTimeMillis()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("Could not open selected audio file")
        dest
    }

    /** Records a clean 16 kHz mono WAV voice sample directly from the phone microphone. */
    @SuppressLint("MissingPermission")
    suspend fun recordSample(
        context: Context,
        name: String,
        maxDurationMs: Long = 12_000L,
        shouldStop: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufBytes = maxOf(minBuf, 4096)
        var recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
        }
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }

        val pcmOut = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        val startMs = System.currentTimeMillis()
        try {
            recorder.startRecording()
            while (currentCoroutineContext().isActive && !shouldStop()) {
                val elapsed = System.currentTimeMillis() - startMs
                onProgress((elapsed.toFloat() / maxDurationMs).coerceIn(0f, 1f))
                if (elapsed >= maxDurationMs) break
                val n = recorder.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                if (n > 0) {
                    pcmOut.write(buf, 0, n)
                } else {
                    delay(20)
                }
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            onProgress(1f)
        }

        val pcm = pcmOut.toByteArray()
        if (pcm.size < sampleRate * 2) {
            throw IOException("Recording too short — speak for at least 2 seconds")
        }
        val safe = name.trim().replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "voice" }
        val dest = File(voicesDir(context), "${safe}_${System.currentTimeMillis()}.wav")
        dest.writeBytes(wrapPcmAsWav(pcm, sampleRate = sampleRate, channels = 1, bitsPerSample = 16))
        dest
    }

    /** Wraps raw PCM16 LE bytes with a standard 44-byte RIFF WAV header. */
    fun wrapPcmAsWav(
        pcmBytes: ByteArray,
        sampleRate: Int = 16_000,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmBytes.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1.toShort()) // AudioFormat = 1 (PCM)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.size)
        }.array()
        return header + pcmBytes
    }

    /**
     * Clones a voice from [sampleFile] using ElevenLabs Instant Voice Cloning (`POST /v1/voices/add`)
     * and returns the created [ClonedVoice] with its `voice_id`.
     */
    suspend fun cloneWithElevenLabs(
        http: OkHttpClient,
        apiKey: String,
        name: String,
        sampleFile: File,
    ): ClonedVoice = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        require(cleanKey.isNotEmpty()) { "ElevenLabs API key is required" }
        require(sampleFile.isFile && sampleFile.length() > 0L) { "Voice sample file is missing" }

        val mediaType = when (sampleFile.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            else -> "audio/wav"
        }.toMediaType()

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("name", name.trim().ifBlank { "Igris Cloned Voice" })
            .addFormDataPart("remove_background_noise", "true")
            .addFormDataPart("files", sampleFile.name, sampleFile.asRequestBody(mediaType))
            .build()

        val req = Request.Builder()
            .url("https://api.elevenlabs.io/v1/voices/add")
            .header("xi-api-key", cleanKey)
            .post(body)
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Voice clone failed (${resp.code}): ${raw.take(200)}")
            }
            val voiceId = json.parseToJsonElement(raw).jsonObject["voice_id"]?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("ElevenLabs did not return a voice_id")
            ClonedVoice(
                id = voiceId,
                name = name.trim().ifBlank { "Cloned Voice" },
                engine = "ELEVENLABS_CLONE",
                samplePath = sampleFile.absolutePath,
            )
        }
    }
}
