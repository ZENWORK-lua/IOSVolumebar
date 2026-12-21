package com.iosvolume.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// =========================================================================
// 1. AYAR VERI MODELI & KALICI DEPOLAMA
// =========================================================================

data class PrefsConfig(
    val enabled: Boolean = true,
    val side: Int = SIDE_RIGHT,
    val barTopPercent: Int = 24,
    val edgeMarginDp: Int = 9,
    val barHeightDp: Int = 168,
    val expandedWidthDp: Int = 50,
    val cornerRadiusDp: Int = 24,
    val useCollapsedPill: Boolean = true,
    val collapsedWidthDp: Int = 7,
    val collapseDelayMs: Int = 1050,
    val dismissDelayMs: Int = 2600,
    val landscapeMode: Int = LANDSCAPE_SAME,

    val animProfile: Int = PROFILE_IOS,
    val stretchEnabled: Boolean = true,
    val stretchStrengthPct: Int = 70,
    val touchDragEnabled: Boolean = true,

    val barThemeMode: Int = BAR_THEME_AUTO,
    val accentPreset: Int = ACCENT_WHITE,
    val displayMode: Int = DISPLAY_ICON_ONLY,
    val matteOpacityPct: Int = 78,

    val blurEnabled: Boolean = true,
    val blurRadiusDp: Int = 18,
    val blurTintAlphaPct: Int = 58,
    val blurEdgeHighlight: Boolean = true,

    val dropsEnabled: Boolean = true,
    val dropExtensionDp: Int = 10,
    val dropThicknessDp: Int = 50,
    val dropUpYPercent: Int = 29,
    val dropDownYPercent: Int = 36,

    val circleEnabled: Boolean = true,
    val circleAction: Int = CIRCLE_ACTION_SYSTEM_PANEL,
    val circleSizeDp: Int = 36,
    val circleGapDp: Int = 10,
    val circleDelayMs: Int = 90,

    val streamMode: Int = STREAM_AUTO,
    val hapticsEnabled: Boolean = true,
    val hapticsMode: Int = HAPTICS_INITIAL_AND_LIMIT,
    val hapticsIntensityPct: Int = 65,

    val appTheme: Int = APP_THEME_AMOLED,
    val disabledPackages: Set<String> = emptySet()
) {
    val effectiveDismissDelayMs: Long
        get() = if (useCollapsedPill) {
            max(dismissDelayMs.toLong(), collapseDelayMs.toLong() + 450L)
        } else {
            dismissDelayMs.toLong().coerceAtLeast(900L)
        }

    companion object {
        const val SIDE_RIGHT = 0
        const val SIDE_LEFT = 1

        const val LANDSCAPE_SAME = 0
        const val LANDSCAPE_HIDE = 1

        const val PROFILE_IOS = 0
        const val PROFILE_SNAPPY = 1
        const val PROFILE_SOFT = 2

        const val BAR_THEME_AUTO = 0
        const val BAR_THEME_DARK = 1
        const val BAR_THEME_LIGHT = 2

        const val ACCENT_WHITE = 0
        const val ACCENT_BLUE = 1
        const val ACCENT_EMERALD = 2
        const val ACCENT_ORANGE = 3
        const val ACCENT_PURPLE = 4

        const val DISPLAY_ICON_ONLY = 0
        const val DISPLAY_ICON_PERCENT = 1
        const val DISPLAY_BAR_ONLY = 2

        const val CIRCLE_ACTION_SYSTEM_PANEL = 0
        const val CIRCLE_ACTION_SOUND_ASSISTANT = 1
        const val CIRCLE_ACTION_TOGGLE_MUTE = 2
        const val CIRCLE_ACTION_SOUND_SETTINGS = 3

        const val STREAM_AUTO = 0
        const val STREAM_MEDIA = 1
        const val STREAM_RING = 2

        const val HAPTICS_LIMIT_ONLY = 0
        const val HAPTICS_INITIAL_AND_LIMIT = 1
        const val HAPTICS_ALL_STEPS = 2

        const val APP_THEME_AMOLED = 0
        const val APP_THEME_GRAPHITE = 1
        const val APP_THEME_LIGHT = 2
    }
}

class PrefsStore(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PrefsConfig {
        val rawSet = sp.getStringSet(K_DISABLED_PKGS, emptySet())
        val safeSet = if (rawSet != null) HashSet(rawSet) else emptySet()
        val collapse = sp.getInt(K_COLLAPSE_MS, 1050).coerceIn(600, 2500)
        val dismiss = sp.getInt(K_DISMISS_MS, 2600).coerceIn(1200, 5000)

        return PrefsConfig(
            enabled = sp.getBoolean(K_ENABLED, true),
            side = sp.getInt(K_SIDE, PrefsConfig.SIDE_RIGHT).coerceIn(0, 1),
            barTopPercent = sp.getInt(K_BAR_TOP_PCT, 24).coerceIn(10, 75),
            edgeMarginDp = sp.getInt(K_EDGE_MARGIN, 9).coerceIn(0, 24),
            barHeightDp = sp.getInt(K_BAR_HEIGHT, 168).coerceIn(110, 240),
            expandedWidthDp = sp.getInt(K_EXPANDED_W, 50).coerceIn(38, 68),
            cornerRadiusDp = sp.getInt(K_CORNER_R, 24).coerceIn(10, 34),
            useCollapsedPill = sp.getBoolean(K_USE_COLLAPSED, true),
            collapsedWidthDp = sp.getInt(K_COLLAPSED_W, 7).coerceIn(4, 14),
            collapseDelayMs = collapse,
            dismissDelayMs = max(dismiss, collapse + 450),
            landscapeMode = sp.getInt(K_LANDSCAPE, PrefsConfig.LANDSCAPE_SAME).coerceIn(0, 1),

            animProfile = sp.getInt(K_ANIM_PROFILE, PrefsConfig.PROFILE_IOS).coerceIn(0, 2),
            stretchEnabled = sp.getBoolean(K_STRETCH_ON, true),
            stretchStrengthPct = sp.getInt(K_STRETCH_PCT, 70).coerceIn(20, 100),
            touchDragEnabled = sp.getBoolean(K_TOUCH_DRAG, true),

            barThemeMode = sp.getInt(K_BAR_THEME, PrefsConfig.BAR_THEME_AUTO).coerceIn(0, 2),
            accentPreset = sp.getInt(K_ACCENT, PrefsConfig.ACCENT_WHITE).coerceIn(0, 4),
            displayMode = sp.getInt(K_DISPLAY_MODE, PrefsConfig.DISPLAY_ICON_ONLY).coerceIn(0, 2),
            matteOpacityPct = sp.getInt(K_MATTE_OPACITY, 78).coerceIn(35, 95),

            blurEnabled = sp.getBoolean(K_BLUR_ON, true),
            blurRadiusDp = sp.getInt(K_BLUR_RADIUS, 18).coerceIn(4, 44),
            blurTintAlphaPct = sp.getInt(K_BLUR_TINT_ALPHA, 58).coerceIn(20, 90),
            blurEdgeHighlight = sp.getBoolean(K_BLUR_HIGHLIGHT, true),

            dropsEnabled = sp.getBoolean(K_DROPS_ON, true),
            dropExtensionDp = sp.getInt(K_DROP_EXT, 10).coerceIn(4, 24),
            dropThicknessDp = sp.getInt(K_DROP_THICK, 50).coerceIn(28, 80),
            dropUpYPercent = sp.getInt(K_DROP_UP_Y, 29).coerceIn(10, 75),
            dropDownYPercent = sp.getInt(K_DROP_DOWN_Y, 36).coerceIn(10, 82),

            circleEnabled = sp.getBoolean(K_CIRCLE_ON, true),
            circleAction = sp.getInt(K_CIRCLE_ACTION, PrefsConfig.CIRCLE_ACTION_SYSTEM_PANEL).coerceIn(0, 3),
            circleSizeDp = sp.getInt(K_CIRCLE_SIZE, 36).coerceIn(28, 48),
            circleGapDp = sp.getInt(K_CIRCLE_GAP, 10).coerceIn(6, 22),
            circleDelayMs = sp.getInt(K_CIRCLE_DELAY, 90).coerceIn(0, 500),

            streamMode = sp.getInt(K_STREAM_MODE, PrefsConfig.STREAM_AUTO).coerceIn(0, 2),
            hapticsEnabled = sp.getBoolean(K_HAPTICS_ON, true),
            hapticsMode = sp.getInt(K_HAPTICS_MODE, PrefsConfig.HAPTICS_INITIAL_AND_LIMIT).coerceIn(0, 2),
            hapticsIntensityPct = sp.getInt(K_HAPTICS_PCT, 65).coerceIn(20, 100),

            appTheme = sp.getInt(K_APP_THEME, PrefsConfig.APP_THEME_AMOLED).coerceIn(0, 2),
            disabledPackages = safeSet
        )
    }

    fun save(c: PrefsConfig) {
        sp.edit()
            .putBoolean(K_ENABLED, c.enabled)
            .putInt(K_SIDE, c.side)
            .putInt(K_BAR_TOP_PCT, c.barTopPercent)
            .putInt(K_EDGE_MARGIN, c.edgeMarginDp)
            .putInt(K_BAR_HEIGHT, c.barHeightDp)
            .putInt(K_EXPANDED_W, c.expandedWidthDp)
            .putInt(K_CORNER_R, c.cornerRadiusDp)
            .putBoolean(K_USE_COLLAPSED, c.useCollapsedPill)
            .putInt(K_COLLAPSED_W, c.collapsedWidthDp)
            .putInt(K_COLLAPSE_MS, c.collapseDelayMs)
            .putInt(K_DISMISS_MS, c.dismissDelayMs)
            .putInt(K_LANDSCAPE, c.landscapeMode)
            .putInt(K_ANIM_PROFILE, c.animProfile)
            .putBoolean(K_STRETCH_ON, c.stretchEnabled)
            .putInt(K_STRETCH_PCT, c.stretchStrengthPct)
            .putBoolean(K_TOUCH_DRAG, c.touchDragEnabled)
            .putInt(K_BAR_THEME, c.barThemeMode)
            .putInt(K_ACCENT, c.accentPreset)
            .putInt(K_DISPLAY_MODE, c.displayMode)
            .putInt(K_MATTE_OPACITY, c.matteOpacityPct)
            .putBoolean(K_BLUR_ON, c.blurEnabled)
            .putInt(K_BLUR_RADIUS, c.blurRadiusDp)
            .putInt(K_BLUR_TINT_ALPHA, c.blurTintAlphaPct)
            .putBoolean(K_BLUR_HIGHLIGHT, c.blurEdgeHighlight)
            .putBoolean(K_DROPS_ON, c.dropsEnabled)
            .putInt(K_DROP_EXT, c.dropExtensionDp)
            .putInt(K_DROP_THICK, c.dropThicknessDp)
            .putInt(K_DROP_UP_Y, c.dropUpYPercent)
            .putInt(K_DROP_DOWN_Y, c.dropDownYPercent)
            .putBoolean(K_CIRCLE_ON, c.circleEnabled)
            .putInt(K_CIRCLE_ACTION, c.circleAction)
            .putInt(K_CIRCLE_SIZE, c.circleSizeDp)
            .putInt(K_CIRCLE_GAP, c.circleGapDp)
            .putInt(K_CIRCLE_DELAY, c.circleDelayMs)
            .putInt(K_STREAM_MODE, c.streamMode)
            .putBoolean(K_HAPTICS_ON, c.hapticsEnabled)
            .putInt(K_HAPTICS_MODE, c.hapticsMode)
            .putInt(K_HAPTICS_PCT, c.hapticsIntensityPct)
            .putInt(K_APP_THEME, c.appTheme)
            .putStringSet(K_DISABLED_PKGS, HashSet(c.disabledPackages))
            .apply()
    }

    fun reset(keepAppTheme: Int): PrefsConfig {
        val defaults = PrefsConfig(appTheme = keepAppTheme)
        save(defaults)
        return defaults
    }

    companion object {
        private const val PREFS_NAME = "ios_volume_prefs_v2"
        private const val K_ENABLED = "enabled"
        private const val K_SIDE = "side"
        private const val K_BAR_TOP_PCT = "bar_top_pct"
        private const val K_EDGE_MARGIN = "edge_margin"
        private const val K_BAR_HEIGHT = "bar_height"
        private const val K_EXPANDED_W = "expanded_w"
        private const val K_CORNER_R = "corner_r"
        private const val K_USE_COLLAPSED = "use_collapsed"
        private const val K_COLLAPSED_W = "collapsed_w"
        private const val K_COLLAPSE_MS = "collapse_ms"
        private const val K_DISMISS_MS = "dismiss_ms"
        private const val K_LANDSCAPE = "landscape"
        private const val K_ANIM_PROFILE = "anim_profile"
        private const val K_STRETCH_ON = "stretch_on"
        private const val K_STRETCH_PCT = "stretch_pct"
        private const val K_TOUCH_DRAG = "touch_drag"
        private const val K_BAR_THEME = "bar_theme"
        private const val K_ACCENT = "accent"
        private const val K_DISPLAY_MODE = "display_mode"
        private const val K_MATTE_OPACITY = "matte_opacity"
        private const val K_BLUR_ON = "blur_on"
        private const val K_BLUR_RADIUS = "blur_radius"
        private const val K_BLUR_TINT_ALPHA = "blur_tint_alpha"
        private const val K_BLUR_HIGHLIGHT = "blur_highlight"
        private const val K_DROPS_ON = "drops_on"
        private const val K_DROP_EXT = "drop_ext"
        private const val K_DROP_THICK = "drop_thick"
        private const val K_DROP_UP_Y = "drop_up_y"
        private const val K_DROP_DOWN_Y = "drop_down_y"
        private const val K_CIRCLE_ON = "circle_on"
        private const val K_CIRCLE_ACTION = "circle_action"
        private const val K_CIRCLE_SIZE = "circle_size"
        private const val K_CIRCLE_GAP = "circle_gap"
        private const val K_CIRCLE_DELAY = "circle_delay"
        private const val K_STREAM_MODE = "stream_mode"
        private const val K_HAPTICS_ON = "haptics_on"
        private const val K_HAPTICS_MODE = "haptics_mode"
        private const val K_HAPTICS_PCT = "haptics_pct"
        private const val K_APP_THEME = "app_theme"
        private const val K_DISABLED_PKGS = "disabled_pkgs"
    }
}

