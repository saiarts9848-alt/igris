package com.phoneuse.model

import com.phoneuse.screen.CoordinateFormat
import com.phoneuse.screen.CoordinateFormat.IMAGE_PIXELS
import com.phoneuse.screen.CoordinateFormat.NORMALIZED_1000
import com.phoneuse.screen.ImageLimits

/**
 * How one model takes screenshots and names points on them. [detail] is OpenAI's image `detail`, sent with
 * screenshots only; [confirmed] false means the format is our default, not something the provider documents.
 */
data class VisionProfile(
    val format: CoordinateFormat,
    val limits: ImageLimits = ImageLimits(),
    val detail: String? = null,
    val confirmed: Boolean = true,
) {
    companion object {
        /** Pixels of an image that is never scaled, which are display pixels. For tests. */
        val UNSCALED = VisionProfile(IMAGE_PIXELS, ImageLimits.NONE)

        /**
         * The table: one row per model family, matched on the model id, since a gateway serves every family under its
         * own provider. To correct a family, change its row.
         *
         * - Claude: pixels of the image it processes; it "does not work well" with normalized coordinates.
         *   Images: 1568 px / 1568 tokens, or 2576 px / 4784 tokens from 4.7 on, one token per 28x28 patch.
         *   https://platform.claude.com/docs/en/build-with-claude/vision-coordinates
         * - GPT: pixels of the image sent. `detail: original` from GPT-5.4 on. The tile-based models (4o, 4.1, 5.1,
         *   o-series) scale the short side to 768. https://developers.openai.com/api/docs/guides/images-vision.md
         * - Gemini: 0-1000 on each axis. https://ai.google.dev/gemini-api/docs/computer-use
         * - Grok: UNCONFIRMED. xAI's docs name no format; 0-1000 is a guess to be checked with a real key.
         * - Qwen: 0-1000 for Qwen3-VL by secondary sources only.
         */
        private val FAMILIES: List<Pair<Regex, (String) -> VisionProfile>> = listOf(
            Regex("""(^|[/.~])claude""") to ::claude,
            Regex("""(^|[/.~])(gpt-|chatgpt|codex|o\d)""") to ::gpt,
            Regex("""(^|[/.~])gemini""") to { _ -> VisionProfile(NORMALIZED_1000, ImageLimits(maxEdge = 800)) },
            Regex("""(^|[/.~])grok""") to { _ -> UNKNOWN },
            Regex("""(^|[/.~])qwen""") to { _ -> UNKNOWN },
        )

        /** Every other model and custom server: 0-1000, the format most open vision models are trained on. */
        private val UNKNOWN = VisionProfile(NORMALIZED_1000, confirmed = false)

        /** The profile of model [id]; [fallback] is a model id of the provider's own family, for an id no row knows. */
        fun of(id: String, fallback: String? = null): VisionProfile = find(id) ?: fallback?.let(::find) ?: UNKNOWN

        private fun find(id: String): VisionProfile? = id.trim().lowercase().let { name ->
            FAMILIES.firstOrNull { it.first.containsMatchIn(name) }?.second?.invoke(name)
        }

        private val CLAUDE_VERSION = Regex("""claude-[a-z]+-(\d+)(?:[-.](\d{1,2})(?!\d))?""")

        private fun claude(id: String): VisionProfile {
            // Haiku is not named in the docs' high-resolution tier, so it keeps the standard limits.
            val high = "haiku" !in id && version(CLAUDE_VERSION, id) >= 4_07
            return VisionProfile(IMAGE_PIXELS, if (high) ImageLimits(maxPatches = 4784) else ImageLimits(maxPatches = 1568))
        }

        private val GPT_VERSION = Regex("""gpt-(\d+)(?:\.(\d+))?""")

        private fun gpt(id: String): VisionProfile {
            val version = version(GPT_VERSION, id)
            val tiled = version < 5_02
            return VisionProfile(
                IMAGE_PIXELS, if (tiled) ImageLimits(maxShortEdge = 768) else ImageLimits(maxPatches = 2500, patch = 32),
                detail = if (version >= 5_04) "original" else null,
            )
        }

        /** "5.4" as 504, so versions compare as numbers; 0 when the id has none. */
        private fun version(pattern: Regex, id: String): Int {
            val m = pattern.find(id) ?: return 0
            return m.groupValues[1].toInt() * 100 + (m.groupValues[2].toIntOrNull() ?: 0)
        }
    }
}
