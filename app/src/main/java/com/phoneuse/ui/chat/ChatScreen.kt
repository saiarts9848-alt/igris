package com.phoneuse.ui.chat

import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.ChatCard
import com.phoneuse.chat.MessageRole
import com.phoneuse.files.AttachmentStore
import com.phoneuse.i18n.tr
import com.phoneuse.skydive.SkydiveRuntime
import com.phoneuse.ui.fold.FoldLayoutPolicy
import com.phoneuse.ui.theme.Buddy
import com.phoneuse.ui.theme.BuddyMood
import com.phoneuse.ui.theme.BuddyTone
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.RoundBtn
import com.phoneuse.ui.theme.floating
import com.phoneuse.ui.theme.pu
import com.phoneuse.voice.VoiceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Where the chat pane sits in the fold layouts (FoldLayoutPolicy). */
enum class ChatPaneLayout {
    NORMAL,

    /** A small window beside the app being operated (board UnfoldedSplit): progress header and the current request only. */
    PROGRESS,
}

/**
 * The chat screen: top bar, Today, the timeline or one focused topic,
 * a question card when the agent asks, and the composer. Lays itself out above the keyboard.
 * The composer draft ([input]) is owned by the caller so it survives moving between layouts (fold/unfold).
 */
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onNewChat: () -> Unit,
    current: Long?,
    attach: AttachActions,
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    input: TextFieldValue,
    onInput: (TextFieldValue) -> Unit,
    onAppendSpeech: (String) -> Unit,
    modifier: Modifier = Modifier,
    memoryIds: Set<Long>? = null,
    onForgetMemory: (Long) -> Unit = {},
    memoryTexts: Set<String>? = null,
    onRestoreMemory: (com.phoneuse.chat.ForgottenMemory) -> Unit = {},
    onOpenMemory: () -> Unit = {},
    layout: ChatPaneLayout = ChatPaneLayout.NORMAL,
    /** Floats Skydive over the other apps. */
    onSkydive: (() -> Unit)? = null,
    /** Scroll position and attach sheet; held by the caller so they survive layout changes. */
    paneState: ChatPaneState = remember { ChatPaneState() },
    /** What the home screen asks the user to set up first. */
    setup: SetupNeeds = SetupNeeds(),
    onSetupAccount: () -> Unit = {},
    onSetupAccessibility: () -> Unit = {},
    /** Settings "Gemini Live (실험)": only then does the ⋯ menu offer Gemini Live. */
    geminiLive: Boolean = true,
    /** Settings "Voice › Auto-send voice prompts": send recognised speech without tapping Send. */
    voiceAutoSend: Boolean = true,
) {
    // A tab bar below has already consumed its own height.
    val bottomInsets = WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)
    val c = pu
    val topic by vm.messages.collectAsState()
    val timeline by vm.timeline.collectAsState()
    val view by vm.view.collectAsState()
    val detail = view == ChatView.TOPIC
    val progress = layout == ChatPaneLayout.PROGRESS
    val unified = !progress && !detail
    val messages = if (unified) timeline.messages else topic.takeIf { it.lastOrNull()?.conversationId == current }.orEmpty()
    val conversations by vm.conversations.collectAsState()
    val titles = remember(conversations) { conversations.associate { it.id to it.title } }
    val topicLive by vm.live.collectAsState()
    val live = topicLive && messages.lastOrNull()?.conversationId == current && messages.lastOrNull()?.id == topic.lastOrNull()?.id
    val running by vm.running.collectAsState()
    val runningHere by vm.runningHere.collectAsState()
    val active by vm.activeConversation.collectAsState()
    val streaming by vm.streamingText.collectAsState()
    val liveSteps by vm.liveSteps.collectAsState()
    val liveWebSearch by vm.liveWebSearch.collectAsState()
    // Only the card of the run shown here; another chat's question shows as the banner below.
    val card by vm.cardHere.collectAsState()
    val anyCard by vm.card.collectAsState()
    val pending by vm.pending.collectAsState()

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { AttachmentStore(context) }
    var attachOpen by paneState::attachOpen
    var liveDialogOpen by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val latestInput by rememberUpdatedState(input)
    var focusRequest by remember { mutableIntStateOf(0) }
    LaunchedEffect(focusRequest) {
        if (focusRequest > 0) runCatching { focus.requestFocus() }
    }

    val home = current == null && messages.isEmpty()
    val listState = paneState.listState(if (unified) null else current)
    // Newest content is item 0 of the reversed list. The list keeps its position by item key, so a new
    // message would land below the screen: follow new messages and the start/end of a live answer.
    // Only for a change: a layout change keeps the position the user scrolled to.
    val followKey = Triple(if (unified) null else current, messages.lastOrNull()?.id, live)
    val reveal = paneState.reveal
    LaunchedEffect(followKey, reveal) {
        if (paneState.follow.shouldFollow(followKey) && !home) listState.animateScrollToItem(0)
        // Opened from a result notification or a routine: once that topic's messages are here, its newest one is
        // shown from its start, in place in the one timeline.
        if (reveal != null && reveal == current && !live && messages.isNotEmpty()) {
            val index = messageRows(messages, live = false).indexOfFirst { it.message?.conversationId == reveal }
            val newest = messages.lastOrNull()
            // The newest answer may not be stored yet: wait for it while that topic is the newest.
            val waiting = index == 0 && newest?.role != MessageRole.ASSISTANT
            if (!waiting) {
                paneState.reveal = null
                if (index >= 0) {
                    if (index > 0) listState.scrollToItem(index)
                    withFrameNanos { }
                    revealStart(listState, index)
                }
            }
        }
    }

    fun submitText(t: String): Boolean {
        if (t.isBlank() && pending.isEmpty()) return false
        return when {
            vm.send(t) -> {
                onInput(TextFieldValue(""))
                attachOpen = false
                // The answer gets the room, also when coming back from a task in another app. A keyboard still
                // composing a Korean syllable writes its text back as the focus goes, so that is emptied again.
                scope.launch {
                    repeat(2) { withFrameNanos {} }
                    focusManager.clearFocus()
                    repeat(3) { withFrameNanos {} }
                    if (latestInput.text == t) onInput(TextFieldValue(""))
                }
                true
            }
            pending.isNotEmpty() && (running || card != null) -> {
                Toast.makeText(context, tr("You can send photos and files when the current task finishes", "사진과 파일은 지금 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
                false
            }
            runningHere -> {
                Toast.makeText(context, tr("Your instruction is still here. Try Send again when the task finishes.", "지시가 입력창에 남아 있어요. 작업이 끝나면 다시 보내 주세요."), Toast.LENGTH_SHORT).show()
                false
            }
            // A session left open in the bubble gives way to a new message here.
            SkydiveRuntime.chat.running.value -> {
                scope.launch {
                    SkydiveRuntime.chat.stopAndWait()
                    vm.running.first { !it }
                    if (vm.send(t)) onInput(TextFieldValue(""))
                }
                true
            }
            running -> {
                Toast.makeText(context, tr("You can send when the current task finishes", "지금 작업이 끝나면 보낼 수 있어요"), Toast.LENGTH_SHORT).show()
                false
            }
            else -> false
        }
    }

    fun submit() {
        submitText(input.text)
    }

    var hearing by remember { mutableStateOf<VoiceState?>(null) }
    val mood = if (hearing != null) BuddyMood.LISTENING else agentMood(asking = card != null, running = runningHere, acting = liveSteps.isNotEmpty())
    Box(modifier.fillMaxSize().background(c.bg)) {
        if (!progress) HomeLight(visible = home)
        Column(Modifier.fillMaxSize()) {
            if (progress) {
                Box(Modifier.windowInsetsPadding(TopInsets)) { ProgressHeader(mood, onStop = { vm.stop() }) }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val inset = if (progress) 0.dp else TopInsets.asPaddingValues().calculateTopPadding()
                // The agent stands in the middle of an empty chat and moves up to the bar once there is one.
                val large = minOf(156.dp, (maxHeight - inset) * 0.34f).coerceAtLeast(72.dp)
                val largeTop = inset + maxOf(64.dp, (maxHeight - inset) * 0.40f - large)
                if (home) {
                    HomeContent(
                        setup, onSetupAccount, onSetupAccessibility,
                        below = largeTop + large,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    MessageList(
                        if (progress) FoldLayoutPolicy.latestExchange(messages) else messages,
                        live, streaming, liveSteps, listState, Modifier.fillMaxSize(),
                        current = current,
                        titles = titles,
                        onContinue = null,
                        onOlder = if (unified && timeline.hasOlder) vm::loadOlder else null,
                        liveWebSearch = liveWebSearch,
                        memoryIds = memoryIds,
                        onForgetMemory = onForgetMemory,
                        memoryTexts = memoryTexts,
                        onRestoreMemory = onRestoreMemory,
                        onOpenMemory = onOpenMemory,
                        // A card button that needs the agent sends its text as the next message of the card's topic.
                        onCardPrompt = { owner, text ->
                            if (!vm.sendCardPrompt(text, owner)) Toast.makeText(context, tr("You can do that when the current task finishes", "지금 작업이 끝나면 할 수 있어요"), Toast.LENGTH_SHORT).show()
                        },
                        topPadding = if (progress) 12.dp else inset + BAR_HEIGHT + 8.dp,
                    )
                }
                if (!progress) {
                    // Messages fade out under the bar.
                    Box(
                        Modifier.fillMaxWidth().height(inset + BAR_HEIGHT).graphicsLayer { alpha = if (home) 0f else 1f }
                            .background(Brush.verticalGradient(0f to c.bg, 0.9f to c.bg, 1f to c.bg.copy(alpha = 0f))),
                    )
                    AgentPresence(home, mood, large, largeTop, inset, level = hearing?.level ?: 0f)
                    TopBar(home, mood, model, fast, showMenuButton, onMenu, onModelChip, onNewChat, geminiLive, Modifier.padding(top = inset))
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(bottomInsets)
                    .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedVisibility(
                    visible = card != null,
                    enter = fadeIn(tween(180)) + slideInVertically(spring(dampingRatio = 0.8f, stiffness = 380f)) { it / 3 },
                    exit = fadeOut(tween(120)) + slideOutVertically { it / 4 },
                ) {
                    // Keep showing the last card while it animates out.
                    var shown by remember { mutableStateOf<ChatCard?>(null) }
                    card?.let { shown = it }
                    shown?.let { ChatCardView(it, onAnswer = { id, text -> vm.answer(id, text) }) }
                }
                if (pending.isNotEmpty() || attach.busy()) {
                    PendingAttachments(
                        pending,
                        busy = attach.busy(),
                        onRemove = { a ->
                            vm.detach(a)
                            scope.launch { store.discard(listOf(a)) }
                        },
                    )
                }
                if (attachOpen) AttachSheet(attach, onDismiss = { attachOpen = false })
                Composer(
                    value = input,
                    onValueChange = onInput,
                    onAppendSpeech = onAppendSpeech,
                    placeholder = when {
                        card is ChatCard.Confirm -> tr("Say here if you want it different", "다르게 하려면 여기에 말해요")
                        card is ChatCard.Ask -> tr("You can type another answer", "다른 답을 써도 돼요")
                        progress && runningHere -> tr("Instruct differently", "다르게 지시")
                        runningHere -> tr("You can instruct while I work", "작업 중에도 지시할 수 있어요")
                        pending.any { it.kind == com.phoneuse.chat.AttachmentKind.IMAGE } -> tr("Ask with the photo", "사진과 함께 물어보기")
                        pending.isNotEmpty() -> tr("Ask with the file", "파일과 함께 물어보기")
                        home -> tr("Ask me anything", "무엇이든 말해 주세요")
                        else -> tr("Message or task", "메시지 또는 할 일")
                    },
                    // Stop and steering belong to the run shown here; another conversation's run has the banner.
                    running = runningHere,
                    showMic = card !is ChatCard.Confirm,
                    onSend = { submit() },
                    onStop = { vm.stop() },
                    focusRequester = focus,
                    attachOpen = attachOpen,
                    onAttach = { attachOpen = !attachOpen },
                    hasAttachments = pending.isNotEmpty(),
                    onHearing = { hearing = it },
                    onSkydive = if (geminiLive && !runningHere && card == null) ({ liveDialogOpen = true }) else null,
                    voiceAutoSend = voiceAutoSend && !runningHere && card == null,
                    onVoiceSend = { spoken ->
                        val existing = latestInput.text
                        val combined = if (existing.isBlank()) spoken.trim() else "$existing ${spoken.trim()}".trim()
                        if (combined.isNotEmpty() && !submitText(combined)) {
                            onAppendSpeech(spoken)
                        }
                    },
                )
            }
        }
    }
    if (liveDialogOpen && geminiLive) com.phoneuse.live.LiveDialog { liveDialogOpen = false }
}

/** Height of the floating top bar, under the status bar. */
private val BAR_HEIGHT = 60.dp

private val SMALL_AGENT = 28.dp

private val TopInsets: WindowInsets
    @Composable get() = WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top)

/** The face for what the run here is doing; a run that just ended leaves a smile for a moment. */
@Composable
private fun agentMood(asking: Boolean, running: Boolean, acting: Boolean): BuddyMood {
    var smiling by remember { mutableStateOf(false) }
    var wasRunning by remember { mutableStateOf(running) }
    LaunchedEffect(running) {
        if (wasRunning && !running) {
            smiling = true
            wasRunning = false
            delay(2_400)
            smiling = false
        }
        wasRunning = running
    }
    return when {
        asking -> BuddyMood.ASKING
        running && acting -> BuddyMood.WORKING
        running -> BuddyMood.THINKING
        smiling -> BuddyMood.HAPPY
        else -> BuddyMood.IDLE
    }
}

/** Soft daylight behind the agent while the chat is empty. */
@Composable
private fun HomeLight(visible: Boolean) {
    val c = pu
    val shown by animateFloatAsState(if (visible) 1f else 0f, tween(420), label = "homeLight")
    if (shown == 0f) return
    Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = shown }) {
        val w = size.width
        val r = maxOf(w * 0.95f, size.height * 0.46f)
        drawRect(Brush.radialGradient(listOf(c.skyTop, c.skyTop.copy(alpha = 0f)), Offset(w * 0.28f, size.height * 0.10f), r))
        drawRect(Brush.radialGradient(listOf(c.skyMid, c.skyMid.copy(alpha = 0f)), Offset(w * 0.92f, size.height * 0.36f), r * 0.82f))
    }
}

