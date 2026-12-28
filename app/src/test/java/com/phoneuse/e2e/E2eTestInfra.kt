package com.phoneuse.e2e

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.DeviceController
import com.phoneuse.agent.GlobalAction
import com.phoneuse.agent.QuickSettle
import com.phoneuse.agent.Screenshot
import com.phoneuse.agent.SettleKind
import com.phoneuse.agent.TwoFingerGesture
import com.phoneuse.agent.declared
import com.phoneuse.i18n.Lang
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import com.phoneuse.model.Usage
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ImageLimits
import com.phoneuse.screen.ImageSize
import com.phoneuse.screen.MarkBox
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import com.phoneuse.security.SecretBox
import com.phoneuse.service.EdgeGuard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/**
 * Gradle pins `user.language = "ko"` in `app/build.gradle.kts`.
 * Use `@get:Rule val langRule = LangRule()` in any E2E test asserting English `tr(en, ko)` strings.
 */
class LangRule(private val korean: Boolean = false) : TestWatcher() {
    private var previous = true

    override fun starting(description: Description) {
        previous = Lang.korean
        Lang.korean = korean
    }

    override fun finished(description: Description) {
        Lang.korean = previous
    }
}

/** Pure-JVM in-memory `DataStore<Preferences>` for `SettingsStore` tests. */
class E2eMemoryPrefs : DataStore<Preferences> {
    val state = MutableStateFlow(emptyPreferences())
    private val lock = Mutex()
    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        lock.withLock { transform(state.value).also { state.value = it } }
}

/** Pure-JVM pass-through `SecretBox` (no Android Keystore dependency). */
class E2eSecretBox : SecretBox {
    override fun seal(plain: String): String = plain
    override fun open(sealed: String): String? = sealed
}

/**
 * Scripted `ModelClient` recording every prompt, input list, and offered `ToolSpec` list.
 * Items in [script] may be `ModelTurn` or `Throwable`.
 */
class E2eScriptedModel(
    script: List<Any>,
    private val delayMs: Long = 0L,
    private val deltas: Map<Int, List<String>> = emptyMap(),
    private val onCall: (Int) -> Unit = {},
) : ModelClient {
    private val queue = ArrayDeque(script)
    val inputs = mutableListOf<List<InputItem>>()
    val prompts = mutableListOf<String>()
    val specs = mutableListOf<List<ToolSpec>>()
    val toolNames = mutableListOf<List<String>>()
    var endRunCount = 0
        private set

    val calls: Int get() = inputs.size

    override fun endRun() {
        endRunCount++
    }

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
    ): ModelTurn {
        inputs += input.toList()
        prompts += instructions
        specs += tools.toList()
        toolNames += tools.map { it.name }
        onCall(inputs.size)
        deltas[inputs.size]?.forEach(onTextDelta)
        if (delayMs > 0) delay(delayMs)
        return when (val item = queue.removeFirst()) {
            is ModelTurn -> item
            is Throwable -> throw item
            else -> error("Unsupported E2eScriptedModel script item: $item")
        }
    }
}

/**
 * Pure-JVM `DeviceController` for E2E tests.
 * Tracks `calls`, `openedUris`, `launchedApps`, `requestedLimits`, and `annotatedCalls`,
 * and supports `screenRevision`, `liveHash`, `quickWindowMs`, and `snapshotHook`.
 */
class E2eFakeDevice(snapshots: List<ScreenSnapshot>) : DeviceController {
    val snapshots: MutableList<ScreenSnapshot> = snapshots.toMutableList()
    val calls = mutableListOf<String>()
    val openedUris = mutableListOf<String>()
    val launchedApps = mutableListOf<Pair<String, Boolean>>()
    val requestedLimits = ArrayList<ImageLimits>()
    val annotatedCalls = mutableListOf<List<MarkBox>>()

    var screenshotBytes: ByteArray? = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    var imageSize: ImageSize? = null
    var apps: List<AppInfo> = emptyList()
    var revision: Long = 0L
    var playing: Boolean = false
    var failAll: Boolean = false
    var clickWorks: Boolean = false
    var quickWindowMs: Long = 0L
    var liveHash: () -> Int? = { null }
    var snapshotHook: ((ScreenSnapshot) -> ScreenSnapshot)? = null
    var annotateHook: ((ByteArray, ImageSize, List<MarkBox>) -> ByteArray)? = null
    var awaitChangeHook: suspend (Long) -> Long = { it }

