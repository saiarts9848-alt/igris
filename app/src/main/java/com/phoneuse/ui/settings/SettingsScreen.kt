package com.phoneuse.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.BuildConfig
import com.phoneuse.agent.Personalization
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.QuietHours
import com.phoneuse.app.SettingsStore
import com.phoneuse.app.ThemeMode
import com.phoneuse.i18n.tr
import com.phoneuse.ui.chat.modelDisplayName
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuSans
import com.phoneuse.ui.theme.ScreenBar
import com.phoneuse.ui.theme.TabTitle
import com.phoneuse.ui.theme.pu
import okhttp3.OkHttpClient

/** Who the app talks to the model as. */
data class AccountInfo(
    val mode: AuthMode = AuthMode.GEMINI,
    val chatGptSignedIn: Boolean = false,
    val email: String? = null,
    val hasApiKey: Boolean = false,
    /** The sign-in was granted the ChatGPT plan's scope; without it it is only an identity. */
    val planEnabled: Boolean = false,
    /** [AuthMode.COMPATIBLE]'s saved server; empty when none. */
    val compatibleBaseUrl: String = "",
    /** A model is chosen (or the server's one listed model is used); a compatible server has no default. */
    val hasModel: Boolean = true,
) {
    /** A task can be sent: signed in with plan use allowed, or a key or server is set, with a model. */
    val ready: Boolean
        get() = when (mode) {
            AuthMode.CHATGPT -> chatGptSignedIn && planEnabled
            AuthMode.COMPATIBLE -> compatibleBaseUrl.isNotBlank() && hasModel
            else -> hasApiKey
        }

    /** The drawer's line under 설정. */
    val summary: String
        get() = when (mode) {
            AuthMode.CHATGPT -> when {
                !chatGptSignedIn -> tr("Sign-in needed", "로그인이 필요해요")
                !planEnabled -> tr("Allow plan use to run tasks", "작업에 쓰려면 요금제 사용을 허용해 주세요")
                else -> tr("Signed in to ChatGPT", "ChatGPT 로그인됨") + (email?.let { " · $it" } ?: "")
            }
            AuthMode.API_KEY -> if (hasApiKey) tr("Using API key", "API 키 사용 중") else tr("Enter an API key", "API 키를 넣어 주세요")
            AuthMode.CLAUDE, AuthMode.GROK, AuthMode.GEMINI -> ModelProviders.label(mode) + " · " +
                if (hasApiKey) tr("Using API key", "API 키 사용 중") else tr("Enter an API key", "API 키를 넣어 주세요")
            AuthMode.COMPATIBLE -> ModelProviders.label(mode) + " · " + when {
                compatibleBaseUrl.isBlank() -> tr("Enter the server address", "서버 주소를 넣어 주세요")
                !hasModel -> tr("Choose a model", "모델을 골라 주세요")
                else -> com.phoneuse.app.CompatibleEndpoints.displayHost(compatibleBaseUrl)
            }
        }
}

val THEME_OPTIONS get() = listOf(ThemeMode.SYSTEM to tr("Follow system", "시스템 따라"), ThemeMode.LIGHT to tr("Light", "라이트"), ThemeMode.DARK to tr("Dark", "다크"))

/** What the settings screen shows and changes about memory and personalization. */
data class MemorySettings(
    val enabled: Boolean = true,
    val autoRemember: Boolean = true,
    val count: Int = 0,
    val personalization: Personalization = Personalization(),
)

/** Board Settings' sub line, e.g. "‘지민님’ · 존댓말 · 짧게". */
fun styleSummary(p: Personalization): String =
    listOfNotNull(
        p.callName.trim().takeIf { it.isNotEmpty() }?.let { "‘$it’" },
        if (p.polite) tr("Formal", "존댓말") else tr("Casual", "반말"),
        p.length.label,
    ).joinToString(" · ")

