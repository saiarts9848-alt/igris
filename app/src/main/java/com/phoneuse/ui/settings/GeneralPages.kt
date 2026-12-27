package com.phoneuse.ui.settings

import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.BuildConfig
import com.phoneuse.agent.AnswerLength
import com.phoneuse.agent.Personalization
import com.phoneuse.app.ControlSpeed
import com.phoneuse.app.FontSize
import com.phoneuse.app.QuietHours
import com.phoneuse.app.SettingsStore
import com.phoneuse.app.ThemeMode
import com.phoneuse.i18n.tr
import com.phoneuse.ui.chat.DeleteDialog
import com.phoneuse.ui.theme.BodyText
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PuDialog
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.Segmented
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.launch

/** "맞춤 설정": how it talks to you and what it knows about you. Memory has its own tab. */
@Composable
internal fun PersonalPage(settings: SettingsStore, memory: MemorySettings, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var styleDialog by remember { mutableStateOf(false) }
    var aboutDialog by remember { mutableStateOf(false) }
    SettingsPage(tr("Personalization", "맞춤 설정"), onBack, modifier) {
        Section(tr("How it talks", "말하는 방식"))
        Group {
            NavRow(PuIcons.Chat, tr("Tone and name", "말투와 호칭"), null, sub = styleSummary(memory.personalization), onClick = { styleDialog = true }, first = true, anchor = "personal.style")
            NavRow(
                PuIcons.Person, tr("Tell me about you", "나에 대해 알려주기"), null,
                sub = memory.personalization.about.trim().ifEmpty { tr("Job, where you live, interests", "직업, 사는 곳, 관심사") },
                onClick = { aboutDialog = true }, anchor = "personal.about",
            )
        }
    }
    if (styleDialog) StyleDialog(memory.personalization, onSave = { p -> scope.launch { settings.setPersonalization(p) } }, onDismiss = { styleDialog = false })
    if (aboutDialog) AboutDialog(memory.personalization.about, onSave = { text ->
        scope.launch { settings.setPersonalization(memory.personalization.copy(about = text)) }
    }, onDismiss = { aboutDialog = false })
}