    private var snapshotCount = 0
    private var gestureEdges = snapshots.first().let { EdgeGuard.Edges(it.displayWidth, it.displayHeight, 0, 0, 0) }

    init {
        require(snapshots.isNotEmpty()) { "E2eFakeDevice requires at least one snapshot" }
    }

    override fun playingOrInCall(): Boolean = playing
    override fun screenRevision(): Long = revision

    override suspend fun awaitScreenChange(since: Long, maxMs: Long) {
        revision = awaitChangeHook(since)
    }

    override suspend fun screenHash(): Int? = liveHash()

    override suspend fun snapshot(): ScreenSnapshot {
        calls += "snapshot()"
        val i = minOf(snapshotCount, snapshots.size - 1)
        snapshotCount++
        return snapshotHook?.invoke(snapshots[i]) ?: snapshots[i]
    }

    override suspend fun canCaptureScreen(): Boolean = screenshotBytes != null

    override suspend fun screenshot(limits: ImageLimits): Screenshot? {
        calls += "screenshot()"
        requestedLimits += limits
        val shown = snapshots[(snapshotCount - 1).coerceIn(0, snapshots.size - 1)]
        return screenshotBytes?.let { Screenshot(it, imageSize ?: limits.fit(shown.displayWidth, shown.displayHeight)) }
    }

    override fun annotateScreenshot(jpeg: ByteArray, size: ImageSize, boxes: List<MarkBox>): ByteArray {
        annotatedCalls += boxes
        return annotateHook?.invoke(jpeg, size, boxes) ?: jpeg
    }

    override suspend fun click(node: UiNode, long: Boolean): Boolean {
        if (!clickWorks) return false
        calls += "click(${node.text})"
        return true
    }

    override suspend fun tap(x: Int, y: Int): Boolean {
        calls += "tap($x,$y)"
        return !failAll
    }

    override suspend fun longPress(x: Int, y: Int): Boolean {
        calls += "longPress($x,$y)"
        return !failAll
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        calls += "swipe($x1,$y1,$x2,$y2,$durationMs)"
        return !failAll
    }

    override fun planRotate(x: Int, y: Int, degrees: Int, spreadPx: Int?): TwoFingerGesture? =
        gestureEdges.rotate(x, y, degrees, spreadPx)

    override fun planTwoFingerSwipe(x1: Int, y1: Int, x2: Int, y2: Int): TwoFingerGesture? =
        gestureEdges.twoFingerSwipe(x1, y1, x2, y2)

    override suspend fun setText(node: UiNode, text: String): Boolean {
        calls += "setText($text)"
        return !failAll
    }

    override suspend fun imeEnter(node: UiNode): Boolean {
        calls += "imeEnter()"
        return !failAll
    }

    override suspend fun scroll(node: UiNode?, direction: String): Boolean {
        calls += "scroll(${if (node == null) "screen" else "node"},$direction)"
        return !failAll
    }

    override suspend fun globalAction(action: GlobalAction): Boolean {
        calls += "globalAction($action)"
        return !failAll
    }

    override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean {
        calls += if (fresh) "launchApp($packageName, fresh)" else "launchApp($packageName)"
        launchedApps += packageName to fresh
        return !failAll
    }

    override suspend fun openUri(uri: String): Boolean {
        calls += "openUri($uri)"
        openedUris += uri
        return !failAll
    }

    override suspend fun installedApps(): List<AppInfo> {
        calls += "installedApps()"
        return apps
    }

    override suspend fun waitForIdle(timeoutMs: Long) {
        calls += "waitForIdle()"
    }

    override suspend fun settleQuick(baseline: String?, kind: SettleKind): QuickSettle {
        if (quickWindowMs == 0L) return super.settleQuick(baseline, kind)
        calls += "settleQuick()"
        return QuickSettle("quiet", quickWindowMs)
    }
}

/** `MockWebServer` wrapper with SSE and 429 helpers for real HTTP client E2E tests. */
class E2eSseServer {
    val server = MockWebServer()

    fun start() = server.start()
    fun shutdown() = server.shutdown()
    fun url(path: String): String = server.url(path).toString()