// =========================================================================
// 2. FIZIK MOTORU (ALT ADIMLI SONUMLU HARMONIK YAY)
// =========================================================================

private class SpringState(initial: Float = 0f, var target: Float = initial) {
    var value: Float = initial
    var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    // 4 ms ust sinirli alt adimlama: 60/90/120 Hz veya kare atlamada patlamaz
    fun step(dtSec: Float, stiffness: Float, dampingRatio: Float): Boolean {
        val safeDt = dtSec.coerceIn(0f, 0.05f)
        if (safeDt <= 0f) return !isSettled()
        val damping = 2f * dampingRatio * sqrt(stiffness)
        var rem = safeDt
        while (rem > 0f) {
            val h = if (rem > MAX_SUB_STEP) MAX_SUB_STEP else rem
            val accel = -stiffness * (value - target) - damping * velocity
            velocity += accel * h
            value += velocity * h
            rem -= h
        }
        if (isSettled()) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }

    fun isSettled(posEps: Float = 0.0012f, velEps: Float = 0.005f): Boolean =
        abs(value - target) <= posEps && abs(velocity) <= velEps

    private companion object {
        const val MAX_SUB_STEP = 0.004f
    }
}

private enum class VolumeState {
    HIDDEN,
    EXPANDED,
    COLLAPSED_PILL,
    DRAGGING,
    DISMISSING
}

private object UiMath {
    fun dp(ctx: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    fun isColorLight(color: Int): Boolean {
        val lum = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return lum > 0.58
    }

    fun accentFillColor(preset: Int, isBarDark: Boolean): Int = when (preset) {
        PrefsConfig.ACCENT_BLUE -> Color.rgb(10, 132, 255)
        PrefsConfig.ACCENT_EMERALD -> Color.rgb(48, 209, 88)
        PrefsConfig.ACCENT_ORANGE -> Color.rgb(255, 159, 10)
        PrefsConfig.ACCENT_PURPLE -> Color.rgb(191, 90, 242)
        else -> if (isBarDark) Color.rgb(245, 245, 247) else Color.rgb(28, 28, 30)
    }
}

// =========================================================================
// 3. CERCEVE SIVI DAMLA GORUNUMU (SIFIR TAHSIS, BEZIER)
// =========================================================================

private class BezelDropView(context: Context) : View(context) {
    private val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(42, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 1f)
    }
    private val calPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 10, 132, 255)
        style = Paint.Style.FILL
    }
    private val dropPath = Path()

    var isRightSide: Boolean = true
    var screenHeightPx: Int = 2340
    var upYPercent: Int = 29
    var downYPercent: Int = 36
    var extensionPx: Float = UiMath.dp(context, 10f)
    var thicknessPx: Float = UiMath.dp(context, 50f)
    var upAmount: Float = 0f
    var downAmount: Float = 0f
    var calibrationPreview: Boolean = false

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = screenHeightPx.toFloat().coerceAtLeast(height.toFloat())
        val bezelX = if (isRightSide) w else 0f
        val dir = if (isRightSide) -1f else 1f

        val upCy = h * (upYPercent / 100f)
        val downCy = h * (downYPercent / 100f)

        if (calibrationPreview) {
            drawDrop(canvas, bezelX, dir, upCy, extensionPx * 0.8f, thicknessPx, calPaint, false)
            drawDrop(canvas, bezelX, dir, downCy, extensionPx * 0.8f, thicknessPx, calPaint, false)
        }
        if (upAmount > 0.008f) {
            drawDrop(canvas, bezelX, dir, upCy, extensionPx * upAmount.coerceIn(0f, 1.35f), thicknessPx, dropPaint, true)
        }
        if (downAmount > 0.008f) {
            drawDrop(canvas, bezelX, dir, downCy, extensionPx * downAmount.coerceIn(0f, 1.35f), thicknessPx, dropPaint, true)
        }
    }

    private fun drawDrop(
        canvas: Canvas,
        bezelX: Float,
        dir: Float,
        cy: Float,
        ext: Float,
        thick: Float,
        paint: Paint,
        withHighlight: Boolean
    ) {
        val half = thick * 0.5f
        val tipX = bezelX + dir * ext
        dropPath.reset()
        dropPath.moveTo(bezelX, cy - half)
        dropPath.cubicTo(
            bezelX, cy - half * 0.48f,
            tipX, cy - half * 0.46f,
            tipX, cy
        )
        dropPath.cubicTo(
            tipX, cy + half * 0.46f,
            bezelX, cy + half * 0.48f,
            bezelX, cy + half
        )
        dropPath.close()
        canvas.drawPath(dropPath, paint)
        if (withHighlight && ext > 3f) {
            canvas.drawPath(dropPath, highlightPaint)
        }
    }
}

// =========================================================================
// 4. SAMSUNG AYAR KOPRUSU DAIRESI (VEKTOR IKON + YUMUSAK OLCEK)
// =========================================================================

private class BridgeCircleView(
    context: Context,
    private val onTap: () -> Unit
) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 0.9f)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val mutedPath = Path()

    var circleSizePx: Float = UiMath.dp(context, 36f)
    var revealProgress: Float = 0f
    var isBarDark: Boolean = true
    var actionType: Int = PrefsConfig.CIRCLE_ACTION_SYSTEM_PANEL
    var matteOpacityPct: Int = 78
    var edgeHighlight: Boolean = true
    var isMuted: Boolean = false
    private var pressScale: Float = 1f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (revealProgress < 0.25f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressScale = 0.90f
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                pressScale = 1f
                invalidate()
                onTap()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressScale = 1f
                invalidate()
                return true
            }
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        val p = revealProgress.coerceIn(0f, 1f)
        if (p <= 0.01f) return

        val eased = UiMath.easeOutCubic(p)
        val cx = width * 0.5f
        val cy = height * 0.5f - UiMath.dp(context, 6f) * (1f - eased)
        val scale = (0.68f + 0.32f * eased) * pressScale
        val r = circleSizePx * 0.5f * scale

        canvas.save()
        val alphaFactor = p

        val baseAlpha = (matteOpacityPct * 2.55f).roundToInt().coerceIn(90, 240)
        shadowPaint.color = Color.argb((42 * alphaFactor).roundToInt(), 0, 0, 0)
        canvas.drawCircle(cx, cy + UiMath.dp(context, 1.5f), r + UiMath.dp(context, 1f), shadowPaint)

        bgPaint.color = if (isBarDark) {
            Color.argb((baseAlpha * alphaFactor).roundToInt(), 28, 28, 30)
        } else {
            Color.argb((baseAlpha * alphaFactor).roundToInt(), 242, 242, 247)
        }
        canvas.drawCircle(cx, cy, r, bgPaint)

        if (edgeHighlight) {
            borderPaint.color = if (isBarDark) {
                Color.argb((60 * alphaFactor).roundToInt(), 255, 255, 255)
            } else {
                Color.argb((46 * alphaFactor).roundToInt(), 0, 0, 0)
            }
            canvas.drawCircle(cx, cy, r, borderPaint)
        }

        val fgColor = if (isBarDark) {
            Color.argb((240 * alphaFactor).roundToInt(), 255, 255, 255)
        } else {
            Color.argb((230 * alphaFactor).roundToInt(), 28, 28, 30)
        }
        iconPaint.color = fgColor
        iconFillPaint.color = fgColor
        iconPaint.strokeWidth = max(UiMath.dp(context, 1.6f), r * 0.11f)

        val ir = r * 0.50f
        when (actionType) {
            PrefsConfig.CIRCLE_ACTION_SOUND_ASSISTANT -> drawEqualizer(canvas, cx, cy, ir)
            PrefsConfig.CIRCLE_ACTION_TOGGLE_MUTE -> drawMuteIcon(canvas, cx, cy, ir, fgColor)
            PrefsConfig.CIRCLE_ACTION_SOUND_SETTINGS -> drawGear(canvas, cx, cy, ir)
            else -> drawThreeDotsSliders(canvas, cx, cy, ir)
        }
        canvas.restore()
    }

    private fun drawThreeDotsSliders(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        val w = ir * 1.1f
        val y1 = cy - ir * 0.52f
        val y2 = cy
        val y3 = cy + ir * 0.52f
        canvas.drawLine(cx - w, y1, cx + w, y1, iconPaint)
        canvas.drawLine(cx - w, y2, cx + w, y2, iconPaint)
        canvas.drawLine(cx - w, y3, cx + w, y3, iconPaint)
        val dotR = max(UiMath.dp(context, 2.0f), ir * 0.22f)
        canvas.drawCircle(cx - w * 0.35f, y1, dotR, iconFillPaint)
        canvas.drawCircle(cx + w * 0.35f, y2, dotR, iconFillPaint)
        canvas.drawCircle(cx - w * 0.10f, y3, dotR, iconFillPaint)
    }

    private fun drawEqualizer(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        val dx = ir * 0.62f
        canvas.drawLine(cx - dx, cy + ir * 0.7f, cx - dx, cy - ir * 0.2f, iconPaint)
        canvas.drawLine(cx, cy + ir * 0.7f, cx, cy - ir * 0.85f, iconPaint)
        canvas.drawLine(cx + dx, cy + ir * 0.7f, cx + dx, cy - ir * 0.45f, iconPaint)
    }

    private fun drawMuteIcon(canvas: Canvas, cx: Float, cy: Float, ir: Float, color: Int) {
        mutedPath.reset()
        mutedPath.moveTo(cx - ir * 0.85f, cy - ir * 0.35f)
        mutedPath.lineTo(cx - ir * 0.40f, cy - ir * 0.35f)
        mutedPath.lineTo(cx + ir * 0.15f, cy - ir * 0.78f)
        mutedPath.lineTo(cx + ir * 0.15f, cy + ir * 0.78f)
        mutedPath.lineTo(cx - ir * 0.40f, cy + ir * 0.35f)
        mutedPath.lineTo(cx - ir * 0.85f, cy + ir * 0.35f)
        mutedPath.close()
        canvas.drawPath(mutedPath, iconFillPaint)
        if (isMuted) {
            canvas.drawLine(cx + ir * 0.40f, cy - ir * 0.35f, cx + ir * 0.90f, cy + ir * 0.35f, iconPaint)
            canvas.drawLine(cx + ir * 0.90f, cy - ir * 0.35f, cx + ir * 0.40f, cy + ir * 0.35f, iconPaint)
        } else {
            val prevAlpha = iconPaint.alpha
            iconPaint.color = color
            canvas.drawLine(cx + ir * 0.55f, cy - ir * 0.45f, cx + ir * 0.55f, cy + ir * 0.45f, iconPaint)
            iconPaint.alpha = prevAlpha
        }
    }

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        canvas.drawCircle(cx, cy, ir * 0.52f, iconPaint)
        for (i in 0 until 6) {
            val ang = (i * 60.0) * Math.PI / 180.0
            val sx = cx + (cos(ang) * ir * 0.68f).toFloat()
            val sy = cy + (sin(ang) * ir * 0.68f).toFloat()
            val ex = cx + (cos(ang) * ir * 1.02f).toFloat()
            val ey = cy + (sin(ang) * ir * 1.02f).toFloat()
            canvas.drawLine(sx, sy, ex, ey, iconPaint)
        }
    }
}

// =========================================================================
// 5. iOS SES BARI (TERS MASKE IKON + SIFIR KARE ATLAMASI)
// =========================================================================

