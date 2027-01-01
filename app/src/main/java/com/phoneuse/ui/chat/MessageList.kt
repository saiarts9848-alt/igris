package com.phoneuse.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.AppGraph
import com.phoneuse.app.ReadAloud
import com.phoneuse.cards.CardAction
import com.phoneuse.chat.ChatMessage
import com.phoneuse.chat.ForgottenMemory
import com.phoneuse.chat.MemoryRef
import com.phoneuse.chat.MessageRole
import com.phoneuse.chat.ReplyExtras
import com.phoneuse.chat.StepLog
import com.phoneuse.i18n.tr
import com.phoneuse.notify.NotifyText
import com.phoneuse.ui.cards.ResultCard
import com.phoneuse.ui.cards.rememberCardActionRunner
import com.phoneuse.ui.cards.cardKey
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.pu

internal data class MessageRow(val key: String, val message: ChatMessage?)

/** The live reply and the answer that replaces it share the request's key, including after recreation. */
internal fun messageRows(messages: List<ChatMessage>, live: Boolean): List<MessageRow> = buildList {
    var request: ChatMessage? = null
    for (message in messages) {
        val key = if (message.role == MessageRole.ASSISTANT && request?.conversationId == message.conversationId) "reply-${request.id}" else "message-${message.id}"
        add(MessageRow(key, message))
        request = message.takeIf { message.role == MessageRole.USER }
    }
    if (live && request != null) add(MessageRow("reply-${request.id}", null))
}.asReversed()

/**
 * The conversation, newest at the bottom. Uses a reversed layout so the newest content stays anchored
 * above the composer while the keyboard opens or an answer streams in.
 */
@Composable
fun MessageList(
    messages: List<ChatMessage>,
    live: Boolean,
    streaming: String,
    liveSteps: List<StepLog>,
    state: LazyListState,
    modifier: Modifier = Modifier,
    current: Long? = null,
    titles: Map<Long, String> = emptyMap(),
    onContinue: ((Long) -> Unit)? = null,
    onOlder: (() -> Unit)? = null,
    /** A card button that needs the agent: its text, sent to the card's own topic [owner]. */
    onCardPrompt: (owner: Long, text: String) -> Unit = { _, _ -> },
    liveWebSearch: ReplyExtras = ReplyExtras.NONE,
    /** Ids of the memories that still exist (null until known); a "기억했어요" line whose memory is gone shows as undone. */
    memoryIds: Set<Long>? = null,
    onForgetMemory: (Long) -> Unit = {},
    memoryTexts: Set<String>? = null,
    onRestoreMemory: (ForgottenMemory) -> Unit = {},
    onOpenMemory: () -> Unit = {},
    /** Room for the floating top bar the messages scroll under. */
    topPadding: Dp = 12.dp,
) {
    val context = LocalContext.current
    // Local actions (dial, directions, a link, copy, share, a permission) run from any card in the timeline. One that
    // needs the agent goes to the topic of the card it came from, where that card's context is; a permission granted
    // later (back from the system dialog) carries on in the topic of the card that asked for it.
    var promptOwner by rememberSaveable { mutableStateOf<Long?>(null) }
    val runCard = rememberCardActionRunner { text -> promptOwner?.let { onCardPrompt(it, text) } }
    val actionsFor: (Long) -> (CardAction) -> Unit = remember(runCard) {
        { owner -> { action -> promptOwner = owner; runCard(action) } }
    }
    // Prompt buttons work only on the newest card of their kind in their own topic (CardStaleness).
    val superseded = remember(messages) {
        messages.groupBy { it.conversationId }.values.flatMapTo(HashSet()) { com.phoneuse.cards.CardStaleness.superseded(it) }
    }
    val diagnosticControls = com.phoneuse.chat.diagnosticsEnabled(androidx.compose.ui.platform.LocalContext.current)
    val rows = remember(messages, live) { messageRows(messages, live) }
    LazyColumn(
        modifier = modifier,
        state = state,
        reverseLayout = true,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = topPadding, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.Bottom),
    ) {
        items(rows.size, key = { rows[it].key }) { index ->
            val m = rows[index].message
            val older = rows.getOrNull(index + 1)?.message
            Column(Modifier.fillMaxWidth()) {
                // One conversation for the user: a quiet time line where a new piece of work began, no topic titles.
                if (m != null && older != null && m.createdAt - older.createdAt >= 30 * 60_000L) {
                    Text(
                        android.text.format.DateUtils.formatDateTime(context, m.createdAt, android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_ALL),
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        color = pu.textSub, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
                val routine = if (m?.role == MessageRole.USER && m.attachments.isEmpty()) RoutineRunLine.title(m.text) else null
                if (m?.role == MessageRole.USER && m.attachments.isEmpty() && com.phoneuse.skydive.SkydiveStart.isStart(m.text)) {
                    SkydiveStartLine()
                } else if (routine != null) {
                    EventLine(RoutineRunLine.text(routine))
                } else if (m?.role == MessageRole.USER) {
                    UserMessage(m)
                } else {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        AgentLine(m?.createdAt)
                        val steps = m?.steps ?: liveSteps
                        // The runner may clear its live rows before the database publishes the saved reply.
                        val panelState = rememberSaveableStateHolder()
                        if (steps.isNotEmpty()) panelState.SaveableStateProvider("steps") { StepsPanel(steps, live = m == null, diagnosticControls) }
                        if (diagnosticControls && m != null) RunExportButton(messages.filter { it.conversationId == m.conversationId }, m)
                        if (m == null) LiveAnswer(streaming, liveWebSearch)
                        else AssistantMessage(m, actionsFor(m.conversationId), memoryIds, onForgetMemory, onOpenMemory, memoryTexts, onRestoreMemory, superseded)
                    }
                }
            }
        }
        if (onOlder != null) item(key = "older") {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(tr("Earlier messages", "이전 메시지 더 보기"), color = pu.textSub, fontSize = 14.sp,
                    modifier = Modifier.clickable(role = Role.Button, onClick = onOlder).padding(14.dp))
            }
        }
    }
}

fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("OpenPhoneUse", text))
    // Android 13+ shows its own confirmation.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, tr("Copied", "복사했어요"), Toast.LENGTH_SHORT).show()
}

/** Long-press copies [text]; no ripple, so it does not flash the whole answer. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.copyOnLongPress(text: String): Modifier {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    return this
        .combinedClickable(
            interactionSource = interaction,
            indication = null,
            onClick = {},
            onLongClickLabel = tr("Copy", "복사"),
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                copyToClipboard(context, text)
            },
        )
}

/** An answer; long-press opens 복사 and 소리 내어 읽기 (읽기 멈추기 while it is being read). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AnswerText(text: String) {
    val c = pu
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    val speaking by ReadAloud.speaking.collectAsState()
    Box(Modifier.fillMaxWidth().padding(end = BubbleInset)) {
        MarkdownText(
            text,
            Modifier
                .clip(AgentShape)
                .background(c.agentBubble)
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                    onLongClickLabel = tr("Copy or read aloud", "복사 또는 소리 내어 읽기"),
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menu = true
                    },
                )
                .padding(horizontal = 18.dp, vertical = 13.dp),
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = c.surface, shape = RoundedCornerShape(20.dp)) {
            DropdownMenuItem(text = { Text(tr("Copy", "복사"), color = c.text) }, onClick = {
                menu = false
                copyToClipboard(context, NotifyText.plain(text).ifBlank { text })
            })
            DropdownMenuItem(text = { Text(if (speaking) tr("Stop reading", "읽기 멈추기") else tr("Read aloud", "소리 내어 읽기"), color = c.text) }, onClick = {
                menu = false
                if (speaking) ReadAloud.stop() else ReadAloud.speak(context, text, AppGraph.voiceLanguage.value?.tag)
            })
        }
    }
}

/** Both sides of the conversation: round, with the corner nearest the speaker drawn in. */
private val BubbleShape = RoundedCornerShape(22.dp)
private val AgentShape = RoundedCornerShape(18.dp)

/** What an answer leaves free on the far side, so the two sides stay apart. */
internal val BubbleInset = 20.dp

/** Who answers and when, above each answer: the agent's small face, its name and the time. */
@Composable
private fun AgentLine(at: Long?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        com.phoneuse.ui.theme.Buddy(24.dp)
        Text("Igris", fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold, color = pu.text)
        if (at != null) Text(
            android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(at)),
            fontSize = 12.sp, lineHeight = 17.sp, color = pu.textSub,
        )
    }
}

