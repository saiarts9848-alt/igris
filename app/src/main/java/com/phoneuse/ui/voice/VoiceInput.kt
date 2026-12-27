package com.phoneuse.ui.voice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.HapticFeedbackConstants
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.phoneuse.app.AppGraph
import com.phoneuse.app.VoiceLanguage
import com.phoneuse.app.dictationWaitNow
import com.phoneuse.app.voiceLanguageNow
import com.phoneuse.i18n.tr
import com.phoneuse.voice.GroqWhisperTranscriber
import com.phoneuse.voice.VoiceEngine
import com.phoneuse.voice.VoiceError
import com.phoneuse.voice.VoicePhase
import com.phoneuse.voice.VoiceRecognizer
import com.phoneuse.voice.VoiceState
import com.phoneuse.voice.speechLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** How long an inline voice error stays before the input comes back. */
private const val ERROR_SHOW_MS = 2_600L
private const val AUDIO_REPORT_INTERVAL_MS = 10_000L

/** Maps Settings "음성으로 말하기" directly to Groq Whisper's ISO-639-1 language parameter (null = auto-detect). */
internal fun groqLanguageTag(setting: VoiceLanguage): String? = when (setting) {
    VoiceLanguage.KOREAN -> "ko"
    VoiceLanguage.ENGLISH -> "en"
    VoiceLanguage.SYSTEM -> null
}

/**
 * One in-app voice input: the mic button calls [toggle], the listening UI draws [state] and offers [done] and
 * [cancel]. Made by [rememberVoiceInput].
 */
@Stable
class VoiceInput internal constructor(
    stateHolder: State<VoiceState>,
    private val begin: () -> Unit,
    private val stopActive: () -> Unit,
    private val interruptActive: () -> Unit,
    private val cancelActive: () -> Unit,
    private val ended: () -> Unit,
    /** Drops a start still waiting for the dictation settings; true when there was one. */
    private val cancelPending: () -> Boolean = { false },
) {
    val state: VoiceState by stateHolder

    /** The mic: starts listening, or finishes when already listening (tap the mic again to stop). */
    fun toggle() {
        when (state.phase) {
            VoicePhase.IDLE, VoicePhase.ERROR -> if (cancelPending()) ended() else begin()
            VoicePhase.STARTING, VoicePhase.LISTENING -> stopActive()
            VoicePhase.PROCESSING -> Unit
        }
    }

    /** Done: keep what was said. */
    fun done() {
        if (cancelPending()) ended() else stopActive()
    }

    /** The input is being hidden: return anything heard to its draft. */
    fun interrupt() {
        cancelPending()
        interruptActive()
    }

    /** Cancel (X): drop what was heard and go back to the input. */
    fun cancel() {
        val wasPending = cancelPending()
        val wasActive = state.active
        cancelActive()
        if (wasActive || wasPending) ended()
    }
}

