package com.phoneuse.agent

import com.phoneuse.i18n.tr
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Zero-LLM-call deterministic router for unambiguous local intents:
 * flashlight, volume, media control, alarm/timer, app launch (resolved via cached
 * ACTION_MAIN/CATEGORY_LAUNCHER app labels — never raw package names), and YouTube search deep links.
 */
object LocalCommandRouter {
    sealed interface LocalAction {
        data class OpenApp(val packageName: String) : LocalAction
        data class OpenUri(val uri: String, val packageName: String? = null) : LocalAction
        data class Flashlight(val on: Boolean) : LocalAction
        data class Volume(val action: String, val level: Int? = null) : LocalAction
        data class Media(val command: String) : LocalAction
        data class Alarm(val hour: Int, val minute: Int) : LocalAction
        data class Timer(val seconds: Int) : LocalAction
        data class SearchInApp(val packageName: String, val appLabel: String, val query: String) : LocalAction
        data class PlayInApp(val packageName: String, val query: String?, val fallbackUri: String? = null) : LocalAction
        data class Navigation(val action: GlobalAction) : LocalAction
        data class Research(val rawCommand: String) : LocalAction
    }

    data class LocalRoute(
        val uri: String? = null,
        val packageName: String? = null,
        val summary: String,
        val stayInApp: Boolean = true,
        val action: LocalAction? = null,
    )

    private const val YOUTUBE_PKG = "com.google.android.youtube"
    private const val YT_MUSIC_PKG = "com.google.android.apps.youtube.music"
    private const val MAPS_PKG = "com.google.android.apps.maps"
    private const val SPOTIFY_PKG = "com.spotify.music"
    private const val PLAY_STORE_PKG = "com.android.vending"
    private const val WIKIPEDIA_PKG = "org.wikipedia"
    private const val REDDIT_PKG = "com.reddit.frontpage"
    private const val X_PKG = "com.twitter.android"
    private val BROWSER_PKGS = listOf(
        "com.android.chrome",
        "com.brave.browser",
        "org.mozilla.firefox",
        "com.duckduckgo.mobile.android",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.sec.android.app.sbrowser",
    )
    private val BROWSER_PKG_SET = BROWSER_PKGS.toSet()

    /** Common Korean/English aliases mapped to lowercase canonical app labels. */
    private val APP_ALIASES: Map<String, List<String>> = mapOf(
        "유튜브" to listOf("youtube"),
        "유투브" to listOf("youtube"),
        "yt" to listOf("youtube"),
        "유튜브 뮤직" to listOf("yt music", "youtube music"),
        "yt music" to listOf("yt music", "youtube music"),
        "youtube music" to listOf("yt music", "youtube music"),
        "설정" to listOf("settings"),
        "카메라" to listOf("camera"),
        "시계" to listOf("clock"),
        "갤러리" to listOf("gallery", "photos"),
        "크롬" to listOf("chrome"),
        "브라우저" to listOf("chrome", "brave", "firefox", "duckduckgo", "samsung internet"),
        "browser" to listOf("chrome", "brave", "firefox", "duckduckgo", "samsung internet"),
        "구글" to listOf("chrome", "google", "brave", "firefox", "duckduckgo"),
        "google" to listOf("chrome", "google", "brave", "firefox", "duckduckgo"),
        "지도" to listOf("maps", "google maps"),
        "구글 지도" to listOf("maps", "google maps"),
        "플레이스토어" to listOf("play store", "google play store"),
        "플레이 스토어" to listOf("play store", "google play store"),
        "스포티파이" to listOf("spotify"),
        "왓츠앱" to listOf("whatsapp"),
        "텔레그램" to listOf("telegram"),
        "인스타" to listOf("instagram"),
        "인스타그램" to listOf("instagram"),
        "연락처" to listOf("contacts"),
        "메시지" to listOf("messages"),
        "문자" to listOf("messages"),
        "위키피디아" to listOf("wikipedia"),
        "wiki" to listOf("wikipedia"),
        "x" to listOf("x", "twitter"),
        "twitter" to listOf("x", "twitter"),
    )