/** "폰 조작": what always asks, what asks unless turned off, the side button and the speed. */
@Composable
internal fun PhoneControlPage(settings: SettingsStore, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val confirmSend by settings.confirmSend.collectAsState(false)
    val floatingButton by settings.floatingButton.collectAsState(true)
    val treeFirst by settings.treeFirst.collectAsState(true)
    val assistAction by settings.assistAction.collectAsState(SettingsStore.DEFAULT_ASSIST_ACTION)
    val speed by settings.controlSpeed.collectAsState(ControlSpeed.FAST)
    var choice by remember { mutableStateOf<Choice?>(null) }
    SettingsPage(tr("Phone control", "폰 조작"), onBack, modifier) {
        Section(tr("Always protected", "항상 보호"))
        Group {
            // Money, security and deletion are the user's always-confirm scope.
            LockRow(PuIcons.Card, tr("Confirm before payments and transfers", "결제 · 송금 전 확인"), first = true, anchor = "control.locks")
            LockRow(PuIcons.Lock, tr("You enter passwords yourself", "비밀번호 입력은 직접"))
            LockRow(PuIcons.Trash, tr("Confirm before deleting", "삭제 전 확인"))
        }
        Section(tr("Asks first", "먼저 물어보기"))
        Group {
            SwitchRow(
                PuIcons.Plane, tr("Confirm before sending messages", "메시지 보내기 전 확인"),
                tr("Asks before sending messages or mail, calling, posting, or changing alarms and wallpaper. A call, alarm or timer you asked for yourself, or a text you dictated word for word, goes ahead without asking. Off: still confirms in tasks that read SMS or outside content", "메시지·메일·전화·게시, 알람·배경화면을 바꾸기 전에 물어봐요. 직접 요청한 전화·알람·타이머와 내용까지 그대로 불러 준 문자는 묻지 않고 진행해요. 꺼도 문자(SMS)나 외부 내용을 읽은 작업에서는 확인해요"),
                confirmSend, first = true, anchor = "control.confirmSend",
            ) { v -> scope.launch { settings.setConfirmSend(v) } }
        }
        Section(tr("Control", "조작"))
        Group {
            SwitchRow(PuIcons.Mic, tr("Floating voice button", "플로팅 음성 버튼"), tr("Keep a draggable mic button over any screen for direct voice access", "접근성이 켜져 있을 때 다른 화면 위에 음성 버튼을 항상 표시해요"), floatingButton, first = true, anchor = "control.floatingButton") { v -> scope.launch { settings.setFloatingButton(v) } }
            SwitchRow(PuIcons.Bolt, tr("Tree-first fast mode", "텍스트 우선 빠른 모드"), tr("Skip screenshots on text-rich screens for faster replies and lower token use. Still captures images when a step stalls or a screen lacks labels", "글자 라벨이 충분한 화면에서는 스크린샷을 생략해 속도를 높이고 토큰을 아껴요. 화면이 바뀌지 않거나 라벨이 적으면 자동으로 스크린샷을 찍어요"), treeFirst, anchor = "control.treeFirst") { v -> scope.launch { settings.setTreeFirst(v) } }
            NavRow(PuIcons.Bolt, tr("Control speed", "조작 속도"), label(SPEED_LABELS, speed), onClick = { choice = Choice.SPEED }, anchor = "control.speed")
            NavRow(PuIcons.Phone, tr("Press and hold side button", "측면 버튼 길게 누르기"), label(ASSIST_LABELS, assistAction), onClick = { choice = Choice.ASSIST }, anchor = "control.assist")
        }
    }
    when (choice) {
        Choice.ASSIST -> ChoiceDialog(
            tr("Press and hold side button", "측면 버튼 길게 누르기"), ASSIST_LABELS, assistAction, { choice = null },
            note = tr("‘Ideas for this screen’ sends the screen to a light model, which suggests things to do. Nothing happens before you press.", "‘이 화면으로 할 일’은 지금 화면을 가벼운 모델에 보내 할 만한 일을 골라 줘요. 누르기 전에는 아무것도 하지 않아요."),
        ) { v -> scope.launch { settings.setAssistAction(v) } }
        Choice.SPEED -> ChoiceDialog(
            tr("Control speed", "조작 속도"), SPEED_LABELS, speed, { choice = null },
            note = tr("How long it waits for the screen to change. If it keeps mis-tapping on a slow phone or app, try ‘Slow’.", "화면이 바뀌기를 기다리는 시간이에요. 느린 폰이나 앱에서 자꾸 헛누르면 ‘천천히’로 바꿔 보세요."),
        ) { v -> scope.launch { settings.setControlSpeed(v) } }
        else -> Unit
    }
}

/** "알림": quiet hours, and the system's switches for this app's notifications. */
@Composable
internal fun NotificationsPage(settings: SettingsStore, resumeTick: Int, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quiet by settings.quietHours.collectAsState(QuietHours())
    var quietDialog by remember { mutableStateOf(false) }
    val allowed = remember(resumeTick) { Permissions.status(context, PermissionKey.NOTIFICATIONS).granted }
    val reading = remember(resumeTick) { Permissions.status(context, PermissionKey.NOTIFICATION_ACCESS).granted }
    SettingsPage(tr("Notifications", "알림"), onBack, modifier) {
        Group(Modifier.padding(top = 6.dp)) {
            NavRow(PuIcons.Bell, tr("Notification settings", "알림 설정"), if (allowed) tr("On", "켜짐") else tr("Off", "꺼짐"), dot = if (allowed) pu.success else pu.accentText,
                sub = tr("Sound, vibration and which kinds arrive", "소리, 진동, 받을 알림 종류"), onClick = { Permissions.open(context, PermissionKey.NOTIFICATIONS) }, first = true, anchor = "notify.system")
            NavRow(PuIcons.Clock, tr("Quiet hours", "방해하지 않는 시간"), quietLabel(quiet), onClick = { quietDialog = true }, mono = quiet.on, anchor = "notify.quiet")
            NavRow(PuIcons.Lines, tr("Notification access", "알림 읽기"), if (reading) tr("Allowed", "허용됨") else tr("Off", "꺼짐"),
                sub = tr("Summaries of the notifications you get", "받은 알림 요약"), onClick = { Permissions.open(context, PermissionKey.NOTIFICATION_ACCESS) })
        }
    }
    if (quietDialog) ChoiceDialog(
        tr("Quiet hours", "방해하지 않는 시간"), QUIET_OPTIONS.map { it to quietLabel(it) }, if (quiet.on) quiet else QUIET_OPTIONS.first(), { quietDialog = false },
        note = tr("During this time, OpenPhoneUse notifications arrive without sound or vibration.", "이 시간에는 OpenPhoneUse 알림이 소리와 진동 없이 와요."),
    ) { v -> scope.launch { settings.setQuietHours(v) } }
}

