package com.phoneuse.ui.settings

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelMenu
import com.phoneuse.app.ModelOption
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.i18n.tr
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuMono
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/**
 * How a host frames a step of [ConnectFlow]: its title, the back action (null = none on this step) and the body.
 * Settings uses its page bar; the model sheet a small header of its own ([SheetChrome]).
 */
internal typealias ConnectChrome = @Composable (title: String, onBack: (() -> Unit)?, body: @Composable ColumnScope.() -> Unit) -> Unit

/**
 * The step of the connect flow, saved across a trip to the browser: the company list, a company's ways to connect
 * (OpenAI: plan sign-in or API key), one way, then its model.
 */
private sealed interface Step {
    data object Pick : Step
    data class Company(val company: ProviderCompany) : Step
    data class Connect(val mode: AuthMode) : Step
    data class Model(val mode: AuthMode) : Step

    fun save(): String = when (this) {
        Pick -> "pick"
        is Company -> "company:" + company.name
        is Connect -> "connect:" + mode.name
        is Model -> "model:" + mode.name
    }

    companion object {
        fun restore(s: String): Step {
            val mode = AuthMode.entries.firstOrNull { it.name == s.substringAfter(':') }
            val company = ProviderCompany.entries.firstOrNull { it.name == s.substringAfter(':') }
            return when {
                company != null && s.startsWith("company:") -> Company(company)
                mode != null && s.startsWith("connect:") -> Connect(mode)
                mode != null && s.startsWith("model:") -> Model(mode)
                else -> Pick
            }
        }
    }
}

/**
 * Connecting an AI, shared by the model sheet and Settings › AI 모델: pick a provider (what it is and how it
 * connects), then one focused step (ChatGPT sign-in, a pasted key checked with the provider, or a server address),
 * then its model with "이 AI를 기본으로". [start] opens straight on that provider. [onClose] leaves from the first
 * step (null = it has no back, e.g. the sheet while nothing is connected); [onDone] after the last.
 */
