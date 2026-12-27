package com.phoneuse.ui.settings

import com.phoneuse.i18n.tr

/** Where a setting lives: one of the settings pages, or a board of its own outside them. */
enum class SettingsDest(val external: Boolean = false) {
    MAIN, MODELS, PROVIDER, PERMISSIONS, PRIVACY, EXPORT, PHONE_CONTROL, PERSONAL, NOTIFICATIONS, VOICE, DISPLAY, ADVANCED, ABOUT, LICENSES,
    MEMORY_BOARD(true), CONNECTORS_BOARD(true), USAGE_BOARD(true), SKYDIVE_SHEET(true),
}

/** A page's name, as a search result shows where a setting is. */
fun SettingsDest.title(): String = when (this) {
    SettingsDest.MAIN -> tr("Me", "나")
    SettingsDest.MODELS, SettingsDest.PROVIDER -> tr("AI models", "AI 모델")
    SettingsDest.PERMISSIONS -> tr("Permissions", "권한")
    SettingsDest.PRIVACY -> tr("Privacy and data", "개인정보와 데이터")
    SettingsDest.EXPORT -> tr("Export chats", "대화 내보내기")
    SettingsDest.PHONE_CONTROL -> tr("Phone control", "폰 조작")
    SettingsDest.PERSONAL -> tr("Personalization", "맞춤 설정")
    SettingsDest.NOTIFICATIONS -> tr("Notifications", "알림")
    SettingsDest.VOICE -> tr("Voice", "음성")
    SettingsDest.DISPLAY -> tr("Display", "화면 표시")
    SettingsDest.ADVANCED -> tr("Advanced", "고급")
    SettingsDest.ABOUT -> tr("About", "앱 정보")
    SettingsDest.LICENSES -> tr("Open-source licenses", "오픈소스 라이선스")
    SettingsDest.MEMORY_BOARD -> tr("Memory", "기억")
    SettingsDest.CONNECTORS_BOARD -> tr("Connectors", "커넥터")
    SettingsDest.USAGE_BOARD -> tr("Usage", "사용량")
    SettingsDest.SKYDIVE_SHEET -> "Skydive"
}

/**
 * One searchable setting: [id] is the anchor of its row on [dest]. Both languages are searched whatever the app
 * shows, so "theme" finds 테마 too, and [keywords] holds the other words people use for it.
 */
data class SettingEntry(val id: String, val dest: SettingsDest, val en: String, val ko: String, val keywords: List<String> = emptyList()) {
    val title: String get() = tr(en, ko)
}

