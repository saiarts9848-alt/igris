package com.phoneuse.e2e

import com.phoneuse.agent.AppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Tier 2: Milestone 4 Contracts — 0-LLM-Call Local Command Router (Feature 11).
 */
class E2eM4ContractsTest {
    @get:Rule val langRule = LangRule()

    private val apps = listOf(
        AppInfo("com.google.android.youtube", "YouTube"),
        AppInfo("com.android.settings", "Settings"),
    )

    /** Feature 11a: LocalCommandRouter launches app with 0 LLM calls [FAIL_UNTIL_M4] */
    @Test fun f11_localRouterLaunchesAppWithZeroLlmCalls() {
        val enRoute = LocalCommandRouterBridge.tryRoute("open youtube", apps)
        assertNotNull("Expected route for 'open youtube'", enRoute)
        assertEquals("com.google.android.youtube", enRoute!!.packageName)
        assertTrue(enRoute.stayInApp)

        val koRoute = LocalCommandRouterBridge.tryRoute("유튜브 열어줘", apps)
        assertNotNull("Expected route for '유튜브 열어줘'", koRoute)
        assertEquals("com.google.android.youtube", koRoute!!.packageName)
        assertTrue(koRoute.stayInApp)
    }

    /** Feature 11b: LocalCommandRouter routes YouTube search to deep link [FAIL_UNTIL_M4] */
    @Test fun f11_localRouterRoutesYouTubeSearchToDeepLink() {
        val route = LocalCommandRouterBridge.tryRoute("open youtube and search lofi beats", apps)
        assertNotNull("Expected route for 'open youtube and search lofi beats'", route)
        val uri = route!!.uri.orEmpty()
        assertTrue(
            "Expected YouTube search URI, got '$uri'",
            uri.contains("youtube.com/results") && (uri.contains("lofi+beats") || uri.contains("lofi%20beats")),
        )
        assertTrue(route.stayInApp)
    }

    /** Feature 11c: AndroidManifest.xml declares <queries> for YouTube / ACTION_VIEW https [FAIL_UNTIL_M4] */
    @Test fun f11_manifestDeclaresQueriesForPackageTargetedIntents() {
        val candidates = listOf(
            File("app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
        )
        val manifest = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate AndroidManifest.xml from ${File(".").absolutePath}")
        val xml = manifest.readText()
        val queriesBlock = Regex("<queries>[\\s\\S]*?</queries>").find(xml)?.value
        assertNotNull("AndroidManifest.xml must declare a <queries> block", queriesBlock)
        assertTrue(
            "AndroidManifest.xml <queries> must declare com.google.android.youtube or ACTION_VIEW https",
            queriesBlock!!.contains("com.google.android.youtube") ||
                (queriesBlock.contains("android.intent.action.VIEW") && queriesBlock.contains("https")),
        )
    }
}
