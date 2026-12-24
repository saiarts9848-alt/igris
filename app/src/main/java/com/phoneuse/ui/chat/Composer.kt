package com.phoneuse.ui.chat

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.i18n.tr
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuSans
import com.phoneuse.ui.theme.SendCircle
import com.phoneuse.ui.theme.StopCircle
import com.phoneuse.ui.theme.floating
import com.phoneuse.ui.theme.pu
import com.phoneuse.ui.voice.VoiceBar
import com.phoneuse.voice.VoiceState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import com.phoneuse.ui.voice.rememberDraftVoiceInput

/**
 * The floating input: + (× while the attach sheet is open), multi-line text, and one filled round button that is the
 * mic while the input is empty, send once there is something to send, and stop while the agent runs. Typing while it
 * runs steers it (the arrow beside stop sends the text). [hasAttachments] lets a message without text be sent.
 * 🎤 listens in place. The pill turns into [VoiceBar] (waveform, live words, × and ✓) and returns the
 * recognised segment to the editable draft.
 */
@Composable
fun Composer(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onAppendSpeech: (String) -> Unit,
    placeholder: String,
    running: Boolean,
    showMic: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    focusRequester: FocusRequester,
    modifier: Modifier = Modifier,
    attachOpen: Boolean = false,
    onAttach: (() -> Unit)? = null,
    hasAttachments: Boolean = false,
    onHearing: (VoiceState?) -> Unit = {},
    onSkydive: (() -> Unit)? = null,
    voiceAutoSend: Boolean = false,
    onVoiceSend: (String) -> Unit = onAppendSpeech,
) {
    val c = pu
    // One draft for the one conversation: dictation keeps going when the hidden topic underneath changes.
    val voice = rememberDraftVoiceInput(onAppendSpeech, enabled = showMic, autoSend = voiceAutoSend, onSpeechComplete = onVoiceSend)
    val listening = voice.state.active
    // The agent on the screen listens along.
    val hearing by rememberUpdatedState(onHearing)
    SideEffect { hearing(voice.state.takeIf { it.active }) }
    DisposableEffect(Unit) { onDispose { hearing(null) } }
    // A confirmation hides the mic. Keep the words that were already visible.
    LaunchedEffect(voice, showMic) { if (!showMic) voice.interrupt() }
    val hasText = value.text.isNotBlank()
    val shape = RoundedCornerShape(30.dp)
    Box(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.bubble)
            .padding(6.dp),
    ) {
        AnimatedContent(
            targetState = listening,
            transitionSpec = {
                (fadeIn(tween(220)) + scaleIn(tween(220), initialScale = 0.96f)) togetherWith fadeOut(tween(150))
            },
            label = "composerVoice",
        ) { active ->
            if (active) {
                VoiceBar(voice.state, onCancel = voice::cancel, onDone = voice::done, onRetry = voice::toggle)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    if (onAttach != null) AttachButton(attachOpen, onAttach)
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .padding(start = if (onAttach != null) 2.dp else 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (value.text.isEmpty()) {
                            Text(placeholder, fontSize = 17.sp, lineHeight = 24.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        BasicTextField(
                            value = value,
                            onValueChange = onValueChange,
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .semantics { contentDescription = placeholder },
                            textStyle = TextStyle(fontFamily = PuSans, fontSize = 17.sp, lineHeight = 24.sp, color = c.text),
                            cursorBrush = SolidColor(c.accent),
                            maxLines = 6,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        )
                    }
                    val canSend = hasText || hasAttachments
                    // One filled button at the end: the mic while there is nothing to send, then send; stop during a run.
                    if (showMic && (running || hasText || hasAttachments)) IconBtn(PuIcons.Mic, tr("Voice input", "음성 입력"), onClick = voice::toggle, tint = c.textSub)
                    if (running && hasText) IconBtn(PuIcons.Send, tr("Send instruction", "지시 보내기"), onSend, tint = c.accentText)
                    when {
                        running -> StopCircle(onStop)
                        // Empty: the mic, then Skydive, which looks at whatever app is open.
                        showMic && !canSend && onSkydive != null -> {
                            IconBtn(PuIcons.Mic, tr("Voice input", "음성 입력"), onClick = voice::toggle, tint = c.text)
                            SkydivePill(onSkydive)
                        }
                        showMic && !canSend -> MicCircle(voice::toggle)
                        else -> SendCircle(onSend, enabled = canSend)
                    }
                }
            }
        }
    }
}

/** The dark Gemini Live pill at the end of an empty composer. */
@Composable
private fun SkydivePill(onClick: () -> Unit) {
    val c = pu
    Row(
        Modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(c.primary)
            .clickable(role = Role.Button, onClickLabel = tr("Open Gemini Live", "Gemini Live 열기"), onClick = onClick)
            .padding(start = 12.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(PuIcons.Mic, null, tint = c.onPrimary, modifier = Modifier.size(19.dp))
        Text("Live", fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold, color = c.onPrimary)
    }
}

/** The filled mic at the end of an empty composer. */
@Composable
fun MicCircle(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = tr("Voice input", "음성 입력") },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(42.dp).clip(CircleShape).background(pu.primary), contentAlignment = Alignment.Center) {
            Icon(PuIcons.Mic, null, tint = pu.onPrimary, modifier = Modifier.size(21.dp))
        }
    }
}

/** + (screen, photo, file), which turns into × while the sheet is open. */
@Composable
private fun AttachButton(open: Boolean, onClick: () -> Unit) {
    val turn by animateFloatAsState(if (open) 45f else 0f, spring(dampingRatio = 0.6f, stiffness = 500f), label = "attach")
    IconBtn(
        PuIcons.Plus,
        if (open) tr("Close attachments", "첨부 닫기") else tr("Attach screen, photo or file", "화면, 사진, 파일 첨부"),
        onClick,
        Modifier.rotate(turn),
        iconSize = 23.dp,
    )
}
