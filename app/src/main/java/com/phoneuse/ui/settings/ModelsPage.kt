package com.phoneuse.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.i18n.tr
import com.phoneuse.ui.chat.modelDisplayName
import com.phoneuse.ui.theme.BodyText
import com.phoneuse.ui.theme.PuDialog
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** "자동 · GPT-6.3 Astra", the model's name, or "모델 미선택" — how a provider's model reads in a row. */
internal fun modelLine(p: ProviderState): String = when {
    p.model.isBlank() -> tr("No model chosen", "모델 미선택")
    p.auto && p.mode != AuthMode.COMPATIBLE -> tr("Auto · ", "자동 · ") + modelDisplayName(p.model)
    else -> modelDisplayName(p.model)
}

/**
 * "AI 모델": the connected AIs (the default marked, with its model; each opens its own page), "AI 연결하기", and web
 * search. Model choice in a chat is the model sheet's; the detail options are automatic.
 */
@Composable
internal fun ModelsPage(
    settings: SettingsStore,
    account: AccountInfo,
    model: String,
    webSearch: Boolean,
    onOpenProvider: (AuthMode) -> Unit,
    onConnect: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val scope = rememberCoroutineScope()
    val providers by produceState<List<ProviderState>?>(null, account, model) { value = runCatching { loadProviders(settings) }.getOrDefault(value) }

    SettingsPage(tr("AI models", "AI 모델"), onBack, modifier) {
        Section(tr("Connected AIs", "연결된 AI"))
        val connected = providers?.filter { it.connected }?.sortedBy { if (it.mode == account.mode) 0 else 1 }
        Group {
            when {
                connected == null -> Box(Modifier.fillMaxWidth().padding(18.dp), contentAlignment = Alignment.Center) { Spinner() }
                connected.isEmpty() -> SettingRow(PuIcons.Cube, tr("No AI connected yet", "아직 연결된 AI가 없어요"), sub = tr("Connect one to start a task.", "작업을 하려면 AI를 하나 연결해 주세요."), anchor = "model.default")
                else -> connected.forEachIndexed { i, p ->
                    NameDivider(i == 0)
                    val isDefault = p.mode == account.mode
                    NameRow(
                        providerName(p.mode),
                        listOf(modelLine(p), p.detail).filter { it.isNotBlank() }.joinToString(" · ") +
                            if (p.needsPlanConsent) tr(" · plan use not allowed", " · 요금제 사용 미허용") else "",
                        onClick = { onOpenProvider(p.mode) }, anchor = if (i == 0) "model.default" else null,
                    ) {
                        if (isDefault) Tag(tr("Default", "기본"), c.onPrimary, c.primary)
                        ValueText(null)
                    }
                }
            }
        }
        Spacer(Modifier.size(10.dp))
        Group {
            NavRow(PuIcons.Plus, tr("Connect an AI", "AI 연결하기"), null, onClick = onConnect, first = true, anchor = "model.add",
                sub = tr("Gemini, Claude, Grok, OpenAI API or your own server", "Gemini, Claude, Grok, OpenAI API, 직접 쓰는 서버"))
        }
        Note(tr("Change the model of a chat from the model name at the top of the chat.", "채팅 모델은 채팅 위쪽의 모델 이름을 눌러 바꿀 수 있어요."))

        if (ModelProviders.supportsWebSearch(account.mode)) {
            Section(tr("Search", "검색"))
            Group {
                SwitchRow(PuIcons.Globe, tr("Web search", "웹 검색"), tr("Looks things up on the web when needed and shows sources", "필요하면 웹에서 찾아보고 출처를 보여줘요"), webSearch, first = true, anchor = "model.web") { v -> scope.launch { settings.setWebSearch(v) } }
            }
        }
        // The same switch as the model menu's "Fast" pill: OpenAI's priority tier, the only fast mode there is.
        if (ModelProviders.supportsFast(account.mode)) {
            val fast by settings.fastMode.collectAsState(false)
            Section(tr("Speed", "속도"))
            Group {
                SwitchRow(PuIcons.Bolt, com.phoneuse.ui.chat.FAST_MODE_LABEL, tr("About 1.5x faster; uses your plan or credits faster", "약 1.5배 빠르게, 요금제나 크레딧을 더 빨리 써요"), fast, first = true, anchor = "model.fast") { v -> scope.launch { settings.setFastMode(v) } }
            }
        }
    }
}

/**
 * One AI's page. Not connected yet (or [mode] null, "AI 연결하기"): the connect flow. Connected: make it the default,
 * its model, its sign-in, key or server, and disconnect.
 */