@Composable
internal fun ConnectFlow(
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    onAccountChanged: () -> Unit,
    onClose: (() -> Unit)?,
    onDone: () -> Unit,
    chrome: ConnectChrome,
    start: AuthMode? = null,
) {
    val scope = rememberCoroutineScope()
    var saved by rememberSaveable(start) { mutableStateOf((start?.let { Step.Connect(it) } ?: Step.Pick).save()) }
    val step = Step.restore(saved)
    val go: (Step) -> Unit = { saved = it.save() }
    // Back from one way of a company with several goes to its list of ways.
    val back: (() -> Unit)? = when {
        step == Step.Pick || start != null -> onClose
        step is Step.Connect && ProviderCompany.of(step.mode).modes.size > 1 -> ({ go(Step.Company(ProviderCompany.of(step.mode))) })
        else -> ({ go(Step.Pick) })
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    // Bumped on every change made here: connecting an AI that isn't the default leaves [account] as it was.
    var refresh by remember { mutableIntStateOf(0) }
    val changed: () -> Unit = { refresh++; onAccountChanged() }
    val providers by produceState(emptyList<ProviderState>(), account, refresh) { value = runCatching { loadProviders(settings) }.getOrDefault(value) }
    // A new connection becomes the default at once when the current one can't run a task, even if the model step is left.
    val connected: (AuthMode) -> Unit = { mode ->
        scope.launch {
            if (!account.ready || account.mode == mode) settings.setAuthMode(mode)
            changed()
            go(Step.Model(mode))
        }
    }

    when (step) {
        Step.Pick -> chrome(tr("Connect an AI", "AI 연결하기"), back) {
            Note(tr("Connect as many as you like and switch between them from the model menu. Keys stay encrypted on this phone.", "여러 AI를 연결해 두고 모델 메뉴에서 바꿔 쓸 수 있어요. 키는 이 폰 안에 암호화해서 저장해요."))
            Group(Modifier.padding(top = 4.dp)) {
                ProviderCompany.entries.forEachIndexed { i, company ->
                    val visibleModes = company.modes.filter { it != AuthMode.CHATGPT }
                    val ready = visibleModes.filter { m -> providers.firstOrNull { it.mode == m }?.let { it.connected && !it.needsPlanConsent } == true }
                    NameDivider(i == 0)
                    NameRow(
                        company.title, company.blurb,
                        onClick = {
                            val only = visibleModes.singleOrNull()
                            go(
                                when {
                                    only == null -> Step.Company(company)
                                    only in ready -> Step.Model(only)
                                    else -> Step.Connect(only)
                                },
                            )
                        },
                    ) {
                        if (ready.isNotEmpty()) Tag(tr("Connected", "연결됨"), pu.success, pu.successSoft)
                    }
                }
            }
        }
        is Step.Company -> chrome(step.company.title, back) {
            Note(step.company.blurb)
            Group(Modifier.padding(top = 4.dp)) {
                step.company.modes.filter { it != AuthMode.CHATGPT }.forEachIndexed { i, mode ->
                    val p = providers.firstOrNull { it.mode == mode }
                    val ready = p?.connected == true && !p.needsPlanConsent
                    NameDivider(i == 0)
                    NameRow(
                        methodName(mode), methodBlurb(mode),
                        onClick = { go(if (ready) Step.Model(mode) else Step.Connect(mode)) },
                    ) {
                        if (ready) Tag(tr("Connected", "연결됨"), pu.success, pu.successSoft)
                    }
                }
            }
        }
        is Step.Connect -> chrome(if (ProviderCompany.of(step.mode).modes.size > 1) methodName(step.mode) else ProviderCompany.of(step.mode).title, back) {
            val mode = step.mode
            // The server form explains itself.
            if (connectMethod(mode) != ConnectMethod.SERVER) Note(methodBlurb(mode))
            when (connectMethod(mode)) {
                ConnectMethod.SIGN_IN -> Card { ChatGptSignInSection(settings, http, account, onChanged = changed, onSignedIn = { connected(mode) }) }
                ConnectMethod.API_KEY -> ApiKeyStep(mode, settings, http, onSaved = { connected(mode) })
                ConnectMethod.SERVER -> Card { CompatibleServerFields(settings, http, account, onSaved = { connected(mode) }) }
            }
            ProviderCompany.of(mode).noPlanNote?.let { Note(it) }
        }
        is Step.Model -> chrome(tr("Choose a model", "모델 고르기"), back) {
            ModelStep(step.mode, settings, http, account, changed, onDone)
        }
    }
}

/**
 * A provider or a way to connect in a list: its name and a quiet line, no mark, and [end] (a tag) on the far side.
 * Rows of names only line up with the group's edge, so its dividers do too ([NameDivider]).
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun NameRow(title: String, sub: String?, onClick: (() -> Unit)?, anchor: String? = null, end: (@Composable () -> Unit)? = null) {
    // A settings search result that lands here scrolls to the row and lights it briefly, as [SettingRow] does.
    val lit = anchor != null && anchor == LocalSettingsTarget.current
    val flash = remember(lit) { androidx.compose.animation.core.Animatable(if (lit) 1f else 0f) }
    val requester = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    if (lit) LaunchedEffect(anchor) {
        kotlinx.coroutines.delay(120)
        requester.bringIntoView()
        kotlinx.coroutines.delay(500)
        flash.animateTo(0f, androidx.compose.animation.core.tween(1400))
    }
    Row(
        Modifier.fillMaxWidth()
            .bringIntoViewRequester(requester)
            .background(pu.text.copy(alpha = 0.09f * flash.value))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontSize = 15.sp, lineHeight = 20.sp, color = pu.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!sub.isNullOrBlank()) Text(sub, Modifier.padding(top = 1.dp), fontSize = 12.5.sp, lineHeight = 17.sp, color = pu.textSub, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        end?.invoke()
    }
}

@Composable
internal fun NameDivider(first: Boolean) {
    if (!first) Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 14.dp).height(1.dp).background(pu.line))
}

/** The small frame of a flow inside a bottom sheet: a back arrow and title, then the scrolling body. */
@Composable
internal fun SheetChrome(title: String, onBack: (() -> Unit)?, body: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconBtn(PuIcons.Back, tr("Back", "뒤로"), onBack, iconSize = 20.dp) else Spacer(Modifier.width(14.dp))
            Text(title, Modifier.weight(1f).semantics { heading() }, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold, color = pu.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 28.dp), content = body)
    }
}

