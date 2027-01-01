package com.phoneuse.agent

import com.phoneuse.i18n.Lang
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FastAppSearchTest {
    private var prevKorean = false

    @Before
    fun setUp() {
        prevKorean = Lang.korean
        Lang.korean = false
    }

    @After
    fun tearDown() {
        Lang.korean = prevKorean
    }

    private val apps = listOf(
        AppInfo("com.google.android.youtube", "YouTube"),
        AppInfo("com.google.android.apps.maps", "Maps"),
        AppInfo("com.spotify.music", "Spotify"),
        AppInfo("com.android.vending", "Play Store"),
        AppInfo("com.android.chrome", "Chrome"),
        AppInfo("com.whatsapp", "WhatsApp"),
    )

    @Test
    fun routesPopularAppsToTargetedDeepLinks() {
        val maps = LocalCommandRouter.tryRoute("search pizza on maps", apps)
        assertNotNull(maps)
        assertEquals("com.google.android.apps.maps", maps!!.packageName)
        assertEquals("geo:0,0?q=pizza", maps.uri)

        val spotify = LocalCommandRouter.tryRoute("open spotify and play coldplay", apps)
        assertNotNull(spotify)
        assertEquals("com.spotify.music", spotify!!.packageName)
        assertEquals("spotify:search:coldplay", spotify.uri)

        val playStore = LocalCommandRouter.tryRoute("search whatsapp in play store", apps)
        assertNotNull(playStore)
        assertEquals("com.android.vending", playStore!!.packageName)
        assertEquals("market://search?q=whatsapp", playStore.uri)

        val chrome = LocalCommandRouter.tryRoute("open chrome and search kotlin coroutines", apps)
        assertNotNull(chrome)
        assertEquals("com.android.chrome", chrome!!.packageName)
        assertTrue(chrome.uri!!.startsWith("https://www.google.com/search?q="))
    }

    @Test
    fun routesOtherInstalledAppsToSearchInApp() {
        val en1 = LocalCommandRouter.tryRoute("open whatsapp and search mom", apps)
        assertNotNull(en1)
        val a1 = en1!!.action as LocalCommandRouter.LocalAction.SearchInApp
        assertEquals("com.whatsapp", a1.packageName)
        assertEquals("mom", a1.query)

        val en2 = LocalCommandRouter.tryRoute("search mom in whatsapp", apps)
        assertNotNull(en2)
        val a2 = en2!!.action as LocalCommandRouter.LocalAction.SearchInApp
        assertEquals("com.whatsapp", a2.packageName)
        assertEquals("mom", a2.query)

        val ko = LocalCommandRouter.tryRoute("왓츠앱에서 엄마 검색해줘", apps)
        assertNotNull(ko)
        val a3 = ko!!.action as LocalCommandRouter.LocalAction.SearchInApp
        assertEquals("com.whatsapp", a3.packageName)
        assertEquals("엄마", a3.query)
    }

    @Test
    fun rejectsMultiStepSearchRequests() {
        assertNull(LocalCommandRouter.tryRoute("open whatsapp and search mom and send hello", apps))
        assertNull(LocalCommandRouter.tryRoute("open youtube, search lofi, and send the link to Mom", apps))
    }

    @Test
    fun fastAppSearchClicksTriggerTypesAndSubmits() = runTest {
        val trigger = UiNode(
            windowId = 1,
            path = listOf(0, 1),
            className = "android.widget.ImageButton",
            text = null,
            contentDescription = "Search",
            hint = null,
            viewId = "com.whatsapp:id/menuitem_search",
            bounds = Bounds(900, 80, 1020, 180),
            clickable = true,
        )
        val editor = UiNode(
            windowId = 1,
            path = listOf(0, 2),
            className = "android.widget.EditText",
            text = null,
            contentDescription = null,
            hint = "Search…",
            viewId = "com.whatsapp:id/search_src_text",
            bounds = Bounds(120, 80, 960, 180),
            clickable = true,
            editable = true,
            focused = true,
        )
        val snapWithTrigger = ScreenSnapshot(
            packageName = "com.whatsapp",
            displayWidth = 1080,
            displayHeight = 1920,
            roots = listOf(
                UiNode(1, listOf(0), "android.widget.FrameLayout", null, null, null, null, Bounds(0, 0, 1080, 1920), children = listOf(trigger)),
            ),
        )
        val snapWithEditor = ScreenSnapshot(
            packageName = "com.whatsapp",
            displayWidth = 1080,
            displayHeight = 1920,
            roots = listOf(
                UiNode(1, listOf(0), "android.widget.FrameLayout", null, null, null, null, Bounds(0, 0, 1080, 1920), children = listOf(editor)),
            ),
        )

        var currentSnap = snapWithTrigger
        var typedText: String? = null
        var submitted = false

        val fakeDevice = object : FakeSearchDevice() {
            override suspend fun preview(areas: List<Bounds>) = currentSnap
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                if (node == trigger) {
                    currentSnap = snapWithEditor
                    return true
                }
                return false
            }

            override suspend fun setText(node: UiNode, text: String): Boolean {
                if (node == editor) {
                    typedText = text
                    return true
                }
                return false
            }

            override suspend fun imeEnter(node: UiNode): Boolean {
                submitted = (node == editor)
                return submitted
            }
        }

        val ok = FastAppSearch.searchInApp(fakeDevice, "com.whatsapp", "mom")
        assertTrue(ok)
        assertEquals("mom", typedText)
        assertTrue(submitted)
    }

    @Test
    fun fastAppSearchFallsBackToSubmitButtonWhenImeEnterUnavailable() = runTest {
        val editor = UiNode(
            windowId = 1,
            path = listOf(0, 1),
            className = "android.widget.EditText",
            text = null,
            contentDescription = null,
            hint = "Search",
            viewId = "com.example:id/search_input",
            bounds = Bounds(40, 80, 880, 180),
            editable = true,
            focused = true,
        )
        val goButton = UiNode(
            windowId = 1,
            path = listOf(0, 2),
            className = "android.widget.Button",
            text = "Search",
            contentDescription = "Search",
            hint = null,
            viewId = "com.example:id/search_go_btn",
            bounds = Bounds(890, 80, 1040, 180),
            clickable = true,
        )
        val snap = ScreenSnapshot(
            packageName = "com.example",
            displayWidth = 1080,
            displayHeight = 1920,
            roots = listOf(
                UiNode(1, listOf(0), "android.widget.FrameLayout", null, null, null, null, Bounds(0, 0, 1080, 1920), children = listOf(editor, goButton)),
            ),
        )

        var clickedGo = false
        val fakeDevice = object : FakeSearchDevice() {
            override suspend fun preview(areas: List<Bounds>) = snap
            override suspend fun setText(node: UiNode, text: String) = true
            override suspend fun imeEnter(node: UiNode) = false
            override suspend fun click(node: UiNode, long: Boolean): Boolean {
                if (node == goButton) {
                    clickedGo = true
                    return true
                }
                return false
            }
        }

        val ok = FastAppSearch.searchInApp(fakeDevice, "com.example", "hello")
        assertTrue(ok)
        assertTrue(clickedGo)
        assertFalse(fakeDevice.launched)
    }

    @Test
    fun routesSpotifyPlayMusicAndSpecificSongs() {
        val generic = LocalCommandRouter.tryRoute("play music in spotify", apps)
        assertNotNull(generic)
        val gAction = generic!!.action as LocalCommandRouter.LocalAction.PlayInApp
        assertEquals("com.spotify.music", gAction.packageName)
        assertNull(gAction.query)

        val specific = LocalCommandRouter.tryRoute("play blinding lights on spotify", apps)
        assertNotNull(specific)
        val sAction = specific!!.action as LocalCommandRouter.LocalAction.PlayInApp
        assertEquals("com.spotify.music", sAction.packageName)
        assertEquals("blinding lights", sAction.query)
        assertEquals("spotify:search:blinding+lights", sAction.fallbackUri)

        val prefix = LocalCommandRouter.tryRoute("spotify play starboy", apps)
        assertNotNull(prefix)
        val pAction = prefix!!.action as LocalCommandRouter.LocalAction.PlayInApp
        assertEquals("com.spotify.music", pAction.packageName)
        assertEquals("starboy", pAction.query)

        val plainPlay = LocalCommandRouter.tryRoute("play music", apps)
        assertNotNull(plainPlay)
        assertTrue(plainPlay!!.action is LocalCommandRouter.LocalAction.Media)
    }

    @Test
    fun routesGoogleAndPrefixAppSearches() {
        val google = LocalCommandRouter.tryRoute("google weather tomorrow", apps)
        assertNotNull(google)
        assertEquals("com.android.chrome", google!!.packageName)
        assertTrue(google.uri!!.startsWith("https://www.google.com/search?q="))

        val ytPrefix = LocalCommandRouter.tryRoute("youtube search lofi beats", apps)
        assertNotNull(ytPrefix)
        assertEquals("com.google.android.youtube", ytPrefix!!.packageName)
        assertTrue(ytPrefix.uri!!.contains("lofi+beats"))
    }

    @Test
    fun filterLeanToolsDropsSchemasForPureQaAndKeepsForScreenSummary() {
        val dummyTools = listOf(
            com.phoneuse.model.ToolSpec("tap", "tap", kotlinx.serialization.json.JsonObject(emptyMap())),
            com.phoneuse.model.ToolSpec("get_screen", "get_screen", kotlinx.serialization.json.JsonObject(emptyMap())),
            com.phoneuse.model.ToolSpec("finish", "finish", kotlinx.serialization.json.JsonObject(emptyMap())),
        )
        assertTrue(AgentLoop.filterLeanTools(dummyTools, "define photosynthesis", freshChat = true).isEmpty())
        assertTrue(AgentLoop.filterLeanTools(dummyTools, "summarize quantum computing", freshChat = true).isEmpty())
        assertFalse(AgentLoop.filterLeanTools(dummyTools, "summarize this screen", freshChat = true).isEmpty())
        assertFalse(AgentLoop.filterLeanTools(dummyTools, "summarize", observeFirst = true, freshChat = true).isEmpty())
    }

    private open class FakeSearchDevice : DeviceController {
        var launched = false
        override suspend fun snapshot() = throw UnsupportedOperationException()
        override suspend fun screenshot(limits: com.phoneuse.screen.ImageLimits) = null
        override suspend fun tap(x: Int, y: Int) = false
        override suspend fun longPress(x: Int, y: Int) = false
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = false
        override suspend fun setText(node: UiNode, text: String) = false
        override suspend fun imeEnter(node: UiNode) = false
        override suspend fun scroll(node: UiNode?, direction: String) = false
        override suspend fun globalAction(action: GlobalAction) = false
        override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean {
            launched = true
            return true
        }
        override suspend fun openUri(uri: String) = false
        override suspend fun installedApps() = emptyList<AppInfo>()
        override suspend fun waitForIdle(timeoutMs: Long) {}
    }
}