@Composable
internal fun ProviderPage(
    mode: AuthMode?,
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    onAccountChanged: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settingsChrome: ConnectChrome = { title, back, body -> SettingsPage(title, back ?: onBack, modifier, body) }
    if (mode == null) {
        ConnectFlow(settings, http, account, onAccountChanged, onClose = onBack, onDone = onBack, chrome = settingsChrome)
        return
    }
    var tick by remember { mutableIntStateOf(0) }
    val state by produceState<ProviderState?>(null, account, tick) {
        value = runCatching { loadProviders(settings).first { it.mode == mode } }.getOrNull()
    }
    // Decided once: a connection made in the flow must not swap it for this page before its model step.
    var connecting by rememberSaveable(mode) { mutableStateOf<Boolean?>(null) }
    val s = state
    if (connecting == null && s != null) connecting = !s.connected || s.needsPlanConsent
    // Signed out or removed while managing it (the account section's 로그아웃): back to connecting it.
    if (connecting == false && s != null && !s.connected) connecting = true
    when {
        s == null || connecting == null -> SettingsPage(providerName(mode), onBack, modifier) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { Spinner() }
        }
        connecting == true -> ConnectFlow(settings, http, account, onAccountChanged, onClose = onBack, onDone = onBack, chrome = settingsChrome, start = mode)
        else -> ManageProvider(s, settings, http, account, onChanged = { tick++; onAccountChanged() }, onBack, modifier)
    }
}

@Composable
private fun ManageProvider(
    s: ProviderState,
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    onChanged: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val c = pu
    val mode = s.mode
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active = account.mode == mode
    var confirmRemove by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    val menus by rememberProviderMenus(settings, http, account, version)
    val menu = menus?.firstOrNull { it.mode == mode }

    SettingsPage(providerName(mode), onBack, modifier) {
        Group(Modifier.padding(top = 6.dp)) {
            NameRow(providerName(mode), s.detail.ifBlank { null }, onClick = null) {
                if (active) Tag(tr("Default", "기본"), c.onPrimary, c.primary)
                else ChipButton(tr("Make default", "기본으로"), {
                    scope.launch {
                        settings.setAuthMode(mode)
                        onChanged()
                    }
                }, kind = ChipKind.PRIMARY)
            }
        }

        Section(tr("Model", "모델"))
        Group(Modifier.padding(4.dp)) {
            if (menu == null) Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) { Spinner() }
            else {
                // Here the check is this AI's own choice, whichever AI is the default.
                val own = remember(menu) { menu.options }
                val pinned = s.model.takeIf { !s.auto || mode == AuthMode.COMPATIBLE }
                ModelOptionList(
                    own,
                    selectedOf = { o -> if (o.auto) s.auto && mode != AuthMode.COMPATIBLE else o.model == pinned },
                    onPick = { o -> scope.launch { settings.setModel(o.model.orEmpty(), mode); version++; onChanged() } },
                    onCustom = { id -> scope.launch { settings.setModel(id, mode); version++; onChanged() } },
                    loading = menu.loading,
                    error = menu.error,
                )
            }
        }

        if (mode == AuthMode.CHATGPT) {
            Section(tr("Plan usage", "요금제 사용량"))
            Card { com.phoneuse.ui.usage.PlanUsageBars() }
        }

        when (connectMethod(mode)) {
            ConnectMethod.SIGN_IN -> {
                Section(tr("Account", "계정"))
                Card { ChatGptSignInSection(settings, http, account, onChanged = onChanged, onSignedIn = onChanged) }
            }
            ConnectMethod.SERVER -> {
                Section(tr("Server", "서버"))
                if (replacing) Card { CompatibleServerFields(settings, http, account, onSaved = { replacing = false; onChanged() }) }
                else Group { NavRow(PuIcons.Globe, tr("Change server", "서버 바꾸기"), s.detail, onClick = { replacing = true }, first = true) }
            }
            ConnectMethod.API_KEY -> {
                Section(tr("API key", "API 키"))
                if (replacing) ApiKeyStep(mode, settings, http, onSaved = { replacing = false; ModelCatalogs.forget(mode); onChanged() })
                else Group { NavRow(PuIcons.Lock, tr("Change key", "키 바꾸기"), s.detail, onClick = { replacing = true }, first = true, mono = true) }
                if (mode == AuthMode.GEMINI) GeminiBackupKeysSection(settings)
            }
        }

        Spacer(Modifier.size(14.dp))
        Group {
            val removeLabel = when (connectMethod(mode)) {
                ConnectMethod.SIGN_IN -> tr("Sign out and disconnect", "로그아웃하고 연결 해제")
                ConnectMethod.API_KEY -> tr("Disconnect and delete key", "연결 해제하고 키 삭제")
                ConnectMethod.SERVER -> tr("Disconnect this server", "이 서버 연결 해제")
            }
            SettingRow(PuIcons.Trash, removeLabel, color = c.danger, onClick = { confirmRemove = true })
        }
        if (mode == AuthMode.GEMINI) Note(tr(
            "Gemini Live uses the primary key. On HTTP 429 or quota errors, runs rotate through backup keys and then fall back to your next connected API provider.",
            "Gemini Live는 기본 키를 써요. 429 또는 할당량 오류 시 백업 키로 먼저 전환하고, 모두 제한되면 연결된 다른 API 제공자로 자동 전환해요.",
        ))
    }

    if (confirmRemove) {
        PuDialog(
            tr("Disconnect ${providerName(mode)}?", "${providerName(mode)} 연결을 해제할까요?"),
            { confirmRemove = false },
            tr("Disconnect", "해제"),
            {
                confirmRemove = false
                scope.launch {
                    val ok = removeCredential(settings, http, credentialOf(s))
                    // removeCredential also moves the default to another connected AI, so tasks keep working.
                    onChanged()
                    if (!ok) Toast.makeText(context, tr("Removed on this phone, but the provider didn't confirm. You can also end the session on its website.", "이 폰에서는 지웠지만 제공자가 확인해 주지 않았어요. 웹사이트에서도 세션을 끝낼 수 있어요."), Toast.LENGTH_LONG).show()
                    onBack()
                }
            },
            danger = true,
        ) {
            BodyText(
                if (active) tr("This is the default AI; another connected AI takes over, if there is one. The sign-in or key is deleted from this phone.", "지금 기본 AI예요. 다른 연결된 AI가 있으면 그 AI가 기본이 돼요. 로그인이나 키는 이 폰에서 지워져요.")
                else tr("The sign-in or key is deleted from this phone.", "로그인이나 키는 이 폰에서 지워져요."),
            )
        }
    }
}

