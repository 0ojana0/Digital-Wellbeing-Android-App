package com.example.guard

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.data.usage.BlockDecision
import com.example.data.usage.BlockReasonType
import com.example.domain.ClockTamperGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Full-screen 100% OPAQUE uncompromising mask rendered via
 * [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY].
 *
 * Supports 0ms synchronous attachment when already on the Main thread (inside onAccessibilityEvent)
 * so blocked apps are masked before a single interactive frame renders.
 */
class AccessibilityBlockOverlayController(
    private val context: Context,
    private val clockTamperGuard: ClockTamperGuard,
    private val mainScope: CoroutineScope
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: View? = null
    private var countdownTextView: TextView? = null
    private var statusBadgeTextView: TextView? = null
    private var countdownJob: Job? = null

    @Volatile
    var currentBlockedPackage: String? = null
        private set

    @Volatile
    var shownAtEpochMs: Long = 0L
        private set

    val isShowing: Boolean
        get() = overlayView != null

    fun show(
        decision: BlockDecision,
        statusNote: String = "Closing & locking app…",
        onReturnHomeClicked: () -> Unit
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showInternal(decision, statusNote, onReturnHomeClicked)
        } else {
            mainScope.launch(Dispatchers.Main.immediate) {
                showInternal(decision, statusNote, onReturnHomeClicked)
            }
        }
    }

    fun updateStatusNote(note: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusBadgeTextView?.text = note
        } else {
            mainScope.launch(Dispatchers.Main) {
                statusBadgeTextView?.text = note
            }
        }
    }

    private fun showInternal(
        decision: BlockDecision,
        statusNote: String,
        onReturnHomeClicked: () -> Unit
    ) {
        if (overlayView != null && currentBlockedPackage == decision.targetPackage) {
            return
        }
        dismissInternal()

        val root = buildOverlayView(decision, statusNote, onReturnHomeClicked)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        runCatching {
            windowManager.addView(root, params)
            overlayView = root
            currentBlockedPackage = decision.targetPackage
            shownAtEpochMs = System.currentTimeMillis()
            startCountdownTicker(decision.unlockEpochMs)
        }
    }

    fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal()
        } else {
            mainScope.launch(Dispatchers.Main) {
                dismissInternal()
            }
        }
    }

    fun dismissAll() {
        dismiss()
    }

    private fun dismissInternal() {
        countdownJob?.cancel()
        countdownJob = null
        countdownTextView = null
        statusBadgeTextView = null
        val view = overlayView ?: return
        overlayView = null
        currentBlockedPackage = null
        runCatching { windowManager.removeViewImmediate(view) }
    }

    private fun startCountdownTicker(unlockEpochMs: Long) {
        countdownJob?.cancel()
        if (unlockEpochMs <= 0L) return
        countdownJob = mainScope.launch(Dispatchers.Main) {
            while (isActive && overlayView != null) {
                val remaining = (unlockEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
                countdownTextView?.text = clockTamperGuard.formatCountdown(remaining)
                if (remaining == 0L) {
                    dismissInternal()
                    break
                }
                delay(1_000L)
            }
        }
    }

    private fun buildOverlayView(
        decision: BlockDecision,
        statusNote: String,
        onReturnHomeClicked: () -> Unit
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#FF111413"))
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    onReturnHomeClicked()
                    true
                } else {
                    false
                }
            }
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(48), dp(28), dp(48))
        }

        val badgeBg = GradientDrawable().apply {
            setColor(Color.parseColor("#3D1518"))
            cornerRadius = dp(20).toFloat()
        }
        val badgeText = TextView(context).apply {
            text = when (decision.reasonType) {
                BlockReasonType.TIME_LIMIT -> "TIME LIMIT REACHED"
                BlockReasonType.LAUNCH_LIMIT -> "LAUNCH LIMIT REACHED"
                BlockReasonType.FOCUS_MODE -> "FOCUS MODE LOCKED"
                BlockReasonType.ANTI_BYPASS_SHIELD -> "ANTI-BYPASS SHIELD"
                null -> "STRICTLY BLOCKED"
            }
            setTextColor(Color.parseColor("#F87171"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            background = badgeBg
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        container.addView(badgeText)

        val appLabelView = TextView(context).apply {
            text = decision.targetAppLabel
            setTextColor(Color.parseColor("#7AD4D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(6))
        }
        container.addView(appLabelView)

        val headlineView = TextView(context).apply {
            text = decision.headline.ifBlank { "App Strictly Blocked" }
            setTextColor(Color.parseColor("#F1F5F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        container.addView(headlineView)

        val detailView = TextView(context).apply {
            text = decision.detail
            setTextColor(Color.parseColor("#BEC9C8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(20))
        }
        container.addView(detailView)

        if (decision.unlockEpochMs > 0L) {
            val cardBg = GradientDrawable().apply {
                setColor(Color.parseColor("#1C2120"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#3F4948"))
            }
            val timerCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = cardBg
                setPadding(dp(24), dp(18), dp(24), dp(18))
            }
            val labelView = TextView(context).apply {
                text = if (decision.reasonType == BlockReasonType.FOCUS_MODE) {
                    "FOCUS ENDS IN"
                } else {
                    "UNLOCKS AT 00:00"
                }
                setTextColor(Color.parseColor("#9AA5A4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val remaining = (decision.unlockEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val timerText = TextView(context).apply {
                text = clockTamperGuard.formatCountdown(remaining)
                setTextColor(Color.parseColor("#F87171"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(0, dp(6), 0, 0)
            }
            countdownTextView = timerText
            timerCard.addView(labelView)
            timerCard.addView(timerText)

            val cardLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(16)
            }
            container.addView(timerCard, cardLp)
        }

        val statusView = TextView(context).apply {
            text = statusNote
            setTextColor(Color.parseColor("#7AD4D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        statusBadgeTextView = statusView
        container.addView(statusView)

        val noticeView = TextView(context).apply {
            text = "No snooze, override, or unlock option is available."
            setTextColor(Color.parseColor("#899392"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(22))
        }
        container.addView(noticeView)

        val btnBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0F6E6E"))
            cornerRadius = dp(24).toFloat()
        }
        val homeButton = Button(context).apply {
            text = "Return to Home"
            setTextColor(Color.WHITE)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            background = btnBg
            setPadding(dp(24), dp(14), dp(24), dp(14))
            setOnClickListener { onReturnHomeClicked() }
        }
        val btnLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(52)
        )
        container.addView(homeButton, btnLp)

        val creditView = TextView(context).apply {
            text = "Made by Ahmad Juhaer. Contact: ahmadjuhaer0@gmail.com"
            setTextColor(Color.parseColor("#899392"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        container.addView(creditView)

        val containerLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        root.addView(container, containerLp)
        return root
    }
}