/** Every setting the search field finds. Each id is a row's anchor on its page. */
object SettingsIndex {
    val entries: List<SettingEntry> = listOf(
        // AI models
        SettingEntry("models", SettingsDest.MODELS, "AI models", "AI 모델", listOf("provider", "프로바이더", "공급자", "gpt", "claude", "gemini", "grok", "chatgpt", "openai", "모델 선택", "model")),
        SettingEntry("model.default", SettingsDest.MODELS, "Connected AIs", "연결된 AI", listOf("default ai", "기본 AI", "default model", "기본 모델", "모델 변경", "disconnect", "연결 해제", "키 바꾸기")),
        SettingEntry("model.add", SettingsDest.MODELS, "Connect an AI", "AI 연결하기", listOf("add", "추가", "api key", "api 키", "connect", "연결", "로그인", "sign in", "openrouter", "ollama", "server", "서버")),
        SettingEntry("model.web", SettingsDest.MODELS, "Web search", "웹 검색", listOf("internet", "인터넷", "sources", "출처")),
        SettingEntry("model.fast", SettingsDest.MODELS, "Fast mode", "Fast 모드", listOf("fast", "빠른 모드", "빠르게", "speed", "속도", "priority")),
        SettingEntry("usage", SettingsDest.USAGE_BOARD, "Usage", "사용량", listOf("tokens", "토큰", "cost", "비용", "limit", "한도")),
        // Personalization
        SettingEntry("personal.style", SettingsDest.PERSONAL, "Tone and name", "말투와 호칭", listOf("formal", "존댓말", "반말", "name", "이름", "answer length", "답 길이")),
        SettingEntry("personal.about", SettingsDest.PERSONAL, "Tell me about you", "나에 대해 알려주기", listOf("profile", "프로필", "job", "직업")),
        // Memory: its own tab, where "기억 사용" and "대화에서 자동으로 기억" are.
        SettingEntry("memory.manage", SettingsDest.MEMORY_BOARD, "Memory", "기억", listOf("memory", "메모리", "remembered", "기억 관리", "manage memory")),
        SettingEntry("memory.use", SettingsDest.MEMORY_BOARD, "Use memory", "기억 사용", listOf("memory", "메모리")),
        SettingEntry("memory.auto", SettingsDest.MEMORY_BOARD, "Remember from chats automatically", "대화에서 자동으로 기억", listOf("memory", "메모리", "auto")),
        // Connections
        SettingEntry("connectors", SettingsDest.CONNECTORS_BOARD, "Connectors", "커넥터", listOf("google", "notion", "mcp", "calendar", "캘린더", "gmail")),
        SettingEntry("skydive", SettingsDest.SKYDIVE_SHEET, "Skydive", "Skydive", listOf("floating", "플로팅", "overlay", "스카이다이브")),
        // Permissions
        SettingEntry("permissions", SettingsDest.PERMISSIONS, "Permissions", "권한", listOf("revoke", "해제", "허용", "allow", "access", "접근")),
        SettingEntry("perm.ACCESSIBILITY", SettingsDest.PERMISSIONS, "Accessibility service", "접근성 서비스", listOf("accessibility", "접근성", "screen", "화면")),
        SettingEntry("perm.NOTIFICATIONS", SettingsDest.PERMISSIONS, "Notifications permission", "알림 권한"),
        SettingEntry("perm.NOTIFICATION_ACCESS", SettingsDest.PERMISSIONS, "Notification access", "알림 읽기", listOf("listener")),
        SettingEntry("perm.MICROPHONE", SettingsDest.PERMISSIONS, "Microphone", "마이크", listOf("mic", "voice", "음성")),
        SettingEntry("perm.LOCATION", SettingsDest.PERMISSIONS, "Location", "위치", listOf("gps", "place", "장소")),
        SettingEntry("perm.CALENDAR", SettingsDest.PERMISSIONS, "Calendar", "캘린더", listOf("schedule", "일정")),
        SettingEntry("perm.PHOTOS", SettingsDest.PERMISSIONS, "Photos", "사진", listOf("gallery", "갤러리", "images")),
        SettingEntry("perm.ALL_FILES", SettingsDest.PERMISSIONS, "All files access", "모든 파일 접근", listOf("storage", "저장공간", "files", "파일")),
        SettingEntry("perm.NEARBY", SettingsDest.PERMISSIONS, "Nearby devices", "근처 기기", listOf("bluetooth", "블루투스")),
        SettingEntry("perm.DND", SettingsDest.PERMISSIONS, "Do Not Disturb access", "방해 금지 접근", listOf("silent", "무음")),
        SettingEntry("perm.ASSISTANT", SettingsDest.PERMISSIONS, "Default digital assistant", "기본 디지털 어시스턴트", listOf("side button", "측면 버튼", "assistant")),
        SettingEntry("perm.BATTERY", SettingsDest.PERMISSIONS, "Battery optimization exemption", "배터리 최적화 예외", listOf("battery", "배터리", "background")),
        SettingEntry("accounts", SettingsDest.PERMISSIONS, "Connected accounts and keys", "연결된 계정과 키", listOf("token", "토큰", "api key", "sign out", "로그아웃", "disconnect", "연결 해제")),
        SettingEntry("accounts.revokeAll", SettingsDest.PERMISSIONS, "Remove all sign-ins and keys", "모든 로그인과 키 해제", listOf("revoke all", "모두 해제")),
        // Phone control
        SettingEntry("control.confirmSend", SettingsDest.PHONE_CONTROL, "Confirm before sending messages", "메시지 보내기 전 확인", listOf("approve", "승인", "confirm", "확인")),
        SettingEntry("control.locks", SettingsDest.PHONE_CONTROL, "Always-on protections", "항상 켜진 보호", listOf("payment", "결제", "password", "비밀번호", "delete", "삭제")),
        SettingEntry("control.floatingButton", SettingsDest.PHONE_CONTROL, "Floating voice button", "플로팅 음성 버튼", listOf("floating", "bubble", "orb", "mic", "플로팅", "음성")),
        SettingEntry("control.treeFirst", SettingsDest.PHONE_CONTROL, "Tree-first fast mode", "텍스트 우선 빠른 모드", listOf("screenshot", "fast", "speed", "tree", "tokens", "빠른", "스크린샷")),
        SettingEntry("control.speed", SettingsDest.PHONE_CONTROL, "Control speed", "조작 속도", listOf("slow", "fast", "천천히", "빠르게")),
        SettingEntry("control.assist", SettingsDest.PHONE_CONTROL, "Press and hold side button", "측면 버튼 길게 누르기", listOf("side key", "assistant", "어시스턴트")),
        // Notifications
        SettingEntry("notify.quiet", SettingsDest.NOTIFICATIONS, "Quiet hours", "방해하지 않는 시간", listOf("do not disturb", "방해 금지", "night", "밤")),
        SettingEntry("notify.system", SettingsDest.NOTIFICATIONS, "Notification settings", "알림 설정", listOf("sound", "소리", "vibration", "진동")),
        // Voice
        SettingEntry("voice.groqToggle", SettingsDest.VOICE, "Use Groq Whisper (whisper-large-v3-turbo)", "Groq Whisper 사용 (whisper-large-v3-turbo)", listOf("groq", "whisper", "stt", "voice", "음성 인식")),
        SettingEntry("voice.groqKey", SettingsDest.VOICE, "Groq API key", "Groq API 키", listOf("groq", "whisper", "api key", "키")),
        SettingEntry("voice.language", SettingsDest.VOICE, "Speak by voice", "음성으로 말하기", listOf("language", "언어", "dictation", "받아쓰기")),
        SettingEntry("voice.wait", SettingsDest.VOICE, "Dictation wait time", "받아쓰기 대기 시간", listOf("pause", "mic", "마이크")),
        SettingEntry("voice.autoSend", SettingsDest.VOICE, "Auto-send voice prompts", "음성 요청 자동 전송", listOf("voice", "hands-free", "auto send", "자동 전송", "음성")),
        SettingEntry("voice.readAloud", SettingsDest.VOICE, "Read answers aloud", "답 소리 내어 읽기", listOf("tts", "speak", "읽어")),
        // Display
        SettingEntry("display.theme", SettingsDest.DISPLAY, "Theme", "테마", listOf("dark mode", "다크 모드", "light", "라이트")),
        SettingEntry("display.font", SettingsDest.DISPLAY, "Text size", "글자 크기", listOf("font", "폰트", "large", "크게")),
        // Privacy and data
        SettingEntry("privacy.retention", SettingsDest.PRIVACY, "Keep chat history", "대화 기록 보관", listOf("history", "기록", "delete old", "자동 삭제")),
        SettingEntry("privacy.export", SettingsDest.EXPORT, "Export chats", "대화 내보내기", listOf("backup", "백업", "json", "markdown", "download", "다운로드")),
        SettingEntry("privacy.deleteAll", SettingsDest.PRIVACY, "Delete all chats and memory", "모든 대화와 기억 삭제", listOf("wipe", "reset", "초기화", "delete", "삭제")),
        // Advanced and about
        SettingEntry("advanced.geminiLive", SettingsDest.ADVANCED, "Gemini Live (experimental)", "Gemini Live (실험)", listOf("experimental", "실험", "live", "라이브", "gemini", "제미나이")),
        SettingEntry("advanced.diagnostics", SettingsDest.ADVANCED, "Show diagnostic controls", "진단 도구 표시", listOf("debug", "디버그", "log", "로그")),
        SettingEntry("about.version", SettingsDest.ABOUT, "Version", "버전", listOf("app info", "앱 정보", "build")),
        SettingEntry("about.licenses", SettingsDest.LICENSES, "Open-source licenses", "오픈소스 라이선스", listOf("license", "라이선스", "open source")),
    )

    /** Spaces and case do not count: "다크모드" finds "다크 모드". */
    private fun norm(s: String) = s.lowercase().filterNot { it.isWhitespace() }

    /** The settings whose names (in either language) or keywords hold [query]; names that start with it come first. */
    /** The entries whose row the AI models page shows for the default [mode]: web search and Fast only where offered. */
    fun available(mode: com.phoneuse.app.AuthMode): List<SettingEntry> = entries.filter { e ->
        when (e.id) {
            "model.web" -> com.phoneuse.app.ModelProviders.supportsWebSearch(mode)
            "model.fast" -> com.phoneuse.app.ModelProviders.supportsFast(mode)
            else -> true
        }
    }

    fun search(query: String, all: List<SettingEntry> = entries): List<SettingEntry> {
        val q = norm(query)
        if (q.isEmpty()) return emptyList()
        fun rank(e: SettingEntry): Int? {
            val names = listOf(norm(e.en), norm(e.ko))
            return when {
                names.any { it.startsWith(q) } -> 0
                names.any { q in it } -> 1
                e.keywords.any { q in norm(it) } -> 2
                else -> null
            }
        }
        return all.mapNotNull { e -> rank(e)?.let { it to e } }.sortedBy { it.first }.map { it.second }
    }
}
