package com.phoneuse.agent

import com.phoneuse.screen.CompressedScreen

/** Coordinate-only input guard for the separate guided Live screen. */
internal object VisionInput {
    val tools = setOf("open_app", "open_uri", "tap", "long_press", "type_text", "scroll", "swipe", "press_key",
        "get_screen", "wait", "finish", "set_timer", "set_alarm", "ask_user", "hand_to_user")

    fun dimensions(s: CompressedScreen) = "Unmarked image. Display ${s.displayWidth}x${s.displayHeight} pixels."
}
