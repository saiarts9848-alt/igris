package com.phoneuse.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Igris's built-in voice engine:
 * 1. Primary: Neural TTS via OkHttp WebSocket (`en-US-AvaMultilingualNeural`, `<prosody rate="-5%" pitch="-2Hz">`)
 *    played through [MediaPlayer] (`USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`) with `LoudnessEnhancer(700)` and audio focus.
 * 2. Fallback 1: Keyless `translate.google.com/translate_tts` MP3 playback if neural WebSocket fails/times out (>4s).
 * 3. Fallback 2: System [TextToSpeech] (if installed) with `USAGE_MEDIA` + max volume.
 * 4. Fallback 3: [ToneGenerator] confirmation beep if completely offline.
 */
class IgrisSpeechPlayer(
    private val context: Context,
    private val http: OkHttpClient,
    private val onNoSystemTts: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playbackLock = Any()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile private var tts: TextToSpeech? = null
    @Volatile var isSystemTtsReady: Boolean = false
        private set

    @Volatile private var playJob: Job? = null
    @Volatile private var activeMediaPlayer: MediaPlayer? = null
    @Volatile private var activeEnhancer: LoudnessEnhancer? = null
    @Volatile private var activeFocusRequest: AudioFocusRequest? = null

    private val speechAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        scope.launch(Dispatchers.IO) {
            runCatching {
                context.cacheDir.listFiles { _, name ->
                    (name.startsWith("igris_neural_") || name.startsWith("igris_tts_")) && name.endsWith(".mp3")
                }?.forEach { it.delete() }
            }
            val hasEngine = runCatching {
                context.packageManager.queryIntentServices(Intent("android.intent.action.TTS_SERVICE"), 0).isNotEmpty()
            }.getOrDefault(false)
            if (!hasEngine) {
                isSystemTtsReady = false
                onNoSystemTts?.invoke()
                return@launch
            }
            withContext(Dispatchers.Main.immediate) {
                tts = TextToSpeech(context.applicationContext) { status ->
                    val engine = tts
                    val engineCount = runCatching { engine?.engines?.size ?: 0 }.getOrDefault(0)
                    val usAvail = if (status == TextToSpeech.SUCCESS && engine != null) {
                        runCatching { engine.isLanguageAvailable(Locale.US) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
                    } else {
                        TextToSpeech.LANG_NOT_SUPPORTED
                    }
                    Log.i(TAG, "system TTS init status=$status engines=$engineCount localeUS=$usAvail")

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
                }
            }
        }
    }

    fun speak(rawText: String, locale: Locale = Locale.US): Boolean {
        val spoken = cleanForSpeech(rawText)
        if (spoken.isBlank()) return false

        stopCurrentPlayback()

        playJob = scope.launch {
            // 1. Primary: Neural WebSocket TTS (en-US-AvaMultilingualNeural) with 4s timeout.
            val neuralFile = fetchNeuralMp3ToCache(spoken)
            if (neuralFile != null) {
                try {
                    if (playMp3File(neuralFile)) return@launch
                } finally {
                    runCatching { neuralFile.delete() }
                }
            }

            // 2. Fallback 1: Google Translate TTS MP3 chunks.
            val chunks = chunkForTts(spoken, MAX_CHUNK_CHARS)
            var playedAny = false
            for (chunk in chunks) {
                ensureActive()
                val mp3File = fetchTranslateMp3ToCache(chunk) ?: break
                try {
                    if (playMp3File(mp3File)) playedAny = true
                } finally {
                    runCatching { mp3File.delete() }
                }
            }
            if (playedAny) return@launch

            // 3. Fallback 2: System TextToSpeech if available.
            if (isSystemTtsReady && speakViaSystemTts(spoken, locale)) {
                return@launch
            }

            // 4. Fallback 3: Offline confirmation beep.
            playConfirmationBeep()
        }
        return true
    }

    fun stopCurrentPlayback() {
        playJob?.cancel()
        playJob = null
        synchronized(playbackLock) {
            runCatching { activeEnhancer?.enabled = false }
            runCatching { activeEnhancer?.release() }
            activeEnhancer = null
            activeMediaPlayer?.let { mp ->
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.release() }
            }
            activeMediaPlayer = null
        }
        abandonAudioFocus()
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
        stopCurrentPlayback()
        runCatching { tts?.shutdown() }
        tts = null
        isSystemTtsReady = false
        scope.cancel()
    }

    private suspend fun fetchNeuralMp3ToCache(text: String): File? = withTimeoutOrNull(NEURAL_TIMEOUT_MS) {
        val bytes = fetchEdgeNeuralAudio(text) ?: return@withTimeoutOrNull null
        if (bytes.isEmpty()) return@withTimeoutOrNull null
        val outFile = File(context.cacheDir, "igris_neural_${System.nanoTime()}.mp3")
        outFile.writeBytes(bytes)
        outFile
    }

    private suspend fun fetchEdgeNeuralAudio(text: String): ByteArray? = suspendCancellableCoroutine { cont ->
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val timestamp = isoTimestamp()
        val ssml = buildSsml(text)
        val request = Request.Builder()
            .url(EDGE_WSS_URL)
            .header("User-Agent", EDGE_USER_AGENT)
            .header("Origin", EDGE_ORIGIN)
            .build()

        val audioOut = ByteArrayOutputStream()
        var finished = false

        val ws = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val configMsg = "X-Timestamp:$timestamp\r\n" +
                        "Content-Type:application/json; charset=utf-8\r\n" +
                        "Path:speech.config\r\n\r\n" +
                        """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                    webSocket.send(configMsg)

                    val ssmlMsg = "X-RequestId:$reqId\r\n" +
                        "Content-Type:application/ssml+xml\r\n" +
                        "X-Timestamp:$timestamp\r\n" +
                        "Path:ssml\r\n\r\n" +
                        ssml
                    webSocket.send(ssmlMsg)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val arr = bytes.toByteArray()
                    if (arr.size < 2) return
                    val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                    val audioStart = 2 + headerLen
                    if (audioStart < arr.size) {
                        audioOut.write(arr, audioStart, arr.size - audioStart)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end", ignoreCase = true) && !finished) {
                        finished = true
                        webSocket.close(1000, "done")
                        if (cont.isActive) cont.resume(audioOut.toByteArray())
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!finished) {
                        finished = true
                        Log.w(TAG, "Neural TTS failed: ${t.javaClass.simpleName}")
                        if (cont.isActive) cont.resume(null)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!finished) {
                        finished = true
                        val data = audioOut.toByteArray()
                        if (cont.isActive) cont.resume(data.takeIf { it.isNotEmpty() })
                    }
                }
            },
        )
        cont.invokeOnCancellation {
            runCatching { ws.cancel() }
        }
    }

    private suspend fun fetchTranslateMp3ToCache(chunk: String): File? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(chunk, StandardCharsets.UTF_8.name())
        val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=en&q=$encoded"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", MOBILE_USER_AGENT)
            .build()
        runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.isEmpty()) return@use null
                val outFile = File(context.cacheDir, "igris_tts_${System.nanoTime()}.mp3")
                outFile.writeBytes(bytes)
                outFile
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.w(TAG, "Fallback TTS fetch failed: ${e.javaClass.simpleName}")
        }.getOrNull()
    }

    private suspend fun playMp3File(file: File): Boolean = suspendCancellableCoroutine { cont ->
        requestAudioFocus()
        val mp = MediaPlayer()
        var enhancer: LoudnessEnhancer? = null
        synchronized(playbackLock) {
            activeMediaPlayer = mp
        }
        fun cleanup() {
            synchronized(playbackLock) {
                runCatching { enhancer?.enabled = false }
                runCatching { enhancer?.release() }
                if (activeEnhancer === enhancer) activeEnhancer = null
                if (activeMediaPlayer === mp) activeMediaPlayer = null
            }
            runCatching { mp.release() }
            abandonAudioFocus()
        }
        cont.invokeOnCancellation {
            runCatching { if (mp.isPlaying) mp.stop() }
            cleanup()
        }
        runCatching {
            mp.setAudioAttributes(speechAudioAttributes)
            mp.setVolume(1.0f, 1.0f)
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
            runCatching {
                enhancer = LoudnessEnhancer(mp.audioSessionId).apply {
                    setTargetGain(LOUDNESS_GAIN_MB)
                    enabled = true
                }
                synchronized(playbackLock) { activeEnhancer = enhancer }
            }
            mp.start()
        }.onFailure {
            cleanup()
            if (cont.isActive) cont.resume(false)
        }
    }

    private fun speakViaSystemTts(text: String, locale: Locale): Boolean {
        return runCatching {
            val engine = tts ?: return false
            engine.setAudioAttributes(speechAudioAttributes)
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
            } else if (engine.isLanguageAvailable(Locale.US) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = Locale.US
            }
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val max = (TextToSpeech.getMaxSpeechInputLength() - 1).coerceAtLeast(200)
            val parts = text.chunked(max)
            for (i in parts.indices) {
                val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val rc = engine.speak(parts[i], mode, params, "$UTTERANCE_PREFIX-${System.nanoTime()}-$i")
                if (rc != TextToSpeech.SUCCESS) return false
            }
            true
        }.getOrDefault(false)
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAudioAttributes)
                .build()
            activeFocusRequest = req
            am.requestAudioFocus(req)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    companion object {
        private const val TAG = "IgrisTTS"
        private const val UTTERANCE_PREFIX = "igris-tts"
        const val MAX_CHUNK_CHARS = 180
        private const val NEURAL_TIMEOUT_MS = 4_000L
        private const val LOUDNESS_GAIN_MB = 700
        private const val NEURAL_VOICE = "en-US-AvaMultilingualNeural"
        private const val EDGE_WSS_URL =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val EDGE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 11; Moto G (5) Plus) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private val MD_LINK_REGEX = Regex("""\[([^\]]+)\]\([^)]+\)""")
        private val URL_REGEX = Regex("""https?://\S+""")
        private val SYMBOL_REGEX = Regex("[*_`#~|<>\\[\\]{}]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EDGE_TIME_FMT: DateTimeFormatter = DateTimeFormatter
            .ofPattern("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
            .withZone(ZoneOffset.UTC)

        /** Strips markdown, URLs, and raw symbols so Igris speaks like natural conversation. */
        internal fun cleanForSpeech(raw: String): String {
            return ReadAloud.plain(raw)
                .replace(MD_LINK_REGEX, "$1")
                .replace(URL_REGEX, "")
                .replace(SYMBOL_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        }

        private fun buildSsml(text: String): String {
            val escaped = text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
            return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$NEURAL_VOICE'>" +
                "<prosody rate='-6%' pitch='-3Hz'>$escaped</prosody>" +
                "</voice></speak>"
        }

        private fun isoTimestamp(): String = EDGE_TIME_FMT.format(Instant.now())

        internal fun chunkForTts(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
            val clean = text.replace(WHITESPACE_REGEX, " ").trim()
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