private class VolumeOverlayView(
    context: Context,
    private val listener: InteractionListener
) : View(context) {

    interface InteractionListener {
        fun onExpandRequested()
        fun onDragStart()
        fun onDragDelta(deltaNorm: Float)
        fun onDragEnd()
    }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 0.9f)
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val pillRect = RectF()
    private val shadowRect = RectF()
    private val clipPath = Path()
    private val speakerPath = Path()
    private val waveRect = RectF()

    private var cachedSheenTop = -1f
    private var cachedSheenBottom = -1f
    private var cachedSheenDark = true
    private var cachedSheenShader: LinearGradient? = null

    var isRightSide: Boolean = true
    var edgeMarginPx: Float = UiMath.dp(context, 9f)
    var barHeightPx: Float = UiMath.dp(context, 168f)
    var expandedWidthPx: Float = UiMath.dp(context, 50f)
    var collapsedWidthPx: Float = UiMath.dp(context, 7f)
    var cornerRadiusPx: Float = UiMath.dp(context, 24f)
    var verticalPadPx: Float = UiMath.dp(context, 14f)

    var expandVal: Float = 0f
    var visVal: Float = 0f
    var volumeNorm: Float = 0.5f
    var stretchVal: Float = 0f
    var pulseVal: Float = 0f
    var stretchMaxPx: Float = UiMath.dp(context, 10f)

    var isBarDark: Boolean = true
    var accentPreset: Int = PrefsConfig.ACCENT_WHITE
    var displayMode: Int = PrefsConfig.DISPLAY_ICON_ONLY
    var blurActive: Boolean = false
    var blurTintAlphaPct: Int = 58
    var matteOpacityPct: Int = 78
    var edgeHighlight: Boolean = true
    var isCollapsedState: Boolean = false
    var touchDragEnabled: Boolean = true
    var tightBlurWindow: Boolean = false

    private var isDraggingTouch = false
    private var lastTouchY = 0f
    private var downTouchY = 0f

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!touchDragEnabled || visVal < 0.25f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val slop = UiMath.dp(context, 10f)
                if (event.x < pillRect.left - slop || event.x > pillRect.right + slop ||
                    event.y < pillRect.top - slop || event.y > pillRect.bottom + slop
                ) {
                    return false
                }
                downTouchY = event.y
                lastTouchY = event.y
                if (isCollapsedState) {
                    isDraggingTouch = true
                    listener.onExpandRequested()
                    listener.onDragStart()
                } else {
                    isDraggingTouch = true
                    listener.onDragStart()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDraggingTouch) return false
                val h = barHeightPx.coerceAtLeast(1f)
                val dy = lastTouchY - event.y
                if (abs(dy) > 0.25f) {
                    listener.onDragDelta(dy / h)
                    lastTouchY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDraggingTouch) {
                    isDraggingTouch = false
                    if (abs(event.y - downTouchY) < UiMath.dp(context, 4f) && isCollapsedState) {
                        listener.onExpandRequested()
                    }
                    listener.onDragEnd()
                }
                return true
            }
        }
        return false
    }

    override fun onDraw(canvas: Canvas) {
        val vis = visVal.coerceIn(0f, 1f)
        if (vis <= 0.005f) return

        val exp = expandVal.coerceIn(0f, 1.08f)
        val expClamped = exp.coerceIn(0f, 1f)

        // Hacim koruyan esneme (uzarken cok hafif incelir)
        val stretchPx = stretchVal * stretchMaxPx
        val widthSqueeze = abs(stretchVal) * UiMath.dp(context, 3.2f) * expClamped
        val curW = (UiMath.lerp(collapsedWidthPx, expandedWidthPx, exp) +
            pulseVal * UiMath.dp(context, 2.5f) - widthSqueeze)
            .coerceAtLeast(UiMath.dp(context, 4f))

        val curTop = verticalPadPx - if (stretchPx > 0f) stretchPx else 0f
        val curBottom = verticalPadPx + barHeightPx + if (stretchPx < 0f) -stretchPx else 0f
        val pillH = (curBottom - curTop).coerceAtLeast(UiMath.dp(context, 20f))

        // Sabit kenar capasi: COLLAPSED_PILL'de kenar boslugu korunur, yalnizca DISMISSING disari kayar
        val slideProgress = if (vis < 0.999f) 1f - UiMath.easeOutCubic(vis) else 0f
        val slideOutPx = if (tightBlurWindow) 0f else (curW + edgeMarginPx + UiMath.dp(context, 8f)) * slideProgress

        val left: Float
        val right: Float
        if (tightBlurWindow) {
            if (isRightSide) {
                right = width.toFloat()
                left = right - curW
            } else {
                left = 0f
                right = curW
            }
        } else if (isRightSide) {
            right = width.toFloat() - edgeMarginPx + slideOutPx
            left = right - curW
        } else {
            left = edgeMarginPx - slideOutPx
            right = left + curW
        }

        pillRect.set(left, curTop, right, curBottom)
        val r = min(cornerRadiusPx, min(curW * 0.5f, pillH * 0.5f))

        // Hafif golge (blur pencere kapaliyken temiz derinlik verir)
        if (!blurActive && vis > 0.08f) {
            shadowRect.set(
                pillRect.left,
                pillRect.top + UiMath.dp(context, 2f),
                pillRect.right,
                pillRect.bottom + UiMath.dp(context, 2.5f)
            )
            shadowPaint.color = Color.argb((46 * vis).roundToInt(), 0, 0, 0)
            canvas.drawRoundRect(shadowRect, r, r, shadowPaint)
        }

        // Cam / mat arka plan
        val alphaPct = if (blurActive) blurTintAlphaPct else matteOpacityPct
        val bgAlpha = ((alphaPct * 2.55f) * vis).roundToInt().coerceIn(0, 245)
        trackPaint.color = if (isBarDark) {
            Color.argb(bgAlpha, 28, 28, 31)
        } else {
            Color.argb(bgAlpha, 240, 240, 245)
        }

        clipPath.reset()
        clipPath.addRoundRect(pillRect, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(pillRect, trackPaint)

        // Cam ust parlama katmani
        if (edgeHighlight && expClamped > 0.15f) {
            if (cachedSheenShader == null ||
                cachedSheenTop != pillRect.top ||
                cachedSheenBottom != pillRect.bottom ||
                cachedSheenDark != isBarDark
            ) {
                cachedSheenTop = pillRect.top
                cachedSheenBottom = pillRect.bottom
                cachedSheenDark = isBarDark
                cachedSheenShader = LinearGradient(
                    0f, pillRect.top,
                    0f, pillRect.bottom,
                    if (isBarDark) Color.argb(34, 255, 255, 255) else Color.argb(55, 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            sheenPaint.shader = cachedSheenShader
            sheenPaint.alpha = (255 * vis * expClamped).roundToInt().coerceIn(0, 255)
            canvas.drawRect(pillRect, sheenPaint)
        }

        // Doluluk katmani
        val vol = volumeNorm.coerceIn(0f, 1f)
        val fillTop = pillRect.bottom - pillH * vol
        val rawFillColor = UiMath.accentFillColor(accentPreset, isBarDark)
        val fillAlpha = ((if (blurActive) 232 else 248) * vis).roundToInt().coerceIn(0, 255)
        fillPaint.color = Color.argb(
            fillAlpha,
            Color.red(rawFillColor),
            Color.green(rawFillColor),
            Color.blue(rawFillColor)
        )
        if (vol > 0.002f) {
            canvas.drawRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom, fillPaint)
        }

        // Ters maskeli ikon ve yuzde (clipRect ile %100 GPU hizli, saveLayer yok)
        if (expClamped > 0.30f && displayMode != PrefsConfig.DISPLAY_BAR_ONLY) {
            val contentAlpha = (((expClamped - 0.30f) / 0.55f).coerceIn(0f, 1f) * vis * 255f).roundToInt()
            val unfilledColor = if (isBarDark) {
                Color.argb(contentAlpha, 245, 245, 247)
            } else {
                Color.argb(contentAlpha, 30, 30, 34)
            }
            val filledIsLight = UiMath.isColorLight(rawFillColor)
            val filledColor = if (filledIsLight) {
                Color.argb(contentAlpha, 24, 24, 26)
            } else {
                Color.argb(contentAlpha, 255, 255, 255)
            }

            val cx = pillRect.centerX()
            val iconCy = pillRect.bottom - min(UiMath.dp(context, 24f), pillH * 0.16f)
            val iconSize = min(UiMath.dp(context, 19f), curW * 0.42f)

            // 1. Ust katman (dolu olmayan kisim)
            canvas.save()
            canvas.clipRect(pillRect.left, pillRect.top, pillRect.right, fillTop)
            drawSpeakerIcon(canvas, cx, iconCy, iconSize, vol, unfilledColor)
            if (displayMode == PrefsConfig.DISPLAY_ICON_PERCENT) {
                drawPercentText(canvas, cx, pillRect.top + UiMath.dp(context, 22f), curW, vol, unfilledColor)
            }
            canvas.restore()

            // 2. Alt katman (dolu kisim - ters kontrast)
            canvas.save()
            canvas.clipRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom)
            drawSpeakerIcon(canvas, cx, iconCy, iconSize, vol, filledColor)
            if (displayMode == PrefsConfig.DISPLAY_ICON_PERCENT) {
                drawPercentText(canvas, cx, pillRect.top + UiMath.dp(context, 22f), curW, vol, filledColor)
            }
            canvas.restore()
        }

        canvas.restore()

        // Dis ince kenarlik
        if (edgeHighlight && expClamped > 0.15f) {
            val borderAlpha = ((if (isBarDark) 52 else 40) * vis * expClamped).roundToInt().coerceIn(0, 255)
            borderPaint.color = if (isBarDark) {
                Color.argb(borderAlpha, 255, 255, 255)
            } else {
                Color.argb(borderAlpha, 0, 0, 0)
            }
            canvas.drawRoundRect(pillRect, r, r, borderPaint)
        }
    }

    private fun drawPercentText(
        canvas: Canvas,
        cx: Float,
        baselineY: Float,
        curW: Float,
        vol: Float,
        color: Int
    ) {
        val pct = (vol * 100f).roundToInt()
        textPaint.color = color
        textPaint.textSize = (curW * 0.27f).coerceIn(UiMath.dp(context, 10f), UiMath.dp(context, 13.5f))
        canvas.drawText(pct.toString(), cx, baselineY, textPaint)
    }

    private fun drawSpeakerIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        vol: Float,
        color: Int
    ) {
        val s = size * 0.5f
        iconFillPaint.color = color
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = max(UiMath.dp(context, 1.4f), size * 0.10f)

        val ox = cx - s * 0.15f
        speakerPath.reset()
        speakerPath.moveTo(ox - s * 0.72f, cy - s * 0.30f)
        speakerPath.lineTo(ox - s * 0.32f, cy - s * 0.30f)
        speakerPath.lineTo(ox + s * 0.16f, cy - s * 0.72f)
        speakerPath.lineTo(ox + s * 0.16f, cy + s * 0.72f)
        speakerPath.lineTo(ox - s * 0.32f, cy + s * 0.30f)
        speakerPath.lineTo(ox - s * 0.72f, cy + s * 0.30f)
        speakerPath.close()
        canvas.drawPath(speakerPath, iconFillPaint)

        if (vol <= 0.005f) {
            canvas.drawLine(ox + s * 0.36f, cy - s * 0.28f, ox + s * 0.86f, cy + s * 0.28f, iconStrokePaint)
            canvas.drawLine(ox + s * 0.86f, cy - s * 0.28f, ox + s * 0.36f, cy + s * 0.28f, iconStrokePaint)
            return
        }

        val waves = when {
            vol < 0.34f -> 1
            vol < 0.68f -> 2
            else -> 3
        }
        for (i in 1..waves) {
            val wr = s * (0.34f + i * 0.21f)
            waveRect.set(ox + s * 0.12f - wr, cy - wr, ox + s * 0.12f + wr, cy + wr)
            canvas.drawArc(waveRect, -42f, 84f, false, iconStrokePaint)
        }
    }
}

// =========================================================================
// 6. ANA ERISEBILEBILIRLIK SERVISI
// =========================================================================

class VolumeAccessibilityService : AccessibilityService(), Choreographer.FrameCallback {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instanceRef: WeakReference<VolumeAccessibilityService>? = null