/** A user message: its photos and files (if any) above the text bubble. */
@Composable
private fun UserMessage(m: ChatMessage) {
    if (m.attachments.isEmpty()) return UserBubble(m.text)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        UserAttachments(m.attachments)
        if (m.text.isNotBlank()) UserBubble(m.text)
    }
}

@Composable
fun UserBubble(text: String) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text,
            modifier = Modifier
                .widthIn(max = maxWidth * 0.80f)
                .clip(BubbleShape)
                .background(pu.userBubble)
                .copyOnLongPress(text)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            fontSize = 16.sp,
            lineHeight = 24.sp,
            color = pu.onUserBubble,
        )
    }
}

@Composable
private fun AssistantMessage(
    m: ChatMessage,
    onCardAction: (com.phoneuse.cards.CardAction) -> Unit,
    memoryIds: Set<Long>?,
    onForgetMemory: (Long) -> Unit,
    onOpenMemory: () -> Unit,
    memoryTexts: Set<String>?,
    onRestoreMemory: (ForgottenMemory) -> Unit,
    superseded: Set<com.phoneuse.cards.CardStaleness.CardAt> = emptySet(),
) {
    val context = LocalContext.current
    // An older card of a kind shown again later: its prompt would be read against the newer card.
    val olderCardAction: (com.phoneuse.cards.CardAction) -> Unit = { action ->
        if (action is com.phoneuse.cards.CardAction.Prompt) {
            Toast.makeText(
                context,
                tr("A newer card of this kind is below. Use that one, or say which one you mean", "아래에 더 새 카드가 있어요. 그 카드를 쓰거나 어느 것인지 말해 주세요"),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            onCardAction(action)
        }
    }
    // Board ChatMemory: the memories this answer drew on, then what it saved, both above the answer.
    if (m.extras.usedMemories.isNotEmpty()) UsedMemoryChips(m.extras.usedMemories, onOpenMemory)
    if (m.extras.remembered.isNotEmpty() || m.extras.forgotten.isNotEmpty()) {
        MemoryFold(m.extras.remembered, m.extras.forgotten, memoryIds, memoryTexts, onForgetMemory, onRestoreMemory, onOpenMemory)
    }
    // A Skydive reply that said several things: the last is the answer, the earlier ones fold above it.
    val spoken = m.extras.spoken
    if (spoken.size > 1) {
        SpokenFold(spoken.dropLast(1))
        AnswerText(spoken.last())
    } else if (m.text.isNotBlank()) {
        AnswerText(m.text)
    }
    // The ChatGPT plan's usage limit: the one thing to do next is in its usage settings.
    if (m.extras.planUsageLimit) {
        PuButton(
            tr("Manage usage", "사용량 관리"),
            { onCardAction(CardAction.OpenUrl(com.phoneuse.auth.PlanConfig.MANAGE_USAGE_URL)) },
            fontSize = 15,
        )
    }
    // Result cards from show_card, in the order the agent produced them.
    // Keyed by message and position, so a card keeps its selection when it scrolls away and back.
    m.cards.forEachIndexed { i, card ->
        val key = cardKey(m.id, i)
        val action = if (com.phoneuse.cards.CardStaleness.promptsAllowed(superseded, m.id, i)) onCardAction else olderCardAction
        ResultCard(card, action, Modifier.padding(top = 4.dp), stateKey = key)
    }
    // Web search: the cited pages and reported queries open from under the answer; a bare count is a plain line.
    val search = remember(m.extras, m.cards) { searchSummary(m.extras, m.cards) }
    if (search.hasDetails) SourcesButton(search, onCardAction) else if (search.count > 0) SearchLine(search)
    m.extras.notice?.takeIf { it.isNotBlank() && !endedNote(it) }?.let { NoticeLine(it) }
}

/** What the answer drew on from memory, in one quiet line that opens the memory screen. */
@Composable
private fun UsedMemoryChips(used: List<MemoryRef>, onOpen: () -> Unit) {
    val c = pu
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClickLabel = tr("Open memory", "메모리 열기"), onClick = onOpen)
            .padding(start = 4.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PuIcons.SparkFilled, null, tint = c.textSub, modifier = Modifier.size(14.dp))
        Text(
            buildAnnotatedString {
                append(tr("From memory  ", "기억에서  "))
                withStyle(SpanStyle(color = c.text2, fontWeight = FontWeight.Medium)) { append(used.take(MAX_MEMORY_CHIPS).joinToString(" · ") { it.text }) }
                if (used.size > MAX_MEMORY_CHIPS) append("  +${used.size - MAX_MEMORY_CHIPS}")
            },
            Modifier.padding(start = 8.dp),
            fontSize = 14.sp, lineHeight = 20.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

private const val MAX_MEMORY_CHIPS = 3

/** "세션을 끝냈어요. 폰 조작 N번." stored by earlier versions after a finished Skydive session: no longer shown. */
private fun endedNote(text: String) =
    text.startsWith("세션을 끝냈어요") || text.startsWith("Skydive가 세션을 끝냈어요") || text.startsWith("마쳤어요 · ") ||
        text.startsWith("Session ended after") || text.startsWith("Skydive ended the session") || text.startsWith("Done after")

/** A one-line note stored with a reply by an earlier version (fast mode was turned off near the usage limit). */
@Composable
private fun NoticeLine(text: String) {
    Row(
        Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(PuIcons.Info, null, tint = pu.textSub, modifier = Modifier.size(16.dp))
        Text(text, Modifier.padding(start = 8.dp), fontSize = 14.sp, lineHeight = 20.sp, color = pu.textSub)
    }
}

/**
 * What the agent did for this answer. While it works: the step in hand, large enough to follow. Afterwards: one line
 * ("4단계를 거쳤어요") that opens to a timeline.
 */
@Composable
private fun StepsPanel(steps: List<StepLog>, live: Boolean, diagnostics: Boolean) {
    val c = pu
    var open by rememberSaveable { mutableStateOf(false) }
    val shape = RoundedCornerShape(24.dp)
    val toggle = Modifier.clickable(
        role = Role.Button,
        onClickLabel = if (open) tr("Collapse steps", "단계 접기") else tr("Expand steps", "단계 펼치기"),
    ) { open = !open }
    Column(
        // Only the live panel has a fill; opening finished steps just unrolls the list under the same line.
        (if (live) Modifier.fillMaxWidth().padding(end = BubbleInset).clip(shape).background(c.agentBubble) else Modifier.fillMaxWidth().padding(end = BubbleInset))
            .animateContentSize(spring(dampingRatio = 1f, stiffness = 400f)),
    ) {
        Row(
            (if (live) Modifier.fillMaxWidth() else Modifier.clip(RoundedCornerShape(16.dp)))
                .then(toggle)
                .heightIn(min = if (live) 64.dp else 44.dp)
                .padding(start = if (live) 18.dp else 4.dp, end = if (live) 16.dp else 10.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (live) {
                WorkRing()
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(tr("Working · step ${steps.size}", "작업 중 · ${steps.size}단계"), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = c.accentText)
                    Text(steps.last().text, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            } else {
                // Only words: each step under it has its own check.
                Text(
                    tr("${steps.size} step${if (steps.size == 1) "" else "s"}", "작업 ${steps.size}단계"),
                    Modifier.padding(end = 6.dp),
                    fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, color = c.textSub,
                )
            }
            Icon(if (open) PuIcons.ChevronUp else PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(15.dp))
        }
        if (open) {
            // Skydive can take a hundred steps: the list keeps to a few rows and scrolls inside.
            val scroll = rememberScrollState()
            if (live) LaunchedEffect(steps.size) {
                withFrameNanos { }
                scroll.animateScrollTo(scroll.maxValue)
            }
            StepLines(
                steps, live, diagnostics,
                Modifier
                    .padding(start = if (live) 18.dp else 4.dp, end = 18.dp, bottom = 10.dp)
                    .heightIn(max = StepsMaxHeight)
                    .fadingEdges(scroll)
                    .verticalScroll(scroll),
            )
        }
    }
}

/** About six and a half step rows: enough to read, and a cut row says there is more. */
private val StepsMaxHeight = 260.dp

/** Fades content out where [scroll] has more to show, above and below. */
internal fun Modifier.fadingEdges(scroll: ScrollState, edge: Dp = 28.dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val h = edge.toPx().coerceAtMost(size.height / 2)
        if (scroll.canScrollBackward) {
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = 0f, endY = h), size = Size(size.width, h), blendMode = BlendMode.DstIn)
        }
        if (scroll.canScrollForward) {
            drawRect(
                Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = size.height - h, endY = size.height),
                topLeft = Offset(0f, size.height - h), size = Size(size.width, h), blendMode = BlendMode.DstIn,
            )
        }
    }

/** A turning ring: the step in hand. */
@Composable
internal fun WorkRing(size: Dp = 22.dp, color: Color = pu.accent) {
    val turn by rememberInfiniteTransition(label = "work").animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "turn")
    val track = pu.accentSoft
    Canvas(Modifier.size(size)) {
        val w = this.size.width * 0.14f
        val box = Size(this.size.width - w, this.size.height - w)
        drawArc(track, 0f, 360f, false, Offset(w / 2, w / 2), box, style = Stroke(w))
        drawArc(color, turn, 105f, false, Offset(w / 2, w / 2), box, style = Stroke(w, cap = StrokeCap.Round))
    }
}