private fun launchGroqCapture(
    scope: CoroutineScope,
    groqKey: String,
    mergedState: MutableStateFlow<VoiceState>,
    groqStopSignal: Array<AtomicBoolean?>,
    groqJob: Array<Job?>,
    isActiveFlag: BooleanArray,
    canStart: () -> Boolean,
    onAudioActivity: () -> Unit,
    onText: (String) -> Unit,
) {
    val priorJob = groqJob[0]
    groqStopSignal[0]?.set(true)
    priorJob?.cancel()
    val stopSignal = AtomicBoolean(false)
    groqStopSignal[0] = stopSignal
    isActiveFlag[0] = true
    mergedState.value = VoiceState(phase = VoicePhase.STARTING)
    lateinit var launched: Job
    launched = scope.launch {
        try {
            // Ensure any previous AudioRecord session finishes stop()/release() before opening a new one.
            priorJob?.join()
            currentCoroutineContext().ensureActive()
            val (language, wait) = coroutineScope {
                val savedLanguage = async { AppGraph.voiceLanguageNow() }
                val savedWait = async { AppGraph.dictationWaitNow() }
                groqLanguageTag(savedLanguage.await()) to savedWait.await()
            }
            currentCoroutineContext().ensureActive()
            if (!canStart()) {
                if (groqJob[0] === launched) {
                    isActiveFlag[0] = false
                    mergedState.value = VoiceState()
                }
                return@launch
            }
            mergedState.value = VoiceState(phase = VoicePhase.LISTENING)
            var nextAudioReport = 0L
            val wav = GroqWhisperTranscriber.recordWav(
                stopSignal = stopSignal,
                waitSeconds = wait,
                onLevel = { level ->
                    if (isActiveFlag[0] && groqJob[0] === launched && mergedState.value.phase == VoicePhase.LISTENING) {
                        mergedState.value = mergedState.value.copy(level = level)
                        if (level >= 0.2f) {
                            val now = SystemClock.elapsedRealtime()
                            if (now >= nextAudioReport) {
                                nextAudioReport = now + AUDIO_REPORT_INTERVAL_MS
                                onAudioActivity()
                            }
                        }
                    }
                },
            )
            currentCoroutineContext().ensureActive()
            if (!canStart()) {
                if (groqJob[0] === launched) {
                    isActiveFlag[0] = false
                    mergedState.value = VoiceState()
                }
                return@launch
            }
            if (wav == null) {
                if (groqJob[0] === launched) {
                    mergedState.value = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.NO_MATCH)
                }
                return@launch
            }
            mergedState.value = VoiceState(phase = VoicePhase.PROCESSING, level = 0f)
            val text = GroqWhisperTranscriber.transcribe(AppGraph.http, groqKey, wav, languageTag = language)
            currentCoroutineContext().ensureActive()
            if (!canStart()) {
                if (groqJob[0] === launched) {
                    isActiveFlag[0] = false
                    mergedState.value = VoiceState()
                }
                return@launch
            }
            if (text.isNullOrBlank()) {
                if (groqJob[0] === launched) {
                    mergedState.value = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.NETWORK)
                }
            } else {
                if (groqJob[0] === launched) {
                    isActiveFlag[0] = false
                    mergedState.value = VoiceState()
                }
                onText(text)
            }
        } finally {
            if (groqJob[0] === launched) groqJob[0] = null
        }
    }
    groqJob[0] = launched
}

/**
 * Speech input that runs inside the app (no Google dialog): asks for the microphone when needed, ticks on
 * start and stop, clears error messages after a moment, uses Groq Whisper when configured and enabled, and
 * falls back to the system speech dialog only on a device without any usable recognizer. [onText] gets the
 * recognised text. [onPartial] receives live revisions. [onInterrupted] receives the last words when the
 * recognizer fails or its host goes away. [onEnd] reports cancellation, a dismissed dialog, or the end of
 * an error message.
 *
 * [sendsWithoutTap] is for an input whose [onText] acts on the words at once. The saved dictation wait then
 * applies only before the first word, and the recognizer's own end of speech ends the session, so the request
 * goes out as soon as it did before the wait was configurable.
 */
