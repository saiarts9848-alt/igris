package com.phoneuse.assist

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.phoneuse.app.AppGraph
import com.phoneuse.app.FontSize
import com.phoneuse.app.ThemeMode
import com.phoneuse.app.dictationWaitNow
import com.phoneuse.ui.theme.PhoneUseTheme
import com.phoneuse.ui.theme.isDark
import com.phoneuse.ui.voice.VoiceBar
import com.phoneuse.ui.voice.VoiceSheet
import com.phoneuse.ui.voice.rememberGroqVoiceInput
import com.phoneuse.ui.voice.rememberVoiceInput
import com.phoneuse.voice.GeminiAudioTranscriber
import com.phoneuse.voice.VoiceEngine
import com.phoneuse.voice.VoiceError
import com.phoneuse.voice.VoicePhase
import com.phoneuse.voice.VoiceRecognizer
import com.phoneuse.voice.VoiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.phoneuse.i18n.tr
import com.phoneuse.ui.theme.pu

/**
 * Voice input for windows that cannot host it themselves: the assistant sheet's 🎤 (the sheet hides and starts
 * this) and the overlay dock's 🎤. Shows a compact in-app listening sheet (the same waveform as the chat
 * composer). The assistant sends recognized text to its conversation. A dock session returns it to [VoiceBridge].
 */
class AssistVoiceActivity : ComponentActivity() {
    /** Set once the session has an outcome, so it is delivered once. */
    private var done = false
    private var partial: String? = null
    private var externalUi = false
    private var activeVoiceCancel: (() -> Unit)? = null
    private val bridgeId: Int? get() = intent.getIntExtra(EXTRA_BRIDGE_SESSION, -1).takeIf { it >= 0 }
    private val conversation: Long? get() = intent.getLongExtra(EXTRA_CONVERSATION, -1L).takeIf { it >= 0 }

    private sealed interface GroqResolution {
        data class Active(val key: String) : GroqResolution
        data object Inactive : GroqResolution
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        com.phoneuse.voice.IgrisVoiceService.setManualMicActive(true)
        com.phoneuse.overlay.FloatingVoiceButton.setListening(true)
        partial = savedInstanceState?.getString(STATE_PARTIAL)
        externalUi = savedInstanceState?.getBoolean(STATE_EXTERNAL) == true
        val id = bridgeId
        if (id != null && VoiceBridge.activeSession.value != id) {
            finish()
            return
        }
        // An in-process recognizer cannot resume across recreation. Recover its last words once.
        if (id != null && !externalUi && !partial.isNullOrBlank()) {
            interrupt()
            finish()
            return
        }
        val autoStart = if (id == null) savedInstanceState == null else !externalUi
        setContent {
            val mode by AppGraph.themeMode.collectAsState()
            val fontSize by AppGraph.fontSize.collectAsState()
            PhoneUseTheme(isDark(mode ?: ThemeMode.SYSTEM), (fontSize ?: FontSize.DEFAULT).scale) {
                // Resolve Groq Whisper before VoiceSheet(autoStart = true) mounts so LaunchedEffect(Unit) never races.
                val groq by produceState<GroqResolution?>(null) {
                    val key = try {
                        AppGraph.settings.groqWhisperKeyIfActive()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    value = if (key != null) GroqResolution.Active(key) else GroqResolution.Inactive
                }
                val resolved = groq ?: return@PhoneUseTheme
                when (resolved) {
                    is GroqResolution.Active -> {
                        val voice = rememberGroqVoiceInput(
                            groqKey = resolved.key,
                            onText = ::onText,
                            onEnd = { interrupt(); finish() },
                            onExternalUi = { visible ->
                                externalUi = visible
                                if (id != null) VoiceBridge.setExternalUi(id, visible)
                            },
                            onAudioActivity = { if (id != null) VoiceBridge.heardAudio(id) },
                            canStart = { !done && (id == null || VoiceBridge.activeSession.value == id) },
                        )
                        DisposableEffect(voice) {
                            activeVoiceCancel = { voice.cancel() }
                            onDispose { activeVoiceCancel = null }
                        }
                        val dismiss = {
                            onText(null)
                            voice.cancel()
                        }
                        BackHandler(onBack = dismiss)
                        if (id != null) {
                            val active by VoiceBridge.activeSession.collectAsState()
                            LaunchedEffect(active) {
                                if (active != id) finish()
                            }
                        }
                        VoiceSheet(voice, autoStart = autoStart, onDismiss = dismiss)
                    }
                    GroqResolution.Inactive -> {
                        val useGeminiAudio = remember(id) {
                            id == null && VoiceRecognizer.detectEngine(this@AssistVoiceActivity) == VoiceEngine.Dialog
                        }
                        if (useGeminiAudio) {
                            GeminiAudioVoiceOverlay(
                                onText = ::onText,
                                onCancel = { onText(null) },
                            )
                            return@PhoneUseTheme
                        }
                        val voice = rememberVoiceInput(
                            onText = ::onText,
                            onEnd = { interrupt(); finish() },
                            onPartial = ::checkpoint,
                            onInterrupted = { heard ->
                                checkpoint(heard)
                                if (!isChangingConfigurations && !done && id != null) {
                                    interrupt()
                                    finish()
                                }
                            },
                            onExternalUi = { visible ->
                                externalUi = visible
                                if (id != null) VoiceBridge.setExternalUi(id, visible)
                            },
                            onAudioActivity = { if (id != null) VoiceBridge.heardAudio(id) },
                            canStart = { !done && (id == null || VoiceBridge.activeSession.value == id) },
                            // The assistant's request is sent as soon as it is heard. A dock dictation goes to a draft.
                            sendsWithoutTap = id == null,
                        )
                        DisposableEffect(voice) {
                            activeVoiceCancel = { voice.cancel() }
                            onDispose { activeVoiceCancel = null }
                        }
                        val dismiss = {
                            // Explicit cancellation discards even a partial the recognizer already delivered.
                            onText(null)
                            voice.cancel()
                        }
                        BackHandler(onBack = dismiss)
                        if (id != null) {
                            val active by VoiceBridge.activeSession.collectAsState()
                            LaunchedEffect(active) {
                                if (active != id) finish()
                            }
                        }
                        // An outstanding permission or system recognition result is delivered to the recreated launcher.
                        VoiceSheet(voice, autoStart = autoStart, onDismiss = dismiss)
                    }
                }
            }
        }
    }