/** "음성": the dictation language and wait, reading answers aloud and alarm approval by voice. */
@Composable
internal fun VoicePage(settings: SettingsStore, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val voice by settings.voiceLanguage.collectAsState(SettingsStore.DEFAULT_VOICE_LANGUAGE)
    val dictationWait by settings.dictationWaitSeconds.collectAsState(SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS)
    val voiceAutoSend by settings.voiceAutoSend.collectAsState(true)
    val readAloud by settings.readAloud.collectAsState(false)
    val groqKey by settings.groqApiKey.collectAsState("")
    val useGroqWhisper by settings.useGroqWhisper.collectAsState(false)
    var choice by remember { mutableStateOf<Choice?>(null) }
    var groqKeyDialog by remember { mutableStateOf(false) }
    SettingsPage(tr("Voice", "음성"), onBack, modifier) {
        Section(tr("Groq Whisper", "Groq Whisper"))
        Group {
            SwitchRow(
                PuIcons.Bolt,
                tr("Use Groq Whisper (whisper-large-v3-turbo)", "Groq Whisper 사용 (whisper-large-v3-turbo)"),
                tr("Records 16 kHz audio with ~1.2s silence detection and transcribes via Groq", "16 kHz로 녹음하고 약 1.2초 무음을 감지해 Groq로 빠르게 변환해요"),
                useGroqWhisper,
                first = true,
                anchor = "voice.groqToggle",
            ) { v -> scope.launch { settings.setUseGroqWhisper(v) } }
            NavRow(
                PuIcons.Lock,
                tr("Groq API key", "Groq API 키"),
                if (groqKey.isBlank()) tr("Not set", "설정 안 됨") else maskKey(groqKey),
                onClick = { groqKeyDialog = true },
                mono = groqKey.isNotBlank(),
                anchor = "voice.groqKey",
            )
        }
        Section(tr("Speaking to it", "말로 부탁하기"))
        Group {
            NavRow(PuIcons.Mic, tr("Speak by voice", "음성으로 말하기"), label(VOICE_LABELS, voice), onClick = { choice = Choice.VOICE }, first = true, anchor = "voice.language")
            NavRow(PuIcons.Clock, tr("Dictation wait time", "받아쓰기 대기 시간"), label(DICTATION_WAIT_LABELS, dictationWait), onClick = { choice = Choice.DICTATION_WAIT }, anchor = "voice.wait")
            SwitchRow(PuIcons.Plane, tr("Auto-send voice prompts", "음성 요청 자동 전송"), tr("Sends what you said as soon as speech recognition finishes", "음성 인식이 끝나면 바로 전송해요"), voiceAutoSend, anchor = "voice.autoSend") { v -> scope.launch { settings.setVoiceAutoSend(v) } }
        }
        Section(tr("It speaks", "읽어 주기"))
        Group {
            SwitchRow(PuIcons.Chat, tr("Read answers aloud", "답 소리 내어 읽기"), tr("Reads the answer when a task finishes", "작업이 끝나면 답을 읽어 줘요"), readAloud, first = true, anchor = "voice.readAloud") { v -> scope.launch { settings.setReadAloud(v) } }
        }
    }
    if (groqKeyDialog) {
        GroqKeyDialog(
            initialKey = groqKey,
            onSave = { key -> scope.launch { settings.setGroqApiKey(key) } },
            onClear = { scope.launch { settings.setGroqApiKey("") } },
            onDismiss = { groqKeyDialog = false },
        )
    }
    when (choice) {
        Choice.VOICE -> ChoiceDialog(tr("Speak by voice", "음성으로 말하기"), VOICE_LABELS, voice, { choice = null }) { v -> scope.launch { settings.setVoiceLanguage(v) } }
        Choice.DICTATION_WAIT -> ChoiceDialog(
            tr("Dictation wait time", "받아쓰기 대기 시간"), DICTATION_WAIT_LABELS, dictationWait, { choice = null },
            note = tr("How long the mic waits for your first word. In the chat box and the floating panel it also waits this long through a pause.", "마이크가 첫마디를 기다리는 시간이에요. 채팅 입력창과 플로팅 패널에서는 말하다 멈췄을 때도 이만큼 기다려요."),
        ) { seconds -> scope.launch { settings.setDictationWaitSeconds(seconds) } }
        else -> Unit
    }
}