@Composable
fun rememberVoiceInput(
    onText: (String) -> Unit,
    onEnd: () -> Unit = {},
    onPartial: (String) -> Unit = {},
    onInterrupted: (String) -> Unit = {},
    onExternalUi: (Boolean) -> Unit = {},
    onAudioActivity: () -> Unit = {},
    canStart: () -> Boolean = { true },
    sendsWithoutTap: Boolean = false,
): VoiceInput {
    val context = LocalContext.current
    val view = LocalView.current
    val latestText by rememberUpdatedState(onText)
    val latestEnd by rememberUpdatedState(onEnd)
    val latestPartial by rememberUpdatedState(onPartial)
    val latestInterrupted by rememberUpdatedState(onInterrupted)
    val latestExternalUi by rememberUpdatedState(onExternalUi)
    val latestAudioActivity by rememberUpdatedState(onAudioActivity)
    val latestCanStart by rememberUpdatedState(canStart)
    val recognizer = remember(context) {
        VoiceRecognizer(
            context,
            onText = { latestText(it) },
            onPartial = { latestPartial(it) },
            onInterrupted = { latestInterrupted(it) },
            onAudioActivity = { latestAudioActivity() },
        )
    }
    val mergedState = remember(recognizer) { MutableStateFlow(recognizer.state.value) }
    val groqActive = remember(recognizer) { booleanArrayOf(false) }
    val groqStopSignal = remember(recognizer) { arrayOfNulls<AtomicBoolean>(1) }
    val groqJob = remember(recognizer) { arrayOfNulls<Job>(1) }
    LaunchedEffect(recognizer) {
        recognizer.state.collect { s ->
            if (!groqActive[0]) mergedState.value = s
        }
    }
    val state = mergedState.collectAsState()

    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        latestExternalUi(false)
        val text = if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        if (text != null) latestText(text) else latestEnd()
    }
    val scope = rememberCoroutineScope()
    // The start that is still reading the Groq toggle or dictation language/wait; a stop or cancel meanwhile drops it.
    val pending = remember(recognizer) { arrayOfNulls<Job>(1) }
    val cancelPending = {
        val job = pending[0]
        pending[0] = null
        job?.cancel()
        job != null
    }
    DisposableEffect(recognizer) {
        onDispose {
            pending[0]?.cancel()
            pending[0] = null
            groqStopSignal[0]?.set(true)
            groqJob[0]?.cancel()
            groqActive[0] = false
            recognizer.destroy()
        }
    }

    val startRecognizer = {
        groqActive[0] = false
        pending[0]?.cancel()
        pending[0] = scope.launch {
            // Read together: each has its own time limit, and one after the other a cold start could wait for both.
            val (language, wait) = coroutineScope {
                val savedLanguage = async { AppGraph.voiceLanguageNow() }
                val savedWait = async { AppGraph.dictationWaitNow() }
                speechLanguageTag(savedLanguage.await(), Locale.getDefault()) to savedWait.await()
            }
            val pause = if (sendsWithoutTap) VoiceRecognizer.SERVICE_PAUSE else wait
            pending[0] = null
            // A permission dialog or settings read can outlive its input or its dock session.
            if (!latestCanStart()) return@launch
            if (recognizer.engine == VoiceEngine.Dialog) {
                try {
                    latestExternalUi(true)
                    // The system dialog decides by itself when the speaker has finished, as it did before.
                    dialog.launch(dialogIntent(language))
                } catch (_: RuntimeException) {
                    latestExternalUi(false)
                    recognizer.fail(VoiceError.UNAVAILABLE)
                }
            } else {
                recognizer.start(language, wait, pause)
            }
        }
    }
    val failVoice: (VoiceError) -> Unit = { err ->
        if (groqActive[0]) {
            groqActive[0] = false
            groqJob[0]?.cancel()
            groqJob[0] = null
            mergedState.value = VoiceState(phase = VoicePhase.ERROR, error = err)
        } else {
            recognizer.fail(err)
        }
    }

    lateinit var beginFlow: () -> Unit
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        latestExternalUi(false)
        // A confirmation can hide the mic while Android is showing the permission prompt.
        if (latestCanStart()) {
            if (granted) beginFlow() else failVoice(VoiceError.PERMISSION)
        }
    }
    beginFlow = {
        pending[0]?.cancel()
        pending[0] = scope.launch {
            // Check Groq Whisper before recognizer.engine == VoiceEngine.Dialog so RECORD_AUDIO is always requested when active.
            val groqKey = try {
                AppGraph.settings.groqWhisperKeyIfActive()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            pending[0] = null
            if (!latestCanStart()) return@launch
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (groqKey != null) {
                if (granted) {
                    launchGroqCapture(
                        scope = scope,
                        groqKey = groqKey,
                        mergedState = mergedState,
                        groqStopSignal = groqStopSignal,
                        groqJob = groqJob,
                        isActiveFlag = groqActive,
                        canStart = { latestCanStart() },
                        onAudioActivity = { latestAudioActivity() },
                        onText = { latestText(it) },
                    )
                } else {
                    latestExternalUi(true)
                    try {
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (_: RuntimeException) {
                        latestExternalUi(false)
                        failVoice(VoiceError.PERMISSION)
                    }
                }
            } else {
                groqActive[0] = false
                // The system dialog records in its own app; only the in-app recognizer needs our microphone permission.
                if (granted || recognizer.engine == VoiceEngine.Dialog) {
                    startRecognizer()
                } else {
                    latestExternalUi(true)
                    try {
                        permission.launch(Manifest.permission.RECORD_AUDIO)
                    } catch (_: RuntimeException) {
                        latestExternalUi(false)
                        recognizer.fail(VoiceError.PERMISSION)
                    }
                }
            }
        }
    }

    // A tick when the mic opens and when it closes, however it closed.
    val listening = state.value.listening
    val seen = remember { booleanArrayOf(false) }
    LaunchedEffect(listening) {
        if (seen[0]) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        seen[0] = true
    }
    val error = state.value.error
    LaunchedEffect(error) {
        if (error != null) {
            delay(ERROR_SHOW_MS)
            if (groqActive[0]) {
                groqActive[0] = false
                if (mergedState.value.phase == VoicePhase.ERROR) mergedState.value = VoiceState()
            } else {
                recognizer.clearError()
                if (mergedState.value.phase == VoicePhase.ERROR) mergedState.value = VoiceState()
            }
            latestEnd()
        }
    }
    val stopAndResetGroq = {
        groqStopSignal[0]?.set(true)
        groqJob[0]?.cancel()
        groqActive[0] = false
        mergedState.value = VoiceState()
    }
    val stopActive = {
        if (groqActive[0]) {
            if (mergedState.value.phase == VoicePhase.STARTING) {
                stopAndResetGroq()
            } else {
                groqStopSignal[0]?.set(true)
                if (mergedState.value.listening) {
                    mergedState.value = mergedState.value.copy(phase = VoicePhase.PROCESSING, level = 0f)
                }
            }
        } else {
            recognizer.stop()
        }
    }
    val interruptActive = {
        if (groqActive[0]) stopAndResetGroq() else recognizer.interrupt()
    }
    val cancelActive = {
        if (groqActive[0]) stopAndResetGroq() else recognizer.cancel()
    }
    return remember(recognizer) {
        VoiceInput(
            stateHolder = state,
            begin = { beginFlow() },
            stopActive = stopActive,
            interruptActive = interruptActive,
            cancelActive = cancelActive,
            ended = { latestEnd() },
            cancelPending = cancelPending,
        )
    }
}

/**
 * Dedicated Groq Whisper [VoiceInput] used when [AssistVoiceActivity] has already resolved [groqKey]
 * before launching [VoiceSheet].
 */
@Composable
internal fun rememberGroqVoiceInput(
    groqKey: String,
    onText: (String) -> Unit,
    onEnd: () -> Unit = {},
    onExternalUi: (Boolean) -> Unit = {},
    onAudioActivity: () -> Unit = {},
    canStart: () -> Boolean = { true },
): VoiceInput {
    val context = LocalContext.current
    val view = LocalView.current
    val latestText by rememberUpdatedState(onText)
    val latestEnd by rememberUpdatedState(onEnd)
    val latestExternalUi by rememberUpdatedState(onExternalUi)
    val latestAudioActivity by rememberUpdatedState(onAudioActivity)
    val latestCanStart by rememberUpdatedState(canStart)
    val latestKey by rememberUpdatedState(groqKey)

    val scope = rememberCoroutineScope()
    val mergedState = remember { MutableStateFlow(VoiceState()) }
    val groqActive = remember { booleanArrayOf(false) }
    val groqStopSignal = remember { arrayOfNulls<AtomicBoolean>(1) }
    val groqJob = remember { arrayOfNulls<Job>(1) }
    val state = mergedState.collectAsState()

    val stopAndReset = {
        groqStopSignal[0]?.set(true)
        groqJob[0]?.cancel()
        groqActive[0] = false
        mergedState.value = VoiceState()
    }

    DisposableEffect(Unit) {
        onDispose { stopAndReset() }
    }

    val startCapture = {
        launchGroqCapture(
            scope = scope,
            groqKey = latestKey,
            mergedState = mergedState,
            groqStopSignal = groqStopSignal,
            groqJob = groqJob,
            isActiveFlag = groqActive,
            canStart = { latestCanStart() },
            onAudioActivity = { latestAudioActivity() },
            onText = { latestText(it) },
        )
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        latestExternalUi(false)
        if (latestCanStart()) {
            if (granted) {
                startCapture()
            } else {
                groqActive[0] = false
                groqJob[0]?.cancel()
                groqJob[0] = null
                mergedState.value = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.PERMISSION)
            }
        }
    }

    val begin = {
        if (latestCanStart()) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startCapture()
            } else {
                latestExternalUi(true)
                try {
                    permission.launch(Manifest.permission.RECORD_AUDIO)
                } catch (_: RuntimeException) {
                    latestExternalUi(false)
                    mergedState.value = VoiceState(phase = VoicePhase.ERROR, error = VoiceError.PERMISSION)
                }
            }
        }
    }

    val listening = state.value.listening
    val seen = remember { booleanArrayOf(false) }
    LaunchedEffect(listening) {
        if (seen[0]) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        seen[0] = true
    }
    val error = state.value.error
    LaunchedEffect(error) {
        if (error != null) {
            delay(ERROR_SHOW_MS)
            groqActive[0] = false
            if (mergedState.value.phase == VoicePhase.ERROR) mergedState.value = VoiceState()
            latestEnd()
        }
    }

    val stopActive = {
        if (mergedState.value.phase == VoicePhase.STARTING) {
            stopAndReset()
        } else {
            groqStopSignal[0]?.set(true)
            if (mergedState.value.listening) {
                mergedState.value = mergedState.value.copy(phase = VoicePhase.PROCESSING, level = 0f)
            }
        }
    }

    return remember {
        VoiceInput(
            stateHolder = state,
            begin = begin,
            stopActive = stopActive,
            interruptActive = stopAndReset,
            cancelActive = stopAndReset,
            ended = { latestEnd() },
        )
    }
}