/**
 * A provider's API key: where to get one, the field (paste, show/hide), and "연결하기", which checks the key with the
 * provider's own model list before saving it. A network failure offers to save it anyway; a refused key does not.
 */
@Composable
internal fun ApiKeyStep(mode: AuthMode, settings: SettingsStore, http: OkHttpClient, onSaved: () -> Unit) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var key by remember(mode) { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var offerAnyway by remember { mutableStateOf(false) }
    val save: (Boolean) -> Unit = { check ->
        val entered = key.trim()
        error = null
        offerAnyway = false
        checking = true
        scope.launch {
            try {
                if (check) {
                    val listed = try {
                        ModelProviders.listModels(mode, entered, http)
                    } catch (e: com.phoneuse.model.ModelException) {
                        val rejected = ModelProviders.keyRejected(e)
                        error = if (rejected) tr("${providerName(mode)} didn't accept this key. Check that it was copied whole.", "${providerName(mode)}에서 이 키를 받지 않았어요. 키 전체를 복사했는지 확인해 주세요.")
                        else if (e.status == null) tr("Couldn't reach ${providerName(mode)}. Check the network.", "${providerName(mode)}에 연결하지 못했어요. 네트워크를 확인해 주세요.")
                        else tr("Couldn't check the key: ", "키를 확인하지 못했어요: ") + (e.message ?: "").take(120)
                        offerAnyway = !rejected
                        return@launch
                    } catch (e: java.io.IOException) {
                        error = tr("Couldn't reach ${providerName(mode)}. Check the network.", "${providerName(mode)}에 연결하지 못했어요. 네트워크를 확인해 주세요.")
                        offerAnyway = true
                        return@launch
                    }
                    settings.rememberListedModels(mode, listed)
                    ModelCatalogs.put(mode, listed)
                } else {
                    ModelCatalogs.forget(mode)
                }
                settings.setProviderKey(mode, entered)
                if (settings.providerKey(mode).first() != entered) {
                    error = tr("Couldn't read back the saved key. Try again.", "저장한 키를 다시 읽지 못했어요. 다시 시도해 주세요.")
                    return@launch
                }
                key = ""
                onSaved()
            } finally {
                checking = false
            }
        }
    }
    Card {
        CardTitle(tr("Paste your ${providerName(mode)} API key", "${providerName(mode)} API 키를 붙여 넣어 주세요"))
        keyPageUrl(mode)?.let { url ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                SmallBody(tr("Get a key at ", "키 받는 곳: "))
                Text(
                    keyPageHost(mode).orEmpty() + " ↗",
                    Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }.padding(horizontal = 2.dp, vertical = 4.dp),
                    fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text,
                    textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(14.dp)).background(c.surface).padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).padding(vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (key.isEmpty()) Text(ModelProviders.keyHint(mode), fontSize = 14.5.sp, color = c.textSub, maxLines = 1)
                BasicTextField(
                    key, { key = it; error = null; offerAnyway = false },
                    enabled = !checking, singleLine = true,
                    visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    textStyle = TextStyle(fontFamily = PuMono, fontSize = 14.sp, lineHeight = 20.sp, color = c.text),
                    cursorBrush = SolidColor(c.text),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = tr("API key", "API 키") },
                )
            }
            if (key.isEmpty()) {
                Text(
                    tr("Paste", "붙여넣기"),
                    Modifier.clip(CircleShape).clickable(role = Role.Button) {
                        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                        clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()?.let { key = it; error = null }
                    }.padding(horizontal = 10.dp, vertical = 8.dp),
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.text,
                )
            } else {
                Text(
                    if (shown) tr("Hide", "숨기기") else tr("Show", "보기"),
                    Modifier.clip(CircleShape).clickable(role = Role.Button) { shown = !shown }.padding(horizontal = 10.dp, vertical = 8.dp),
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = c.textSub,
                )
            }
        }
        error?.let { SmallBody(it, c.danger) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            if (offerAnyway) ChipButton(tr("Save anyway", "그래도 저장"), { save(false) }, enabled = !checking)
            ChipButton(if (checking) tr("Checking…", "확인 중…") else tr("Connect", "연결하기"), { save(true) }, kind = ChipKind.PRIMARY, enabled = key.isNotBlank() && !checking)
        }
    }
    Note(tr("The key is checked with ${providerName(mode)}, then kept encrypted on this phone.", "키는 ${providerName(mode)}에 확인한 뒤 이 폰 안에 암호화해서 저장해요."))
}