/** A finished step. */
@Composable
internal fun CheckDot(size: Dp = 22.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(pu.successSoft), contentAlignment = Alignment.Center) {
        Icon(PuIcons.Check, null, tint = pu.success, modifier = Modifier.size(size * 0.62f))
    }
}

/** The steps as a timeline: a check for each finished one, joined by a line. */
@Composable
private fun StepLines(steps: List<StepLog>, live: Boolean, diagnostics: Boolean, modifier: Modifier) {
    Column(modifier.fillMaxWidth()) {
        // Rows are appended in order and updated in place; equal summaries may be different actions.
        for ((index, step) in steps.withIndex()) {
            key(index) { StepLine(step, index + 1, diagnostics, working = live && index == steps.lastIndex, last = index == steps.lastIndex) }
        }
    }
}

@Composable
private fun StepLine(step: StepLog, number: Int, diagnostics: Boolean, working: Boolean, last: Boolean) {
    val c = pu
    val detail = listOfNotNull(step.detailText, step.diagnostic?.takeIf { diagnostics }).joinToString("\n").ifBlank { null }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val toggle = if (detail == null) Modifier else Modifier
        .heightIn(min = 48.dp)
        .clickable(
            role = Role.Button,
            onClickLabel = if (expanded) tr("Collapse step details", "단계 상세 내용 접기") else tr("Expand step details", "단계 상세 내용 펼치기"),
        ) { expanded = !expanded }
        .semantics { stateDescription = if (expanded) tr("Expanded", "펼쳐짐") else tr("Collapsed", "접힘") }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).then(toggle)) {
        Column(Modifier.width(22.dp).fillMaxHeight().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (working) WorkRing(18.dp) else CheckDot(18.dp)
            if (!last) Box(Modifier.padding(top = 4.dp).width(2.dp).weight(1f).background(c.line))
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (diagnostics) "$number. ${step.text}" else step.text, Modifier.weight(1f), fontSize = 15.sp, lineHeight = 22.sp, color = if (working) c.text else c.text2)
                if (detail != null) Icon(if (expanded) PuIcons.ChevronUp else PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(15.dp))
            }
            if (expanded && detail != null) Text(detail, Modifier.padding(top = 4.dp), fontSize = 14.sp, lineHeight = 20.sp, color = c.textSub)
        }
    }
}