@Composable
private fun GroqKeyDialog(
    initialKey: String,
    onSave: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }
    PuDialog(
        title = tr("Groq API key", "Groq API 키"),
        onDismiss = onDismiss,
        confirm = tr("Save", "저장"),
        onConfirm = {
            val entered = draft.trim()
            if (entered.isNotEmpty()) {
                onSave(entered)
                onDismiss()
            }
        },
        confirmEnabled = draft.isNotBlank(),
    ) {
        BodyText(
            tr(
                "Enter or paste your Groq API key. It is stored encrypted in Android Keystore and never logged.",
                "Groq API 키를 입력하거나 붙여넣어 주세요. Android Keystore에 암호화해 저장하며 로그에 남기지 않아요.",
            ),
            Modifier.padding(bottom = 10.dp),
            pu.textSub,
        )
        if (initialKey.isNotBlank()) {
            SmallBody(tr("Current key: ", "현재 키: ") + maskKey(initialKey))
            Spacer(Modifier.height(8.dp))
        }
        FieldBox(
            value = draft,
            onChange = { draft = it },
            placeholder = "gsk_…",
            label = tr("Groq API key", "Groq API 키"),
            secret = true,
            fill = pu.sunken,
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            ChipButton(tr("Paste", "붙여넣기"), {
                val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()?.let { draft = it }
            })
            if (initialKey.isNotBlank() || draft.isNotBlank()) {
                ChipButton(
                    tr("Clear", "지우기"),
                    {
                        onClear()
                        onDismiss()
                    },
                    kind = ChipKind.DANGER,
                )
            }
        }
    }
}

/** "화면 표시": theme and text size, each chosen right on the page. */
@Composable
internal fun DisplayPage(settings: SettingsStore, theme: ThemeMode, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val fontSize by settings.fontSize.collectAsState(FontSize.DEFAULT)
    SettingsPage(tr("Display", "화면 표시"), onBack, modifier) {
        Section(tr("Theme", "테마"))
        AnchoredSegment("display.theme") { Segmented(THEME_OPTIONS, theme, { scope.launch { settings.setThemeMode(it) } }) }
        Section(tr("Text size", "글자 크기"))
        AnchoredSegment("display.font") { Segmented(FONT_LABELS, fontSize, { scope.launch { settings.setFontSize(it) } }) }
    }
}

/** A control that is not a row, still found by search: it scrolls into view the same way. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AnchoredSegment(anchor: String, content: @Composable () -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    val target = LocalSettingsTarget.current
    if (target == anchor) LaunchedEffect(anchor) {
        delay(120)
        requester.bringIntoView()
    }
    Box(Modifier.bringIntoViewRequester(requester)) { content() }
}

/** "고급": tools for looking into how a run went, and experimental features (off by default). */
@Composable
internal fun AdvancedPage(settings: SettingsStore, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var diagnosticControls by remember { mutableStateOf(com.phoneuse.chat.diagnosticsEnabled(context)) }
    val geminiLive by settings.geminiLive.collectAsState(false)
    SettingsPage(tr("Advanced", "고급"), onBack, modifier) {
        Group(Modifier.padding(top = 6.dp)) {
            SwitchRow(PuIcons.Gear, tr("Show diagnostic controls", "진단 도구 표시"),
                tr("Record masked tool details for new steps and preview one run before saving.", "새 단계의 도구 정보를 가려서 기록하고 한 작업씩 미리 보고 저장해요."), diagnosticControls, first = true, anchor = "advanced.diagnostics") {
                com.phoneuse.chat.setDiagnostics(context, it)
                diagnosticControls = it
            }
            NavRow(PuIcons.Gear, tr("App info in Android settings", "Android 앱 정보"), null, onClick = { Permissions.openAppDetails(context) },
                sub = tr("Storage, battery use, force stop", "저장공간, 배터리 사용량, 강제 종료"))
        }
        Section(tr("Experimental features", "실험 기능"))
        Group {
            SwitchRow(PuIcons.Mic, tr("Gemini Live (experimental)", "Gemini Live (실험)"),
                tr("Experimental: may change or stop working. Adds it to the chat's ⋯ menu.", "실험 기능이라 바뀌거나 잘 안 될 수 있어요. 대화 화면 ⋯ 메뉴에 나와요."),
                geminiLive, first = true, anchor = "advanced.geminiLive") { v -> scope.launch { settings.setGeminiLive(v) } }
        }
    }
}

