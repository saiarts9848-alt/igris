package com.phoneuse.ui.routines

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.agent.ModelRetry
import com.phoneuse.app.AppGraph
import com.phoneuse.i18n.tr
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelOptions
import com.phoneuse.routine.Routine
import com.phoneuse.routine.PlaceEdge
import com.phoneuse.routine.RoutineDraft
import com.phoneuse.routine.RoutinePermissions
import com.phoneuse.routine.RoutineSuggester
import com.phoneuse.routine.RoutineSuggestion
import com.phoneuse.routine.RoutineSystem
import com.phoneuse.routine.RoutineTemplate
import com.phoneuse.routine.RoutineText
import com.phoneuse.routine.Trigger
import com.phoneuse.routine.TriggerKind
import com.phoneuse.ui.cards.PermissionCardView
import com.phoneuse.ui.cards.rememberCardActionRunner
import com.phoneuse.ui.theme.GroupShape
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuSwitch
import com.phoneuse.ui.theme.ScreenBar
import com.phoneuse.ui.theme.TabTitle
import com.phoneuse.ui.theme.floating
import com.phoneuse.ui.theme.pu
import com.phoneuse.ui.theme.scrollFade
import java.time.ZonedDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** How long the one suggestion call may take. */
private const val SUGGEST_TIMEOUT_MS = 60_000L

/**
 * Board Routines: the sentence box (drafted by the model in the builder, see [RoutineComposer]), "틀에서 시작하기"
 * (a few fill-in starts, no model call, see [RoutineTemplate]), "맞춤 추천" (three suggestions from the user's model,
 * only on a tap) and the routines, each a title, a "언제 → 무엇" line and its switch. Tapping a routine opens the
 * builder. [resumeTick] re-reads permissions when the user comes back from settings.
 */