/** The answer as it is written, below the live step panel. */
@Composable
private fun LiveAnswer(streaming: String, webSearch: ReplyExtras) {
    // Queries and cited pages open from the saved reply; until then the count shows that a search ran.
    val search = remember(webSearch) { searchSummary(webSearch) }
    if (search.count > 0) SearchLine(search)
    Column(
        Modifier.padding(end = BubbleInset).clip(AgentShape).background(pu.agentBubble).animateContentSize(spring(dampingRatio = 0.95f, stiffness = 700f)).padding(horizontal = 18.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (streaming.isNotBlank()) MarkdownText(Markdown.withoutOpenLink(streaming))
        ThinkingDots()
    }
}

/** Three dots that rise in turn while an answer is on its way. */
@Composable
fun ThinkingDots(label: String = tr("Thinking", "생각 중")) {
    val t = rememberInfiniteTransition(label = "thinking")
    Row(
        Modifier.height(24.dp).semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        repeat(3) { i ->
            val a by t.animateFloat(0f, 1f, infiniteRepeatable(tween(460), RepeatMode.Reverse, StartOffset(i * 150)), label = "dot$i")
            Box(
                Modifier.graphicsLayer {
                    translationY = -3.dp.toPx() * a
                    alpha = 0.35f + 0.65f * a
                }.size(8.dp).clip(CircleShape).background(pu.textSub),
            )
        }
    }
}
