package com.phoneuse.app

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * "소리 내어 읽기": replies read with the system text-to-speech, one at a time (a new one replaces the last).
 * The engine starts on first use; text asked for before it is ready is spoken once it is.
 * Runs all [TextToSpeech] lifecycle calls on the main thread so low-end / custom ROMs (e.g. crDroid without GMS)
 * bind and recover reliably.
 */
object ReadAloud {
    private const val TAG = "ReadAloud"
    private const val UTTERANCE = "phoneuse-reply"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val speechAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private var appContext: Context? = null
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: Pair<String, Locale>? = null
    private var triedFallbackEngine = false
    private var systemTtsUnavailable = false

    /** Each reading's chunks share a number; only the last chunk's end clears [speaking]. */
    private var reading = 0

    @Volatile
    private var lastChunk: String? = null

    private val _speaking = MutableStateFlow(false)

    /** True while a reply is being read; the chat's menu offers "읽기 멈추기" then. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    /** Pre-initializes the TTS engine in the background so the first spoken reply starts immediately. */
    fun warmUp(context: Context) {
        val app = context.applicationContext
        onMain {
            synchronized(this) {
                appContext = app
                if (tts == null && !systemTtsUnavailable) {
                    triedFallbackEngine = false
                    initEngine(app, enginePackage = null)
                }
            }
        }
    }

    /** Reads [text] (Markdown marks dropped) using the configured human/cloned voice, with system TTS fallback. */
    fun speak(context: Context, text: String, language: String? = null) {
        val plain = plain(text)
        if (plain.isBlank()) return
        com.phoneuse.voice.HumanTtsEngine.speak(context, plain) { fallbackText ->
            speakSystem(context, fallbackText, language)
        }
    }

    private fun speakSystem(context: Context, plain: String, language: String? = null) {
        val locale = language?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
        val app = context.applicationContext
        onMain {
            synchronized(this) {
                appContext = app
                if (systemTtsUnavailable) {
                    speakViaGemini(plain)
                    return@synchronized
                }
                val engine = tts
                if (engine == null) {
                    pending = plain to locale
                    triedFallbackEngine = false
                    initEngine(app, enginePackage = null)
                    return@synchronized
                }
                if (!ready) {
                    pending = plain to locale
                    return@synchronized
                }
                if (!say(engine, plain, locale)) {
                    // Binder died (common on low-RAM devices): re-initialize and speak once ready.
                    Log.w(TAG, "TTS speak failed; re-initializing engine")
                    resetEngineLocked()
                    pending = plain to locale
                    triedFallbackEngine = false
                    initEngine(app, enginePackage = null)
                }
            }
        }
    }

    fun stop() {
        com.phoneuse.voice.HumanTtsEngine.stop()
        com.phoneuse.voice.GeminiSpeechPlayer.stop { active -> _speaking.value = active }
        onMain {
            synchronized(this) {
                pending = null
                lastChunk = null
                runCatching { tts?.stop() }
                _speaking.value = false
            }
        }
    }

    private fun speakViaGemini(plainText: String) {
        com.phoneuse.voice.GeminiSpeechPlayer.speak(
            http = AppGraph.http,
            keysProvider = { AppGraph.settings.geminiKeys() },
            text = plainText,
            onSpeakingChanged = { active -> _speaking.value = active },
        )
    }

    private fun initEngine(app: Context, enginePackage: String?) {
        ready = false
        tts = if (enginePackage == null) {
            TextToSpeech(app) { status -> onInit(status) }
        } else {
            TextToSpeech(app, { status -> onInit(status) }, enginePackage)
        }
    }

    private fun resetEngineLocked() {
        ready = false
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
    }

    @Synchronized
    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "text-to-speech unavailable ($status)")
            val fallbackPkg = if (!triedFallbackEngine) {
                val defaultPkg = runCatching { engine.defaultEngine }.getOrNull()
                runCatching { engine.engines.firstOrNull { it.name != defaultPkg }?.name }.getOrNull()
            } else {
                null
            }
            resetEngineLocked()
            val app = appContext
            if (fallbackPkg != null && app != null) {
                triedFallbackEngine = true
                Log.i(TAG, "Retrying TTS with fallback engine: $fallbackPkg")
                initEngine(app, fallbackPkg)
            } else {
                systemTtsUnavailable = true
                val toSpeak = pending?.first
                pending = null
                if (!toSpeak.isNullOrBlank()) {
                    Log.i(TAG, "No system TTS engine available; using built-in GeminiSpeechPlayer")
                    speakViaGemini(toSpeak)
                }
            }
            return
        }
        systemTtsUnavailable = false
        ready = true
        runCatching { engine.setAudioAttributes(speechAttributes) }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == lastChunk) _speaking.value = false
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == lastChunk) _speaking.value = false
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId == lastChunk) _speaking.value = false
            }
        })
        val toSpeak = pending
        pending = null
        if (toSpeak != null) {
            say(engine, toSpeak.first, toSpeak.second)
        }
    }

    private fun say(engine: TextToSpeech, text: String, locale: Locale): Boolean {
        runCatching {
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
            } else if (engine.isLanguageAvailable(Locale.ENGLISH) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = Locale.ENGLISH
            }
        }
        // Long answers go in pieces the engine accepts; the first flushes whatever was being read.
        val max = (TextToSpeech.getMaxSpeechInputLength() - 1).coerceAtLeast(200)
        val parts = text.chunked(max)
        val id = ++reading
        lastChunk = "$UTTERANCE-$id-${parts.lastIndex}"
        for (i in parts.indices) {
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val rc = runCatching {
                engine.speak(parts[i], mode, null, "$UTTERANCE-$id-$i")
            }.getOrDefault(TextToSpeech.ERROR)
            if (rc != TextToSpeech.SUCCESS) {
                lastChunk = null
                _speaking.value = false
                return false
            }
        }
        return true
    }

    /** The reply as it should sound: no Markdown marks, links read by their text, bare URLs dropped. */
    fun plain(markdown: String): String =
        markdown
            .replace(Regex("""```[\s\S]*?```"""), " ")
            .replace(Regex("""!?\[([^\]]*)]\((?:[^()]|\([^()]*\))*\)"""), "$1")
            .replace(Regex("""https?://\S+"""), " ")
            .replace(Regex("""(?m)^\s{0,3}(#{1,6}\s+|>\s?|[-*+]\s+|\d+\.\s+)"""), "")
            .replace(Regex("""[*_`~|]"""), "")
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
}