/**
 * Chat dictation commits one segment on completion or when the input goes offscreen.
 * When [autoSend] is true, completed speech goes straight to [onSpeechComplete] and ends at the
 * recognizer's own end-of-speech pause so hands-free prompts send without tapping Send.
 */
@Composable
fun rememberDraftVoiceInput(
    onAppendSpeech: (String) -> Unit,
    enabled: Boolean = true,
    autoSend: Boolean = false,
    onSpeechComplete: (String) -> Unit = onAppendSpeech,
): VoiceInput {
    val voice = rememberVoiceInput(
        onText = if (autoSend) onSpeechComplete else onAppendSpeech,
        onInterrupted = onAppendSpeech,
        canStart = { enabled },
        sendsWithoutTap = autoSend,
    )
    // Preserve recognised words before the activity saves its draft, including on rotation.
    InterruptOnPause(voice)
    return voice
}

/**
 * Closes [voice] when its activity is paused (Home, the screen turning off, a rotation), so the mic is not left
 * open on a screen nobody is looking at. Words already heard go to the input's `onInterrupted`.
 */
@Composable
fun InterruptOnPause(voice: VoiceInput) {
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle
    DisposableEffect(voice, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) voice.interrupt()
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
}

private fun dialogIntent(language: String): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
    .putExtra(RecognizerIntent.EXTRA_PROMPT, tr("Speak now", "말해 주세요"))
