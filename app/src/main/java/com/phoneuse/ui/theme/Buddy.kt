package com.phoneuse.ui.theme

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import com.phoneuse.R
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp

/** What the agent is doing, shown on its face. */
enum class BuddyMood { IDLE, LISTENING, THINKING, WORKING, ASKING, HAPPY }

/** The agent in the app, and Skydive: the same character in a lighter body. */
enum class BuddyTone { BRAND, SKY }

/** One frame of the character. Everything is relative to its size, so one drawing serves 24dp and 160dp. */
data class BuddyFrame(
    val mood: BuddyMood = BuddyMood.IDLE,
    /** 1 open, 0 closed. */
    val open: Float = 1f,
    /** Where the eyes look, -1..1 on both axes. */
    val lookX: Float = 0f,
    val lookY: Float = 0f,
    /** The body's tilt in degrees. */
    val tilt: Float = 0f,
    /** The voice level while listening, 0..1. */
    val level: Float = 0f,
)

/**
 * The agent: a small phone with a face. Its eyes carry the state, so the same shape says "waiting for you" in the
 * chat, over another app and on the voice sheet. Decorative; the text beside it has the words.
 */
@Composable
fun Buddy(
    size: Dp,
    modifier: Modifier = Modifier,
    mood: BuddyMood = BuddyMood.IDLE,
    tone: BuddyTone = BuddyTone.BRAND,
    level: Float = 0f,
) {
    val loud by animateFloatAsState(level, spring(stiffness = Spring.StiffnessMediumLow), label = "loud")
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                val s = 1f + (loud * 0.04f).coerceIn(0f, 0.06f)
                scaleX = s
                scaleY = s
            }
            .clip(CircleShape)
            .background(Color(0xFF0D0E12))
            .padding(size * 0.14f),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_igris_visor),
            contentDescription = null,
            colorFilter = null,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** The pose of [mood] at one moment of its [blink] and [sway] (both loop). */
internal fun buddyFrame(mood: BuddyMood, blink: Float, sway: Float, level: Float): BuddyFrame = when (mood) {
    BuddyMood.IDLE -> BuddyFrame(mood, blink, lookX = sway * 0.22f, tilt = sway * 1.2f)
    BuddyMood.LISTENING -> BuddyFrame(mood, 1f, tilt = sway * 1.5f, level = level)
    BuddyMood.THINKING -> BuddyFrame(mood, blink, lookX = sway * 0.7f, lookY = -0.75f, tilt = sway * 2f)
    BuddyMood.WORKING -> BuddyFrame(mood, 0.82f, lookX = sway * 0.45f, lookY = 0.7f, tilt = sway * 2.4f)
    BuddyMood.ASKING -> BuddyFrame(mood, blink, lookY = -0.12f, tilt = 7f + sway * 1.4f)
    BuddyMood.HAPPY -> BuddyFrame(mood, 1f, tilt = sway * 3f)
}

private class Body(val light: Color, val mid: Color, val deep: Color, val warm: Color, val nub: Color, val face: Color, val faceLow: Color)

private val Brand = Body(Color(0xFF9CC4FF), Color(0xFF4F74FF), Color(0xFF2B3FE0), Color(0xFFFFB38A), Color(0xFF2436BE), Color(0xFF0E1230), Color(0xFF1B2358))
private val Sky = Body(Color(0xFFF2FAFF), Color(0xFF9BD8FF), Color(0xFF3F9DFF), Color(0xFFFFE0C2), Color(0xFF2E86E6), Color(0xFF0B2440), Color(0xFF15406B))

/** Draws the character into the whole [DrawScope]; also used by the floating bubble, which is a plain View. */
internal fun DrawScope.drawBuddy(frame: BuddyFrame, tone: BuddyTone = BuddyTone.BRAND) {
    val b = if (tone == BuddyTone.SKY) Sky else Brand
    val s = size.minDimension
    val w = s * 0.80f
    val h = s * 0.94f
    val left = (size.width - w) / 2
    val top = (size.height - h) / 2
    val radius = CornerRadius(w * 0.40f)
    rotate(frame.tilt, Offset(size.width / 2, size.height * 0.62f)) {
        // The side button.
        drawRoundRect(b.nub, Offset(left + w - s * 0.02f, top + h * 0.34f), Size(s * 0.055f, h * 0.19f), CornerRadius(s * 0.03f))
        val body = Path().apply {
            addRoundRect(androidx.compose.ui.geometry.RoundRect(left, top, left + w, top + h, radius))
        }
        drawPath(body, Brush.linearGradient(listOf(b.light, b.mid, b.deep), Offset(left, top), Offset(left + w * 0.85f, top + h)))
        clipPath(body) {
            drawCircle(
                Brush.radialGradient(listOf(b.warm.copy(alpha = 0.9f), b.warm.copy(alpha = 0f)), Offset(left + w * 0.86f, top + h * 1.02f), w * 0.62f),
                w * 0.62f, Offset(left + w * 0.86f, top + h * 1.02f),
            )
            drawCircle(
                Brush.radialGradient(listOf(Color.White.copy(alpha = 0.75f), Color.White.copy(alpha = 0f)), Offset(left + w * 0.24f, top + h * 0.07f), w * 0.44f),
                w * 0.44f, Offset(left + w * 0.24f, top + h * 0.07f),
            )
        }
        // The screen it looks out of.
        val fx = left + w * 0.125f
        val fy = top + h * 0.17f
        val fw = w * 0.75f
        val fh = h * 0.56f
        drawRoundRect(Brush.verticalGradient(listOf(b.face, b.faceLow), fy, fy + fh), Offset(fx, fy), Size(fw, fh), CornerRadius(w * 0.27f))
        drawEyes(frame, fx + fw / 2, fy + fh / 2, fw, fh)
    }
}

private fun DrawScope.drawEyes(frame: BuddyFrame, cx: Float, cy: Float, fw: Float, fh: Float) {
    val gap = fw * 0.215f
    val x = cx + frame.lookX * fw * 0.085f
    val y = cy + frame.lookY * fh * 0.13f
    val eye = Color.White
    val ew = fw * 0.165f
    val eh = fh * 0.46f
    when (frame.mood) {
        BuddyMood.HAPPY -> for (side in intArrayOf(-1, 1)) {
            val ex = x + side * gap
            val arc = Path().apply {
                moveTo(ex - ew * 0.85f, y + eh * 0.2f)
                quadraticTo(ex, y - eh * 0.62f, ex + ew * 0.85f, y + eh * 0.2f)
            }
            drawPath(arc, eye, style = Stroke(ew * 0.62f, cap = StrokeCap.Round))
        }
        BuddyMood.LISTENING -> for (side in intArrayOf(-1, 1)) {
            // The eyes stretch with the voice.
            val tall = eh * (0.72f + 0.75f * frame.level)
            pill(eye, x + side * gap, y, ew * 1.06f, tall)
        }
        BuddyMood.ASKING -> {
            pill(eye, x - gap, y, ew * 1.08f, eh * 1.12f * frame.open)
            pill(eye, x + gap, y, ew * 1.08f, eh * 1.12f * frame.open)
        }
        else -> for (side in intArrayOf(-1, 1)) pill(eye, x + side * gap, y, ew, eh * frame.open)
    }
}

private fun DrawScope.pill(color: Color, cx: Float, cy: Float, w: Float, h: Float) {
    val height = h.coerceAtLeast(w * 0.34f)
    drawRoundRect(color, Offset(cx - w / 2, cy - height / 2), Size(w, height), CornerRadius(w / 2, minOf(w, height) / 2))
}
