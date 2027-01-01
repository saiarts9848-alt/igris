package com.phoneuse.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.util.Log
import com.phoneuse.app.ReadAloud
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Built-in voice engine for Igris:
 * 1. Tries Android's system [TextToSpeech] when an engine is installed and [Locale.US] is available.
 * 2. Falls back automatically to Igris's built-in HTTPS MP3 + [MediaPlayer] speech player
 *    (`USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`) so no external TTS app is required on no-GMS phones.
 * 3. Falls back to a short [ToneGenerator] confirmation beep if completely offline.
 */
class IgrisSpeechPlayer(
    private val context: Context,
    private val http: OkHttpClient,
    private val onNoSystemTts: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackLock = Any()

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsInitialized = false
    @Volatile var isSystemTtsReady: Boolean = false
        private set

    @Volatile private var pendingText: String? = null
    @Volatile private var pendingLocale: Locale = Locale.US
    @Volatile private var playJob: Job? = null
    @Volatile private var activeMediaPlayer: MediaPlayer? = null

    private val speechAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            val engine = tts
            val engineCount = runCatching { engine?.engines?.size ?: 0 }.getOrDefault(0)
            val usAvail = if (status == TextToSpeech.SUCCESS && engine != null) {
                runCatching { engine.isLanguageAvailable(Locale.US) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            } else {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            Log.i(TAG, "init status=$status engines=$engineCount localeUS=$usAvail")

            ttsInitialized = true
            if (status == TextToSpeech.SUCCESS && engine != null && engineCount > 0 && usAvail >= TextToSpeech.LANG_AVAILABLE) {
                runCatching {
                    engine.setAudioAttributes(speechAudioAttributes)
                    engine.language = Locale.US
                }
                isSystemTtsReady = true
            } else {
                isSystemTtsReady = false
                onNoSystemTts?.invoke()
            }

            pendingText?.let { queued ->
                val loc = pendingLocale
                pendingText = null
                speak(queued, loc)
            }
        }
    }

    fun speak(rawText: String, locale: Locale = Locale.US): Boolean {
        val plain = ReadAloud.plain(rawText).replace(Regex("\\s+"), " ").trim()
        if (plain.isBlank()) return false

        if (!ttsInitialized) {
            pendingText = plain
            pendingLocale = locale
            return true
        }

        stopCurrentPlayback()

        if (isSystemTtsReady && speakViaSystemTts(plain, locale)) {
            return true
        }

        speakViaBuiltInMp3(plain)
        return true
    }

    fun stopCurrentPlayback() {
        playJob?.cancel()
        playJob = null
        synchronized(playbackLock) {
            activeMediaPlayer?.let { mp ->
                runCatching {
                    if (mp.isPlaying) mp.stop()
                }
                runCatching { mp.release() }
            }
            activeMediaPlayer = null
        }
        runCatching { tts?.stop() }
    }

    fun playConfirmationBeep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            scope.launch {
                delay(220)
                runCatching { tone.release() }
            }
        }
    }

    fun shutdown() {
        pendingText = null
        stopCurrentPlayback()
        runCatching { tts?.shutdown() }
        tts = null
        isSystemTtsReady = false
        scope.cancel()
    }

    private fun speakViaSystemTts(text: String, locale: Locale): Boolean {
        return runCatching {
            val engine = tts ?: return false
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
            } else if (engine.isLanguageAvailable(Locale.US) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = Locale.US
            }
            val max = (TextToSpeech.getMaxSpeechInputLength() - 1).coerceAtLeast(200)
            val parts = text.chunked(max)
            for (i in parts.indices) {
                val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val rc = engine.speak(parts[i], mode, null, "$UTTERANCE_PREFIX-${System.nanoTime()}-$i")
                if (rc != TextToSpeech.SUCCESS) return false
            }
            true
        }.getOrDefault(false)
    }

    private fun speakViaBuiltInMp3(text: String) {
        val chunks = chunkForTts(text, MAX_CHUNK_CHARS)
        if (chunks.isEmpty()) return

        playJob = scope.launch {
            var playedAny = false
            for (chunk in chunks) {
                ensureActive()
                val tempFile = fetchMp3ToCache(chunk)
                if (tempFile == null) {
                    if (!playedAny) {
                        playConfirmationBeep()
                    }
                    break
                }
                try {
                    val ok = playMp3File(tempFile)
                    if (ok) playedAny = true
                } finally {
                    runCatching { tempFile.delete() }
                }
            }
        }
    }

    private suspend fun fetchMp3ToCache(chunk: String): File? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(chunk, StandardCharsets.UTF_8.name())
        val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=en&q=$encoded"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_USER_AGENT)
            .build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Built-in TTS HTTP ${resp.code}")
                    return@use null
                }
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.isEmpty()) return@use null
                val outFile = File(context.cacheDir, "igris_tts_${System.nanoTime()}.mp3")
                outFile.writeBytes(bytes)
                outFile
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "Built-in TTS fetch failed: ${e.javaClass.simpleName}")
        }.getOrNull()
    }

    private suspend fun playMp3File(file: File): Boolean = suspendCancellableCoroutine { cont ->
        val mp = MediaPlayer()
        synchronized(playbackLock) {
            activeMediaPlayer = mp
        }
        fun cleanup() {
            synchronized(playbackLock) {
                if (activeMediaPlayer === mp) activeMediaPlayer = null
            }
            runCatching { mp.release() }
        }
        cont.invokeOnCancellation {
            runCatching { if (mp.isPlaying) mp.stop() }
            cleanup()
        }
        runCatching {
            mp.setAudioAttributes(speechAudioAttributes)
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                cleanup()
                if (cont.isActive) cont.resume(true)
            }
            mp.setOnErrorListener { _, _, _ ->
                cleanup()
                if (cont.isActive) cont.resume(false)
                true
            }
            mp.prepare()
            mp.start()
        }.onFailure {
            cleanup()
            if (cont.isActive) cont.resume(false)
        }
    }

    companion object {
        private const val TAG = "IgrisTTS"
        private const val UTTERANCE_PREFIX = "igris-tts"
        const val MAX_CHUNK_CHARS = 180
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 11; Moto G (5) Plus) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        internal fun chunkForTts(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= maxChars) return listOf(clean)

            val result = ArrayList<String>()
            var remaining = clean
            while (remaining.length > maxChars) {
                val window = remaining.substring(0, maxChars)
                val splitAt = listOf(
                    window.lastIndexOf(". "),
                    window.lastIndexOf("! "),
                    window.lastIndexOf("? "),
                    window.lastIndexOf(", "),
                    window.lastIndexOf(' '),
                ).firstOrNull { it > maxChars / 3 } ?: maxChars
                val piece = remaining.substring(0, if (splitAt < maxChars && remaining[splitAt] != ' ') splitAt + 1 else splitAt).trim()
                if (piece.isNotEmpty()) result += piece
                remaining = remaining.substring(if (splitAt < maxChars && remaining[splitAt] != ' ') splitAt + 1 else splitAt).trim()
            }
            if (remaining.isNotEmpty()) result += remaining
            return result
        }
    }
}