    private val YT_SEARCH_EN = Regex(
        """^(?:open|launch|start)\s+(?:youtube|yt)\s+(?:and\s+)?(?:search(?:\s+for)?|find|play)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val YT_SEARCH_DIRECT_EN = Regex(
        """^search\s+(?:on\s+)?(?:youtube|yt)\s+(?:for\s+)?(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val YT_SEARCH_KO = Regex("""^(?:유튜브|유투브)(?:에서)?\s+(.+?)\s*(?:검색|찾아줘|검색해줘|틀어줘|재생해줘)$""")

    private val SPOTIFY_PLAY_GENERIC_EN = Regex(
        """^(?:(?:open|launch|start)\s+spotify\s+and\s+(?:play|resume|start)(?:\s+(?:some|my|the))?(?:\s+(?:music|songs?|tracks?|something))?|(?:play|resume|start)\s+(?:(?:some|my|the)\s+)?(?:music|songs?|tracks?|something)?\s*(?:on|in)\s+spotify|(?:play|resume)\s+spotify)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SPOTIFY_PLAY_QUERY_EN = Regex(
        """^(?:open\s+spotify\s+and\s+play|play\s+(.+?)\s+(?:on|in)\s+spotify|play\s+(.+?)\s+spotify|spotify\s+play)\s*(.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val SPOTIFY_PLAY_KO = Regex(
        """^스포티파이(?:에서|\s*열고)?\s*(?:(.+?)\s*)?(?:음악\s*)?(?:틀어줘|재생해줘|재생)$""",
    )
    private val GENERIC_MUSIC_WORDS = setOf("music", "song", "songs", "track", "tracks", "some music", "my music", "something", "음악", "노래")

    private val GOOGLE_SEARCH_EN = Regex(
        """^(?:google(?:\s+search)?(?:\s+for)?|search\s+(?:on\s+)?google(?:\s+for)?|web\s+search(?:\s+for)?)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val GOOGLE_SEARCH_ON_EN = Regex(
        """^search\s+(?:for\s+)?(.+?)\s+(?:on|in)\s+google$""",
        RegexOption.IGNORE_CASE,
    )

    private val APP_SEARCH_OPEN_EN = Regex(
        """^(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app)?\s+and\s+(?:search(?:\s+for)?|find|look\s+up|play)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val APP_SEARCH_IN_EN = Regex(
        """^(?:search(?:\s+for)?|find|look\s+up|play)\s+(.+?)\s+(?:on|in)\s+(?:the\s+)?(.+?)(?:\s+app)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val APP_SEARCH_FOR_EN = Regex(
        """^search\s+(?:on\s+|in\s+)?(.+?)\s+for\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val APP_SEARCH_PREFIX_EN = Regex(
        """^(.+?)\s+(?:search(?:\s+for)?|find|look\s+up)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val APP_SEARCH_KO = Regex(
        """^(.+?)(?:에서|를\s*열고|을\s*열고|\s+열고)\s+(.+?)\s*(?:검색해줘|검색해|검색|찾아줘|찾아|틀어줘|재생해줘)$""",
    )
    private val MULTI_STEP_GUARD = Regex(
        """(?:,\s*and\b|\band\s+(?:then|send|message|text|call|turn|set|delete|remove|buy|pay|order|share|reply)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private val OPEN_APP_EN = Regex("""^(?:open|launch|start)\s+(?:the\s+)?(.+?)(?:\s+app)?$""", RegexOption.IGNORE_CASE)
    private val OPEN_APP_KO = Regex("""^(.+?)\s*(?:앱\s*)?(?:열어줘|열어|실행해줘|실행|켜줘)$""")

    private val FLASHLIGHT_ON = Regex(
        """^(?:turn\s+on\s+(?:the\s+)?(?:flashlight|torch)|(?:flashlight|torch)\s+on|손전등\s*(?:켜줘|켜|온))$""",
        RegexOption.IGNORE_CASE,
    )
    private val FLASHLIGHT_OFF = Regex(
        """^(?:turn\s+off\s+(?:the\s+)?(?:flashlight|torch)|(?:flashlight|torch)\s+off|손전등\s*(?:꺼줘|꺼|오프))$""",
        RegexOption.IGNORE_CASE,
    )

    private val VOL_UP = Regex("""^(?:volume\s+up|turn\s+up\s+(?:the\s+)?volume|increase\s+volume|볼륨\s*(?:올려줘|올려|크게)|소리\s*키워줘)$""", RegexOption.IGNORE_CASE)
    private val VOL_DOWN = Regex("""^(?:volume\s+down|turn\s+down\s+(?:the\s+)?volume|decrease\s+volume|볼륨\s*(?:내려줘|내려|작게)|소리\s*줄여줘)$""", RegexOption.IGNORE_CASE)
    private val VOL_MUTE = Regex("""^(?:mute|mute\s+volume|silence|음소거|무음)$""", RegexOption.IGNORE_CASE)
    private val VOL_SET = Regex("""^(?:set\s+)?volume(?:\s+to)?\s+(\d{1,3})%?$""", RegexOption.IGNORE_CASE)

    private val MEDIA_PAUSE = Regex("""^(?:pause|pause\s+music|stop\s+music|일시\s*정지|음악\s*멈춰줘|멈춰줘)$""", RegexOption.IGNORE_CASE)
    private val MEDIA_PLAY = Regex("""^(?:play|resume|play\s+music|resume\s+music|재생|계속\s*재생|음악\s*틀어줘)$""", RegexOption.IGNORE_CASE)
    private val MEDIA_NEXT = Regex("""^(?:next|next\s+track|next\s+song|skip|다음\s*곡|넘겨줘)$""", RegexOption.IGNORE_CASE)
    private val MEDIA_PREV = Regex("""^(?:previous|prev|previous\s+track|previous\s+song|이전\s*곡)$""", RegexOption.IGNORE_CASE)

    private val TIMER_EN = Regex("""^(?:set\s+(?:a\s+)?timer(?:\s+for)?|timer(?:\s+for)?)\s+(\d+)\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours)$""", RegexOption.IGNORE_CASE)
    private val TIMER_KO = Regex("""^(\d+)\s*(초|분|시간)\s*타이머(?:\s*(?:설정|맞춰줘|시작|해줘))?$""")
    private val ALARM_EN = Regex("""^(?:set\s+(?:an\s+)?alarm(?:\s+for)?|alarm(?:\s+for)?)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""", RegexOption.IGNORE_CASE)
    private val NAV_HOME_REGEX = Regex("""^(?:go\s+home|home|close\s+(?:this\s+|current\s+)?app|홈|홈으로|앱\s*닫아줘)$""", RegexOption.IGNORE_CASE)
    private val NAV_BACK_REGEX = Regex("""^(?:go\s+back|back|뒤로|뒤로\s*가)$""", RegexOption.IGNORE_CASE)

    @Volatile private var cachedAppsRef: List<AppInfo>? = null
    @Volatile private var cachedLabelMap: Map<String, AppInfo> = emptyMap()

    /** Cached normalized launcher-label -> [AppInfo] map (ACTION_MAIN/CATEGORY_LAUNCHER). */
    private fun labelMap(installedApps: List<AppInfo>): Map<String, AppInfo> {
        if (cachedAppsRef === installedApps) return cachedLabelMap
        val map = LinkedHashMap<String, AppInfo>()
        for (app in installedApps) {
            val key = normalizeLabel(app.label)
            if (key.isNotEmpty() && key !in map) map[key] = app
        }
        cachedAppsRef = installedApps
        cachedLabelMap = map
        return map
    }

    private fun normalizeLabel(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun resolveApp(spoken: String, installedApps: List<AppInfo>): AppInfo? {
        val norm = normalizeLabel(spoken)
        if (norm.isEmpty()) return null
        val map = labelMap(installedApps)
        map[norm]?.let { return it }
        APP_ALIASES[norm]?.forEach { alias ->
            map[alias]?.let { return it }
        }
        // Only match by launcher label prefix/exact token — never match raw package names.
        return map.entries.firstOrNull { (label, _) ->
            label == norm || label.startsWith("$norm ") || label.endsWith(" $norm")
        }?.value
    }

    fun tryRoute(
        userText: String,
        installedApps: List<AppInfo>,
        packageInstalled: (String) -> Boolean = { pkg -> installedApps.any { it.packageName == pkg } },
    ): LocalRoute? {
        val text = userText.trim().replace(Regex("[.!?]+$"), "").trim()
        if (text.isEmpty()) return null
        if (com.phoneuse.research.ResearchSkill.matches(text)) {
            return LocalRoute(
                summary = tr("Researching…", "조사 중이에요…"),
                stayInApp = true,
                action = LocalAction.Research(text),
            )
        }
        if (text.length > 160) return null

        // 0. Instant navigation (home, close app, back)
        if (NAV_HOME_REGEX.matches(text)) {
            return LocalRoute(
                summary = tr("All set, Sunny—back home.", "홈으로 이동했어요."),
                stayInApp = false,
                action = LocalAction.Navigation(GlobalAction.HOME),
            )
        }
        if (NAV_BACK_REGEX.matches(text)) {
            return LocalRoute(
                summary = tr("Got it, Sunny—going back.", "뒤로 갔어요."),
                stayInApp = false,
                action = LocalAction.Navigation(GlobalAction.BACK),
            )
        }

        // 1. Flashlight
        if (FLASHLIGHT_ON.matches(text)) {
            return LocalRoute(
                summary = tr("Got it, Sunny—flashlight's on.", "손전등을 켰어요."),
                stayInApp = false,
                action = LocalAction.Flashlight(on = true),
            )
        }
        if (FLASHLIGHT_OFF.matches(text)) {
            return LocalRoute(
                summary = tr("All set for you—flashlight's off.", "손전등을 껐어요."),
                stayInApp = false,
                action = LocalAction.Flashlight(on = false),
            )
        }

        // 2. Volume
        if (VOL_UP.matches(text)) {
            return LocalRoute(
                summary = tr("All set for you—volume's up.", "볼륨을 올렸어요."),
                stayInApp = false,
                action = LocalAction.Volume("up"),
            )
        }
        if (VOL_DOWN.matches(text)) {
            return LocalRoute(
                summary = tr("Got it, Sunny—volume's down.", "볼륨을 내렸어요."),
                stayInApp = false,
                action = LocalAction.Volume("down"),
            )
        }
        if (VOL_MUTE.matches(text)) {
            return LocalRoute(
                summary = tr("Muted for you, Sunny.", "음소거했어요."),
                stayInApp = false,
                action = LocalAction.Volume("mute"),
            )
        }
        VOL_SET.matchEntire(text)?.let { m ->
            val pct = m.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return LocalRoute(
                summary = tr("All set—volume's at $pct%.", "볼륨을 $pct%로 설정했어요."),
                stayInApp = false,
                action = LocalAction.Volume("set", level = pct),
            )
        }

        // 3. Media controls
        if (MEDIA_PAUSE.matches(text)) {
            return LocalRoute(summary = tr("Paused that for you, Sunny.", "재생을 일시 정지했어요."), stayInApp = false, action = LocalAction.Media("pause"))
        }
        if (MEDIA_PLAY.matches(text)) {
            return LocalRoute(summary = tr("Resuming playback for you.", "재생을 시작했어요."), stayInApp = false, action = LocalAction.Media("play"))
        }
        if (MEDIA_NEXT.matches(text)) {
            return LocalRoute(summary = tr("Skipping to the next track.", "다음 곡으로 넘겼어요."), stayInApp = false, action = LocalAction.Media("next"))
        }
        if (MEDIA_PREV.matches(text)) {
            return LocalRoute(summary = tr("Going back to the previous track.", "이전 곡으로 돌아갔어요."), stayInApp = false, action = LocalAction.Media("previous"))
        }

        // 4. Timer & Alarm
        TIMER_EN.matchEntire(text)?.let { m ->
            val amount = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val unit = m.groupValues[2].lowercase()
            val seconds = when {
                unit.startsWith("h") -> amount * 3600
                unit.startsWith("m") -> amount * 60
                else -> amount
            }
            return LocalRoute(
                summary = tr("Timer set for $amount $unit.", "$amount${unit} 타이머를 설정했어요."),
                stayInApp = false,
                action = LocalAction.Timer(seconds),
            )
        }
        TIMER_KO.matchEntire(text)?.let { m ->
            val amount = m.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
            val unit = m.groupValues[2]
            val seconds = when (unit) {
                "시간" -> amount * 3600
                "분" -> amount * 60
                else -> amount
            }
            return LocalRoute(
                summary = tr("Timer set for $seconds seconds.", "$amount$unit 타이머를 설정했어요."),
                stayInApp = false,
                action = LocalAction.Timer(seconds),
            )
        }
        ALARM_EN.matchEntire(text)?.let { m ->
            var hour = m.groupValues[1].toIntOrNull() ?: return null
            val minute = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3].lowercase()
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour !in 0..23 || minute !in 0..59) return null
            val formatted = "%02d:%02d".format(hour, minute)
            return LocalRoute(
                summary = tr("Alarm set for $formatted.", "$formatted 알람을 설정했어요."),
                stayInApp = false,
                action = LocalAction.Alarm(hour, minute),
            )
        }

        // 5. Spotify direct play / play-from-search (0 LLM calls)
        if (packageInstalled(SPOTIFY_PKG)) {
            if (SPOTIFY_PLAY_GENERIC_EN.matches(text)) {
                return LocalRoute(
                    packageName = SPOTIFY_PKG,
                    summary = tr("Playing music on Spotify.", "스포티파이에서 음악을 재생했어요."),
                    stayInApp = true,
                    action = LocalAction.PlayInApp(SPOTIFY_PKG, query = null),
                )
            }
            val spotifyQuery = SPOTIFY_PLAY_QUERY_EN.matchEntire(text)?.let { m ->
                m.groupValues[1].ifBlank { m.groupValues[2] }.ifBlank { m.groupValues[3] }.trim()
            } ?: SPOTIFY_PLAY_KO.matchEntire(text)?.groupValues?.get(1)?.trim()
            if (spotifyQuery != null && !MULTI_STEP_GUARD.containsMatchIn(spotifyQuery)) {
                if (spotifyQuery.isEmpty() || spotifyQuery.lowercase() in GENERIC_MUSIC_WORDS) {
                    return LocalRoute(
                        packageName = SPOTIFY_PKG,
                        summary = tr("Playing music on Spotify.", "스포티파이에서 음악을 재생했어요."),
                        stayInApp = true,
                        action = LocalAction.PlayInApp(SPOTIFY_PKG, query = null),
                    )
                }
                val encoded = URLEncoder.encode(spotifyQuery, StandardCharsets.UTF_8.name())
                val fallbackUri = "spotify:search:$encoded"
                return LocalRoute(
                    uri = fallbackUri,
                    packageName = SPOTIFY_PKG,
                    summary = tr("Playing \"$spotifyQuery\" on Spotify.", "스포티파이에서 \"$spotifyQuery\"를 재생했어요."),
                    stayInApp = true,
                    action = LocalAction.PlayInApp(SPOTIFY_PKG, query = spotifyQuery, fallbackUri = fallbackUri),
                )
            }
        }

        // 6. YouTube search deep link (0 LLM calls)
        val ytQuery = (YT_SEARCH_EN.matchEntire(text)
            ?: YT_SEARCH_DIRECT_EN.matchEntire(text)
            ?: YT_SEARCH_KO.matchEntire(text))
            ?.groupValues?.get(1)?.trim()
        if (!ytQuery.isNullOrEmpty() && !MULTI_STEP_GUARD.containsMatchIn(ytQuery) && packageInstalled(YOUTUBE_PKG)) {
            val encoded = URLEncoder.encode(ytQuery, StandardCharsets.UTF_8.name())
            val uri = "https://www.youtube.com/results?search_query=$encoded"
            return LocalRoute(
                uri = uri,
                packageName = YOUTUBE_PKG,
                summary = tr("Opened YouTube search for \"$ytQuery\".", "유튜브에서 \"$ytQuery\" 검색 결과를 열었어요."),
                stayInApp = true,
                action = LocalAction.OpenUri(uri, YOUTUBE_PKG),
            )
        }

        // 7. Explicit Google / web search in browser (0 LLM calls)
        val googleQuery = (GOOGLE_SEARCH_EN.matchEntire(text) ?: GOOGLE_SEARCH_ON_EN.matchEntire(text))
            ?.groupValues?.get(1)?.trim()
        if (!googleQuery.isNullOrEmpty() && !MULTI_STEP_GUARD.containsMatchIn(googleQuery)) {
            val browserPkg = BROWSER_PKGS.firstOrNull { packageInstalled(it) }
            if (browserPkg != null) {
                val encoded = URLEncoder.encode(googleQuery, StandardCharsets.UTF_8.name())
                val uri = "https://www.google.com/search?q=$encoded"
                return LocalRoute(
                    uri = uri,
                    packageName = browserPkg,
                    summary = tr("Searched Google for \"$googleQuery\".", "구글에서 \"$googleQuery\"를 검색했어요."),
                    stayInApp = true,
                    action = LocalAction.OpenUri(uri, browserPkg),
                )
            }
        }

        // 8. Fast search in ANY installed app (deep link when known, else zero-LLM UI search)
        extractAppSearch(text)?.let { (appName, rawQuery) ->
            val query = rawQuery.trim()
            if (query.isEmpty() || MULTI_STEP_GUARD.containsMatchIn(appName) || MULTI_STEP_GUARD.containsMatchIn(query)) {
                return null
            }
            val app = resolveApp(appName, installedApps) ?: return null
            if (!packageInstalled(app.packageName)) return null
            val deepUri = buildSearchUri(app.packageName, query)
            if (deepUri != null) {
                return LocalRoute(
                    uri = deepUri,
                    packageName = app.packageName,
                    summary = tr("Searched \"$query\" in ${app.label}.", "${app.label}에서 \"$query\" 검색 결과를 열었어요."),
                    stayInApp = true,
                    action = LocalAction.OpenUri(deepUri, app.packageName),
                )
            }
            return LocalRoute(
                packageName = app.packageName,
                summary = tr("Searched \"$query\" in ${app.label}.", "${app.label}에서 \"$query\"를 검색했어요."),
                stayInApp = true,
                action = LocalAction.SearchInApp(app.packageName, app.label, query),
            )
        }

        // 9. Simple app launch (strictly resolved from cached launcher labels, NOT raw package names)
        val appCandidate = (OPEN_APP_EN.matchEntire(text) ?: OPEN_APP_KO.matchEntire(text))
            ?.groupValues?.get(1)?.trim()
        if (!appCandidate.isNullOrEmpty() && !appCandidate.contains(" and ", ignoreCase = true)) {
            val app = resolveApp(appCandidate, installedApps) ?: return null
            if (!packageInstalled(app.packageName)) return null
            return LocalRoute(
                packageName = app.packageName,
                summary = tr("On it, Sunny—opening ${app.label}.", "${app.label} 앱을 열었어요."),
                stayInApp = true,
                action = LocalAction.OpenApp(app.packageName),
            )
        }

        return null
    }

    private fun extractAppSearch(text: String): Pair<String, String>? {
        APP_SEARCH_OPEN_EN.matchEntire(text)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        APP_SEARCH_IN_EN.matchEntire(text)?.let { m ->
            return m.groupValues[2].trim() to m.groupValues[1].trim()
        }
        APP_SEARCH_FOR_EN.matchEntire(text)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        APP_SEARCH_PREFIX_EN.matchEntire(text)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        APP_SEARCH_KO.matchEntire(text)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        return null
    }

    private fun buildSearchUri(packageName: String, query: String): String? {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        return when {
            packageName == YOUTUBE_PKG -> "https://www.youtube.com/results?search_query=$encoded"
            packageName == YT_MUSIC_PKG -> "https://music.youtube.com/search?q=$encoded"
            packageName == MAPS_PKG -> "geo:0,0?q=$encoded"
            packageName == SPOTIFY_PKG -> "spotify:search:$encoded"
            packageName == PLAY_STORE_PKG -> "market://search?q=$encoded"
            packageName == WIKIPEDIA_PKG -> "https://en.wikipedia.org/wiki/Special:Search?search=$encoded"
            packageName == REDDIT_PKG -> "https://www.reddit.com/search/?q=$encoded"
            packageName == X_PKG -> "https://x.com/search?q=$encoded"
            packageName in BROWSER_PKG_SET -> "https://www.google.com/search?q=$encoded"
            else -> null
        }
    }
}