@Composable
private fun GeminiBackupKeysSection(settings: SettingsStore) {
    val c = pu
    val scope = rememberCoroutineScope()
    val savedRaw by settings.geminiBackupKeys.collectAsState("")
    val savedList = remember(savedRaw) { ModelProviders.parseApiKeys(savedRaw) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val summary = if (savedList.isEmpty()) {
        tr("None saved — add backup keys to rotate on 429", "저장된 백업 키 없음 — 429 시 전환할 키를 추가할 수 있어요")
    } else {
        val masked = savedList.joinToString(", ") { maskKey(it) }
        tr("${savedList.size} saved ($masked)", "${savedList.size}개 저장됨 ($masked)")
    }

    Section(tr("Backup API keys", "백업 API 키"))
    if (!editing) {
        Group {
            NavRow(PuIcons.Lock, tr("Backup Gemini keys", "백업 Gemini 키"), summary, onClick = {
                draft = savedRaw
                shown = false
                error = null
                editing = true
            }, first = true, mono = savedList.isNotEmpty())
        }
    } else {
        Card {
            CardTitle(tr("Comma-separated backup keys", "쉼표로 구분한 백업 키"))
            SmallBody(tr(
                "Add Gemini API keys from different Google Cloud projects, separated by commas. They are encrypted with Android Keystore (SecretBox) and never logged.",
                "다른 Google Cloud 프로젝트의 Gemini API 키를 쉼표로 구분해 넣어 주세요. Android Keystore(SecretBox)에 암호화해 저장하며 로그에 남기지 않아요.",
            ))
            FieldBox(
                value = draft,
                onChange = { draft = it; error = null },
                placeholder = "AIza…, AIza…",
                label = tr("Backup Gemini API keys", "백업 Gemini API 키"),
                secret = !shown,
                singleLine = false,
                minHeight = 64.dp,
                enabled = !saving,
            )
            error?.let { SmallBody(it, c.danger) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                ChipButton(if (shown) tr("Hide", "숨기기") else tr("Show", "보기"), { shown = !shown }, enabled = !saving)
                if (savedList.isNotEmpty()) {
                    ChipButton(tr("Clear", "지우기"), {
                        saving = true
                        error = null
                        scope.launch {
                            try {
                                settings.setGeminiBackupKeys("")
                                draft = ""
                                editing = false
                            } finally {
                                saving = false
                            }
                        }
                    }, kind = ChipKind.DANGER, enabled = !saving)
                }
                ChipButton(tr("Cancel", "취소"), {
                    draft = ""
                    shown = false
                    error = null
                    editing = false
                }, enabled = !saving)
                ChipButton(if (saving) tr("Saving…", "저장 중…") else tr("Save", "저장"), {
                    saving = true
                    error = null
                    val expected = ModelProviders.parseApiKeys(draft)
                    scope.launch {
                        try {
                            settings.setGeminiBackupKeys(draft)
                            val readBack = ModelProviders.parseApiKeys(settings.geminiBackupKeys.first())
                            if (readBack != expected) {
                                error = tr("Could not read back the saved backup keys. Try again.", "저장한 백업 키를 다시 읽지 못했어요. 다시 시도해 주세요.")
                                return@launch
                            }
                            draft = ""
                            shown = false
                            editing = false
                        } finally {
                            saving = false
                        }
                    }
                }, kind = ChipKind.PRIMARY, enabled = !saving)
            }
        }
    }
}

/** The line about routines said wherever the ChatGPT plan is offered: they run on their own, with nobody tapping. */
internal fun backgroundUseNote(): String =
    tr("Routines can also run in the background and use your plan without you tapping anything.", "루틴은 백그라운드에서도 실행되어 직접 누르지 않아도 요금제를 사용할 수 있어요.")