/** The page to go back to from [dest]. */
internal fun parentOf(dest: SettingsDest): SettingsDest = when (dest) {
    SettingsDest.PROVIDER -> SettingsDest.MODELS
    SettingsDest.EXPORT -> SettingsDest.PRIVACY
    SettingsDest.LICENSES -> SettingsDest.ABOUT
    else -> SettingsDest.MAIN
}

/**
 * The "나" tab: a search field over every setting, then grouped rows that open one page each (AI models,
 * personalization, permissions, phone control, privacy and data, notifications, voice, display, advanced, about).
 * [resumeTick] changes whenever the activity resumes, so permission states are re-read after returning from
 * system settings. [onExport] is no longer used: the export page builds and saves the file itself.
 */
@Composable
fun SettingsScreen(
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    model: String,
    theme: ThemeMode,
    resumeTick: Int,
    webSearch: Boolean,
    memory: MemorySettings,
    onAccountChanged: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenMemory: () -> Unit,
    /** Wipes everything; returns the line to show (what failed, if anything). */
    onDeleteAll: suspend () -> String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Board Connectors; [connectorsSummary] is its sub line (what is connected). */
    onOpenConnectors: () -> Unit = {},
    /** Skydive's sheet: its sign-in, permissions and tile. */
    onOpenSkydive: () -> Unit = {},
    connectorsSummary: String = "",
    @Suppress("UNUSED_PARAMETER") onExport: suspend () -> String = { error("export unavailable") },
    /** How many conversations a retention of this many days would delete right now (asked before shortening). */
    countExpired: suspend (Int) -> Int = { 0 },
    /** True while a page other than the main list is open (the tab bar hides then); false again on leaving. */
    onSubPage: (Boolean) -> Unit = {},
) {
    var page by rememberSaveable { mutableStateOf(SettingsDest.MAIN) }
    val subPage = page != SettingsDest.MAIN
    LaunchedEffect(subPage) { onSubPage(subPage) }
    DisposableEffect(Unit) { onDispose { onSubPage(false) } }
    var provider by rememberSaveable { mutableStateOf<AuthMode?>(null) }
    var target by remember { mutableStateOf<String?>(null) }
    val go: (SettingsDest, String?) -> Unit = { dest, anchor ->
        when (dest) {
            SettingsDest.MEMORY_BOARD -> onOpenMemory()
            SettingsDest.CONNECTORS_BOARD -> onOpenConnectors()
            SettingsDest.USAGE_BOARD -> onOpenUsage()
            SettingsDest.SKYDIVE_SHEET -> onOpenSkydive()
            else -> {
                target = anchor
                page = dest
            }
        }
    }
    val back: () -> Unit = {
        target = null
        page = parentOf(page)
    }
    if (page != SettingsDest.MAIN) BackHandler(onBack = back)

    CompositionLocalProvider(LocalSettingsTarget provides target) {
        when (page) {
            SettingsDest.MAIN -> MainPage(settings, account, model, theme, resumeTick, memory, connectorsSummary, go, onBack, modifier)
            SettingsDest.MODELS -> ModelsPage(
                settings, account, model, webSearch,
                onOpenProvider = { provider = it; go(SettingsDest.PROVIDER, null) },
                onConnect = { provider = null; go(SettingsDest.PROVIDER, null) }, back, modifier,
            )
            // No provider: "AI 연결하기", the connect flow from its first step.
            SettingsDest.PROVIDER -> ProviderPage(provider, settings, http, account, onAccountChanged, back, modifier)
            SettingsDest.PERMISSIONS -> PermissionsPage(settings, http, resumeTick, onAccountChanged, back, modifier)
            SettingsDest.PRIVACY -> PrivacyPage(
                settings, onOpenExport = { go(SettingsDest.EXPORT, null) }, onOpenPermissions = { go(SettingsDest.PERMISSIONS, null) },
                onDeleteAll, countExpired, back, modifier,
            )
            SettingsDest.EXPORT -> ExportPage(back, modifier)
            SettingsDest.PHONE_CONTROL -> PhoneControlPage(settings, back, modifier)
            SettingsDest.PERSONAL -> PersonalPage(settings, memory, back, modifier)
            SettingsDest.NOTIFICATIONS -> NotificationsPage(settings, resumeTick, back, modifier)
            SettingsDest.VOICE -> VoicePage(settings, back, modifier)
            SettingsDest.DISPLAY -> DisplayPage(settings, theme, back, modifier)
            SettingsDest.ADVANCED -> AdvancedPage(settings, back, modifier)
            SettingsDest.ABOUT -> AboutPage(onOpenLicenses = { go(SettingsDest.LICENSES, null) }, back, modifier)
            SettingsDest.LICENSES -> LicensesPage(onBack = back, modifier = modifier)
            else -> Unit
        }
    }
}