/** "앱 정보": the version and the bundled libraries. */
@Composable
internal fun AboutPage(onOpenLicenses: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    SettingsPage(tr("About", "앱 정보"), onBack, modifier) {
        Text("OpenPhoneUse", Modifier.fillMaxWidth().padding(top = 16.dp), fontSize = 20.sp, color = pu.text, textAlign = TextAlign.Center)
        Text(tr("An open-source AI that uses your phone for you", "폰을 대신 써 주는 오픈소스 AI"), Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 10.dp), fontSize = 13.sp, color = pu.textSub, textAlign = TextAlign.Center)
        Group {
            SettingRow(PuIcons.Info, tr("Version", "버전"), anchor = "about.version") { ValueText(BuildConfig.VERSION_NAME, mono = true, chevron = false) }
            NavRow(PuIcons.File, tr("Open-source licenses", "오픈소스 라이선스"), null, sub = tr("Libraries bundled in this app", "이 앱에 들어 있는 라이브러리"), onClick = onOpenLicenses, anchor = "about.licenses")
        }
    }
}

/** "개인정보와 데이터": how long chats are kept, exporting them, and deleting everything. */
@Composable
internal fun PrivacyPage(
    settings: SettingsStore,
    onOpenExport: () -> Unit,
    onOpenPermissions: () -> Unit,
    onDeleteAll: suspend () -> String,
    countExpired: suspend (Int) -> Int,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val retention by settings.retentionDays.collectAsState(0)
    var retentionDialog by remember { mutableStateOf(false) }
    var deleteAllDialog by remember { mutableStateOf(false) }
    // A shorter retention that would delete conversations at once: (days, how many) until confirmed.
    var shorten by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    SettingsPage(tr("Privacy and data", "개인정보와 데이터"), onBack, modifier) {
        Section(tr("What the AI sees", "AI가 보는 것"))
        Group {
            SettingRow(PuIcons.Screen, tr("The whole screen while it works", "작업 중에는 화면 전체"), sub = tr("Screenshots and the screen's text go to your AI provider only during a task you started", "직접 시작한 작업 중에만 스크린샷과 화면 글자를 AI 제공자에게 보내요"))
            NavRow(PuIcons.Shield, tr("Permissions and keys", "권한과 키"), null, onClick = onOpenPermissions, sub = tr("See and revoke what the app can do", "앱이 할 수 있는 것을 보고 해제해요"))
        }
        Note(tr("The model always sees the whole screen, screenshots included, so it can act reliably.", "정확하게 조작하도록 모델은 항상 화면 전체(스크린샷 포함)를 봐요."))
        Section(tr("Chats", "대화"))
        Group {
            NavRow(PuIcons.Clock, tr("Keep chat history", "대화 기록 보관"), label(RETENTION_LABELS, retention), onClick = { retentionDialog = true }, first = true, anchor = "privacy.retention")
            NavRow(PuIcons.File, tr("Export chats", "대화 내보내기"), tr("JSON · Markdown · Text", "JSON · Markdown · 텍스트"), onClick = onOpenExport)
        }
        Section(tr("Delete", "삭제"))
        Group {
            SettingRow(PuIcons.Trash, tr("Delete all chats and memory", "모든 대화와 기억 삭제"), color = pu.danger, anchor = "privacy.deleteAll", onClick = { deleteAllDialog = true })
        }
    }
    if (retentionDialog) ChoiceDialog(
        tr("Keep chat history", "대화 기록 보관"), RETENTION_LABELS, retention, { retentionDialog = false },
        note = tr("Chats older than this, counted from the last message, are cleared every day. Deleted chats can't be restored.", "마지막 대화 뒤로 이 기간이 지난 대화는 매일 정리돼요. 지운 대화는 되돌릴 수 없어요."),
    ) { v ->
        scope.launch {
            val shorter = v > 0 && (retention <= 0 || v < retention)
            val count = if (shorter) countExpired(v) else 0
            if (count > 0) shorten = v to count else settings.setRetentionDays(v)
        }
    }
    shorten?.let { (days, count) ->
        PuDialog(
            tr("Delete $count chats?", "대화 ${count}개를 지울까요?"),
            { shorten = null },
            tr("Delete and change", "지우고 바꾸기"),
            {
                shorten = null
                scope.launch { settings.setRetentionDays(days) }
            },
            danger = true,
        ) {
            BodyText(tr("Shortening the retention to ‘${label(RETENTION_LABELS, days)}’ deletes $count older chats right away. This can't be undone.", "보관 기간을 ‘${label(RETENTION_LABELS, days)}’로 줄이면 그보다 오래된 대화 ${count}개가 바로 지워져요. 되돌릴 수 없어요."))
        }
    }
    if (deleteAllDialog) {
        DeleteDialog(
            title = tr("Delete all chats and memory?", "모든 대화와 기억을 지울까요?"),
            body = tr("Saved chats and messages, memories, app tips, 'About me', notification history, routines and usage will all be deleted. ", "저장된 대화와 메시지, 기억, 앱 조작 요령, '나에 대해', 알림 기록, 루틴과 사용량이 전부 지워져요. ") +
                tr("This can't be undone. Sign-ins and keys stay (you can remove them under Permissions).", "되돌릴 수 없어요. 로그인과 키는 남아요(권한 화면에서 해제할 수 있어요)."),
            confirm = tr("Delete all", "모두 삭제"),
            onConfirm = {
                deleteAllDialog = false
                scope.launch {
                    val line = onDeleteAll()
                    Toast.makeText(context, line, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { deleteAllDialog = false },
        )
    }
}

@Composable
internal fun StyleDialog(initial: Personalization, onSave: (Personalization) -> Unit, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial.callName) }
    var polite by rememberSaveable { mutableStateOf(initial.polite) }
    var length by rememberSaveable { mutableStateOf(initial.length) }
    PuDialog(tr("Tone and name", "말투와 호칭"), onDismiss, tr("Save", "저장"), {
        onSave(initial.copy(callName = name.trim(), polite = polite, length = length))
        onDismiss()
    }) {
        FieldLabel(tr("Name to call you", "부를 이름"))
        FieldBox(name, { name = it.take(30) }, tr("e.g. Alex", "예: 지민님"), tr("Name to call you", "부를 이름"), fill = pu.sunken)
        FieldLabel(tr("Tone", "말투"))
        Segmented(listOf(true to tr("Formal", "존댓말"), false to tr("Casual", "반말")), polite, { polite = it })
        FieldLabel(tr("Answer length", "답 길이"))
        Segmented(AnswerLength.entries.map { it to it.label }, length, { length = it })
    }
}

@Composable
internal fun AboutDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val c = pu
    var text by rememberSaveable { mutableStateOf(initial) }
    PuDialog(tr("Tell me about you", "나에 대해 알려주기"), onDismiss, tr("Save", "저장"), {
        onSave(text.trim())
        onDismiss()
    }) {
        BodyText(tr("Always used when answering. Write only what you want me to know, like your job, where you live or your interests.", "답할 때 늘 참고해요. 직업, 사는 곳, 관심사처럼 알려주고 싶은 것만 써 주세요."), Modifier.padding(bottom = 12.dp), c.textSub)
        FieldBox(
            text,
            { text = it.take(Personalization.ABOUT_MAX) },
            tr("e.g. I work as a developer in Seattle. I hike on weekends.", "예: 판교에서 개발자로 일해요. 주말엔 등산을 다녀요."),
            tr("About you", "나에 대해"),
            singleLine = false, minHeight = 130.dp, fill = c.sunken,
        )
        Text(
            "${text.length} / ${Personalization.ABOUT_MAX}",
            Modifier.fillMaxWidth().padding(top = 8.dp, end = 4.dp),
            style = MonoStyle, fontSize = 12.5.sp, color = c.textSub, textAlign = TextAlign.End,
        )
    }
}