@Composable
fun RoutinesScreen(
    onBack: (() -> Unit)?,
    /**
     * Kept for the caller's signature: the sentence used to go to a new chat (make_routine). It is now drafted
     * in the builder with the model directly, so this is no longer called.
     */
    @Suppress("UNUSED_PARAMETER") onMakeFromSentence: (String) -> Boolean,
    onOpenConversation: (Long) -> Unit,
    resumeTick: Int,
    modifier: Modifier = Modifier,
) {
    val c = pu
    val context = LocalContext.current
    val system = remember(context) { RoutineSystem.get(context) }
    val scope = rememberCoroutineScope()
    val routines by system.store.routines.collectAsState()
    val placesOk = remember(context) { system.geofences.available() }
    var editing by remember { mutableStateOf<RoutineDraft?>(null) }
    // The sentence the builder drafts from as it opens; null for a template, a suggestion and editing.
    var request by remember { mutableStateOf<String?>(null) }
    var sentence by rememberSaveable { mutableStateOf("") }
    var template by remember { mutableStateOf<RoutineTemplate?>(null) }
    // "맞춤 추천": the last suggestions, and the one the builder is open for (removed once it is saved).
    var suggestions by remember { mutableStateOf<List<RoutineSuggestion>>(emptyList()) }
    var suggesting by remember { mutableStateOf(false) }
    var suggestError by remember { mutableStateOf<String?>(null) }
    var openSuggestion by remember { mutableStateOf<RoutineSuggestion?>(null) }
    // After a permission is allowed, register geofences again instead of starting an agent run.
    val onCardAction = rememberCardActionRunner { system.changed() }
    val placesPaused by system.store.paused.collectAsState()
    // Back from Settings (a permission or location turned on there): register geofences if anything changed.
    LaunchedEffect(resumeTick) { system.changed() }

    fun suggest() {
        if (suggesting) return
        suggesting = true
        suggestError = null
        scope.launch {
            val result: Pair<List<RoutineSuggestion>?, String?> = try {
                val backend = AppGraph.runner.resolveBackend()
                if (backend == null) {
                    null to tr("Connect a model in Settings first, then try again.", "먼저 설정에서 모델을 연결한 뒤 다시 시도해 주세요.")
                } else {
                    val signals = withContext(Dispatchers.IO) {
                        RoutineSuggester.signals(
                            memories = AppGraph.memories.observe().first(),
                            memoryOn = AppGraph.settings.memoryEnabled.first(),
                            routines = routines,
                            conversations = AppGraph.chats.conversations().first(),
                        )
                    }
                    // The plan's light model when it has one, at low effort: a few hundred tokens, once per tap.
                    val model = backend.client(ModelOptions(backend.selection.quick, fast = false, effort = com.phoneuse.app.SettingsStore.reasoningEffort(backend.mode)), AppGraph.http)
                    try {
                        val list = withTimeout(SUGGEST_TIMEOUT_MS) {
                            withContext(Dispatchers.IO) { RoutineSuggester.suggest(model, signals, routines.map { it.title }, ZonedDateTime.now()) }
                        }
                        if (list.isEmpty()) null to tr("Couldn't come up with suggestions. Please try again.", "추천을 만들지 못했어요. 다시 시도해 주세요.") else list to null
                    } finally {
                        model.endRun()
                    }
                }
            } catch (e: TimeoutCancellationException) {
                null to tr("The model took too long. Please try again.", "모델 응답이 너무 오래 걸려요. 다시 시도해 주세요.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelException) {
                null to ModelRetry.message(e)
            } catch (e: Exception) {
                null to tr("Couldn't come up with suggestions. Please try again.", "추천을 만들지 못했어요. 다시 시도해 주세요.")
            }
            suggesting = false
            result.first?.let { suggestions = it }
            suggestError = result.second
        }
    }

    editing?.let { draft ->
        BackHandler { editing = null; openSuggestion = null }
        RoutineBuilderScreen(
            initial = draft,
            placesSupported = placesOk,
            onClose = { editing = null; openSuggestion = null },
            onSaved = {
                openSuggestion?.let { s -> suggestions = suggestions - s }
                openSuggestion = null
                editing = null
            },
            modifier = modifier,
            request = request,
        )
        return
    }

    template?.let { t ->
        TemplateDialog(
            t,
            onDismiss = { template = null },
            onDone = { draft ->
                template = null
                request = null
                editing = draft
            },
        )
    }

    Column(
        modifier
            .fillMaxSize()
            .background(c.bg)
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
    ) {
        if (onBack != null) ScreenBar(tr("Routines", "루틴"), onBack) else TabTitle(tr("Routines", "루틴"))
        LazyColumn(
            Modifier.fillMaxSize().scrollFade(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "input") {
                SentenceBox(sentence, { sentence = it }) {
                    val text = sentence.trim()
                    if (text.isNotEmpty()) {
                        request = text
                        editing = RoutineDraft()
                        sentence = ""
                    }
                }
            }
            system.store.brokenAside?.let { aside ->
                item(key = "broken") {
                    Text(system.brokenText(aside), Modifier.padding(horizontal = 8.dp, vertical = 8.dp), fontSize = 15.sp, lineHeight = 22.sp, color = c.textSub)
                }
            }
            item(key = "templates") {
                Column {
                    Caption(tr("Start from a template", "틀에서 시작하기"))
                    TemplateGrid(RoutineTemplate.entries.filter { it != RoutineTemplate.ARRIVE || placesOk }) { template = it }
                }
            }
            item(key = "suggest") {
                SuggestSection(
                    suggestions = suggestions,
                    loading = suggesting,
                    error = suggestError,
                    onSuggest = ::suggest,
                    onAdd = { s ->
                        openSuggestion = s
                        request = null
                        editing = s.draft
                    },
                    appName = { appLabel(context, it) },
                )
            }
            if (routines.isNotEmpty()) {
                item(key = "mine") { Caption(tr("My routines", "내 루틴")) }
            }
            items(routines, key = { "r${it.id}" }) { r ->
                // Re-read with resumeTick: the user may have just granted a permission in settings.
                val missing = remember(r, resumeTick) { if (r.enabled) system.missingPermission(r) else null }
                // A routine that cannot fire even so (accessibility service off, location off) says why.
                val warning = remember(r, resumeTick, placesPaused) { if (r.enabled) system.warning(r) else null }
                Column {
                    RoutineRow(
                        r,
                        placesOk = placesOk,
                        onToggle = { on ->
                            scope.launch {
                                if (!system.edit { update(r.id) { it.copy(enabled = on) } }) Toast.makeText(context, tr("Couldn't save", "저장하지 못했어요"), Toast.LENGTH_SHORT).show()
                            }
                        },
                        onOpen = { request = null; editing = RoutineDraft.from(r) },
                        onOpenConversation = r.conversationId?.let { id -> { onOpenConversation(id) } },
                    )
                    if (warning != null && (r.trigger !is Trigger.Place || placesOk)) {
                        Text(warning, Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp), fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
                    }
                    if (missing != null && (r.trigger !is Trigger.Place || placesOk)) {
                        Column(Modifier.padding(top = 6.dp)) {
                            PermissionCardView(missing, onCardAction)
                            if (missing.label == RoutinePermissions.ALWAYS_LABEL) {
                                Text(RoutinePermissions.ALWAYS_HINT, Modifier.padding(4.dp), fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A small muted heading over a part of the screen. */
@Composable
private fun Caption(text: String) {
    Text(
        text,
        Modifier.padding(start = 8.dp, end = 8.dp, top = 14.dp, bottom = 8.dp).semantics { heading() },
        fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = pu.textSub,
    )
}

@Composable
private fun SentenceBox(value: String, onChange: (String) -> Unit, onMake: () -> Unit) {
    val c = pu
    val shape = RoundedCornerShape(30.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .floating(shape)
            .clip(shape)
            .background(c.surface)
            .padding(start = 20.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(end = 8.dp), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(tr("Describe a routine in your own words", "원하는 루틴을 말로 적어 보세요"), fontSize = 16.sp, lineHeight = 22.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            androidx.compose.foundation.text.BasicTextField(
                value,
                onChange,
                singleLine = true,
                textStyle = androidx.compose.ui.text.TextStyle(fontFamily = com.phoneuse.ui.theme.PuSans, fontSize = 16.sp, color = c.text),
                cursorBrush = SolidColor(c.text),
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            )
        }
        PuButton(tr("Draft", "만들기"), onMake, height = 44.dp, fontSize = 14, enabled = value.isNotBlank())
    }
}

private fun RoutineTemplate.icon(): ImageVector = when (this) {
    RoutineTemplate.AT_TIME -> PuIcons.Clock
    RoutineTemplate.ARRIVE -> PuIcons.Pin
    RoutineTemplate.NOTIFICATION -> PuIcons.Bell
    RoutineTemplate.DEVICE -> PuIcons.Plug
}

/** The templates two to a row: quiet tiles, an icon, the name and what it asks for. */
@Composable
private fun TemplateGrid(templates: List<RoutineTemplate>, onPick: (RoutineTemplate) -> Unit) {
    val c = pu
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (pair in templates.chunked(2)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (t in pair) {
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(20.dp))
                            .background(c.bubble)
                            .clickable(role = Role.Button, onClickLabel = tr("Start from this", "이 틀로 시작")) { onPick(t) }
                            .heightIn(min = 76.dp)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Icon(t.icon(), null, tint = c.textSub, modifier = Modifier.size(18.dp))
                        Text(t.label, Modifier.padding(top = 8.dp), fontSize = 14.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.hint, fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

/** "맞춤 추천": what it uses in one muted line, the button, then up to three suggestions with "추가". */
@Composable
private fun SuggestSection(
    suggestions: List<RoutineSuggestion>,
    loading: Boolean,
    error: String?,
    onSuggest: () -> Unit,
    onAdd: (RoutineSuggestion) -> Unit,
    appName: (String) -> String?,
) {
    val c = pu
    Column {
        Caption(tr("Suggested for you", "맞춤 추천"))
        Column(
            Modifier.fillMaxWidth().clip(GroupShape).background(c.bubble).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr(
                        "Sends your connected model only your confirmed memories, routine names and recent chat titles.",
                        "연결된 모델에 확인된 기억, 루틴 이름, 최근 대화 제목만 보내요.",
                    ),
                    Modifier.weight(1f).padding(end = 10.dp),
                    fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub,
                )
                PuButton(
                    if (suggestions.isEmpty()) tr("Suggest", "추천 받기") else tr("Again", "다시 추천"),
                    onSuggest,
                    height = 38.dp,
                    fontSize = 13,
                    maxLines = 1,
                    enabled = !loading,
                    loading = loading,
                )
            }
            if (error != null && !loading) Text(error, fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
            for (s in suggestions) SuggestionRow(s, { onAdd(s) }, appName)
        }
    }
}

@Composable
private fun SuggestionRow(s: RoutineSuggestion, onAdd: () -> Unit, appName: (String) -> String?) {
    val c = pu
    val routine = remember(s) { (s.draft.toRoutineOrNull()) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(c.surface).padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(s.title, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val line = routine?.let { RoutineText.summary(it, appName) } ?: s.draft.sketchWhen()
            Text(line, fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
            s.why?.let { Text(it, fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        Text(
            tr("Add", "추가"),
            Modifier.clip(RoundedCornerShape(16.dp)).clickable(role = Role.Button, onClickLabel = tr("Review and add", "확인하고 추가"), onClick = onAdd)
                .heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 10.dp),
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = c.text,
        )
    }
}

/** The draft as a routine for its summary line; a place not picked yet has no routine. */
private fun RoutineDraft.toRoutineOrNull(): Routine? =
    (toRoutine() as? com.phoneuse.routine.RoutineParse.Ok)?.routine

/** A draft's "when" without checks (a place named but not picked). */
private fun RoutineDraft.sketchWhen(): String = when (trigger) {
    TriggerKind.PLACE -> (
        if (edge == PlaceEdge.EXIT) tr("When I leave ${placeName}", "${placeName}${RoutineText.objectParticle(placeName)} 떠나면") else tr("When I arrive at ${placeName}", "${placeName}에 도착하면")
    ) + " → " + effectivePrompt.take(40)
    else -> effectivePrompt.take(40)
}

/**
 * One routine: the title, "언제 → 무엇" on one muted line and the switch. Tapping opens the builder. The last run
 * shows only when it failed, as a small muted line (with the conversation one tap away).
 */
@Composable
private fun RoutineRow(
    r: Routine,
    placesOk: Boolean,
    onToggle: (Boolean) -> Unit,
    onOpen: () -> Unit,
    onOpenConversation: (() -> Unit)?,
) {
    val c = pu
    val context = LocalContext.current
    val unsupported = r.trigger is Trigger.Place && !placesOk
    val active = r.enabled && !unsupported
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(c.bubble)
            .clickable(role = Role.Button, onClickLabel = tr("Edit routine", "루틴 고치기"), onClick = onOpen)
            .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                r.title, fontSize = 16.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp, fontWeight = FontWeight.Bold,
                color = if (active) c.text else c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                RoutineText.summary(r) { appLabel(context, it) },
                Modifier.padding(top = 2.dp),
                fontSize = 13.5.sp, lineHeight = 19.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (unsupported) {
                Text(tr("Needs Google Play services on this device", "이 기기에선 Google Play 서비스가 있어야 해요"), Modifier.padding(top = 2.dp), fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub)
            } else if (RoutineText.failed(r.lastResult)) {
                Text(
                    tr("Last run: ", "마지막 실행: ") + r.lastResult.orEmpty(),
                    Modifier.padding(top = 2.dp).then(if (onOpenConversation != null) Modifier.clickable(role = Role.Button, onClick = onOpenConversation) else Modifier),
                    fontSize = 12.5.sp, lineHeight = 17.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PuSwitch(
            active,
            onToggle,
            tr("${r.title} routine ${if (r.enabled) "on" else "off"}", "${r.title} 루틴 ${if (r.enabled) "켜짐" else "꺼짐"}"),
            enabled = !unsupported,
        )
    }
}

/** The app's name for [pkg], or null when it is not installed. */
internal fun appLabel(context: Context, pkg: String): String? = try {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (e: Exception) {
    null
}

/** Launchable apps as (label, package), by label. */
internal fun launchableApps(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(main, 0)
        .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        .filter { it.second != context.packageName }
        .distinctBy { it.second }
        .sortedBy { it.first }
}