/** The agent itself: large in an empty chat, small at the top of a conversation, moving between the two. */
@Composable
private fun AgentPresence(home: Boolean, mood: BuddyMood, large: Dp, largeTop: Dp, inset: Dp, level: Float) {
    val p by animateFloatAsState(if (home) 0f else 1f, spring(dampingRatio = 0.78f, stiffness = 170f), label = "agentPlace")
    val size = large + (SMALL_AGENT - large) * p
    val top = largeTop + (inset + 4.dp - largeTop) * p
    if (p >= 0.99f) return
    // Hands over to the small face in the bar as it arrives there.
    Box(Modifier.fillMaxWidth().padding(top = top.coerceAtLeast(0.dp)).graphicsLayer { alpha = 1f - p }, contentAlignment = Alignment.TopCenter) {
        Buddy(size.coerceAtLeast(24.dp), mood = mood, level = level)
    }
}

@Composable
private fun TopBar(
    home: Boolean,
    mood: BuddyMood,
    model: String,
    fast: Boolean,
    showMenuButton: Boolean,
    onMenu: () -> Unit,
    onModelChip: () -> Unit,
    onNewChat: () -> Unit,
    geminiLive: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = pu
    var menu by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(false) }
    // A flat bar: past conversations, the agent and its model in the middle, the rest behind "⋯".
    Box(modifier.fillMaxWidth().height(BAR_HEIGHT).padding(horizontal = 8.dp)) {
        if (showMenuButton) IconBtn(PuIcons.History, tr("Conversations", "대화 목록"), onMenu, Modifier.align(Alignment.CenterStart))
        // While the chat is empty the large agent stands below with the model under it.
        val drop by animateDpAsState(if (home) 4.dp else 0.dp, spring(dampingRatio = 0.8f, stiffness = 260f), label = "modelDrop")
        val face by animateFloatAsState(if (home) 0f else 1f, tween(220), label = "barFace")
        Row(
            Modifier
                .align(Alignment.Center)
                .padding(horizontal = 56.dp)
                .offset(y = drop)
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(22.dp))
                .clickable(role = Role.Button, onClick = onModelChip)
                .semantics {
                    contentDescription = if (model.isBlank()) tr("No AI connected. Connect one", "연결된 AI 없음. 연결하기")
                    else tr("Model: ${modelDisplayName(model)}${if (fast) ", $FAST_MODE_LABEL" else ""}. Change", "모델: ${modelDisplayName(model)}${if (fast) ", $FAST_MODE_LABEL" else ""}. 바꾸기")
                }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (face > 0f) Box(Modifier.graphicsLayer { alpha = face }) { Buddy(28.dp, mood = mood) }
            Text(
                // Blank: nothing is connected yet, and the sheet it opens is the connect flow.
                if (model.isBlank()) tr("Connect an AI", "AI 연결하기") else modelChipName(model),
                fontSize = 17.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Bold,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(PuIcons.ChevronDown, null, tint = c.textSub, modifier = Modifier.size(14.dp))
        }
        // The menu holds only the experimental Gemini Live, so it is there only when that is turned on.
        if (geminiLive) Box(Modifier.align(Alignment.CenterEnd)) {
            IconBtn(PuIcons.More, tr("More", "더 보기"), { menu = true })
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = c.surface, shape = RoundedCornerShape(20.dp)) {
                // An empty chat is already new.
                DropdownMenuItem(
                    text = { Text("Gemini Live", color = c.text) },
                    leadingIcon = { Icon(PuIcons.Mic, null, tint = c.text, modifier = Modifier.size(20.dp)) },
                    onClick = { menu = false; live = true },
                )
            }
        }
    }
    if (live && geminiLive) com.phoneuse.live.LiveDialog { live = false }
}