@Composable
private fun MainPage(
    settings: SettingsStore,
    account: AccountInfo,
    model: String,
    theme: ThemeMode,
    resumeTick: Int,
    memory: MemorySettings,
    connectorsSummary: String,
    go: (SettingsDest, String?) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier,
) {
    val c = pu
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    // Only Accessibility is needed; the other permissions are optional and leave the row quiet.
    val accessibilityOff = remember(resumeTick) { !Permissions.status(context, PermissionKey.ACCESSIBILITY).granted }
    val notificationsOn = remember(resumeTick) { Permissions.status(context, PermissionKey.NOTIFICATIONS).granted }
    val quiet by settings.quietHours.collectAsState(QuietHours())
    val voice by settings.voiceLanguage.collectAsState(SettingsStore.DEFAULT_VOICE_LANGUAGE)

    Column(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
    ) {
        if (onBack != null) ScreenBar(tr("Settings", "설정"), onBack) else TabTitle(tr("Settings", "설정"))
        SettingsColumn(Modifier.weight(1f)) {
            SearchField(query, { query = it })
            if (query.isNotBlank()) {
                SearchResults(query, account.mode, go)
                return@SettingsColumn
            }

            Group(Modifier.padding(top = 12.dp)) {
                ProfileRow(memory.personalization, account) { go(SettingsDest.PERSONAL, null) }
            }

            Section(tr("AI", "AI"))
            Group {
                val modelLine = if (account.ready) providerShort(account.mode) + " · " + modelDisplayName(model) else tr("Not connected", "연결 필요")
                NavRow(PuIcons.Cube, tr("AI models", "AI 모델"), modelLine, onClick = { go(SettingsDest.MODELS, null) }, first = true,
                    dot = if (account.ready) null else c.accentText, anchor = "models")
            }

            Section(tr("Connections", "연결"))
            Group {
                NavRow(PuIcons.Plug, tr("Connectors", "커넥터"), null, sub = connectorsSummary.ifEmpty { tr("Google, Notion, MCP servers", "Google, Notion, MCP 서버") }, onClick = { go(SettingsDest.CONNECTORS_BOARD, null) }, first = true)
                NavRow(null, "Skydive", null, sub = tr("Floats over other apps, by voice or typing", "다른 앱 위에 띄워 말이나 글로 쓰기"), onClick = { go(SettingsDest.SKYDIVE_SHEET, null) })
            }

            Section(tr("Safety and data", "보안과 데이터"))
            Group {
                NavRow(PuIcons.Hand, tr("Permissions", "권한"), if (accessibilityOff) tr("Accessibility needed", "접근성 필요") else null,
                    onClick = { go(SettingsDest.PERMISSIONS, null) }, first = true, dot = if (accessibilityOff) c.accentText else null, sub = tr("Phone access, accounts and keys", "폰 접근, 계정과 키"))
                NavRow(PuIcons.Shield, tr("Phone control", "폰 조작"), null, sub = tr("What it asks before doing", "실행 전에 묻는 것"), onClick = { go(SettingsDest.PHONE_CONTROL, null) })
                NavRow(PuIcons.Lock, tr("Privacy and data", "개인정보와 데이터"), null, sub = tr("History, export, delete", "기록 보관, 내보내기, 삭제"), onClick = { go(SettingsDest.PRIVACY, null) })
            }

            Section(tr("App", "앱"))
            Group {
                NavRow(PuIcons.Bell, tr("Notifications", "알림"), when {
                    !notificationsOn -> tr("Off", "꺼짐")
                    quiet.on -> tr("On · quiet ", "켜짐 · 조용히 ") + quietLabel(quiet)
                    else -> tr("On", "켜짐")
                }, onClick = { go(SettingsDest.NOTIFICATIONS, null) }, first = true)
                NavRow(PuIcons.Mic, tr("Voice", "음성"), label(VOICE_LABELS, voice), onClick = { go(SettingsDest.VOICE, null) })
                NavRow(PuIcons.Sun, tr("Display", "화면 표시"), label(THEME_OPTIONS, theme), onClick = { go(SettingsDest.DISPLAY, null) })
                NavRow(PuIcons.Chart, tr("Usage", "사용량"), null, onClick = { go(SettingsDest.USAGE_BOARD, null) }, anchor = "usage")
                NavRow(PuIcons.Gear, tr("Advanced", "고급"), null, onClick = { go(SettingsDest.ADVANCED, null) })
                NavRow(PuIcons.Info, tr("About", "앱 정보"), BuildConfig.VERSION_NAME, mono = true, onClick = { go(SettingsDest.ABOUT, null) })
            }
        }
    }
}