private const val AUTO_PICK = "\u0000auto"

/** After connecting: the provider's models with the recommended one picked, and "이 AI를 기본으로" on. */
@Composable
private fun ModelStep(
    mode: AuthMode,
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    onAccountChanged: () -> Unit,
    onDone: () -> Unit,
) {
    val c = pu
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    val options by produceState<List<ModelOption>?>(null, mode) {
        val listed = try {
            ModelCatalogs.load(settings, http, mode)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = catalogError(e, mode)
            ModelCatalogs.cached(mode)
        }
        value = menuOptions(settings, mode, listed, inUse = false)
    }
    val detail by produceState("", account) { value = runCatching { loadProviders(settings).first { it.mode == mode }.detail }.getOrDefault("") }
    var pick by rememberSaveable(mode) { mutableStateOf<String?>(null) }
    val list = options.orEmpty().let { o -> pick?.takeIf { it != AUTO_PICK && o.none { x -> x.model == it } }?.let { o + ModelOption(it, it, false) } ?: o }
    val chosen: ModelOption? = when (val p = pick) {
        null -> ModelMenu.recommended(list)
        AUTO_PICK -> list.firstOrNull { it.auto }
        else -> list.firstOrNull { it.model == p }
    }
    // Only a choice when another AI can already run tasks; otherwise this one is the default anyway.
    val canKeepOther = account.ready && account.mode != mode
    var makeDefault by rememberSaveable(mode) { mutableStateOf(true) }
    if (mode == AuthMode.CHATGPT) LaunchedEffect(Unit) { settings.claimPlanWelcome() }

    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(c.successSoft), contentAlignment = Alignment.Center) {
            Icon(PuIcons.Check, null, tint = c.success, modifier = Modifier.size(16.dp))
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(tr("${providerName(mode)} connected", "${providerName(mode)} 연결됨"), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.text)
            if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, lineHeight = 16.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (mode == AuthMode.CHATGPT) {
        Note(tr("Requests in this app use your ChatGPT plan. The model menu shows its 5-hour and weekly usage. ", "이 앱의 요청은 ChatGPT 요금제 사용량을 써요. 5시간·주간 사용량은 모델 메뉴에서 볼 수 있어요. ") + backgroundUseNote())
    }
    Section(tr("Model", "모델"))
    Group(Modifier.padding(4.dp)) {
        val o = options
        if (o == null) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Spinner()
                Spacer(Modifier.width(8.dp))
                Text(tr("Loading models…", "모델 목록을 불러오는 중…"), fontSize = 13.sp, color = c.textSub)
            }
        } else {
            ModelOptionList(
                list,
                selectedOf = { chosen != null && it.model == chosen.model },
                onPick = { pick = it.model ?: AUTO_PICK },
                onCustom = { pick = it },
                error = error,
                customFirst = list.isEmpty(),
            )
        }
    }
    if (canKeepOther) {
        Spacer(Modifier.height(10.dp))
        Group {
            SwitchRow(PuIcons.Check, tr("Use this AI by default", "이 AI를 기본으로"), tr("Chats and routines use it from now on", "이제부터 채팅과 루틴이 이 AI를 써요"), makeDefault, first = true) { makeDefault = it }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.End) {
        ChipButton(tr("Done", "완료"), {
            val model = chosen ?: return@ChipButton
            scope.launch {
                if (makeDefault || !canKeepOther) settings.useModel(mode, model.model) else settings.setModel(model.model.orEmpty(), mode)
                onAccountChanged()
                onDone()
            }
        }, kind = ChipKind.PRIMARY, enabled = chosen != null)
    }
}