    private fun onText(text: String?) {
        if (done) return
        done = true
        activeVoiceCancel = null
        val id = bridgeId
        finish()
        if (id != null) {
            VoiceBridge.deliver(id, text)
        } else if (!text.isNullOrBlank()) {
            val result = AssistSession.sender.submit(text, conversation) {}
            // No sheet to keep open here: say why and keep the words visible.
            if (result is SubmitResult.Blocked) {
                Toast.makeText(applicationContext, "${result.reason}: $text", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun checkpoint(text: String) {
        val id = bridgeId ?: return
        if (done || text.isBlank()) return
        partial = text
        VoiceBridge.update(id, text)
    }

    private fun interrupt() {
        if (done) return
        done = true
        bridgeId?.let(VoiceBridge::interrupt)
    }

    /** Home pressed while listening: the microphone must not stay open behind the launcher. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!externalUi) {
            interrupt()
            activeVoiceCancel?.invoke()
            finish()
        }
    }

    /** The screen turned off, or another app came in front: the microphone must not stay open there either. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !externalUi) {
            interrupt()
            activeVoiceCancel?.invoke()
            finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PARTIAL, partial)
        outState.putBoolean(STATE_EXTERNAL, externalUi)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            com.phoneuse.overlay.FloatingVoiceButton.setListening(false)
            com.phoneuse.voice.IgrisVoiceService.setManualMicActive(false)
            com.phoneuse.voice.IgrisVoiceService.ensureRunning(applicationContext)
            interrupt()
            activeVoiceCancel?.invoke()
        }
        super.onDestroy()
    }

    @androidx.compose.runtime.Composable
    private fun GeminiAudioVoiceOverlay(onText: (String?) -> Unit, onCancel: () -> Unit) {
        val scope = rememberCoroutineScope()
        val stopSignal = remember { AtomicBoolean(false) }
        var state by remember { mutableStateOf(VoiceState(phase = VoicePhase.STARTING)) }
        var startTick by remember { mutableStateOf(0) }

        DisposableEffect(stopSignal) {
            activeVoiceCancel = { stopSignal.set(true) }
            onDispose {
                stopSignal.set(true)
                activeVoiceCancel = null
            }
        }

        fun runRecording() {
            stopSignal.set(false)
            scope.launch {
                val keys = runCatching { AppGraph.settings.geminiKeys() }.getOrDefault(emptyList())
                if (keys.isEmpty()) {
                    state = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.UNAVAILABLE)
                    Toast.makeText(
                        applicationContext,
                        tr("Add a Gemini API key in Settings for voice input.", "음성 입력을 쓰려면 설정에서 Gemini API 키를 넣어 주세요."),
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                state = VoiceState(phase = VoicePhase.LISTENING, partial = tr("Listening…", "듣는 중…"))
                val wait = runCatching { AppGraph.dictationWaitNow() }.getOrDefault(6)
                val wav = GeminiAudioTranscriber.recordWav(stopSignal, waitSeconds = wait) { level ->
                    state = state.copy(level = level)
                }
                if (done) return@launch
                if (wav == null) {
                    state = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.NO_MATCH)
                    return@launch
                }
                state = VoiceState(phase = VoicePhase.PROCESSING, partial = tr("Transcribing…", "변환 중…"))
                val text = GeminiAudioTranscriber.transcribe(AppGraph.http, keys, wav)
                if (done) return@launch
                if (text.isNullOrBlank()) {
                    state = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.NO_MATCH)
                } else {
                    onText(text)
                }
            }
        }

        val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) runRecording()
            else state = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.PERMISSION)
        }

        LaunchedEffect(startTick) {
            val granted = ContextCompat.checkSelfPermission(this@AssistVoiceActivity, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) runRecording()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        }

        val dismiss = {
            stopSignal.set(true)
            onCancel()
        }
        BackHandler(onBack = dismiss)
        Box(
            Modifier
                .fillMaxSize()
                .background(pu.scrim)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = dismiss)
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(30.dp))
                    .background(pu.bubble)
                    .clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .padding(6.dp),
            ) {
                VoiceBar(
                    state = state,
                    onCancel = dismiss,
                    onDone = { stopSignal.set(true) },
                    onRetry = { startTick++ },
                )
            }
        }
    }

    companion object {
        const val EXTRA_CONVERSATION = "conversation"
        const val EXTRA_BRIDGE_SESSION = "bridge_session"
        private const val STATE_PARTIAL = "partial"
        private const val STATE_EXTERNAL = "external"
    }
}
