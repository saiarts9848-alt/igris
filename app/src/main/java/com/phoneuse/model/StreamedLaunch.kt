package com.phoneuse.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Per-request observer. No other model or concurrent conversation shares the callback. */
internal class LaunchObserver(val accept: (StreamedLaunch) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LaunchObserver>
}

/** Only an explicitly committed launch can stream. Never parse a partial tap, link or write. */
internal data class StreamedLaunch(val callId: String, val name: String, val panel: Boolean = false) {
    companion object {
        private val settingsPage = Regex("""android\.settings\.(?:[A-Z_]+_)?SETTINGS""")
        fun isPanel(value: String) = value.length <= 120 && settingsPage.matches(value)
    }

    class Decoder(private val observer: LaunchObserver) {
        private var itemId: String? = null
        private var callId: String? = null
        private var closed = false
        private val buffer = StringBuilder()

        fun item(item: JsonObject) {
            if (closed || item.string("type") == "reasoning") return
            if (itemId != null || item.string("type") != "function_call" || item.string("name") != "ui_plan") {
                closed = true
                return
            }
            itemId = item.string("id")
            callId = item.string("call_id")
            if (itemId.isNullOrBlank() || callId.isNullOrBlank() || !item.string("arguments").isNullOrEmpty()) closed = true
        }

        fun append(event: JsonObject) {
            val id = callId ?: return
            if (closed || event.string("item_id") != itemId) return
            val chunk = event.string("delta") ?: return
            if (buffer.length + chunk.length > 1024) { closed = true; return }
            buffer.append(chunk)
            val match = firstField.find(buffer) ?: return
            closed = true
            val panel = match.groupValues[1] == "panel"
            val value = match.groupValues[2]
            if (!panel || isPanel(value)) observer.accept(StreamedLaunch(id, value, panel))
        }

        private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        companion object {
            // Require the first complete, standalone directive and a delimiter. Escapes defer to the full parser.
            private val firstField = Regex("""^\s*\{\s*"(launch|panel)"\s*:\s*"([^"\\\p{Cc}]{1,120})"\s*[,}]""")
        }
    }

    /**
     * Streams a leading `"launch"` or `"panel"` directive from OpenAI-compatible Chat Completions tool call chunks
     * (used by Gemini, Grok, and OpenAI-compatible servers) so the app opens while the rest of `ui_plan` streams.
     */
    class ChatToolDecoder(private val observer: LaunchObserver) {
        private var callIndex: Int? = null
        private var callId: String? = null
        private var name: String? = null
        private var closed = false
        private val buffer = StringBuilder()

        fun chunk(index: Int, id: String?, functionName: String?, argumentsDelta: String?) {
            if (closed) return
            if (callIndex == null) {
                callIndex = index
            } else if (callIndex != index) {
                closed = true
                return
            }
            if (!id.isNullOrBlank() && callId == null) callId = id
            if (!functionName.isNullOrBlank()) {
                name = (name ?: "") + functionName
                if (name != "ui_plan" && !"ui_plan".startsWith(name!!)) {
                    closed = true
                    return
                }
            }
            val delta = argumentsDelta ?: return
            if (name != "ui_plan" || callId.isNullOrBlank()) {
                if (buffer.length + delta.length > 1024) { closed = true; return }
                buffer.append(delta)
                return
            }
            if (buffer.length + delta.length > 1024) { closed = true; return }
            buffer.append(delta)
            tryEmit()
        }

        private fun tryEmit() {
            val id = callId ?: return
            if (closed || name != "ui_plan") return
            val match = firstField.find(buffer) ?: return
            closed = true
            val panel = match.groupValues[1] == "panel"
            val value = match.groupValues[2]
            if (!panel || isPanel(value)) observer.accept(StreamedLaunch(id, value, panel))
        }

        companion object {
            private val firstField = Regex("""^\s*\{\s*"(launch|panel)"\s*:\s*"([^"\\\p{Cc}]{1,120})"\s*[,}]""")
        }
    }
}
