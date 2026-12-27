package com.phoneuse.ui.skydive

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.i18n.tr
import com.phoneuse.live.LiveProtocol
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.skydive.SkydiveRuntime
import com.phoneuse.skydive.SkydiveTile
import com.phoneuse.ui.theme.BodyText
import com.phoneuse.ui.theme.Buddy
import com.phoneuse.ui.theme.BuddyTone
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.Segmented
import com.phoneuse.ui.theme.SheetGrip
import com.phoneuse.ui.theme.SheetShape
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Everything the floating Skydive bubble needs: Gemini API key, live model preset, accessibility, microphone, and quick tile. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkydiveSheet(microphone: Boolean, onMicrophone: (Boolean) -> Unit, onDismiss: () -> Unit) {
    val c = pu
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    val settings = AppGraph.settings
    val connected by PhoneUseAccessibilityService.connected.collectAsState()
    val hasKey by remember { settings.providerKey(AuthMode.GEMINI).map { it.isNotBlank() } }.collectAsState(null)
    val liveModel by remember { settings.liveModel }.collectAsState(LiveProtocol.DEFAULT_MODEL)
    var keyDraft by remember { mutableStateOf("") }
    var editingKey by remember { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onMicrophone(SkydiveRuntime.hasMicrophone(activity))
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = SheetShape,
        containerColor = c.surface,
        scrimColor = c.scrim,
        dragHandle = { SheetGrip() },
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Buddy(72.dp, tone = BuddyTone.SKY)
                Column(Modifier.padding(start = 16.dp)) {
                    Text("Skydive", Modifier.semantics { heading() }, fontSize = 26.sp, lineHeight = 34.sp, letterSpacing = (-0.6).sp, fontWeight = FontWeight.Bold, color = c.text)
                    if (microphone) {
                        BodyText(tr("Tap the floating orb to type or talk; hold it to talk at once.", "떠 있는 버튼을 누르면 쓰거나 말할 수 있고, 길게 누르면 바로 말할 수 있어요."), color = c.textSub)
                    }
                }
            }
            BodyText(
                tr(
                    "Open another app and speak or type in the floating bubble. During a session, your screen (1 frame/s) and microphone audio are sent to Google Gemini Live; API charges may apply. Touching outside the bubble pauses control.",
                    "다른 앱을 열고 떠 있는 버튼으로 말하거나 입력해 보세요. 세션 중에는 화면(초당 1장)과 마이크 소리가 Google Gemini Live로 전송되며 API 요금이 발생할 수 있어요. 버튼 바깥 화면을 누르면 조작이 즉시 일시 정지돼요.",
                ),
                color = c.text2,
            )
            Segmented(
                options = LiveProtocol.PRESETS.map { it to it },
                selected = liveModel,
                onSelect = { chosen -> scope.launch { settings.setLiveModel(chosen) } },
            )
            if (hasKey == true && !editingKey) {
                Setup(tr("Gemini API key is saved in Keystore.", "Gemini API 키가 안전하게 저장돼 있어요."), tr("Change", "변경")) {
                    editingKey = true
                }
            } else if (hasKey == false || editingKey) {
                OutlinedTextField(
                    value = keyDraft,
                    onValueChange = { keyDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(tr("Gemini API key", "Gemini API 키")) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (editingKey) {
                        PuButton(tr("Cancel", "취소"), { editingKey = false; keyDraft = "" }, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
                    }
                    PuButton(
                        tr("Save key", "키 저장"),
                        {
                            val trimmed = keyDraft.trim()
                            if (trimmed.isNotEmpty()) {
                                scope.launch {
                                    settings.setProviderKey(AuthMode.GEMINI, trimmed)
                                    keyDraft = ""
                                    editingKey = false
                                }
                            }
                        },
                        Modifier.weight(1f),
                        enabled = keyDraft.isNotBlank(),
                    )
                }
            }
            if (!connected) {
                Setup(tr("The accessibility service is off.", "접근성 서비스가 꺼져 있어요."), tr("Open settings", "설정 열기")) {
                    activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            if (!microphone) {
                Setup(tr("Allow the microphone to give instructions by voice.", "마이크를 허용하면 말로 지시할 수 있어요."), tr("Allow", "허용")) {
                    permissions.launch(
                        listOfNotNull(
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 },
                        ).toTypedArray(),
                    )
                }
            }
            val keyReady = hasKey == true || keyDraft.isNotBlank()
            PuButton(
                tr("Float Skydive", "Skydive 띄우기"),
                {
                    val pendingKey = keyDraft.trim()
                    if (pendingKey.isNotEmpty()) {
                        scope.launch {
                            settings.setProviderKey(AuthMode.GEMINI, pendingKey)
                            onDismiss()
                            SkydiveRuntime.open(activity)
                        }
                    } else {
                        onDismiss()
                        SkydiveRuntime.open(activity)
                    }
                },
                Modifier.fillMaxWidth(),
                enabled = connected && keyReady,
            )
            if (Build.VERSION.SDK_INT >= 33) {
                Setup(tr("Float it from any app with a quick settings tile.", "빠른 설정 타일로 어느 앱에서든 띄울 수 있어요."), tr("Add tile", "타일 추가")) {
                    activity.getSystemService(StatusBarManager::class.java).requestAddTileService(
                        ComponentName(activity, SkydiveTile::class.java), "Skydive", Icon.createWithResource(activity, R.drawable.ic_stat_phoneuse), activity.mainExecutor,
                    ) {}
                }
            }
        }
    }
}

/** One thing to set up: what it is for, then its button. */
@Composable
private fun Setup(text: String, action: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(pu.sunken).padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(text, Modifier.weight(1f), fontSize = 15.sp, lineHeight = 21.sp, color = pu.text)
        PuButton(action, onClick, kind = ButtonKind.OUTLINE)
    }
}