    fun enqueueSse(vararg chunks: String) {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"),
        )
    }

    fun enqueue429(body: String, headers: Map<String, String> = emptyMap()) {
        enqueueJsonError(429, body, headers)
    }

    fun enqueueJsonError(code: Int, body: String, headers: Map<String, String> = emptyMap()) {
        val resp = MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
        headers.forEach { (k, v) -> resp.setHeader(k, v) }
        server.enqueue(resp)
    }

    fun takeRequest(): RecordedRequest = server.takeRequest()

    fun takeRequestJson(): JsonObject =
        Json.parseToJsonElement(takeRequest().body.readUtf8()) as JsonObject

    companion object {
        fun shutdownClient(http: okhttp3.OkHttpClient) {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }
}

data class LocalRouteResult(
    val uri: String?,
    val packageName: String?,
    val summary: String,
    val stayInApp: Boolean,
)

/**
 * Reflection bridge to `com.phoneuse.agent.LocalCommandRouter` so M4 tests compile cleanly
 * before M4 lands and fail with an explicit `AssertionError` until implemented.
 */
object LocalCommandRouterBridge {
    private const val CLASS_NAME = "com.phoneuse.agent.LocalCommandRouter"

    fun tryRoute(
        userText: String,
        installedApps: List<AppInfo>,
        packageInstalled: (String) -> Boolean = { pkg -> installedApps.any { it.packageName == pkg } },
    ): LocalRouteResult? {
        val clazz = try {
            Class.forName(CLASS_NAME)
        } catch (_: ClassNotFoundException) {
            throw AssertionError("LocalCommandRouter not implemented yet (M4): missing $CLASS_NAME")
        }
        val instance = runCatching { clazz.getField("INSTANCE").get(null) }
            .getOrElse { clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }

        val method = clazz.methods.firstOrNull { m ->
            m.name == "tryRoute" && m.parameterCount == 3
        } ?: throw AssertionError("LocalCommandRouter.tryRoute(userText, installedApps, packageInstalled) not found")

        val raw = method.invoke(instance, userText, installedApps, packageInstalled)
            ?: return null

        val rClass = raw.javaClass
        fun prop(name: String): Any? {
            val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
            val method = rClass.methods.firstOrNull { it.name == getter && it.parameterCount == 0 }
            if (method != null) {
                return try {
                    method.invoke(raw)
                } catch (e: Exception) {
                    throw AssertionError("Failed to invoke $getter() on ${rClass.name}", e)
                }
            }
            val field = try {
                rClass.getDeclaredField(name).apply { isAccessible = true }
            } catch (e: NoSuchFieldException) {
                throw AssertionError("LocalRoute missing property '$name' (no $getter() or field) on ${rClass.name}", e)
            }
            return try {
                field.get(raw)
            } catch (e: IllegalAccessException) {
                throw AssertionError("Cannot access field '$name' on ${rClass.name}", e)
            }
        }

        return LocalRouteResult(
            uri = prop("uri") as? String,
            packageName = prop("packageName") as? String,
            summary = (prop("summary") as? String)
                ?: throw AssertionError("LocalRoute.summary must be a non-null String"),
            stayInApp = (prop("stayInApp") as? Boolean)
                ?: throw AssertionError("LocalRoute.stayInApp must be a non-null Boolean"),
        )
    }
}

/* Shared E2E test data builders */

private var e2eCallSeq = 0

fun e2eButton(text: String, y: Int, viewId: String? = null) = UiNode(
    windowId = 0,
    path = listOf(y),
    className = "android.widget.Button",
    text = text,
    contentDescription = null,
    hint = null,
    viewId = viewId,
    bounds = Bounds(100, y, 420, y + 72),
    clickable = true,
)

fun e2eRichSnapshot(
    pkg: String = "com.google.android.youtube",
    vararg labels: String = arrayOf("Home", "Shorts", "Subscriptions", "You", "Search", "Library"),
) = ScreenSnapshot(
    packageName = pkg,
    displayWidth = 1080,
    displayHeight = 2400,
    roots = labels.mapIndexed { i, label -> e2eButton(label, 120 + i * 110) },
)

fun e2eSparseSnapshot(pkg: String = "com.video.player") = ScreenSnapshot(
    packageName = pkg,
    displayWidth = 1080,
    displayHeight = 2400,
    roots = listOf(e2eButton("Play", 200)),
)

fun e2eCall(name: String, argsJson: String = "{}") =
    InputItem.FunctionCall("e2e_${++e2eCallSeq}", name, declared(name, argsJson))

fun e2eTurn(vararg calls: InputItem.FunctionCall, text: String? = null, usage: Usage? = null) =
    ModelTurn(text = text, calls = calls.toList(), usage = usage)
