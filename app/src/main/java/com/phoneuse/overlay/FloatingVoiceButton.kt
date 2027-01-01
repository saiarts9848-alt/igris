package com.phoneuse.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import com.phoneuse.R
import com.phoneuse.assist.AssistVoiceActivity
import com.phoneuse.i18n.tr
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlin.math.abs

/**
 * Always-on floating voice orb shown over any app or the home screen whenever Accessibility is enabled
 * (and hidden automatically while an agent task overlay is running). Tapping it launches direct
 * hands-free voice input ([AssistVoiceActivity]) without opening the Igris home screen.
 *
 * Uses [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] so no extra overlay permission is needed.
 */
class FloatingVoiceButton(private val service: PhoneUseAccessibilityService) {
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var bgDrawable: GradientDrawable? = null
    private var params: WindowManager.LayoutParams? = null
    private var destroyed = false

    init {
        activeInstance = this
    }

    fun setVisible(visible: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) applyVisible(visible)
        else main.post { applyVisible(visible) }
    }

    fun destroy() {
        destroyed = true
        if (activeInstance === this) activeInstance = null
        if (Looper.myLooper() == Looper.getMainLooper()) remove()
        else main.post { remove() }
    }

    private fun applyVisible(visible: Boolean) {
        if (destroyed) return
        if (visible) show() else remove()
    }

    private fun updateRing(isListening: Boolean) {
        val bg = bgDrawable ?: return
        val density = service.resources.displayMetrics.density
        if (isListening) {
            bg.setStroke((2.5f * density).toInt().coerceAtLeast(2), Color.parseColor("#FF1E2D"))
        } else {
            bg.setStroke((1.5f * density).toInt().coerceAtLeast(1), Color.parseColor("#66C8CFD8"))
        }
    }

    private fun show() {
        if (view != null || !service.isConnectionLive()) return
        val density = service.resources.displayMetrics.density
        val sizePx = (SIZE_DP * density).toInt()
        val marginPx = (MARGIN_DP * density).toInt()
        val touchSlopPx = (TOUCH_SLOP_DP * density)
        val startY = (service.resources.displayMetrics.heightPixels * 0.42f).toInt()

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = marginPx
            y = startY
            title = "Igris voice button"
        }

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0D0E12"))
        }
        bgDrawable = bg
        updateRing(listening)

        val button = ImageView(service).apply {
            setImageResource(R.drawable.ic_igris_visor)
            imageTintList = null
            clearColorFilter()
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = (2 * density).toInt()
            setPadding(pad, pad, pad, pad)
            background = bg
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            elevation = 8 * density
            contentDescription = tr("Igris voice input", "Igris 음성 입력")
            setOnTouchListener(dragOrTapListener(lp, touchSlopPx))
        }

        try {
            wm.addView(button, lp)
            view = button
            params = lp
        } catch (e: RuntimeException) {
            bgDrawable = null
            Log.w(TAG, "could not attach floating voice button: ${e.javaClass.simpleName}")
        }
    }

    private fun remove() {
        val current = view ?: return
        view = null
        bgDrawable = null
        params = null
        runCatching { wm.removeViewImmediate(current) }
    }

    private fun dragOrTapListener(lp: WindowManager.LayoutParams, touchSlopPx: Float): View.OnTouchListener {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        return View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        dragging = true
                    }
                    if (dragging) {
                        val metrics = service.resources.displayMetrics
                        lp.x = (startX - dx.toInt()).coerceIn(0, (metrics.widthPixels - lp.width).coerceAtLeast(0))
                        lp.y = (startY + dy.toInt()).coerceIn(0, (metrics.heightPixels - lp.height).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(v, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        launchDirectVoice()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun launchDirectVoice() {
        val intent = Intent(service, AssistVoiceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            service.startActivity(intent)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not start voice input: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "FloatingVoiceButton"
        private const val SIZE_DP = 52
        private const val MARGIN_DP = 12
        private const val TOUCH_SLOP_DP = 10

        @Volatile private var activeInstance: FloatingVoiceButton? = null
        @Volatile private var listening: Boolean = false

        fun setListening(active: Boolean) {
            listening = active
            val inst = activeInstance ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) inst.updateRing(active)
            else inst.main.post { inst.updateRing(active) }
        }
    }
}