/** "맞춤 설정" at the top: how it talks and what it knows about you, as set now; it opens that page. */
@Composable
private fun ProfileRow(p: Personalization, account: AccountInfo, onClick: () -> Unit) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(c.sunken), contentAlignment = Alignment.Center) {
            Icon(PuIcons.Person, null, tint = c.text, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
            Text(tr("Personalization", "맞춤 설정"), fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(tr("Tone, name, about me", "말투, 호칭, 나에 대해") + " · " + styleSummary(p), fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        ValueText(null)
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    val c = pu
    val focus = LocalFocusManager.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 2.dp)
            .heightIn(min = 42.dp)
            .clip(CircleShape)
            .background(c.sunken)
            .padding(start = 14.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PuIcons.Search, null, tint = c.textSub, modifier = Modifier.size(18.dp))
        Box(Modifier.weight(1f).padding(start = 10.dp, end = 6.dp), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text(tr("Search settings", "설정 검색"), fontSize = 14.5.sp, color = c.textSub, maxLines = 1)
            BasicTextField(
                query, onChange, singleLine = true,
                textStyle = TextStyle(fontFamily = PuSans, fontSize = 14.5.sp, color = c.text),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = tr("Search settings", "설정 검색") },
            )
        }
        if (query.isNotEmpty()) Box(
            Modifier.size(32.dp).clip(CircleShape).clickable(role = Role.Button) { onChange("") }.semantics { contentDescription = tr("Clear", "지우기") },
            contentAlignment = Alignment.Center,
        ) { Icon(PuIcons.Close, null, tint = c.textSub, modifier = Modifier.size(15.dp)) }
    }
}

@Composable
private fun SearchResults(query: String, mode: AuthMode, go: (SettingsDest, String?) -> Unit) {
    val results = remember(query, mode) { SettingsIndex.search(query, SettingsIndex.available(mode)) }
    if (results.isEmpty()) {
        Note(tr("No setting matches ‘$query’.", "‘$query’에 맞는 설정이 없어요."), Modifier.padding(top = 14.dp))
        return
    }
    Section(tr("${results.size} found", "${results.size}개 찾음"))
    Group {
        results.forEachIndexed { i, e ->
            NavRow(PuIcons.Search, e.title, null, sub = e.dest.title(), onClick = { go(e.dest, e.id) }, first = i == 0)
        }
    }
}
