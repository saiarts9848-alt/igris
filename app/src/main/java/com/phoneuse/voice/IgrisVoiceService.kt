package com.phoneuse.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Toast
import com.phoneuse.R
import com.phoneuse.agent.LocalCommandRouter
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.agent.UserGate
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ReadAloud
import com.phoneuse.app.Source
import com.phoneuse.i18n.tr
import com.phoneuse.risk.RiskCategory
import com.phoneuse.service.ForegroundStart
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlin.math.sqrt

/**
 * Lightweight, no-GMS foreground VoiceService for the "Igris" wake word and spoken action replies.
 *
 * - Uses public [AudioRecord] (16 kHz mono PCM16) with RMS VAD silence gating.
 * - Supports an optional offline Vosk small-grammar engine when the model directory is present on device
 *   (`filesDir/vosk-model-small-en-us` with `vosk-android` on classpath), keeping APK lean for low-end devices.
 * - Initializes a SINGLE [TextToSpeech] instance in [onCreate] and shuts it down in [onDestroy].
 * - NO WakeLock: auto-stops listening and releases [AudioRecord]/Vosk 30s after `ACTION_SCREEN_OFF`.
 * - Reuses the same session safely across screen rotations and app switches.
 */
class IgrisVoiceService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null
    private var screenOffJob: Job? = null
    private var receiverRegistered = false

    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var isTtsReady = false
    @Volatile private var pendingSpeech: String? = null
    @Volatile private var wakeEngine: WakeGrammarEngine? = null
    @Volatile private var statusBanner: String? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffJob?.cancel()
                    screenOffJob = scope.launch {
                        delay(SCREEN_OFF_STOP_MS)
                        Log.i(TAG, "Screen off for 30s — releasing AudioRecord/Vosk and stopping VoiceService")
                        stopListening()
                        stopSelf()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOffJob?.cancel()
                    screenOffJob = null
                }
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        // Single TextToSpeech instance for the entire service lifecycle (never instantiated inside speak()).
        tts = TextToSpeech(applicationContext) { status ->
            val engine = tts
            val engineCount = runCatching { engine?.engines?.size ?: 0 }.getOrDefault(0)
            val usAvail = if (status == TextToSpeech.SUCCESS && engine != null) {
                runCatching { engine.isLanguageAvailable(Locale.US) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            } else {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            Log.i(TTS_TAG, "init status=$status engines=$engineCount localeUS=$usAvail")

            if (status != TextToSpeech.SUCCESS || engine == null || engineCount == 0) {
                isTtsReady = false
                pendingSpeech = null
                showNoTtsEngineMessage()
                return@TextToSpeech
            }

            runCatching {
                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
            }
            val locale = if (usAvail >= TextToSpeech.LANG_AVAILABLE) Locale.US else Locale.getDefault()
            if (runCatching { engine.isLanguageAvailable(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
            }
            isTtsReady = true
            statusBanner = null
            pendingSpeech?.let { text ->
                pendingSpeech = null
                speakInternal(text)
            }
        }
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
        )
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListening()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val ok = ForegroundStart.start(
            this,
            NOTIFICATION_ID,
            notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            allowed = micGranted,
        )
        if (!ok) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Reuse the same session safely across screen rotations and app switches.
        if (listenJob?.isActive == true) return START_NOT_STICKY

        listenJob = scope.launch {
            try {
                listenLoop()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "VoiceService listen loop ended: ${e.javaClass.simpleName}")
            }
        }
        return START_NOT_STICKY
    }

    /** Speaks a short confirmation using the single [TextToSpeech] instance created in [onCreate], or beep fallback. */
    fun speak(rawText: String) {
        val concise = shortConfirmation(rawText)
        if (concise.isBlank()) return
        if (!isTtsReady) {
            playConfirmationBeep()
            showNoTtsEngineMessage()
            return
        }
        if (!speakInternal(concise)) {
            playConfirmationBeep()
            ReadAloud.speak(applicationContext, concise)
        }
    }

    /** Speaks a full answer (e.g. definition, summary, search result) using the single [TextToSpeech] instance. */
    fun speakAnswer(rawText: String): Boolean {
        val plain = ReadAloud.plain(rawText).replace(Regex("\\s+"), " ").trim()
        if (plain.isBlank()) return false
        if (!isTtsReady) {
            playConfirmationBeep()
            showNoTtsEngineMessage()
            return false
        }
        val ok = speakInternal(plain)
        if (!ok) playConfirmationBeep()
        return ok
    }

    /** Speaks an English (en-US) research/compare summary immediately via the single [TextToSpeech] instance. */
    fun speakEnglish(rawText: String): Boolean {
        val plain = ReadAloud.plain(rawText).replace(Regex("\\s+"), " ").trim()
        if (plain.isBlank()) return false
        if (!isTtsReady) {
            playConfirmationBeep()
            showNoTtsEngineMessage()
            return false
        }
        val ok = speakInternal(plain, Locale.US)
        if (!ok) playConfirmationBeep()
        return ok
    }

    private fun playConfirmationBeep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 150)
            scope.launch {
                delay(220)
                runCatching { tone.release() }
            }
        }
    }

    private fun showNoTtsEngineMessage() {
        val msg = NO_TTS_ENGINE_MSG
        if (statusBanner == msg) return
        statusBanner = msg
        Log.w(TTS_TAG, msg)
        scope.launch {
            runCatching {
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification())
            }
            runCatching {
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun speakInternal(text: String, locale: Locale? = null): Boolean {
        return runCatching {
            val engine = tts ?: return false
            if (locale != null && engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = locale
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

    private fun stopListening() {
        listenJob?.cancel()
        listenJob = null
        releaseWakeEngine()
    }

    private fun releaseWakeEngine() {
        val engine = wakeEngine
        wakeEngine = null
        runCatching { engine?.close() }
    }

    @SuppressLint("MissingPermission") // Checked in onStartCommand before starting listenLoop.
    private suspend fun listenLoop() = withContext(Dispatchers.IO) {
        val modelDir = File(filesDir, VOSK_MODEL_DIR)
        val engine = VoskGrammarEngine.tryCreate(modelDir, WAKE_GRAMMAR_JSON)
        wakeEngine = engine

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        var recorder: AudioRecord? = null
        val buffer = ByteArray(FRAME_BYTES)
        val speechBuf = ByteArrayOutputStream()
        var vadHangover = 0
        var inSpeech = false
        var awaitingCommand = false
        var commandDeadlineMs = 0L

        fun releaseRecorder() {
            recorder?.let { rec ->
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            recorder = null
        }

        fun ensureRecorder(): AudioRecord? {
            recorder?.let { return it }
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(FRAME_BYTES * 4, minBuf),
                )
            }.getOrNull() ?: return null
            runCatching { rec.startRecording() }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { rec.release() }
                return null
            }
            recorder = rec
            return rec
        }

        try {
            while (isActive) {
                if (manualMicActive || ReadAloud.speaking.value) {
                    releaseRecorder()
                    speechBuf.reset()
                    inSpeech = false
                    vadHangover = 0
                    delay(120)
                    continue
                }
                val rec = ensureRecorder()
                if (rec == null) {
                    delay(500)
                    continue
                }
                val read = rec.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (read <= 0) {
                    delay(20)
                    continue
                }
                val rms = computeRms(buffer, read)
                val isVoice = rms >= VAD_RMS_THRESHOLD

                if (isVoice) {
                    vadHangover = VAD_HANGOVER_FRAMES
                    inSpeech = true
                } else if (vadHangover > 0) {
                    vadHangover--
                }

                // 1. Offline Vosk small-grammar path when available on device.
                if (engine != null && (inSpeech || vadHangover > 0)) {
                    val resultText = engine.acceptPcm(buffer, read)
                    if (!resultText.isNullOrBlank()) {
                        val parsed = parseWakeUtterance(resultText)
                        if (parsed != null) {
                            if (parsed.command.isNotEmpty()) {
                                com.phoneuse.overlay.FloatingVoiceButton.setListening(true)
                                try {
                                    handleCommand(parsed.command)
                                } finally {
                                    com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                                }
                            } else {
                                speak("Yes?")
                                awaitingCommand = true
                                commandDeadlineMs = System.currentTimeMillis() + COMMAND_WINDOW_MS
                                com.phoneuse.overlay.FloatingVoiceButton.setListening(true)
                            }
                            speechBuf.reset()
                            inSpeech = false
                            vadHangover = 0
                            continue
                        } else if (awaitingCommand && System.currentTimeMillis() <= commandDeadlineMs) {
                            awaitingCommand = false
                            try {
                                handleCommand(resultText)
                            } finally {
                                com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                            }
                            speechBuf.reset()
                            inSpeech = false
                            vadHangover = 0
                            continue
                        }
                    }
                }

                // 2. VAD-gated PCM capture for wake/command fallback (when Vosk model is absent).
                if (inSpeech || vadHangover > 0) {
                    speechBuf.write(buffer, 0, read)
                    if (speechBuf.size() >= MAX_UTTERANCE_BYTES) {
                        val pcm = speechBuf.toByteArray()
                        speechBuf.reset()
                        inSpeech = false
                        vadHangover = 0
                        if (engine == null) {
                            handleAudioUtterance(pcm, awaitingCommand)
                            awaitingCommand = false
                            com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                        }
                    }
                } else if (inSpeech || speechBuf.size() > 0) {
                    val pcm = speechBuf.toByteArray()
                    speechBuf.reset()
                    inSpeech = false
                    if (engine == null && pcm.size >= MIN_UTTERANCE_BYTES) {
                        val triggered = handleAudioUtterance(pcm, awaitingCommand)
                        awaitingCommand = triggered.awaitingNextCommand
                        if (awaitingCommand) {
                            commandDeadlineMs = System.currentTimeMillis() + COMMAND_WINDOW_MS
                            com.phoneuse.overlay.FloatingVoiceButton.setListening(true)
                        } else {
                            com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                        }
                    }
                }
                if (awaitingCommand && System.currentTimeMillis() > commandDeadlineMs) {
                    awaitingCommand = false
                    com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                }
            }
        } finally {
            com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
            releaseRecorder()
            releaseWakeEngine()
        }
    }

    private data class UtteranceOutcome(val awaitingNextCommand: Boolean)

    private suspend fun handleAudioUtterance(pcm: ByteArray, awaitingCommand: Boolean): UtteranceOutcome {
        val wav = GeminiAudioTranscriber.buildWav(pcm, SAMPLE_RATE)
        val groqKey = runCatching { AppGraph.settings.groqWhisperKeyIfActive() }.getOrNull()
        val transcript = if (!groqKey.isNullOrBlank()) {
            runCatching { GroqWhisperTranscriber.transcribe(AppGraph.http, groqKey, wav) }.getOrNull()
        } else {
            val keys = runCatching { AppGraph.settings.geminiKeys() }.getOrDefault(emptyList())
            if (keys.isEmpty()) return UtteranceOutcome(false)
            runCatching {
                GeminiAudioTranscriber.transcribe(AppGraph.http, keys, wav, GeminiAudioTranscriber.DEFAULT_MODEL)
            }.getOrNull()
        }?.trim().orEmpty()
        if (transcript.isEmpty()) return UtteranceOutcome(awaitingCommand)

        val wake = parseWakeUtterance(transcript)
        if (wake != null) {
            return if (wake.command.isNotEmpty()) {
                com.phoneuse.overlay.FloatingVoiceButton.setListening(true)
                try {
                    handleCommand(wake.command)
                } finally {
                    com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
                }
                UtteranceOutcome(false)
            } else {
                speak("Yes?")
                UtteranceOutcome(true)
            }
        }
        if (awaitingCommand) {
            try {
                handleCommand(transcript)
            } finally {
                com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
            }
        }
        return UtteranceOutcome(false)
    }

    private suspend fun handleCommand(commandText: String) {
        val clean = commandText.trim()
        if (clean.isEmpty()) return
        Log.i(TAG, "Handling command (len=${clean.length})")

        // 0. If a task is currently running, allow voice stop or mid-task steering!
        if (AppGraph.runner.running.value) {
            if (STOP_COMMAND_REGEX.matches(clean.replace(Regex("[.!?]+$"), "").trim())) {
                AppGraph.runner.stop()
                speak(tr("Stopped.", "중단했어요."))
                return
            }
            if (AppGraph.runner.steer(clean)) {
                speak(tr("Got it.", "알겠어요."))
                return
            }
            // Task is finishing right now: wait briefly for the slot to clear so between-task speech still runs.
            var waited = 0L
            while (AppGraph.runner.running.value && waited < 1_500L) {
                delay(100)
                waited += 100
            }
        }

        // 1. Always try Lane 1 (ResearchSkill + LocalCommandRouter) first!
        val controller = PhoneUseAccessibilityService.instance?.controller
        if (com.phoneuse.research.ResearchSkill.matches(clean)) {
            val result = com.phoneuse.research.ResearchSkill.execute(
                rawCommand = clean,
                notesStore = AppGraph.notes,
                http = AppGraph.http,
                settings = AppGraph.settings,
                pageTextProvider = {
                    val snap = runCatching { controller?.snapshot() }.getOrNull()
                    if (snap != null) com.phoneuse.screen.TreeCompressor.extractReadablePageText(snap) else ""
                },
            )
            if (!speakEnglish(result.spokenText)) {
                ReadAloud.speak(applicationContext, result.spokenText)
            }
            return
        }
        val apps = if (controller != null) runCatching { controller.installedApps() }.getOrDefault(emptyList()) else emptyList()
        val route = LocalCommandRouter.tryRoute(clean, apps)
        if (route != null && controller != null) {
            val ok = executeLocalRoute(controller, route)
            if (ok) {
                speak(route.summary)
                return
            }
        }

        // 2. Fallback to AgentRunner / Gemini.
        withContext(Dispatchers.Main.immediate) {
            AppGraph.runner.send(
                conversationId = null,
                text = clean,
                source = Source.ASSIST,
            )
        }
    }

    private suspend fun executeLocalRoute(
        controller: com.phoneuse.agent.DeviceController,
        route: LocalCommandRouter.LocalRoute,
    ): Boolean {
        return when (val action = route.action) {
            is LocalCommandRouter.LocalAction.OpenApp -> controller.launchApp(action.packageName, fresh = false)
            is LocalCommandRouter.LocalAction.OpenUri -> {
                val uriOk = controller.openUri(action.uri, action.packageName)
                if (!uriOk && action.packageName != null) controller.launchApp(action.packageName, fresh = false) else uriOk
            }
            is LocalCommandRouter.LocalAction.SearchInApp -> {
                com.phoneuse.agent.FastAppSearch.searchInApp(controller, action.packageName, action.query)
            }
            is LocalCommandRouter.LocalAction.PlayInApp -> {
                controller.playMediaInApp(action.packageName, action.query, action.fallbackUri)
            }
            else -> {
                val executor = ToolExecutor(controller, DENY_GATE, appContext = this)
                executor.tryLocalRoute(
                    when (action) {
                        is LocalCommandRouter.LocalAction.Flashlight -> if (action.on) "turn on flashlight" else "turn off flashlight"
                        is LocalCommandRouter.LocalAction.Volume -> if (action.level != null) "set volume to ${action.level}%" else "volume ${action.action}"
                        is LocalCommandRouter.LocalAction.Media -> action.command
                        is LocalCommandRouter.LocalAction.Alarm -> "set alarm for %02d:%02d".format(action.hour, action.minute)
                        is LocalCommandRouter.LocalAction.Timer -> "set timer for ${action.seconds} seconds"
                        else -> ""
                    },
                ) != null
            }
        }
    }

    private val DENY_GATE = object : UserGate {
        override suspend fun confirm(category: RiskCategory, summary: String) = false
        override suspend fun ask(question: String, options: List<String>) = ""
        override suspend fun handToUser(reason: String) = Unit
    }

    private fun notification(): Notification {
        val channel = "igris_voice"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Igris Voice", NotificationManager.IMPORTANCE_LOW),
        )
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, IgrisVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("Igris")
            .setContentText(tr("Listening for \"Igris\"", "\"Igris\" 호출 대기 중"))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, tr("Stop", "종료"), stop).build())
            .build()
    }

    override fun onDestroy() {
        screenOffJob?.cancel()
        stopListening()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        ttsReady = false
        pendingSpeech = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        if (activeInstance === this) activeInstance = null
        scope.cancel()
        super.onDestroy()
    }

    /** Optional offline Vosk grammar recognizer interface (loaded via reflection only when present on device). */
    internal interface WakeGrammarEngine {
        fun acceptPcm(pcm: ByteArray, length: Int): String?
        fun close()
    }

    private class VoskGrammarEngine(
        private val model: Any,
        private val recognizer: Any,
        private val acceptMethod: java.lang.reflect.Method,
        private val resultMethod: java.lang.reflect.Method,
        private val closeRecognizer: java.lang.reflect.Method,
        private val closeModel: java.lang.reflect.Method,
    ) : WakeGrammarEngine {
        override fun acceptPcm(pcm: ByteArray, length: Int): String? {
            val chunk = if (length == pcm.size) pcm else pcm.copyOf(length)
            val ended = runCatching { acceptMethod.invoke(recognizer, chunk, chunk.size) as? Boolean }.getOrDefault(false)
            if (ended != true) return null
            val rawJson = runCatching { resultMethod.invoke(recognizer) as? String }.getOrNull() ?: return null
            return runCatching {
                (json.parseToJsonElement(rawJson) as? JsonObject)
                    ?.get("text")
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
            }.getOrNull()?.takeIf { it.isNotBlank() }
        }

        override fun close() {
            runCatching { closeRecognizer.invoke(recognizer) }
            runCatching { closeModel.invoke(model) }
        }

        companion object {
            private val json = Json { ignoreUnknownKeys = true }

            fun tryCreate(modelDir: File, grammarJson: String): WakeGrammarEngine? {
                if (!modelDir.isDirectory) return null
                return runCatching {
                    val modelClass = Class.forName("org.vosk.Model")
                    val recClass = Class.forName("org.vosk.Recognizer")
                    val model = modelClass.getConstructor(String::class.java).newInstance(modelDir.absolutePath)
                    val rec = recClass.getConstructor(modelClass, Float::class.javaPrimitiveType, String::class.java)
                        .newInstance(model, SAMPLE_RATE.toFloat(), grammarJson)
                    VoskGrammarEngine(
                        model = model,
                        recognizer = rec,
                        acceptMethod = recClass.getMethod("acceptWaveForm", ByteArray::class.java, Int::class.javaPrimitiveType),
                        resultMethod = recClass.getMethod("getResult"),
                        closeRecognizer = recClass.getMethod("close"),
                        closeModel = modelClass.getMethod("close"),
                    )
                }.getOrNull()
            }
        }
    }

    data class WakeMatch(val wakePhrase: String, val command: String)

    companion object {
        private const val TAG = "IgrisVoiceService"
        private const val TTS_TAG = "IgrisTTS"
        const val NO_TTS_ENGINE_MSG = "No TTS engine found — install RHVoice or eSpeak NG"
        private const val UTTERANCE_PREFIX = "igris-tts"
        private const val NOTIFICATION_ID = 0x5019
        const val ACTION_STOP = "com.phoneuse.voice.IGRIS_STOP"
        const val VOSK_MODEL_DIR = "vosk-model-small-en-us"

        const val SAMPLE_RATE = 16_000
        /** 100 ms of 16 kHz mono 16-bit PCM = 3200 bytes. */
        const val FRAME_BYTES = 3_200
        const val MIN_UTTERANCE_BYTES = SAMPLE_RATE // 0.5 s
        const val MAX_UTTERANCE_BYTES = SAMPLE_RATE * 2 * 8 // 8 s max
        const val VAD_RMS_THRESHOLD = 450.0
        const val VAD_HANGOVER_FRAMES = 5
        const val COMMAND_WINDOW_MS = 6_000L
        const val SCREEN_OFF_STOP_MS = 30_000L
        const val MAX_SPOKEN_CHARS = 120

        val WAKE_PHRASES = listOf("hey igris", "ok igris", "igris")
        val CORE_LOCAL_PHRASES = listOf(
            "open youtube", "open settings", "open camera",
            "turn on flashlight", "turn off flashlight",
            "volume up", "volume down", "mute",
            "pause", "play", "next", "previous",
        )
        val WAKE_GRAMMAR_JSON: String =
            (WAKE_PHRASES + CORE_LOCAL_PHRASES).joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

        private val WAKE_REGEX = Regex(
            """^(?:hey|ok|okay|hi)?\s*(?:igris|igress|egress|egris|igres)[\s,:.!?-]*(.*)$""",
            RegexOption.IGNORE_CASE,
        )
        private val STOP_COMMAND_REGEX = Regex(
            """^(?:stop|cancel|abort|never\s*mind|멈춰|중단|그만|취소)$""",
            RegexOption.IGNORE_CASE,
        )

        @Volatile
        private var activeInstance: IgrisVoiceService? = null

        @Volatile
        private var manualMicActive: Boolean = false

        val isRunning: Boolean get() = activeInstance != null

        fun setManualMicActive(active: Boolean) {
            manualMicActive = active
        }

        /** Starts [IgrisVoiceService] idempotently if microphone permission is granted. */
        fun ensureRunning(context: Context) {
            if (isRunning) return
            val micGranted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (!micGranted) return
            runCatching { start(context.applicationContext) }
        }

        /** Reuses the single [TextToSpeech] instance when [IgrisVoiceService] is active; returns false otherwise. */
        fun speakReply(text: String): Boolean {
            val svc = activeInstance ?: return false
            if (!svc.isTtsReady) {
                svc.playConfirmationBeep()
                svc.showNoTtsEngineMessage()
                return false
            }
            return svc.speakAnswer(text)
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, IgrisVoiceService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, IgrisVoiceService::class.java).setAction(ACTION_STOP))
        }

        /** Matches `"igris"`, `"hey igris"`, or `"ok igris"` and returns any inline command text after it. */
        internal fun parseWakeUtterance(raw: String): WakeMatch? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val m = WAKE_REGEX.matchEntire(trimmed) ?: return null
            val cmd = m.groupValues[1].trim()
            val wake = trimmed.removeSuffix(cmd).trim().trimEnd(',', ':', '.', '!', '?', '-').lowercase()
            return WakeMatch(wakePhrase = wake.ifEmpty { "igris" }, command = cmd)
        }

        /** Produces a short, instant 1-sentence confirmation safe for low-end TTS (<= 120 chars). */
        internal fun shortConfirmation(raw: String): String {
            val plain = ReadAloud.plain(raw).replace(Regex("\\s+"), " ").trim()
            if (plain.isEmpty()) return "Done"
            val firstSentence = Regex("""^(.+?[.!?])(?:\s|$)""").find(plain)?.groupValues?.get(1) ?: plain
            return if (firstSentence.length <= MAX_SPOKEN_CHARS) {
                firstSentence
            } else {
                firstSentence.take(MAX_SPOKEN_CHARS - 1).trimEnd() + "…"
            }
        }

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