/** In a small window beside the app being operated: who is working and the way to stop it, in place of the top bar. */
@Composable
private fun ProgressHeader(mood: BuddyMood, onStop: () -> Unit) {
    val c = pu
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Buddy(36.dp, mood = mood)
        Text(
            tr("Operating another app", "다른 앱 조작 중"), Modifier.weight(1f).padding(horizontal = 10.dp),
            fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        StopPill(onStop)
    }
}

/** Stop, spelled out: wherever a run can be ended without looking for it. */
@Composable
fun StopPill(onStop: () -> Unit, modifier: Modifier = Modifier) {
    val c = pu
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(c.dangerSoft)
            .clickable(role = Role.Button, onClickLabel = tr("Stop task", "작업 중단"), onClick = onStop)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(Modifier.size(11.dp).clip(RoundedCornerShape(3.dp)).background(c.danger))
        Text(tr("Stop", "중단"), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.danger)
    }
}

/**
 * Scrolls the reversed message list so item [index] (0 = the newest) shows from its top: an answer taller than the
 * list would otherwise show only its end. A short one is left where it is.
 */
private suspend fun revealStart(state: LazyListState, index: Int) {
    val info = state.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val viewport = info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding
    if (viewport <= 0 || item.size <= viewport) return
    state.scrollToItem(index, item.size - viewport)
}