        val activeInstance: VolumeAccessibilityService?
            get() = instanceRef?.get()

        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    }

    private lateinit var prefsStore: PrefsStore
    private lateinit var cfg: PrefsConfig
    private lateinit var wm: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var vibrator: Vibrator

    private lateinit var pillView: VolumeOverlayView
    private lateinit var circleView: BridgeCircleView
    private lateinit var bezelView: BezelDropView

    private lateinit var pillLp: WindowManager.LayoutParams
    private lateinit var circleLp: WindowManager.LayoutParams
    private lateinit var bezelLp: WindowManager.LayoutParams

    private val handler = Handler(Looper.getMainLooper())
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    private var viewsAttached = false
    private var animRunning = false
    private var lastFrameNanos = 0L
    private var systemBlurEnabled = false
    private var blurListenerRegistered = false
    private var receiverRegistered = false
    private var lastAppliedBlurRadius = -1
    private var lastAppRulesNonEmpty: Boolean? = null

    private var screenW = 1080
    private var screenH = 2340
    private var isLandscape = false
    private var isSystemDark = true

    private var state = VolumeState.HIDDEN
    private var activePackage = ""
    private var calibrationMode = false
    private var isKeyHeld = false
    private var repeatDir = 0

    private var lastActiveStream = AudioManager.STREAM_MUSIC
    private var lastSelfAdjustUptimeMs = 0L
    private var lastDragStreamVol = -1
    private var dragAccumulator = 0f

    private val expandSpring = SpringState(0f)
    private val visSpring = SpringState(0f)
    private val volumeSpring = SpringState(0.5f)
    private val stretchSpring = SpringState(0f)
    private val pulseSpring = SpringState(0f)
    private val circleSpring = SpringState(0f)
    private val dropUpSpring = SpringState(0f)
    private val dropDownSpring = SpringState(0f)

    private val blurStateConsumer = Consumer<Boolean> { enabled ->
        systemBlurEnabled = enabled
        lastAppliedBlurRadius = -1
        if (viewsAttached) applyVisualConfigToViews()
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            if (!::cfg.isInitialized || !viewsAttached || !cfg.enabled) return
            if (isKeyHeld || state == VolumeState.DRAGGING || calibrationMode) return
            if (SystemClock.uptimeMillis() - lastSelfAdjustUptimeMs < 360L) return

            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            val newVal = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            val targetStream = resolveTargetStream()
            if (stream != targetStream || newVal < 0) return

            val minV = safeStreamMin(stream)
            val maxV = safeStreamMax(stream, minV)
            val norm = ((newVal - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)

            if (state == VolumeState.HIDDEN) {
                volumeSpring.snapTo(norm)
            } else {
                volumeSpring.target = norm
                ensureAnimating()
            }
        }
    }

    private val repeatRunnable = object : Runnable {
        override fun run() {
            if (!isKeyHeld || repeatDir == 0 || !powerManager.isInteractive) {
                stopKeyHold(0)
                return
            }
            stepVolume(repeatDir, isInitialPress = false)
            scheduleDropWatchdog(260L)
            handler.postDelayed(this, 68L)
        }
    }

    // Ekran goruntusu gibi sistem ACTION_UP yutarsa damlanin takili kalmasini onler
    private val dropSafetyRunnable = Runnable {
        if (isKeyHeld || repeatDir != 0) {
            stopKeyHold(0)
        } else {
            dropUpSpring.target = 0f
            dropDownSpring.target = 0f
            stretchSpring.target = 0f
            ensureAnimating()
        }
    }

    private val circleShowRunnable = Runnable {
        if (!cfg.circleEnabled) return@Runnable
        if (state == VolumeState.EXPANDED || state == VolumeState.DRAGGING || calibrationMode) {
            circleView.visibility = View.VISIBLE
            circleSpring.target = 1f
            ensureAnimating()
        }
    }

    private val collapseRunnable = Runnable {
        if (calibrationMode || isKeyHeld || state == VolumeState.DRAGGING) return@Runnable
        if (state == VolumeState.EXPANDED) {
            if (cfg.useCollapsedPill) {
                state = VolumeState.COLLAPSED_PILL
                pillView.isCollapsedState = true
                expandSpring.target = 0f
                circleSpring.target = 0f
                handler.removeCallbacks(circleShowRunnable)
                ensureAnimating()
                val remain = (cfg.effectiveDismissDelayMs - cfg.collapseDelayMs.toLong()).coerceAtLeast(450L)
                handler.removeCallbacks(dismissRunnable)
                handler.postDelayed(dismissRunnable, remain)
            } else {
                startDismissing()
            }
        }
    }

    private val dismissRunnable = Runnable {
        if (calibrationMode || isKeyHeld || state == VolumeState.DRAGGING) return@Runnable
        startDismissing()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        isRunning = true

        try {
            prefsStore = PrefsStore(this)
            wm = getSystemService(WindowManager::class.java)
            audioManager = getSystemService(AudioManager::class.java)
            powerManager = getSystemService(PowerManager::class.java)
            vibrator = getSystemService(VibratorManager::class.java).defaultVibrator

            cfg = prefsStore.load()
            systemBlurEnabled = try {
                wm.isCrossWindowBlurEnabled
            } catch (_: Throwable) {
                false
            }
            if (!blurListenerRegistered) {
                try {
                    wm.addCrossWindowBlurEnabledListener(mainExecutor, blurStateConsumer)
                    blurListenerRegistered = true
                } catch (_: Throwable) {
                    blurListenerRegistered = false
                }
            }

            refreshMetricsAndTheme()
            buildViews()
            attachOverlays()
            applyVisualConfigToViews()
            updateEventSubscription()
            registerVolumeReceiver()
        } catch (_: Throwable) {
            // Guvenli dusus: servis baglanirken beklenmeyen ROM hatasi uygulamayi cokertmesin
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!viewsAttached) return
        stopKeyHold(0)
        refreshMetricsAndTheme()
        applyVisualConfigToViews()
        if (isLandscape && cfg.landscapeMode == PrefsConfig.LANDSCAPE_HIDE && !calibrationMode) {
            forceHideImmediate()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!viewsAttached || !::cfg.isInitialized || !cfg.enabled || !powerManager.isInteractive) {
            return false
        }
        if (isLandscape && cfg.landscapeMode == PrefsConfig.LANDSCAPE_HIDE && !calibrationMode) {
            return false
        }
        if (activePackage.isNotEmpty() && cfg.disabledPackages.contains(activePackage)) {
            return false
        }

        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }

        val dir = if (code == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    isKeyHeld = true
                    repeatDir = dir
                    if (cfg.dropsEnabled) {
                        bezelView.visibility = View.VISIBLE
                        if (dir > 0) {
                            dropUpSpring.target = 1f
                            dropUpSpring.velocity = max(dropUpSpring.velocity, 4.5f)
                            dropDownSpring.target = 0f
                        } else {
                            dropDownSpring.target = 1f
                            dropDownSpring.velocity = max(dropDownSpring.velocity, 4.5f)
                            dropUpSpring.target = 0f
                        }
                    }
                    stepVolume(dir, isInitialPress = true)
                    handler.removeCallbacks(repeatRunnable)
                    handler.postDelayed(repeatRunnable, 320L)
                    scheduleDropWatchdog(520L)
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                stopKeyHold(dir)
                return true
            }
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::cfg.isInitialized || !viewsAttached) return
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg.isNotEmpty() && pkg != packageName && pkg != "com.android.systemui") {
                activePackage = pkg
            }
        }
    }

    override fun onInterrupt() {
        stopKeyHold(0)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupService()
        super.onDestroy()
    }

    private fun cleanupService() {
        isRunning = false
        if (instanceRef?.get() === this) instanceRef = null
        handler.removeCallbacksAndMessages(null)
        stopAnimating()
        if (receiverRegistered) {
            try {
                unregisterReceiver(volumeReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        if (blurListenerRegistered) {
            try {
                wm.removeCrossWindowBlurEnabledListener(blurStateConsumer)
            } catch (_: Throwable) {
            }
            blurListenerRegistered = false
        }
        detachOverlays()
    }

    // Disaridan (MainActivity) canli ayar yenileme
    fun reloadConfig() {
        if (!::prefsStore.isInitialized || !viewsAttached) return
        cfg = prefsStore.load()
        lastAppliedBlurRadius = -1
        updateEventSubscription()
        applyVisualConfigToViews()
        if (!cfg.enabled && !calibrationMode) {
            forceHideImmediate()
        } else if (calibrationMode) {
            ensureCalibrationVisible()
        }
    }

    fun triggerPreview() {
        if (!viewsAttached || !::cfg.isInitialized) return
        val stream = resolveTargetStream()
        val minV = safeStreamMin(stream)
        val maxV = safeStreamMax(stream, minV)
        val cur = safeStreamVol(stream)
        val norm = ((cur - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
        presentOverlay(norm, isFreshVolumeChange = false)
        scheduleTimers()
    }

    fun setCalibrationMode(enabled: Boolean) {
        if (!viewsAttached || !::cfg.isInitialized) return
        calibrationMode = enabled
        bezelView.calibrationPreview = enabled && cfg.dropsEnabled
        if (enabled) {
            ensureCalibrationVisible()
        } else {
            bezelView.invalidate()
            scheduleTimers()
        }
    }

    private fun ensureCalibrationVisible() {
        cancelTimers()
        state = VolumeState.EXPANDED
        pillView.isCollapsedState = false
        pillView.visibility = View.VISIBLE
        if (cfg.circleEnabled) {
            circleView.visibility = View.VISIBLE
            circleSpring.target = 1f
        } else {
            circleView.visibility = View.GONE
            circleSpring.snapTo(0f)
        }
        bezelView.visibility = if (cfg.dropsEnabled) View.VISIBLE else View.GONE
        bezelView.calibrationPreview = cfg.dropsEnabled
        val stream = resolveTargetStream()
        val minV = safeStreamMin(stream)
        val maxV = safeStreamMax(stream, minV)
        volumeSpring.target = ((safeStreamVol(stream) - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
        expandSpring.target = 1f
        visSpring.target = 1f
        updatePillTouchFlag(touchable = cfg.touchDragEnabled)
        ensureAnimating()
        bezelView.invalidate()
    }

    private fun buildViews() {
        pillView = VolumeOverlayView(this, object : VolumeOverlayView.InteractionListener {
            override fun onExpandRequested() {
                cancelTimers()
                val stream = resolveTargetStream()
                val minV = safeStreamMin(stream)
                val maxV = safeStreamMax(stream, minV)
                val cur = safeStreamVol(stream)
                val norm = ((cur - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
                presentOverlay(norm, isFreshVolumeChange = false)
            }

            override fun onDragStart() {
                cancelTimers()
                state = VolumeState.DRAGGING
                pillView.isCollapsedState = false
                val stream = resolveTargetStream()
                lastActiveStream = stream
                val minV = safeStreamMin(stream)
                val maxV = safeStreamMax(stream, minV)
                val cur = safeStreamVol(stream)
                lastDragStreamVol = cur
                dragAccumulator = ((cur - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
                expandSpring.target = 1f
                visSpring.target = 1f
                ensureAnimating()
            }

            override fun onDragDelta(deltaNorm: Float) {
                dragAccumulator += deltaNorm
                when {
                    dragAccumulator > 1f -> {
                        volumeSpring.target = 1f
                        if (cfg.stretchEnabled) {
                            stretchSpring.target = ((dragAccumulator - 1f) * 3.0f).coerceIn(0f, 1f)
                        }
                        dragAccumulator = dragAccumulator.coerceAtMost(1.35f)
                    }
                    dragAccumulator < 0f -> {
                        volumeSpring.target = 0f
                        if (cfg.stretchEnabled) {
                            stretchSpring.target = (dragAccumulator * 3.0f).coerceIn(-1f, 0f)
                        }
                        dragAccumulator = dragAccumulator.coerceAtLeast(-0.35f)
                    }
                    else -> {
                        volumeSpring.target = dragAccumulator
                        stretchSpring.target = 0f
                    }
                }

                val stream = lastActiveStream
                val minV = safeStreamMin(stream)
                val maxV = safeStreamMax(stream, minV)
                val clamped = dragAccumulator.coerceIn(0f, 1f)
                val step = minV + (clamped * (maxV - minV) + 0.5f).toInt()
                if (step != lastDragStreamVol) {
                    applyStreamVolumeSafe(stream, step)
                    lastDragStreamVol = step
                    circleView.isMuted = step <= minV
                    if (step == minV || step == maxV) {
                        pulseSpring.velocity = max(pulseSpring.velocity, 3.8f)
                        fireHaptic(isLimit = true, isInitial = false)
                    } else {
                        fireHaptic(isLimit = false, isInitial = false)
                    }
                }
                ensureAnimating()
            }

            override fun onDragEnd() {
                dragAccumulator = dragAccumulator.coerceIn(0f, 1f)
                stretchSpring.target = 0f
                state = VolumeState.EXPANDED
                if (!calibrationMode) scheduleTimers()
                ensureAnimating()
            }
        })

        circleView = BridgeCircleView(this) {
            handleCircleAction()
        }

        bezelView = BezelDropView(this)
    }

    private fun attachOverlays() {
        val baseOverlayFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        pillLp = WindowManager.LayoutParams(
            120,
            200,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        circleLp = WindowManager.LayoutParams(
            80,
            80,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        bezelLp = WindowManager.LayoutParams(
            48,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        pillView.visibility = View.GONE
        circleView.visibility = View.GONE
        bezelView.visibility = View.GONE

        wm.addView(bezelView, bezelLp)
        wm.addView(pillView, pillLp)
        wm.addView(circleView, circleLp)
        viewsAttached = true
    }

    private fun detachOverlays() {
        if (!viewsAttached) return
        try { wm.removeView(pillView) } catch (_: Throwable) {}
        try { wm.removeView(circleView) } catch (_: Throwable) {}
        try { wm.removeView(bezelView) } catch (_: Throwable) {}
        viewsAttached = false
    }

    private fun applyVisualConfigToViews() {
        if (!viewsAttached) return

        val isRight = cfg.side == PrefsConfig.SIDE_RIGHT
        val sideGravity = if (isRight) Gravity.RIGHT else Gravity.LEFT
        val isBarDark = when (cfg.barThemeMode) {
            PrefsConfig.BAR_THEME_DARK -> true
            PrefsConfig.BAR_THEME_LIGHT -> false
            else -> isSystemDark
        }

        val edgePx = UiMath.dp(this, cfg.edgeMarginDp.toFloat())
        val barHPx = UiMath.dp(this, cfg.barHeightDp.toFloat())
        val expWPx = UiMath.dp(this, cfg.expandedWidthDp.toFloat())
        val colWPx = UiMath.dp(this, cfg.collapsedWidthDp.toFloat())
        val cornerPx = UiMath.dp(this, cfg.cornerRadiusDp.toFloat())
        val stretchPadPx = UiMath.dp(this, 14f)
        val shadowBufPx = UiMath.dp(this, 10f)
        val barTopPx = (screenH * (cfg.barTopPercent / 100f))
            .coerceIn(UiMath.dp(this, 24f), (screenH - barHPx - UiMath.dp(this, 84f)).coerceAtLeast(UiMath.dp(this, 24f)))

        val canUseRealBlur = cfg.blurEnabled && systemBlurEnabled

        pillView.isRightSide = isRight
        pillView.edgeMarginPx = edgePx
        pillView.barHeightPx = barHPx
        pillView.expandedWidthPx = expWPx
        pillView.collapsedWidthPx = colWPx
        pillView.cornerRadiusPx = cornerPx
        pillView.verticalPadPx = stretchPadPx
        pillView.stretchMaxPx = UiMath.dp(this, 10f * (cfg.stretchStrengthPct / 100f))
        pillView.isBarDark = isBarDark
        pillView.accentPreset = cfg.accentPreset
        pillView.displayMode = cfg.displayMode
        pillView.blurActive = canUseRealBlur
        pillView.blurTintAlphaPct = cfg.blurTintAlphaPct
        pillView.matteOpacityPct = cfg.matteOpacityPct
        pillView.edgeHighlight = cfg.blurEdgeHighlight
        pillView.touchDragEnabled = cfg.touchDragEnabled
        pillView.tightBlurWindow = canUseRealBlur

        pillLp.gravity = Gravity.TOP or sideGravity
        pillLp.y = (barTopPx - stretchPadPx).roundToInt().coerceAtLeast(0)
        pillLp.height = (barHPx + stretchPadPx * 2f).roundToInt()

        if (canUseRealBlur) {
            pillLp.x = edgePx.roundToInt()
            pillLp.width = expWPx.roundToInt()
            pillLp.flags = pillLp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            val radius = if (state != VolumeState.HIDDEN) computeBlurRadiusPx() else 0
            pillLp.blurBehindRadius = radius
            lastAppliedBlurRadius = radius
        } else {
            pillLp.x = 0
            pillLp.width = (expWPx + edgePx + shadowBufPx).roundToInt()
            pillLp.flags = pillLp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            pillLp.blurBehindRadius = 0
            lastAppliedBlurRadius = 0
        }

        if (!cfg.touchDragEnabled) {
            pillLp.flags = pillLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else if (state != VolumeState.HIDDEN && state != VolumeState.DISMISSING) {
            pillLp.flags = pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }

        val cSizePx = UiMath.dp(this, cfg.circleSizeDp.toFloat())
        val cGapPx = UiMath.dp(this, cfg.circleGapDp.toFloat())
        val cPadPx = UiMath.dp(this, 8f)
        circleView.circleSizePx = cSizePx
        circleView.isBarDark = isBarDark
        circleView.actionType = cfg.circleAction
        circleView.matteOpacityPct = if (canUseRealBlur) cfg.blurTintAlphaPct else cfg.matteOpacityPct
        circleView.edgeHighlight = cfg.blurEdgeHighlight

        circleLp.gravity = Gravity.TOP or sideGravity
        circleLp.width = (cSizePx + cPadPx * 2f).roundToInt()
        circleLp.height = (cSizePx + cPadPx * 2f).roundToInt()
        circleLp.x = (edgePx + expWPx * 0.5f - circleLp.width * 0.5f).roundToInt().coerceAtLeast(0)
        circleLp.y = (barTopPx + barHPx + cGapPx - cPadPx).roundToInt().coerceAtLeast(0)

        val dExtPx = UiMath.dp(this, cfg.dropExtensionDp.toFloat())
        bezelView.isRightSide = isRight
        bezelView.screenHeightPx = screenH
        bezelView.upYPercent = cfg.dropUpYPercent
        bezelView.downYPercent = cfg.dropDownYPercent
        bezelView.extensionPx = dExtPx
        bezelView.thicknessPx = UiMath.dp(this, cfg.dropThicknessDp.toFloat())
        bezelView.calibrationPreview = calibrationMode && cfg.dropsEnabled

        bezelLp.gravity = Gravity.TOP or sideGravity
        bezelLp.width = (dExtPx * 1.45f + UiMath.dp(this, 6f)).roundToInt()
        bezelLp.x = 0
        bezelLp.y = 0

        try {
            wm.updateViewLayout(pillView, pillLp)
            wm.updateViewLayout(circleView, circleLp)
            wm.updateViewLayout(bezelView, bezelLp)
        } catch (_: Throwable) {
        }

        pillView.invalidate()
        circleView.invalidate()
        bezelView.invalidate()
    }

    private fun computeBlurRadiusPx(): Int {
        if (!cfg.blurEnabled || !systemBlurEnabled) return 0
        val factor = ((expandSpring.value - 0.35f) / 0.5f).coerceIn(0f, 1f) * visSpring.value.coerceIn(0f, 1f)
        val raw = (UiMath.dp(this, cfg.blurRadiusDp.toFloat()) * factor).roundToInt()
        return (raw / 4) * 4
    }

    private fun updatePillTouchFlag(touchable: Boolean) {
        if (!viewsAttached) return
        val shouldTouch = touchable && cfg.touchDragEnabled
        val hasNotTouch = (pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        if (shouldTouch && hasNotTouch) {
            pillLp.flags = pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            try { wm.updateViewLayout(pillView, pillLp) } catch (_: Throwable) {}
        } else if (!shouldTouch && !hasNotTouch) {
            pillLp.flags = pillLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            try { wm.updateViewLayout(pillView, pillLp) } catch (_: Throwable) {}
        }
    }

    private fun handleCircleAction() {
        fireHaptic(isLimit = false, isInitial = true)
        when (cfg.circleAction) {
            PrefsConfig.CIRCLE_ACTION_TOGGLE_MUTE -> {
                val stream = resolveTargetStream()
                try {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_TOGGLE_MUTE, 0)
                    lastSelfAdjustUptimeMs = SystemClock.uptimeMillis()
                    val minV = safeStreamMin(stream)
                    val maxV = safeStreamMax(stream, minV)
                    val cur = safeStreamVol(stream)
                    circleView.isMuted = cur <= minV
                    volumeSpring.target = ((cur - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
                    ensureAnimating()
                    scheduleTimers()
                } catch (_: SecurityException) {
                    Toast.makeText(this, "Rahatsiz Etmeyin izni gerekiyor", Toast.LENGTH_SHORT).show()
                }
            }
            PrefsConfig.CIRCLE_ACTION_SOUND_ASSISTANT -> {
                forceHideImmediate()
                val sa = packageManager.getLaunchIntentForPackage("com.samsung.android.soundassistant")
                val gl = packageManager.getLaunchIntentForPackage("com.samsung.android.goodlock")
                when {
                    sa != null -> {
                        sa.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try { startActivity(sa) } catch (_: Throwable) { openSystemVolumePanel() }
                    }
                    gl != null -> {
                        gl.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try { startActivity(gl) } catch (_: Throwable) { openSystemVolumePanel() }
                    }
                    else -> {
                        Toast.makeText(this, "SoundAssistant kurulu degil, sistem paneli aciliyor", Toast.LENGTH_SHORT).show()
                        openSystemVolumePanel()
                    }
                }
            }
            PrefsConfig.CIRCLE_ACTION_SOUND_SETTINGS -> {
                forceHideImmediate()
                val i = Intent(Settings.ACTION_SOUND_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                try { startActivity(i) } catch (_: Throwable) {}
            }
            else -> {
                forceHideImmediate()
                openSystemVolumePanel()
            }
        }
    }

    private fun openSystemVolumePanel() {
        try {
            audioManager.adjustStreamVolume(resolveTargetStream(), AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        } catch (_: Throwable) {
        }
    }

    private fun stepVolume(dir: Int, isInitialPress: Boolean) {
        val stream = resolveTargetStream()
        lastActiveStream = stream
        val minV = safeStreamMin(stream)
        val maxV = safeStreamMax(stream, minV)
        val cur = safeStreamVol(stream)
        val next = (cur + dir).coerceIn(minV, maxV)

        if (next != cur) {
            applyStreamVolumeSafe(stream, next)
            val atEdge = next == minV || next == maxV
            if (atEdge) {
                pulseSpring.velocity = max(pulseSpring.velocity, 3.6f)
            }
            fireHaptic(isLimit = atEdge, isInitial = isInitialPress)
        } else {
            // Alt / ust sinirda esneme ve sert titresim
            if (cfg.stretchEnabled) {
                stretchSpring.target = if (dir > 0) 0.92f else -0.92f
                stretchSpring.velocity = if (dir > 0) 3.5f else -3.5f
            }
            pulseSpring.velocity = max(pulseSpring.velocity, 4.2f)
            fireHaptic(isLimit = true, isInitial = false)
        }

        val norm = ((next - minV).toFloat() / (maxV - minV).toFloat()).coerceIn(0f, 1f)
        circleView.isMuted = next <= minV
        presentOverlay(norm, isFreshVolumeChange = true)
        scheduleTimers()
    }

    private fun presentOverlay(targetNorm: Float, isFreshVolumeChange: Boolean) {
        cancelTimers()
        val prev = state
        state = VolumeState.EXPANDED
        pillView.isCollapsedState = false
        pillView.visibility = View.VISIBLE
        updatePillTouchFlag(touchable = true)

        when (prev) {
            VolumeState.HIDDEN -> {
                // Ilk acilista ses degeri eski yerde kalmasin, temiz basla
                volumeSpring.snapTo(targetNorm)
                expandSpring.snapTo(0.18f)
                expandSpring.velocity = 0f
                visSpring.snapTo(0.08f)
                visSpring.velocity = 0f
                circleSpring.snapTo(0f)
                expandSpring.target = 1f
                visSpring.target = 1f
                scheduleCircleShow()
            }
            VolumeState.COLLAPSED_PILL -> {
                // Ince seritten donuste opacity 1.0 kilitli kalir -> yarim saydam sicrama yok
                if (visSpring.value < 0.85f) visSpring.snapTo(1f)
                visSpring.target = 1f
                expandSpring.target = 1f
                volumeSpring.target = targetNorm
                if (isFreshVolumeChange) pulseSpring.velocity = max(pulseSpring.velocity, 2.0f)
                scheduleCircleShow()
            }
            VolumeState.DISMISSING -> {
                // Kapanis yari yolda kesildiyse mevcut konum ve hizla geri sar
                visSpring.target = 1f
                expandSpring.target = 1f
                volumeSpring.target = targetNorm
                scheduleCircleShow()
            }
            VolumeState.EXPANDED, VolumeState.DRAGGING -> {
                visSpring.target = 1f
                expandSpring.target = 1f
                volumeSpring.target = targetNorm
                if (cfg.circleEnabled && circleSpring.target < 1f) {
                    circleView.visibility = View.VISIBLE
                    circleSpring.target = 1f
                }
            }
        }
        ensureAnimating()
    }

    private fun scheduleCircleShow() {
        handler.removeCallbacks(circleShowRunnable)
        if (!cfg.circleEnabled) {
            circleView.visibility = View.GONE
            circleSpring.snapTo(0f)
            return
        }
        if (cfg.circleDelayMs <= 0) {
            circleView.visibility = View.VISIBLE
            circleSpring.target = 1f
        } else {
            handler.postDelayed(circleShowRunnable, cfg.circleDelayMs.toLong())
        }
    }

    private fun stopKeyHold(dir: Int) {
        handler.removeCallbacks(repeatRunnable)
        handler.removeCallbacks(dropSafetyRunnable)
        isKeyHeld = false
        repeatDir = 0
        if (dir > 0) dropUpSpring.target = 0f
        else if (dir < 0) dropDownSpring.target = 0f
        else {
            dropUpSpring.target = 0f
            dropDownSpring.target = 0f
        }
        stretchSpring.target = 0f
        if (!calibrationMode && (state == VolumeState.EXPANDED || state == VolumeState.COLLAPSED_PILL)) {
            scheduleTimers()
        }
        ensureAnimating()
    }

    private fun scheduleDropWatchdog(timeoutMs: Long) {
        handler.removeCallbacks(dropSafetyRunnable)
        handler.postDelayed(dropSafetyRunnable, timeoutMs)
    }

    private fun cancelTimers() {
        handler.removeCallbacks(collapseRunnable)
        handler.removeCallbacks(dismissRunnable)
    }

    private fun scheduleTimers() {
        cancelTimers()
        if (calibrationMode || isKeyHeld || state == VolumeState.DRAGGING) return
        if (cfg.useCollapsedPill) {
            handler.postDelayed(collapseRunnable, cfg.collapseDelayMs.toLong())
        } else {
            handler.postDelayed(dismissRunnable, cfg.effectiveDismissDelayMs)
        }
    }

    private fun startDismissing() {
        cancelTimers()
        handler.removeCallbacks(circleShowRunnable)
        state = VolumeState.DISMISSING
        visSpring.target = 0f
        expandSpring.target = 0f
        circleSpring.target = 0f
        stretchSpring.target = 0f
        updatePillTouchFlag(touchable = false)
        ensureAnimating()
    }

    private fun forceHideImmediate() {
        cancelTimers()
        handler.removeCallbacks(circleShowRunnable)
        stopKeyHold(0)
        state = VolumeState.HIDDEN
        expandSpring.snapTo(0f)
        visSpring.snapTo(0f)
        circleSpring.snapTo(0f)
        stretchSpring.snapTo(0f)
        pulseSpring.snapTo(0f)
        dropUpSpring.snapTo(0f)
        dropDownSpring.snapTo(0f)
        pillView.visibility = View.GONE
        circleView.visibility = View.GONE
        if (!calibrationMode) bezelView.visibility = View.GONE
        updatePillTouchFlag(touchable = false)
        stopAnimating()
    }

    private fun ensureAnimating() {
        if (!animRunning) {
            animRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }
    }

    private fun stopAnimating() {
        if (animRunning) {
            animRunning = false
            choreographer.removeFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!animRunning || !viewsAttached) return
        val dt = if (lastFrameNanos == 0L) 1f / 60f else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f)
        lastFrameNanos = frameTimeNanos

        // Profil bazli asimetrik yay katsayilari
        val mul = when (cfg.animProfile) {
            PrefsConfig.PROFILE_SNAPPY -> 1.38f
            PrefsConfig.PROFILE_SOFT -> 0.72f
            else -> 1.0f
        }

        val expanding = expandSpring.target > expandSpring.value
        val expK = (if (expanding) 280f else 205f) * mul
        val expZ = if (expanding) 0.89f else 0.94f

        val visOpening = visSpring.target > visSpring.value
        val visK = (if (visOpening) 360f else 225f) * mul
        val visZ = 0.96f

        var active = false
        active = expandSpring.step(dt, expK, expZ) || active
        active = visSpring.step(dt, visK, visZ) || active
        active = volumeSpring.step(dt, 460f * mul, 0.92f) || active
        active = stretchSpring.step(dt, 330f * mul, 0.72f) || active
        active = pulseSpring.step(dt, 400f, 0.76f) || active
        active = circleSpring.step(dt, 270f * mul, 0.88f) || active
        active = dropUpSpring.step(dt, if (dropUpSpring.target > dropUpSpring.value) 420f else 290f, 0.84f) || active
        active = dropDownSpring.step(dt, if (dropDownSpring.target > dropDownSpring.value) 420f else 290f, 0.84f) || active

        // Degerleri gorunumlere aktar
        pillView.expandVal = expandSpring.value
        pillView.visVal = visSpring.value
        pillView.volumeNorm = volumeSpring.value
        pillView.stretchVal = stretchSpring.value
        pillView.pulseVal = pulseSpring.value
        pillView.invalidate()

        circleView.revealProgress = circleSpring.value
        if (circleSpring.value <= 0.01f && circleSpring.target == 0f) {
            circleView.visibility = View.GONE
        } else if (cfg.circleEnabled) {
            circleView.visibility = View.VISIBLE
            circleView.invalidate()
        }

        bezelView.upAmount = dropUpSpring.value
        bezelView.downAmount = dropDownSpring.value
        val dropsActive = dropUpSpring.value > 0.008f || dropDownSpring.value > 0.008f
        if (dropsActive || (calibrationMode && cfg.dropsEnabled)) {
            bezelView.visibility = View.VISIBLE
            bezelView.invalidate()
        } else {
            bezelView.visibility = View.GONE
        }

        // Gercek pencere blur yaricapini yalnizca 4px adimla guncelle (layout thrashing yok)
        if (cfg.blurEnabled && systemBlurEnabled && state != VolumeState.HIDDEN) {
            val newRadius = computeBlurRadiusPx()
            if (newRadius != lastAppliedBlurRadius) {
                lastAppliedBlurRadius = newRadius
                pillLp.blurBehindRadius = newRadius
                try { wm.updateViewLayout(pillView, pillLp) } catch (_: Throwable) {}
            }
        }

        if (!active && !calibrationMode) {
            if (state == VolumeState.DISMISSING && visSpring.value <= 0.008f) {
                state = VolumeState.HIDDEN
                pillView.visibility = View.GONE
                circleView.visibility = View.GONE
                if (!dropsActive) bezelView.visibility = View.GONE
                updatePillTouchFlag(touchable = false)
                if (lastAppliedBlurRadius != 0 && cfg.blurEnabled && systemBlurEnabled) {
                    lastAppliedBlurRadius = 0
                    pillLp.blurBehindRadius = 0
                    try { wm.updateViewLayout(pillView, pillLp) } catch (_: Throwable) {}
                }
            }
            stopAnimating()
        } else if (active) {
            choreographer.postFrameCallback(this)
        } else {
            stopAnimating()
        }
    }

    private fun refreshMetricsAndTheme() {
        val bounds = wm.currentWindowMetrics.bounds
        screenW = bounds.width().coerceAtLeast(320)
        screenH = bounds.height().coerceAtLeast(480)
        isLandscape = screenW > screenH
        isSystemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun updateEventSubscription() {
        val needsEvents = cfg.disabledPackages.isNotEmpty()
        if (lastAppRulesNonEmpty == needsEvents) return
        lastAppRulesNonEmpty = needsEvents
        val info = serviceInfo ?: return
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        info.eventTypes = if (needsEvents) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
        try {
            serviceInfo = info
        } catch (_: Throwable) {
        }
    }

    private fun registerVolumeReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_VOLUME_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(volumeReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {
            receiverRegistered = false
        }
    }

    private fun resolveTargetStream(): Int = when (cfg.streamMode) {
        PrefsConfig.STREAM_MEDIA -> AudioManager.STREAM_MUSIC
        PrefsConfig.STREAM_RING -> AudioManager.STREAM_RING
        else -> {
            val mode = audioManager.mode
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
        }
    }

    private fun safeStreamMin(stream: Int): Int = try {
        audioManager.getStreamMinVolume(stream)
    } catch (_: Throwable) {
        0
    }

    private fun safeStreamMax(stream: Int, minV: Int): Int = try {
        audioManager.getStreamMaxVolume(stream).coerceAtLeast(minV + 1)
    } catch (_: Throwable) {
        max(15, minV + 1)
    }

    private fun safeStreamVol(stream: Int): Int = try {
        audioManager.getStreamVolume(stream)
    } catch (_: Throwable) {
        0
    }

    private fun applyStreamVolumeSafe(stream: Int, value: Int) {
        lastSelfAdjustUptimeMs = SystemClock.uptimeMillis()
        try {
            audioManager.setStreamVolume(stream, value, 0)
        } catch (_: SecurityException) {
            // DND aktifken STREAM_RING degistirilirse cokmeyi engelle
        } catch (_: Throwable) {
        }
    }

    private fun fireHaptic(isLimit: Boolean, isInitial: Boolean) {
        if (!cfg.hapticsEnabled || !vibrator.hasVibrator()) return
        val shouldVibrate = when (cfg.hapticsMode) {
            PrefsConfig.HAPTICS_LIMIT_ONLY -> isLimit
            PrefsConfig.HAPTICS_INITIAL_AND_LIMIT -> isLimit || isInitial
            else -> true
        }
        if (!shouldVibrate) return

        val durMs = if (isLimit) 22L else 10L
        val ampScale = (cfg.hapticsIntensityPct / 100f).coerceIn(0.2f, 1f)
        val amp = ((if (isLimit) 235f else 135f) * ampScale).roundToInt().coerceIn(25, 255)
        try {
            if (vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createOneShot(durMs, amp))
            } else {
                val effectId = if (isLimit) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_TICK
                vibrator.vibrate(VibrationEffect.createPredefined(effectId))
            }
        } catch (_: Throwable) {
        }
    }
}

// =========================================================================
// 7. SADE, HIZLI & BAGIMLI KILITLI AYARLAR EKRANI (MainActivity)
// =========================================================================

class MainActivity : Activity() {

    private data class Palette(
        val bg: Int,
        val card: Int,
        val divider: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val accent: Int,
        val ok: Int,
        val warn: Int,
        val switchTrackOff: Int,
        val isDark: Boolean
    )

    private lateinit var store: PrefsStore
    private lateinit var cfg: PrefsConfig
    private lateinit var wm: WindowManager
    private lateinit var pal: Palette
    private lateinit var contentRoot: LinearLayout

    private var systemBlurAvailable = false
    private var blurListenerRegistered = false
    private var calibrationActive = false
    private var suppressListeners = false

    // Durum gorunumleri
    private lateinit var accessStatusText: TextView
    private lateinit var accessActionBtn: TextView
    private lateinit var blurStatusText: TextView
    private lateinit var blurActionBtn: TextView
    private lateinit var calibrationBtn: TextView

    // Bagimli kilit gruplari (ana anahtar kapaliysa soluk + kilitli)
    private val collapsedChildren = mutableListOf<View>()
    private val stretchChildren = mutableListOf<View>()
    private val blurChildren = mutableListOf<View>()
    private val dropChildren = mutableListOf<View>()
    private val circleChildren = mutableListOf<View>()
    private val hapticChildren = mutableListOf<View>()

    private var dismissSliderRef: SeekBar? = null
    private var dismissLabelRef: TextView? = null
    private var blurHintText: TextView? = null

    private val blurStateConsumer = Consumer<Boolean> { enabled ->
        systemBlurAvailable = enabled
        updateStatusAndLocks()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PrefsStore(this)
        cfg = store.load()
        wm = getSystemService(WindowManager::class.java)
        pal = buildPalette(cfg.appTheme)
        systemBlurAvailable = querySystemBlur()

        applySystemBarsAppearance()
        buildUi()
        updateStatusAndLocks()

        try {
            wm.addCrossWindowBlurEnabledListener(mainExecutor, blurStateConsumer)
            blurListenerRegistered = true
        } catch (_: Throwable) {
            blurListenerRegistered = false
        }
    }

    override fun onResume() {
        super.onResume()
        systemBlurAvailable = querySystemBlur()
        updateStatusAndLocks()
    }

    override fun onDestroy() {
        if (calibrationActive) {
            calibrationActive = false
            VolumeAccessibilityService.activeInstance?.setCalibrationMode(false)
        }
        if (blurListenerRegistered) {
            try { wm.removeCrossWindowBlurEnabledListener(blurStateConsumer) } catch (_: Throwable) {}
            blurListenerRegistered = false
        }
        super.onDestroy()
    }

    private fun querySystemBlur(): Boolean = try {
        wm.isCrossWindowBlurEnabled
    } catch (_: Throwable) {
        false
    }

    private fun buildPalette(theme: Int): Palette = when (theme) {
        PrefsConfig.APP_THEME_GRAPHITE -> Palette(
            bg = Color.rgb(18, 19, 22),
            card = Color.rgb(28, 30, 35),
            divider = Color.rgb(44, 46, 54),
            textPrimary = Color.rgb(242, 243, 247),
            textSecondary = Color.rgb(154, 158, 170),
            accent = Color.rgb(10, 132, 255),
            ok = Color.rgb(48, 209, 88),
            warn = Color.rgb(255, 159, 10),
            switchTrackOff = Color.rgb(58, 60, 68),
            isDark = true
        )
        PrefsConfig.APP_THEME_LIGHT -> Palette(
            bg = Color.rgb(242, 242, 247),
            card = Color.rgb(255, 255, 255),
            divider = Color.rgb(225, 226, 232),
            textPrimary = Color.rgb(20, 20, 24),
            textSecondary = Color.rgb(102, 104, 114),
            accent = Color.rgb(0, 122, 255),
            ok = Color.rgb(36, 178, 72),
            warn = Color.rgb(214, 120, 0),
            switchTrackOff = Color.rgb(204, 206, 214),
            isDark = false
        )
        else -> Palette(
            bg = Color.rgb(0, 0, 0),
            card = Color.rgb(20, 20, 22),
            divider = Color.rgb(38, 38, 42),
            textPrimary = Color.rgb(245, 245, 247),
            textSecondary = Color.rgb(142, 142, 147),
            accent = Color.rgb(10, 132, 255),
            ok = Color.rgb(48, 209, 88),
            warn = Color.rgb(255, 159, 10),
            switchTrackOff = Color.rgb(52, 52, 58),
            isDark = true
        )
    }

    private fun applySystemBarsAppearance() {
        window.decorView.setBackgroundColor(pal.bg)
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (pal.isDark) 0 else mask, mask)
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(pal.bg)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        contentRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, dp(14), pad, dp(32))
        }

        // Edge-to-edge guvenli ic bosluk (Android 15/16/17 status/nav bar cakismaz)
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        // Baslik
        contentRoot.addView(TextView(this).apply {
            text = "iOS Volume"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(pal.textPrimary)
            setPadding(dp(2), dp(6), dp(2), dp(2))
        })
        contentRoot.addView(TextView(this).apply {
            text = "Donanım tuşu ses çubuğu ve fizik ayarları"
            textSize = 13f
            setTextColor(pal.textSecondary)
            setPadding(dp(2), 0, dp(2), dp(14))
        })

        // DURUM & HIZLI KONTROLLER
        val statusCard = newCard()
        accessStatusText = statusRowTitle()
        accessActionBtn = smallActionButton("Ayarlara Git") {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "Ayarlar acilamadi", Toast.LENGTH_SHORT).show()
            }
        }
        statusCard.addView(buildStatusRow("Erişilebilirlik Servisi", accessStatusText, accessActionBtn))
        statusCard.addView(divider())

        blurStatusText = statusRowTitle()
        blurActionBtn = smallActionButton("Geliştirici") {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
            } catch (_: Throwable) {
                Toast.makeText(this, "Gelistirici secenekleri acilamadi", Toast.LENGTH_SHORT).show()
            }
        }
        statusCard.addView(buildStatusRow("Sistem Pencere Blur", blurStatusText, blurActionBtn))
        statusCard.addView(divider())

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val previewBtn = pillButton("Önizle", filled = true) {
            if (!VolumeAccessibilityService.isRunning) {
                Toast.makeText(this, "Önce Erişilebilirlik servisini aç", Toast.LENGTH_SHORT).show()
            } else {
                VolumeAccessibilityService.activeInstance?.triggerPreview()
            }
        }
        calibrationBtn = pillButton("Hizalama Modu", filled = false) {
            if (!VolumeAccessibilityService.isRunning) {
                Toast.makeText(this, "Önce Erişilebilirlik servisini aç", Toast.LENGTH_SHORT).show()
            } else {
                calibrationActive = !calibrationActive
                VolumeAccessibilityService.activeInstance?.setCalibrationMode(calibrationActive)
                updateStatusAndLocks()
            }
        }
        btnRow.addView(previewBtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(8) })
        btnRow.addView(calibrationBtn, LinearLayout.LayoutParams(0, dp(40), 1f))
        statusCard.addView(btnRow)
        contentRoot.addView(statusCard)

        // GENEL
        sectionHeader("Genel")
        val genCard = newCard()
        genCard.addView(toggleRow("Ses Barı Etkin", "Kapatılırsa stok Samsung barı çalışır", cfg.enabled) { v ->
            updateCfg(cfg.copy(enabled = v))
        })
        genCard.addView(divider())
        genCard.addView(selectorRow(
            "Uygulama Bazlı Devre Dışı",
            if (cfg.disabledPackages.isEmpty()) "Hiçbiri seçili değil" else "${cfg.disabledPackages.size} uygulama hariç tutuldu"
        ) { tv ->
            openDisabledAppsDialog(tv)
        })
        genCard.addView(divider())
        genCard.addView(selectorRow(
            "Uygulama Teması",
            themeLabel(cfg.appTheme)
        ) { _ ->
            showChoiceDialog(
                "Uygulama Teması",
                arrayOf("AMOLED Siyah", "Koyu Grafit", "Açık"),
                cfg.appTheme
            ) { idx ->
                if (idx != cfg.appTheme) {
                    updateCfg(cfg.copy(appTheme = idx))
                    recreate()
                }
            }
        })
        contentRoot.addView(genCard)

        // 1. KONUM & BOYUT
        sectionHeader("Konum ve Boyut")
        val posCard = newCard()
        posCard.addView(selectorRow("Kenar Tarafı", if (cfg.side == 0) "Sağ" else "Sol") { tv ->
            showChoiceDialog("Kenar Tarafı", arrayOf("Sağ", "Sol"), cfg.side) { idx ->
                updateCfg(cfg.copy(side = idx))
                tv.text = if (idx == 0) "Sağ" else "Sol"
            }
        })
        posCard.addView(divider())
        posCard.addView(sliderRow("Dikey Konum", cfg.barTopPercent, 10, 75, 1, "%") { v ->
            updateCfg(cfg.copy(barTopPercent = v))
        })
        posCard.addView(divider())
        posCard.addView(sliderRow("Kenar Boşluğu", cfg.edgeMarginDp, 0, 24, 1, " dp") { v ->
            updateCfg(cfg.copy(edgeMarginDp = v))
        })
        posCard.addView(divider())
        posCard.addView(sliderRow("Bar Yüksekliği", cfg.barHeightDp, 110, 240, 2, " dp") { v ->
            updateCfg(cfg.copy(barHeightDp = v))
        })
        posCard.addView(divider())
        posCard.addView(sliderRow("Açık Bar Genişliği", cfg.expandedWidthDp, 38, 68, 1, " dp") { v ->
            updateCfg(cfg.copy(expandedWidthDp = v))
        })
        posCard.addView(divider())
        posCard.addView(sliderRow("Köşe Yuvarlaklığı", cfg.cornerRadiusDp, 10, 34, 1, " dp") { v ->
            updateCfg(cfg.copy(cornerRadiusDp = v))
        })
        posCard.addView(divider())
        posCard.addView(toggleRow("İnce Şerit Aşaması", "Kapanmadan önce ince çizgiye daralır", cfg.useCollapsedPill) { v ->
            updateCfg(cfg.copy(useCollapsedPill = v))
            updateStatusAndLocks()
        })
        posCard.addView(divider())
        val colWRow = sliderRow("İnce Şerit Genişliği", cfg.collapsedWidthDp, 4, 14, 1, " dp") { v ->
            updateCfg(cfg.copy(collapsedWidthDp = v))
        }
        collapsedChildren.add(colWRow)
        posCard.addView(colWRow)
        posCard.addView(divider())
        val colDelayRow = sliderRow("İnce Şeride Geçiş", cfg.collapseDelayMs, 600, 2500, 50, " ms") { v ->
            val nextDismiss = max(cfg.dismissDelayMs, v + 450)
            updateCfg(cfg.copy(collapseDelayMs = v, dismissDelayMs = nextDismiss))
            syncDismissSlider(nextDismiss)
        }
        collapsedChildren.add(colDelayRow)
        posCard.addView(colDelayRow)
        posCard.addView(divider())
        val disRow = sliderRow("Tamamen Kapanma", cfg.dismissDelayMs, 1200, 5000, 50, " ms", captureRefs = { sb, valTv ->
            dismissSliderRef = sb
            dismissLabelRef = valTv
        }) { v ->
            val minSafe = if (cfg.useCollapsedPill) cfg.collapseDelayMs + 450 else 1200
            val clamped = max(v, minSafe)
            updateCfg(cfg.copy(dismissDelayMs = clamped))
            if (clamped != v) syncDismissSlider(clamped)
        }
        posCard.addView(disRow)
        posCard.addView(divider())
        posCard.addView(selectorRow("Yatay Ekran Davranışı", if (cfg.landscapeMode == 0) "Aynı Kenarda Göster" else "Yatayda Gizle") { tv ->
            showChoiceDialog(
                "Yatay Ekran Davranışı",
                arrayOf("Aynı Kenarda Göster", "Yatayda Gizle"),
                cfg.landscapeMode
            ) { idx ->
                updateCfg(cfg.copy(landscapeMode = idx))
                tv.text = if (idx == 0) "Aynı Kenarda Göster" else "Yatayda Gizle"
            }
        })
        contentRoot.addView(posCard)

        // 2. ANIMASYON & FIZIK
        sectionHeader("Animasyon ve Fizik")
        val animCard = newCard()
        animCard.addView(selectorRow("Yay Profili", profileLabel(cfg.animProfile)) { tv ->
            showChoiceDialog(
                "Yay Profili",
                arrayOf("iOS Dengeli", "Hızlı / Keskin", "Yumuşak / Ağır"),
                cfg.animProfile
            ) { idx ->
                updateCfg(cfg.copy(animProfile = idx))
                tv.text = profileLabel(idx)
            }
        })
        animCard.addView(divider())
        animCard.addView(toggleRow("Lastik Esneme", "0% ve 100% sınırlarında dikey uzama", cfg.stretchEnabled) { v ->
            updateCfg(cfg.copy(stretchEnabled = v))
            updateStatusAndLocks()
        })
        animCard.addView(divider())
        val stretchRow = sliderRow("Esneme Şiddeti", cfg.stretchStrengthPct, 20, 100, 5, "%") { v ->
            updateCfg(cfg.copy(stretchStrengthPct = v))
        }
        stretchChildren.add(stretchRow)
        animCard.addView(stretchRow)
        animCard.addView(divider())
        animCard.addView(toggleRow("Dokunarak Kaydırma", "Bar açıkken parmakla sesi ayarla", cfg.touchDragEnabled) { v ->
            updateCfg(cfg.copy(touchDragEnabled = v))
        })
        contentRoot.addView(animCard)

        // 3. GORUNUM & CAM (BLUR)
        sectionHeader("Görünüm ve Cam")
        val visCard = newCard()
        visCard.addView(selectorRow("Bar Teması", barThemeLabel(cfg.barThemeMode)) { tv ->
            showChoiceDialog("Bar Teması", arrayOf("Otomatik", "Koyu Cam", "Açık Cam"), cfg.barThemeMode) { idx ->
                updateCfg(cfg.copy(barThemeMode = idx))
                tv.text = barThemeLabel(idx)
            }
        })
        visCard.addView(divider())
        visCard.addView(selectorRow("Doluluk Rengi", accentLabel(cfg.accentPreset)) { tv ->
            showChoiceDialog("Doluluk Rengi", arrayOf("Otomatik (Beyaz/Siyah)", "iOS Mavi", "Zümrüt", "Turuncu", "Mor"), cfg.accentPreset) { idx ->
                updateCfg(cfg.copy(accentPreset = idx))
                tv.text = accentLabel(idx)
            }
        })
        visCard.addView(divider())
        visCard.addView(selectorRow("İçerik Gösterimi", displayLabel(cfg.displayMode)) { tv ->
            showChoiceDialog("İçerik Gösterimi", arrayOf("Sadece İkon", "İkon + Yüzde", "Sadece Çubuk"), cfg.displayMode) { idx ->
                updateCfg(cfg.copy(displayMode = idx))
                tv.text = displayLabel(idx)
            }
        })
        visCard.addView(divider())
        visCard.addView(sliderRow("Mat Arka Plan Opaklığı", cfg.matteOpacityPct, 35, 95, 1, "%") { v ->
            updateCfg(cfg.copy(matteOpacityPct = v))
        })
        visCard.addView(divider())
        visCard.addView(toggleRow("Pencere Bulanıklaştırma (Blur)", "Gerçek sistem blur-behind katmanı", cfg.blurEnabled) { v ->
            updateCfg(cfg.copy(blurEnabled = v))
            updateStatusAndLocks()
        })
        blurHintText = TextView(this).apply {
            textSize = 11.5f
            setPadding(dp(14), 0, dp(14), dp(8))
            setTextColor(pal.warn)
            visibility = View.GONE
        }
        visCard.addView(blurHintText)
        visCard.addView(divider())
        val blurRadRow = sliderRow("Bulanıklaştırma Şiddeti", cfg.blurRadiusDp, 4, 44, 2, " dp") { v ->
            updateCfg(cfg.copy(blurRadiusDp = v))
        }
        blurChildren.add(blurRadRow)
        visCard.addView(blurRadRow)
        visCard.addView(divider())
        val blurAlphaRow = sliderRow("Cam Buzlanma Yoğunluğu", cfg.blurTintAlphaPct, 20, 90, 2, "%") { v ->
            updateCfg(cfg.copy(blurTintAlphaPct = v))
        }
        blurChildren.add(blurAlphaRow)
        visCard.addView(blurAlphaRow)
        visCard.addView(divider())
        val blurHighlightRow = toggleRow("Kenar Yansıması", "İnce dış çerçeve ve üst ışık geçişi", cfg.blurEdgeHighlight) { v ->
            updateCfg(cfg.copy(blurEdgeHighlight = v))
        }
        blurChildren.add(blurHighlightRow)
        visCard.addView(blurHighlightRow)
        contentRoot.addView(visCard)

        // 4. CERCEVE DAMLA EFEKTI
        sectionHeader("Çerçeve Damla Efekti")
        val dropCard = newCard()
        dropCard.addView(toggleRow("Damla Efekti", "Yalnızca ses tuşu basılıyken görünür", cfg.dropsEnabled) { v ->
            updateCfg(cfg.copy(dropsEnabled = v))
            updateStatusAndLocks()
        })
        dropCard.addView(divider())
        val dExtRow = sliderRow("Damla Uzaması", cfg.dropExtensionDp, 4, 24, 1, " dp") { v ->
            updateCfg(cfg.copy(dropExtensionDp = v))
        }
        dropChildren.add(dExtRow)
        dropCard.addView(dExtRow)
        dropCard.addView(divider())
        val dThickRow = sliderRow("Damla Kalınlığı", cfg.dropThicknessDp, 28, 80, 2, " dp") { v ->
            updateCfg(cfg.copy(dropThicknessDp = v))
        }
        dropChildren.add(dThickRow)
        dropCard.addView(dThickRow)
        dropCard.addView(divider())
        val dUpRow = sliderRow("Ses Açma Damlası (Y)", cfg.dropUpYPercent, 10, 75, 1, "%") { v ->
            updateCfg(cfg.copy(dropUpYPercent = v))
        }
        dropChildren.add(dUpRow)
        dropCard.addView(dUpRow)
        dropCard.addView(divider())
        val dDownRow = sliderRow("Ses Kısma Damlası (Y)", cfg.dropDownYPercent, 10, 82, 1, "%") { v ->
            updateCfg(cfg.copy(dropDownYPercent = v))
        }
        dropChildren.add(dDownRow)
        dropCard.addView(dDownRow)
        contentRoot.addView(dropCard)

        // 5. AYAR KOPRUSU DAIRESI
        sectionHeader("Ayar Köprüsü Dairesi")
        val cirCard = newCard()
        cirCard.addView(toggleRow("Köprü Dairesi", "Barın altındaki hızlı aksiyon butonu", cfg.circleEnabled) { v ->
            updateCfg(cfg.copy(circleEnabled = v))
            updateStatusAndLocks()
        })
        cirCard.addView(divider())
        val cActRow = selectorRow("Tıklama İşlevi", circleActionLabel(cfg.circleAction)) { tv ->
            showChoiceDialog(
                "Tıklama İşlevi",
                arrayOf("Sistem Ses Paneli", "SoundAssistant", "Sessize Al / Aç", "Ses Ayarları"),
                cfg.circleAction
            ) { idx ->
                updateCfg(cfg.copy(circleAction = idx))
                tv.text = circleActionLabel(idx)
            }
        }
        circleChildren.add(cActRow)
        cirCard.addView(cActRow)
        cirCard.addView(divider())
        val cSizeRow = sliderRow("Daire Boyutu", cfg.circleSizeDp, 28, 48, 1, " dp") { v ->
            updateCfg(cfg.copy(circleSizeDp = v))
        }
        circleChildren.add(cSizeRow)
        cirCard.addView(cSizeRow)
        cirCard.addView(divider())
        val cGapRow = sliderRow("Bar ile Mesafe", cfg.circleGapDp, 6, 22, 1, " dp") { v ->
            updateCfg(cfg.copy(circleGapDp = v))
        }
        circleChildren.add(cGapRow)
        cirCard.addView(cGapRow)
        cirCard.addView(divider())
        val cDelRow = sliderRow("Görünme Gecikmesi", cfg.circleDelayMs, 0, 500, 10, " ms") { v ->
            updateCfg(cfg.copy(circleDelayMs = v))
        }
        circleChildren.add(cDelRow)
        cirCard.addView(cDelRow)
        contentRoot.addView(cirCard)

        // 6. SES KANALI & TITRESIM
        sectionHeader("Ses Kanalı ve Titreşim")
        val audioCard = newCard()
        audioCard.addView(selectorRow("Varsayılan Ses Kanalı", streamLabel(cfg.streamMode)) { tv ->
            showChoiceDialog(
                "Varsayılan Ses Kanalı",
                arrayOf("Otomatik (Medya/Arama)", "Her Zaman Medya", "Her Zaman Zil"),
                cfg.streamMode
            ) { idx ->
                updateCfg(cfg.copy(streamMode = idx))
                tv.text = streamLabel(idx)
            }
        })
        audioCard.addView(divider())
        audioCard.addView(toggleRow("Titreşim Geri Bildirimi", "Tuş ve sınır dokunsal tepkisi", cfg.hapticsEnabled) { v ->
            updateCfg(cfg.copy(hapticsEnabled = v))
            updateStatusAndLocks()
        })
        audioCard.addView(divider())
        val hModeRow = selectorRow("Titreşim Modu", hapticsLabel(cfg.hapticsMode)) { tv ->
            showChoiceDialog(
                "Titreşim Modu",
                arrayOf("Sadece Alt/Üst Sınır", "İlk Basış + Sınır", "Her Adım + Sınır"),
                cfg.hapticsMode
            ) { idx ->
                updateCfg(cfg.copy(hapticsMode = idx))
                tv.text = hapticsLabel(idx)
            }
        }
        hapticChildren.add(hModeRow)
        audioCard.addView(hModeRow)
        audioCard.addView(divider())
        val hPctRow = sliderRow("Titreşim Şiddeti", cfg.hapticsIntensityPct, 20, 100, 5, "%") { v ->
            updateCfg(cfg.copy(hapticsIntensityPct = v))
        }
        hapticChildren.add(hPctRow)
        audioCard.addView(hPctRow)
        contentRoot.addView(audioCard)

        // 7. SISTEM & SIFIRLAMA
        sectionHeader("Sistem")
        val sysCard = newCard()
        sysCard.addView(selectorRow("Pil Kısıtlamasını Kaldır", batteryOptStatus()) { tv ->
            try {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(i)
            } catch (_: Throwable) {
                Toast.makeText(this, "Pil ayari acilamadi", Toast.LENGTH_SHORT).show()
            }
            tv.text = batteryOptStatus()
        })
        sysCard.addView(divider())
        sysCard.addView(selectorRow("Varsayılanlara Dön", "Tüm ayarları sıfırla") { _ ->
            AlertDialog.Builder(this, dialogTheme())
                .setTitle("Varsayılanlara Dön")
                .setMessage("Uygulama teması korunarak diğer tüm ayarlar sıfırlanacak. Devam edilsin mi?")
                .setPositiveButton("Sıfırla") { _, _ ->
                    cfg = store.reset(keepAppTheme = cfg.appTheme)
                    VolumeAccessibilityService.activeInstance?.reloadConfig()
                    recreate()
                }
                .setNegativeButton("Vazgeç", null)
                .show()
        })
        contentRoot.addView(sysCard)

        scroll.addView(contentRoot)
        setContentView(scroll)
    }

    private fun updateCfg(newCfg: PrefsConfig) {
        cfg = newCfg
        store.save(cfg)
        VolumeAccessibilityService.activeInstance?.reloadConfig()
    }

    private fun syncDismissSlider(msValue: Int) {
        val sb = dismissSliderRef ?: return
        suppressListeners = true
        sb.progress = ((msValue - 1200) / 50).coerceIn(0, sb.max)
        dismissLabelRef?.text = "$msValue ms"
        suppressListeners = false
    }

    private fun updateStatusAndLocks() {
        val accOk = isAccessibilityEnabled()
        accessStatusText.text = if (accOk && VolumeAccessibilityService.isRunning) {
            "Açık"
        } else if (accOk) {
            "Açık (Yeniden başlatma bekleniyor)"
        } else {
            "Kapalı"
        }
        accessStatusText.setTextColor(if (accOk) pal.ok else pal.warn)
        accessActionBtn.visibility = if (accOk) View.GONE else View.VISIBLE

        blurStatusText.text = if (systemBlurAvailable) "Açık" else "Kapalı (Mat cam aktif)"
        blurStatusText.setTextColor(if (systemBlurAvailable) pal.ok else pal.warn)
        blurActionBtn.visibility = if (systemBlurAvailable) View.GONE else View.VISIBLE

        calibrationBtn.text = if (calibrationActive) "Hizalamayı Bitir" else "Hizalama Modu"

        // Bagimli kilit mekanizmasi: ust ayar kapaliysa alt ayarlar gri ve etkisiz
        setGroupEnabled(collapsedChildren, cfg.useCollapsedPill)
        setGroupEnabled(stretchChildren, cfg.stretchEnabled)
        setGroupEnabled(dropChildren, cfg.dropsEnabled)
        setGroupEnabled(circleChildren, cfg.circleEnabled)
        setGroupEnabled(hapticChildren, cfg.hapticsEnabled)

        val blurUsable = cfg.blurEnabled && systemBlurAvailable
        setGroupEnabled(blurChildren, blurUsable)
        blurHintText?.let { tv ->
            if (cfg.blurEnabled && !systemBlurAvailable) {
                tv.text = "Geliştirici Seçenekleri'nde 'Pencere bulanıklaştırmaya izin ver' kapalı olduğu için blur ayarları kilitlendi."
                tv.visibility = View.VISIBLE
            } else if (!cfg.blurEnabled) {
                tv.visibility = View.GONE
            } else {
                tv.text = "Not: Sistem blur-behind dikdörtgen pencere tabanlıdır; daha keskin kenar için mat camı veya düşük şiddeti kullan."
                tv.setTextColor(pal.textSecondary)
                tv.visibility = View.VISIBLE
            }
        }
    }

    private fun setGroupEnabled(views: List<View>, enabled: Boolean) {
        for (v in views) {
            v.alpha = if (enabled) 1f else 0.34f
            applyEnabledRecursive(v, enabled)
        }
    }

    private fun applyEnabledRecursive(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        if (v is SeekBar || v is Switch || v.tag == "interactive_row") {
            v.isClickable = enabled
            v.isFocusable = enabled
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                applyEnabledRecursive(v.getChildAt(i), enabled)
            }
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val target = ComponentName(this, VolumeAccessibilityService::class.java)
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val comp = ComponentName.unflattenFromString(splitter.next())
            if (comp != null && comp == target) return true
        }
        return false
    }

    private fun batteryOptStatus(): String {
        val pm = getSystemService(PowerManager::class.java)
        return if (pm.isIgnoringBatteryOptimizations(packageName)) {
            "Kısıtlamasız (Arka planda stabil)"
        } else {
            "Optimize ediliyor — kapatmak için dokun"
        }
    }

    private fun openDisabledAppsDialog(summaryView: TextView) {
        Toast.makeText(this, "Uygulamalar yükleniyor...", Toast.LENGTH_SHORT).show()
        Thread {
            val pm = packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            val apps = resolved
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                    if (pkg == packageName) return@mapNotNull null
                    val label = ri.loadLabel(pm).toString()
                    Pair(label, pkg)
                }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val labels = Array<CharSequence>(apps.size) { apps[it].first }
                val checked = BooleanArray(apps.size) { cfg.disabledPackages.contains(apps[it].second) }
                val working = HashSet(cfg.disabledPackages)

                AlertDialog.Builder(this, dialogTheme())
                    .setTitle("Devre Dışı Uygulamalar")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        val pkg = apps[which].second
                        if (isChecked) working.add(pkg) else working.remove(pkg)
                    }
                    .setPositiveButton("Kaydet") { _, _ ->
                        updateCfg(cfg.copy(disabledPackages = HashSet(working)))
                        summaryView.text = if (working.isEmpty()) "Hiçbiri seçili değil" else "${working.size} uygulama hariç tutuldu"
                    }
                    .setNegativeButton("Vazgeç", null)
                    .show()
            }
        }.start()
    }

    private fun showChoiceDialog(
        title: String,
        options: Array<CharSequence>,
        selected: Int,
        onSelected: (Int) -> Unit
    ) {
        AlertDialog.Builder(this, dialogTheme())
            .setTitle(title)
            .setSingleChoiceItems(options, selected) { dialog, which ->
                onSelected(which)
                dialog.dismiss()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun dialogTheme(): Int = if (pal.isDark) {
        android.R.style.Theme_DeviceDefault_Dialog_Alert
    } else {
        android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
    }

    // --- UI Fabrika Metodlari (sifir XML, sifir efekt, maksimum hiz) ---

    private fun sectionHeader(title: String) {
        contentRoot.addView(TextView(this).apply {
            text = title.uppercase()
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(pal.textSecondary)
            letterSpacing = 0.06f
            setPadding(dp(6), dp(18), dp(6), dp(6))
        })
    }

    private fun newCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(pal.card)
            cornerRadius = UiMath.dp(this@MainActivity, 14f)
            setStroke(1, pal.divider)
        }
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(pal.divider)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1
        ).apply {
            leftMargin = dp(14)
        }
    }

    private fun statusRowTitle(): TextView = TextView(this).apply {
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun buildStatusRow(label: String, statusTv: TextView, actionBtn: TextView): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 14.5f
                setTextColor(pal.textPrimary)
            })
            addView(statusTv)
        }
        row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(actionBtn)
        return row
    }

    private fun smallActionButton(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 12.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(pal.accent)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            cornerRadius = UiMath.dp(this@MainActivity, 8f)
            setStroke(1, pal.accent)
        }
        setOnClickListener { onClick() }
    }

    private fun pillButton(text: String, filled: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 13.5f
        gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (filled) Color.WHITE else pal.textPrimary)
        background = GradientDrawable().apply {
            cornerRadius = UiMath.dp(this@MainActivity, 10f)
            if (filled) setColor(pal.accent) else {
                setColor(Color.TRANSPARENT)
                setStroke(1, pal.divider)
            }
        }
        setOnClickListener { onClick() }
    }

    private fun toggleRow(
        title: String,
        subtitle: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            tag = "interactive_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = false
            isFocusable = false
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 14.5f
                setTextColor(pal.textPrimary)
                isClickable = false
            })
            addView(TextView(this@MainActivity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(pal.textSecondary)
                isClickable = false
            })
        }
        val sw = Switch(this).apply {
            isChecked = initial
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf(-android.R.attr.state_checked)),
                intArrayOf(pal.accent, pal.switchTrackOff)
            )
            setOnCheckedChangeListener { _, checked ->
                if (!suppressListeners && isEnabled) onChange(checked)
            }
        }
        row.setOnClickListener {
            if (row.isEnabled && sw.isEnabled) {
                sw.isChecked = !sw.isChecked
            }
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(10)
        })
        row.addView(sw)
        return row
    }

    private fun selectorRow(
        title: String,
        initialValue: String,
        onClick: (TextView) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            tag = "interactive_row"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(14), dp(13), dp(14), dp(13))
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = false
            isFocusable = false
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 14.5f
                setTextColor(pal.textPrimary)
                isClickable = false
            })
        }
        val valueTv = TextView(this).apply {
            text = initialValue
            textSize = 13f
            setTextColor(pal.textSecondary)
            isClickable = false
            setPadding(dp(8), 0, dp(4), 0)
        }
        val chevron = TextView(this).apply {
            text = ">"
            textSize = 14f
            setTextColor(pal.textSecondary)
            isClickable = false
        }
        row.setOnClickListener {
            if (row.isEnabled) onClick(valueTv)
        }
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valueTv)
        row.addView(chevron)
        return row
    }

    private fun sliderRow(
        title: String,
        initial: Int,
        minVal: Int,
        maxVal: Int,
        step: Int,
        unit: String,
        captureRefs: ((SeekBar, TextView) -> Unit)? = null,
        onChange: (Int) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(pal.textPrimary)
        }
        val valueTv = TextView(this).apply {
            text = "$initial$unit"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(pal.accent)
        }
        header.addView(titleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(valueTv)

        val steps = ((maxVal - minVal) / step).coerceAtLeast(1)
        val sb = SeekBar(this).apply {
            max = steps
            progress = ((initial - minVal) / step).coerceIn(0, steps)
            progressTintList = ColorStateList.valueOf(pal.accent)
            thumbTintList = ColorStateList.valueOf(pal.accent)
            progressBackgroundTintList = ColorStateList.valueOf(pal.switchTrackOff)
            setPadding(dp(4), dp(8), dp(4), dp(2))

            // ScrollView icinde surukleme cakismasini engeller
            setOnTouchListener { v, event ->
                if (!v.isEnabled) return@setOnTouchListener true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }

            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || suppressListeners || !isEnabled) return
                    val v = minVal + progress * step
                    valueTv.text = "$v$unit"
                    onChange(v)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        captureRefs?.invoke(sb, valueTv)
        row.addView(header)
        row.addView(sb)
        return row
    }

    private fun dp(v: Int): Int = UiMath.dp(this, v.toFloat()).roundToInt()

    private fun themeLabel(i: Int) = when (i) {
        PrefsConfig.APP_THEME_GRAPHITE -> "Koyu Grafit"
        PrefsConfig.APP_THEME_LIGHT -> "Açık"
        else -> "AMOLED Siyah"
    }

    private fun profileLabel(i: Int) = when (i) {
        PrefsConfig.PROFILE_SNAPPY -> "Hızlı / Keskin"
        PrefsConfig.PROFILE_SOFT -> "Yumuşak / Ağır"
        else -> "iOS Dengeli"
    }

    private fun barThemeLabel(i: Int) = when (i) {
        PrefsConfig.BAR_THEME_DARK -> "Koyu Cam"
        PrefsConfig.BAR_THEME_LIGHT -> "Açık Cam"
        else -> "Otomatik"
    }

    private fun accentLabel(i: Int) = when (i) {
        PrefsConfig.ACCENT_BLUE -> "iOS Mavi"
        PrefsConfig.ACCENT_EMERALD -> "Zümrüt"
        PrefsConfig.ACCENT_ORANGE -> "Turuncu"
        PrefsConfig.ACCENT_PURPLE -> "Mor"
        else -> "Otomatik (Beyaz/Siyah)"
    }

    private fun displayLabel(i: Int) = when (i) {
        PrefsConfig.DISPLAY_ICON_PERCENT -> "İkon + Yüzde"
        PrefsConfig.DISPLAY_BAR_ONLY -> "Sadece Çubuk"
        else -> "Sadece İkon"
    }

    private fun circleActionLabel(i: Int) = when (i) {
        PrefsConfig.CIRCLE_ACTION_SOUND_ASSISTANT -> "SoundAssistant"
        PrefsConfig.CIRCLE_ACTION_TOGGLE_MUTE -> "Sessize Al / Aç"
        PrefsConfig.CIRCLE_ACTION_SOUND_SETTINGS -> "Ses Ayarları"
        else -> "Sistem Ses Paneli"
    }

    private fun streamLabel(i: Int) = when (i) {
        PrefsConfig.STREAM_MEDIA -> "Her Zaman Medya"
        PrefsConfig.STREAM_RING -> "Her Zaman Zil"
        else -> "Otomatik (Medya/Arama)"
    }

    private fun hapticsLabel(i: Int) = when (i) {
        PrefsConfig.HAPTICS_LIMIT_ONLY -> "Sadece Alt/Üst Sınır"
        PrefsConfig.HAPTICS_ALL_STEPS -> "Her Adım + Sınır"
        else -> "İlk Basış + Sınır"
    }
}
