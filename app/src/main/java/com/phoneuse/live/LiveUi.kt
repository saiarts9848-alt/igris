package com.phoneuse.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.i18n.tr
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
internal fun LiveButton() {
    var show by remember { mutableStateOf(false) }
    Text("Live", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = pu.accentText,
        modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) { show = true }.padding(10.dp))
    if (show) LiveDialog { show = false }
}

@Composable
internal fun LiveDialog(close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = AppGraph.settings
    val hasKey by remember { settings.providerKey(AuthMode.GEMINI).map { it.isNotBlank() } }.collectAsState(null)
    val liveModel by remember { settings.liveModel }.collectAsState(LiveProtocol.DEFAULT_MODEL)
    val connected by PhoneUseAccessibilityService.connected.collectAsState()
    val busy by AppGraph.runner.running.collectAsState()
    var control by remember { mutableStateOf(true) }
    var key by remember { mutableStateOf("") }
    var starting by remember { mutableStateOf(false) }
    fun start() {
        scope.launch {
            try {
                if (hasKey == false) settings.setProviderKey(AuthMode.GEMINI, key.trim())
                context.startForegroundService(Intent(context, LiveService::class.java).putExtra(LiveService.CONTROL, control))
                close()
            } catch (_: Exception) {
                starting = false
                Toast.makeText(context, tr("Live couldn't start", "Live를 시작하지 못했어요"), Toast.LENGTH_SHORT).show()
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else {
            starting = false
            Toast.makeText(context, tr("Allow microphone access for Live", "Live에 마이크 권한이 필요해요"), Toast.LENGTH_LONG).show()
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = RoundedCornerShape(24.dp), color = pu.surface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Gemini Live", fontWeight = FontWeight.SemiBold, fontSize = 21.sp)
                Text(tr("Open another app and speak. Google receives your microphone audio and full screen (up to 1 image/s), including visible notifications. API charges may apply. Stop from the floating bar.",
                    "다른 앱을 열고 말해 보세요. 마이크 소리와 알림을 포함한 전체 화면이 초당 최대 1장씩 Google에 전송돼요. API 요금이 발생할 수 있어요. 화면 위 바에서 종료하세요."),
                    color = pu.text2, fontSize = 14.sp, lineHeight = 21.sp)
                Segmented(listOf(false to tr("Guide", "화면 안내"), true to tr("Confirm steps", "승인 후 조작")), control, { if (!starting) control = it })
                Segmented(LiveProtocol.PRESETS.map { it to it }, liveModel, { chosen ->
                    if (!starting) scope.launch { settings.setLiveModel(chosen) }
                })
                Text(if (control) tr("Review each tap, swipe, text edit or Back before it runs. Handle sensitive actions yourself.",
                    "탭, 밀기, 글자 입력, 뒤로 가기를 한 번씩 확인해요. 민감한 작업은 직접 진행하세요.")
                    else tr("Gemini points to controls and talks you through each step. You do the tapping.",
                    "Gemini가 위치를 표시하고 음성으로 설명해요. 직접 눌러서 진행하세요."), color = pu.textSub, fontSize = 14.sp)
                if (hasKey == false) {
                    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true, enabled = !starting,
                        label = { Text(tr("Gemini API key", "Gemini API 키")) }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    Text(tr("Starting saves this key in Gemini settings on this phone.", "시작하면 이 기기의 Gemini 설정에 키가 저장돼요."), color = pu.textSub, fontSize = 13.sp)
                }
                when {
                    !connected -> PuButton(tr("Accessibility settings", "접근성 설정 열기"),
                        { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, Modifier.fillMaxWidth())
                    else -> {
                        if (busy) {
                            Text(tr("A task is running — Live will run alongside it.", "작업이 실행 중이에요 — Live가 함께 실행돼요."), color = pu.accentText, fontSize = 13.sp)
                        }
                        PuButton(tr("Share & start", "공유하고 시작"), {
                            starting = true
                            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
                            else permission.launch(Manifest.permission.RECORD_AUDIO)
                        }, Modifier.fillMaxWidth(), enabled = !starting &&
                            (hasKey == true || (hasKey == false && key.isNotBlank())))
                    }
                }
                PuButton(tr("Cancel", "취소"), close, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE)
            }
        }
    }
}

@Composable
internal fun LiveDock(panel: LivePanel, atTop: Boolean, stop: () -> Unit, focus: (Boolean) -> Unit, move: () -> Unit) {
    val status by panel.status.collectAsState()
    val mic by panel.mic.collectAsState()
    val editing by panel.editing.collectAsState()
    var draft by remember { mutableStateOf("") }
    fun edit(value: Boolean) {
        panel.editing.value = value
        focus(value)
    }
    val proposal by panel.proposal.collectAsState()
    Surface(Modifier.padding(8.dp), shape = RoundedCornerShape(20.dp), color = pu.surface, shadowElevation = 5.dp) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(if (mic) "● Live" else tr("● Live · muted", "● Live · 음소거"), color = pu.accentText,
                        fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(status, color = pu.text2, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 15.sp)
                }
                IconBtn(if (mic) PuIcons.Mic else PuIcons.MicOff, if (mic) tr("Mute", "마이크 끄기") else tr("Unmute", "마이크 켜기"),
                    { panel.mic.value = !mic }, tint = if (mic) pu.accentText else pu.textSub)
                if (proposal == null) IconBtn(if (editing) PuIcons.Close else PuIcons.Lines,
                    if (editing) tr("Close input", "입력 닫기") else tr("Type instruction", "글로 지시"), { edit(!editing) })
                IconBtn(if (atTop) PuIcons.ChevronDown else PuIcons.ChevronUp, tr("Move bar", "위치 이동"), move)
                PuButton(tr("Stop", "종료"), stop, kind = ButtonKind.DANGER, height = 42.dp, fontSize = 14)
            }
            if (editing) {
                val requester = remember { FocusRequester() }
                LaunchedEffect(Unit) { requester.requestFocus() }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(draft, { draft = it.take(1000) }, Modifier.weight(1f).focusRequester(requester),
                        placeholder = { Text(tr("Ask Gemini Live", "Gemini Live에 지시")) }, maxLines = 3)
                    IconBtn(PuIcons.Send, tr("Send", "보내기"), {
                        if (panel.instructions.trySend(draft.trim()).isSuccess) {
                            draft = ""
                            edit(false)
                        }
                    }, enabled = draft.isNotBlank())
                }
            }
            proposal?.let { p ->
                Text(p.label, Modifier.heightIn(max = 104.dp).verticalScroll(rememberScrollState()).padding(8.dp), color = pu.text)
                ButtonPair {
                    PuButton(tr("Decline", "거절"), { p.decision.complete(false) }, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
                    PuButton(tr("Allow once", "한 번 허용"), { p.decision.complete(true) }, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
internal fun LiveMarker(panel: LivePanel) {
    val pointer by panel.pointer.collectAsState()
    val proposal by panel.proposal.collectAsState()
    LaunchedEffect(pointer) {
        val shown = pointer ?: return@LaunchedEffect
        delay(3500)
        panel.pointer.compareAndSet(shown, null)
    }
    val from = proposal?.start ?: pointer ?: return
    val to = proposal?.end
    val color = pu.accent
    Canvas(Modifier.fillMaxSize()) {
        val a = Offset(from.x.toFloat(), from.y.toFloat())
        drawCircle(Color.White, 19.dp.toPx(), a, style = Stroke(6.dp.toPx()))
        drawCircle(color, 19.dp.toPx(), a, style = Stroke(4.dp.toPx()))
        if (to != null) {
            val b = Offset(to.x.toFloat(), to.y.toFloat())
            val unit = (b - a) / (b - a).getDistance().coerceAtLeast(1f)
            val wing = Offset(-unit.y, unit.x) * 9.dp.toPx()
            val base = b - unit * 16.dp.toPx()
            drawLine(color, a, b, 4.dp.toPx())
            drawLine(color, base + wing, b, 4.dp.toPx())
            drawLine(color, base - wing, b, 4.dp.toPx())
        }
    }
}
