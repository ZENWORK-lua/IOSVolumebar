package com.iosvolume.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.InputType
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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.Random
import java.util.function.Consumer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// =========================================================================
// 1. AYAR VERI MODELI, JSON YEDEK & KALICI DEPOLAMA (v2.0.0)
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

    // Yay fizigi & Acilis animasyonu
    val animProfile: Int = PROFILE_IOS,
    val customStiffness: Int = 280,
    val customDampingPct: Int = 82,
    val customOpenSpeedPct: Int = 100,
    val customBounceAmtPct: Int = 55,
    val openAnimStyle: Int = OPEN_BOUNCE,
    val openAnchor: Int = ANCHOR_CENTER,
    val stepMotionEnabled: Boolean = true,
    val stepMotionPct: Int = 55,
    val stretchEnabled: Boolean = true,
    val stretchStrengthPct: Int = 70,
    val touchDragEnabled: Boolean = true,

    // Ozel tasarim, renk & ikon gecisi
    val barThemeMode: Int = BAR_THEME_AUTO,
    val accentPreset: Int = ACCENT_WHITE,
    val useCustomColors: Boolean = false,
    val customFillColor: Int = 0xFF0A84FF.toInt(),
    val customBgColor: Int = 0xFF1C1C1F.toInt(),
    val fillOpacityPct: Int = 96,
    val displayMode: Int = DISPLAY_ICON_ONLY,
    val iconTransitionMode: Int = TRANSITION_GRADIENT,
    val matteOpacityPct: Int = 82,
    val grainEnabled: Boolean = true,
    val grainStrengthPct: Int = 35,
    val liquidWaveEnabled: Boolean = true,
    val waveStrengthPct: Int = 55,
    val gradientFillEnabled: Boolean = true,

    // Sistem pencere blur (kilitli cihazlarda pasif kalir)
    val blurEnabled: Boolean = false,
    val blurRadiusDp: Int = 18,
    val blurTintAlphaPct: Int = 58,
    val blurEdgeHighlight: Boolean = true,

    // Cerceve damla efekti & opsiyonel kontur
    val dropsEnabled: Boolean = true,
    val dropExtensionDp: Int = 10,
    val dropThicknessDp: Int = 50,
    val dropUpYPercent: Int = 29,
    val dropDownYPercent: Int = 36,
    val dropContourEnabled: Boolean = false,
    val dropContourColor: Int = 0xFFFFFFFF.toInt(),
    val dropContourAlphaPct: Int = 22,

    // Kopru dairesi (varsayilan: 3'lu Android Zil Modu)
    val circleEnabled: Boolean = true,
    val circleAction: Int = CIRCLE_ACTION_RINGER_CYCLE,
    val circleSizeDp: Int = 36,
    val circleGapDp: Int = 10,
    val circleDelayMs: Int = 90,

    // Ses & titresim
    val streamMode: Int = STREAM_AUTO,
    val hapticsEnabled: Boolean = true,
    val hapticsMode: Int = HAPTICS_INITIAL_AND_LIMIT,
    val hapticsIntensityPct: Int = 65,

    val appTheme: Int = APP_THEME_GRAPHITE,
    val disabledPackages: Set<String> = emptySet()
) {
    val effectiveDismissDelayMs: Long
        get() = if (useCollapsedPill) {
            max(dismissDelayMs.toLong(), collapseDelayMs.toLong() + 450L)
        } else {
            dismissDelayMs.toLong().coerceAtLeast(900L)
        }

    companion object {
        const val APP_VERSION = "v2.0.0"

        const val SIDE_RIGHT = 0
        const val SIDE_LEFT = 1

        const val LANDSCAPE_SAME = 0
        const val LANDSCAPE_HIDE = 1

        const val PROFILE_IOS = 0
        const val PROFILE_SNAPPY = 1
        const val PROFILE_SOFT = 2
        const val PROFILE_BOUNCY = 3
        const val PROFILE_LIQUID = 4
        const val PROFILE_CUSTOM = 5

        const val OPEN_STANDARD = 0
        const val OPEN_BOUNCE = 1
        const val OPEN_ANGLED_IOS26 = 2
        const val OPEN_BEZEL_MORPH = 3
        const val OPEN_ELASTIC_ACCORDION = 4
        const val OPEN_FLUID_GLIDE = 5

        const val ANCHOR_TOP = 0
        const val ANCHOR_CENTER = 1
        const val ANCHOR_BOTTOM = 2

        const val BAR_THEME_AUTO = 0
        const val BAR_THEME_DARK = 1
        const val BAR_THEME_LIGHT = 2

        const val ACCENT_WHITE = 0
        const val ACCENT_BLUE = 1
        const val ACCENT_EMERALD = 2
        const val ACCENT_ORANGE = 3
        const val ACCENT_PURPLE = 4
        const val ACCENT_TITANIUM = 5
        const val ACCENT_OBSIDIAN = 6

        const val DISPLAY_ICON_ONLY = 0
        const val DISPLAY_ICON_PERCENT = 1
        const val DISPLAY_BAR_ONLY = 2

        const val TRANSITION_SHARP = 0
        const val TRANSITION_GRADIENT = 1

        const val CIRCLE_ACTION_SYSTEM_PANEL = 0
        const val CIRCLE_ACTION_SOUND_ASSISTANT = 1
        const val CIRCLE_ACTION_RINGER_CYCLE = 2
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

            animProfile = sp.getInt(K_ANIM_PROFILE, PrefsConfig.PROFILE_IOS).coerceIn(0, 5),
            customStiffness = sp.getInt(K_CUSTOM_STIFF, 280).coerceIn(120, 600),
            customDampingPct = sp.getInt(K_CUSTOM_DAMP, 82).coerceIn(35, 110),
            customOpenSpeedPct = sp.getInt(K_CUSTOM_SPEED, 100).coerceIn(50, 160),
            customBounceAmtPct = sp.getInt(K_CUSTOM_BOUNCE, 55).coerceIn(0, 100),
            openAnimStyle = sp.getInt(K_OPEN_STYLE, PrefsConfig.OPEN_BOUNCE).coerceIn(0, 5),
            openAnchor = sp.getInt(K_OPEN_ANCHOR, PrefsConfig.ANCHOR_CENTER).coerceIn(0, 2),
            stepMotionEnabled = sp.getBoolean(K_STEP_MOTION_ON, true),
            stepMotionPct = sp.getInt(K_STEP_MOTION_PCT, 55).coerceIn(15, 100),
            stretchEnabled = sp.getBoolean(K_STRETCH_ON, true),
            stretchStrengthPct = sp.getInt(K_STRETCH_PCT, 70).coerceIn(20, 100),
            touchDragEnabled = sp.getBoolean(K_TOUCH_DRAG, true),

            barThemeMode = sp.getInt(K_BAR_THEME, PrefsConfig.BAR_THEME_AUTO).coerceIn(0, 2),
            accentPreset = sp.getInt(K_ACCENT, PrefsConfig.ACCENT_WHITE).coerceIn(0, 6),
            useCustomColors = sp.getBoolean(K_USE_CUSTOM_COLORS, false),
            customFillColor = sp.getInt(K_CUSTOM_FILL_COLOR, 0xFF0A84FF.toInt()),
            customBgColor = sp.getInt(K_CUSTOM_BG_COLOR, 0xFF1C1C1F.toInt()),
            fillOpacityPct = sp.getInt(K_FILL_OPACITY, 96).coerceIn(35, 100),
            displayMode = sp.getInt(K_DISPLAY_MODE, PrefsConfig.DISPLAY_ICON_ONLY).coerceIn(0, 2),
            iconTransitionMode = sp.getInt(K_ICON_TRANS, PrefsConfig.TRANSITION_GRADIENT).coerceIn(0, 1),
            matteOpacityPct = sp.getInt(K_MATTE_OPACITY, 82).coerceIn(30, 98),
            grainEnabled = sp.getBoolean(K_GRAIN_ON, true),
            grainStrengthPct = sp.getInt(K_GRAIN_PCT, 35).coerceIn(10, 100),
            liquidWaveEnabled = sp.getBoolean(K_WAVE_ON, true),
            waveStrengthPct = sp.getInt(K_WAVE_PCT, 55).coerceIn(15, 100),
            gradientFillEnabled = sp.getBoolean(K_GRAD_FILL_ON, true),

            blurEnabled = sp.getBoolean(K_BLUR_ON, false),
            blurRadiusDp = sp.getInt(K_BLUR_RADIUS, 18).coerceIn(4, 44),
            blurTintAlphaPct = sp.getInt(K_BLUR_TINT_ALPHA, 58).coerceIn(20, 90),
            blurEdgeHighlight = sp.getBoolean(K_BLUR_HIGHLIGHT, true),

            dropsEnabled = sp.getBoolean(K_DROPS_ON, true),
            dropExtensionDp = sp.getInt(K_DROP_EXT, 10).coerceIn(4, 24),
            dropThicknessDp = sp.getInt(K_DROP_THICK, 50).coerceIn(28, 80),
            dropUpYPercent = sp.getInt(K_DROP_UP_Y, 29).coerceIn(10, 75),
            dropDownYPercent = sp.getInt(K_DROP_DOWN_Y, 36).coerceIn(10, 82),
            dropContourEnabled = sp.getBoolean(K_DROP_CONTOUR_ON, false),
            dropContourColor = sp.getInt(K_DROP_CONTOUR_COLOR, 0xFFFFFFFF.toInt()),
            dropContourAlphaPct = sp.getInt(K_DROP_CONTOUR_ALPHA, 22).coerceIn(5, 90),

            circleEnabled = sp.getBoolean(K_CIRCLE_ON, true),
            circleAction = sp.getInt(K_CIRCLE_ACTION, PrefsConfig.CIRCLE_ACTION_RINGER_CYCLE).coerceIn(0, 3),
            circleSizeDp = sp.getInt(K_CIRCLE_SIZE, 36).coerceIn(28, 48),
            circleGapDp = sp.getInt(K_CIRCLE_GAP, 10).coerceIn(6, 22),
            circleDelayMs = sp.getInt(K_CIRCLE_DELAY, 90).coerceIn(0, 500),

            streamMode = sp.getInt(K_STREAM_MODE, PrefsConfig.STREAM_AUTO).coerceIn(0, 2),
            hapticsEnabled = sp.getBoolean(K_HAPTICS_ON, true),
            hapticsMode = sp.getInt(K_HAPTICS_MODE, PrefsConfig.HAPTICS_INITIAL_AND_LIMIT).coerceIn(0, 2),
            hapticsIntensityPct = sp.getInt(K_HAPTICS_PCT, 65).coerceIn(20, 100),

            appTheme = sp.getInt(K_APP_THEME, PrefsConfig.APP_THEME_GRAPHITE).coerceIn(0, 2),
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
            .putInt(K_CUSTOM_STIFF, c.customStiffness)
            .putInt(K_CUSTOM_DAMP, c.customDampingPct)
            .putInt(K_CUSTOM_SPEED, c.customOpenSpeedPct)
            .putInt(K_CUSTOM_BOUNCE, c.customBounceAmtPct)
            .putInt(K_OPEN_STYLE, c.openAnimStyle)
            .putInt(K_OPEN_ANCHOR, c.openAnchor)
            .putBoolean(K_STEP_MOTION_ON, c.stepMotionEnabled)
            .putInt(K_STEP_MOTION_PCT, c.stepMotionPct)
            .putBoolean(K_STRETCH_ON, c.stretchEnabled)
            .putInt(K_STRETCH_PCT, c.stretchStrengthPct)
            .putBoolean(K_TOUCH_DRAG, c.touchDragEnabled)
            .putInt(K_BAR_THEME, c.barThemeMode)
            .putInt(K_ACCENT, c.accentPreset)
            .putBoolean(K_USE_CUSTOM_COLORS, c.useCustomColors)
            .putInt(K_CUSTOM_FILL_COLOR, c.customFillColor)
            .putInt(K_CUSTOM_BG_COLOR, c.customBgColor)
            .putInt(K_FILL_OPACITY, c.fillOpacityPct)
            .putInt(K_DISPLAY_MODE, c.displayMode)
            .putInt(K_ICON_TRANS, c.iconTransitionMode)
            .putInt(K_MATTE_OPACITY, c.matteOpacityPct)
            .putBoolean(K_GRAIN_ON, c.grainEnabled)
            .putInt(K_GRAIN_PCT, c.grainStrengthPct)
            .putBoolean(K_WAVE_ON, c.liquidWaveEnabled)
            .putInt(K_WAVE_PCT, c.waveStrengthPct)
            .putBoolean(K_GRAD_FILL_ON, c.gradientFillEnabled)
            .putBoolean(K_BLUR_ON, c.blurEnabled)
            .putInt(K_BLUR_RADIUS, c.blurRadiusDp)
            .putInt(K_BLUR_TINT_ALPHA, c.blurTintAlphaPct)
            .putBoolean(K_BLUR_HIGHLIGHT, c.blurEdgeHighlight)
            .putBoolean(K_DROPS_ON, c.dropsEnabled)
            .putInt(K_DROP_EXT, c.dropExtensionDp)
            .putInt(K_DROP_THICK, c.dropThicknessDp)
            .putInt(K_DROP_UP_Y, c.dropUpYPercent)
            .putInt(K_DROP_DOWN_Y, c.dropDownYPercent)
            .putBoolean(K_DROP_CONTOUR_ON, c.dropContourEnabled)
            .putInt(K_DROP_CONTOUR_COLOR, c.dropContourColor)
            .putInt(K_DROP_CONTOUR_ALPHA, c.dropContourAlphaPct)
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

    fun exportJson(c: PrefsConfig): String {
        val j = JSONObject()
        j.put("app", "iOS Volume")
        j.put("version", PrefsConfig.APP_VERSION)
        j.put(K_ENABLED, c.enabled)
        j.put(K_SIDE, c.side)
        j.put(K_BAR_TOP_PCT, c.barTopPercent)
        j.put(K_EDGE_MARGIN, c.edgeMarginDp)
        j.put(K_BAR_HEIGHT, c.barHeightDp)
        j.put(K_EXPANDED_W, c.expandedWidthDp)
        j.put(K_CORNER_R, c.cornerRadiusDp)
        j.put(K_USE_COLLAPSED, c.useCollapsedPill)
        j.put(K_COLLAPSED_W, c.collapsedWidthDp)
        j.put(K_COLLAPSE_MS, c.collapseDelayMs)
        j.put(K_DISMISS_MS, c.dismissDelayMs)
        j.put(K_LANDSCAPE, c.landscapeMode)
        j.put(K_ANIM_PROFILE, c.animProfile)
        j.put(K_CUSTOM_STIFF, c.customStiffness)
        j.put(K_CUSTOM_DAMP, c.customDampingPct)
        j.put(K_CUSTOM_SPEED, c.customOpenSpeedPct)
        j.put(K_CUSTOM_BOUNCE, c.customBounceAmtPct)
        j.put(K_OPEN_STYLE, c.openAnimStyle)
        j.put(K_OPEN_ANCHOR, c.openAnchor)
        j.put(K_STEP_MOTION_ON, c.stepMotionEnabled)
        j.put(K_STEP_MOTION_PCT, c.stepMotionPct)
        j.put(K_STRETCH_ON, c.stretchEnabled)
        j.put(K_STRETCH_PCT, c.stretchStrengthPct)
        j.put(K_TOUCH_DRAG, c.touchDragEnabled)
        j.put(K_BAR_THEME, c.barThemeMode)
        j.put(K_ACCENT, c.accentPreset)
        j.put(K_USE_CUSTOM_COLORS, c.useCustomColors)
        j.put(K_CUSTOM_FILL_COLOR, c.customFillColor)
        j.put(K_CUSTOM_BG_COLOR, c.customBgColor)
        j.put(K_FILL_OPACITY, c.fillOpacityPct)
        j.put(K_DISPLAY_MODE, c.displayMode)
        j.put(K_ICON_TRANS, c.iconTransitionMode)
        j.put(K_MATTE_OPACITY, c.matteOpacityPct)
        j.put(K_GRAIN_ON, c.grainEnabled)
        j.put(K_GRAIN_PCT, c.grainStrengthPct)
        j.put(K_WAVE_ON, c.liquidWaveEnabled)
        j.put(K_WAVE_PCT, c.waveStrengthPct)
        j.put(K_GRAD_FILL_ON, c.gradientFillEnabled)
        j.put(K_BLUR_ON, c.blurEnabled)
        j.put(K_BLUR_RADIUS, c.blurRadiusDp)
        j.put(K_BLUR_TINT_ALPHA, c.blurTintAlphaPct)
        j.put(K_BLUR_HIGHLIGHT, c.blurEdgeHighlight)
        j.put(K_DROPS_ON, c.dropsEnabled)
        j.put(K_DROP_EXT, c.dropExtensionDp)
        j.put(K_DROP_THICK, c.dropThicknessDp)
        j.put(K_DROP_UP_Y, c.dropUpYPercent)
        j.put(K_DROP_DOWN_Y, c.dropDownYPercent)
        j.put(K_DROP_CONTOUR_ON, c.dropContourEnabled)
        j.put(K_DROP_CONTOUR_COLOR, c.dropContourColor)
        j.put(K_DROP_CONTOUR_ALPHA, c.dropContourAlphaPct)
        j.put(K_CIRCLE_ON, c.circleEnabled)
        j.put(K_CIRCLE_ACTION, c.circleAction)
        j.put(K_CIRCLE_SIZE, c.circleSizeDp)
        j.put(K_CIRCLE_GAP, c.circleGapDp)
        j.put(K_CIRCLE_DELAY, c.circleDelayMs)
        j.put(K_STREAM_MODE, c.streamMode)
        j.put(K_HAPTICS_ON, c.hapticsEnabled)
        j.put(K_HAPTICS_MODE, c.hapticsMode)
        j.put(K_HAPTICS_PCT, c.hapticsIntensityPct)
        j.put(K_APP_THEME, c.appTheme)
        val pkgs = JSONArray()
        for (p in c.disabledPackages) pkgs.put(p)
        j.put(K_DISABLED_PKGS, pkgs)
        return j.toString(2)
    }

    // Eksik anahtarlarda mevcut degeri koruyarak surumler arasi akilli geri yukleme yapar
    fun importJson(raw: String, fallback: PrefsConfig): PrefsConfig? {
        return try {
            val j = JSONObject(raw.trim())
            val collapse = j.optInt(K_COLLAPSE_MS, fallback.collapseDelayMs).coerceIn(600, 2500)
            val dismiss = j.optInt(K_DISMISS_MS, fallback.dismissDelayMs).coerceIn(1200, 5000)
            val pkgs = if (j.has(K_DISABLED_PKGS)) {
                val arr = j.optJSONArray(K_DISABLED_PKGS)
                val out = HashSet<String>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isNotEmpty()) out.add(s)
                    }
                }
                out
            } else {
                HashSet(fallback.disabledPackages)
            }

            val restored = fallback.copy(
                enabled = j.optBoolean(K_ENABLED, fallback.enabled),
                side = j.optInt(K_SIDE, fallback.side).coerceIn(0, 1),
                barTopPercent = j.optInt(K_BAR_TOP_PCT, fallback.barTopPercent).coerceIn(10, 75),
                edgeMarginDp = j.optInt(K_EDGE_MARGIN, fallback.edgeMarginDp).coerceIn(0, 24),
                barHeightDp = j.optInt(K_BAR_HEIGHT, fallback.barHeightDp).coerceIn(110, 240),
                expandedWidthDp = j.optInt(K_EXPANDED_W, fallback.expandedWidthDp).coerceIn(38, 68),
                cornerRadiusDp = j.optInt(K_CORNER_R, fallback.cornerRadiusDp).coerceIn(10, 34),
                useCollapsedPill = j.optBoolean(K_USE_COLLAPSED, fallback.useCollapsedPill),
                collapsedWidthDp = j.optInt(K_COLLAPSED_W, fallback.collapsedWidthDp).coerceIn(4, 14),
                collapseDelayMs = collapse,
                dismissDelayMs = max(dismiss, collapse + 450),
                landscapeMode = j.optInt(K_LANDSCAPE, fallback.landscapeMode).coerceIn(0, 1),
                animProfile = j.optInt(K_ANIM_PROFILE, fallback.animProfile).coerceIn(0, 5),
                customStiffness = j.optInt(K_CUSTOM_STIFF, fallback.customStiffness).coerceIn(120, 600),
                customDampingPct = j.optInt(K_CUSTOM_DAMP, fallback.customDampingPct).coerceIn(35, 110),
                customOpenSpeedPct = j.optInt(K_CUSTOM_SPEED, fallback.customOpenSpeedPct).coerceIn(50, 160),
                customBounceAmtPct = j.optInt(K_CUSTOM_BOUNCE, fallback.customBounceAmtPct).coerceIn(0, 100),
                openAnimStyle = j.optInt(K_OPEN_STYLE, fallback.openAnimStyle).coerceIn(0, 5),
                openAnchor = j.optInt(K_OPEN_ANCHOR, fallback.openAnchor).coerceIn(0, 2),
                stepMotionEnabled = j.optBoolean(K_STEP_MOTION_ON, fallback.stepMotionEnabled),
                stepMotionPct = j.optInt(K_STEP_MOTION_PCT, fallback.stepMotionPct).coerceIn(15, 100),
                stretchEnabled = j.optBoolean(K_STRETCH_ON, fallback.stretchEnabled),
                stretchStrengthPct = j.optInt(K_STRETCH_PCT, fallback.stretchStrengthPct).coerceIn(20, 100),
                touchDragEnabled = j.optBoolean(K_TOUCH_DRAG, fallback.touchDragEnabled),
                barThemeMode = j.optInt(K_BAR_THEME, fallback.barThemeMode).coerceIn(0, 2),
                accentPreset = j.optInt(K_ACCENT, fallback.accentPreset).coerceIn(0, 6),
                useCustomColors = j.optBoolean(K_USE_CUSTOM_COLORS, fallback.useCustomColors),
                customFillColor = j.optInt(K_CUSTOM_FILL_COLOR, fallback.customFillColor),
                customBgColor = j.optInt(K_CUSTOM_BG_COLOR, fallback.customBgColor),
                fillOpacityPct = j.optInt(K_FILL_OPACITY, fallback.fillOpacityPct).coerceIn(35, 100),
                displayMode = j.optInt(K_DISPLAY_MODE, fallback.displayMode).coerceIn(0, 2),
                iconTransitionMode = j.optInt(K_ICON_TRANS, fallback.iconTransitionMode).coerceIn(0, 1),
                matteOpacityPct = j.optInt(K_MATTE_OPACITY, fallback.matteOpacityPct).coerceIn(30, 98),
                grainEnabled = j.optBoolean(K_GRAIN_ON, fallback.grainEnabled),
                grainStrengthPct = j.optInt(K_GRAIN_PCT, fallback.grainStrengthPct).coerceIn(10, 100),
                liquidWaveEnabled = j.optBoolean(K_WAVE_ON, fallback.liquidWaveEnabled),
                waveStrengthPct = j.optInt(K_WAVE_PCT, fallback.waveStrengthPct).coerceIn(15, 100),
                gradientFillEnabled = j.optBoolean(K_GRAD_FILL_ON, fallback.gradientFillEnabled),
                blurEnabled = j.optBoolean(K_BLUR_ON, fallback.blurEnabled),
                blurRadiusDp = j.optInt(K_BLUR_RADIUS, fallback.blurRadiusDp).coerceIn(4, 44),
                blurTintAlphaPct = j.optInt(K_BLUR_TINT_ALPHA, fallback.blurTintAlphaPct).coerceIn(20, 90),
                blurEdgeHighlight = j.optBoolean(K_BLUR_HIGHLIGHT, fallback.blurEdgeHighlight),
                dropsEnabled = j.optBoolean(K_DROPS_ON, fallback.dropsEnabled),
                dropExtensionDp = j.optInt(K_DROP_EXT, fallback.dropExtensionDp).coerceIn(4, 24),
                dropThicknessDp = j.optInt(K_DROP_THICK, fallback.dropThicknessDp).coerceIn(28, 80),
                dropUpYPercent = j.optInt(K_DROP_UP_Y, fallback.dropUpYPercent).coerceIn(10, 75),
                dropDownYPercent = j.optInt(K_DROP_DOWN_Y, fallback.dropDownYPercent).coerceIn(10, 82),
                dropContourEnabled = j.optBoolean(K_DROP_CONTOUR_ON, fallback.dropContourEnabled),
                dropContourColor = j.optInt(K_DROP_CONTOUR_COLOR, fallback.dropContourColor),
                dropContourAlphaPct = j.optInt(K_DROP_CONTOUR_ALPHA, fallback.dropContourAlphaPct).coerceIn(5, 90),
                circleEnabled = j.optBoolean(K_CIRCLE_ON, fallback.circleEnabled),
                circleAction = j.optInt(K_CIRCLE_ACTION, fallback.circleAction).coerceIn(0, 3),
                circleSizeDp = j.optInt(K_CIRCLE_SIZE, fallback.circleSizeDp).coerceIn(28, 48),
                circleGapDp = j.optInt(K_CIRCLE_GAP, fallback.circleGapDp).coerceIn(6, 22),
                circleDelayMs = j.optInt(K_CIRCLE_DELAY, fallback.circleDelayMs).coerceIn(0, 500),
                streamMode = j.optInt(K_STREAM_MODE, fallback.streamMode).coerceIn(0, 2),
                hapticsEnabled = j.optBoolean(K_HAPTICS_ON, fallback.hapticsEnabled),
                hapticsMode = j.optInt(K_HAPTICS_MODE, fallback.hapticsMode).coerceIn(0, 2),
                hapticsIntensityPct = j.optInt(K_HAPTICS_PCT, fallback.hapticsIntensityPct).coerceIn(20, 100),
                appTheme = j.optInt(K_APP_THEME, fallback.appTheme).coerceIn(0, 2),
                disabledPackages = pkgs
            )
            save(restored)
            restored
        } catch (_: Throwable) {
            null
        }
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
        private const val K_CUSTOM_STIFF = "custom_stiff"
        private const val K_CUSTOM_DAMP = "custom_damp"
        private const val K_CUSTOM_SPEED = "custom_speed"
        private const val K_CUSTOM_BOUNCE = "custom_bounce"
        private const val K_OPEN_STYLE = "open_style"
        private const val K_OPEN_ANCHOR = "open_anchor"
        private const val K_STEP_MOTION_ON = "step_motion_on"
        private const val K_STEP_MOTION_PCT = "step_motion_pct"
        private const val K_STRETCH_ON = "stretch_on"
        private const val K_STRETCH_PCT = "stretch_pct"
        private const val K_TOUCH_DRAG = "touch_drag"
        private const val K_BAR_THEME = "bar_theme"
        private const val K_ACCENT = "accent"
        private const val K_USE_CUSTOM_COLORS = "use_custom_colors"
        private const val K_CUSTOM_FILL_COLOR = "custom_fill_color"
        private const val K_CUSTOM_BG_COLOR = "custom_bg_color"
        private const val K_FILL_OPACITY = "fill_opacity"
        private const val K_DISPLAY_MODE = "display_mode"
        private const val K_ICON_TRANS = "icon_trans"
        private const val K_MATTE_OPACITY = "matte_opacity"
        private const val K_GRAIN_ON = "grain_on"
        private const val K_GRAIN_PCT = "grain_pct"
        private const val K_WAVE_ON = "wave_on"
        private const val K_WAVE_PCT = "wave_pct"
        private const val K_GRAD_FILL_ON = "grad_fill_on"
        private const val K_BLUR_ON = "blur_on"
        private const val K_BLUR_RADIUS = "blur_radius"
        private const val K_BLUR_TINT_ALPHA = "blur_tint_alpha"
        private const val K_BLUR_HIGHLIGHT = "blur_highlight"
        private const val K_DROPS_ON = "drops_on"
        private const val K_DROP_EXT = "drop_ext"
        private const val K_DROP_THICK = "drop_thick"
        private const val K_DROP_UP_Y = "drop_up_y"
        private const val K_DROP_DOWN_Y = "drop_down_y"
        private const val K_DROP_CONTOUR_ON = "drop_contour_on"
        private const val K_DROP_CONTOUR_COLOR = "drop_contour_color"
        private const val K_DROP_CONTOUR_ALPHA = "drop_contour_alpha"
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
// 2. FIZIK MOTORU (250Hz ALT ADIMLI HARMONIK YAY) & YARDIMCILAR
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
        val safeK = stiffness.coerceAtLeast(25f)
        val safeZ = dampingRatio.coerceIn(0.28f, 1.45f)
        val damping = 2f * safeZ * sqrt(safeK)
        var rem = safeDt
        while (rem > 0f) {
            val h = if (rem > MAX_SUB_STEP) MAX_SUB_STEP else rem
            val accel = -safeK * (value - target) - damping * velocity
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

private data class SpringSpec(
    val expK: Float,
    val expZ: Float,
    val visK: Float,
    val visZ: Float,
    val volK: Float,
    val volZ: Float,
    val bounceKick: Float
)

private enum class VolumeState {
    HIDDEN,
    EXPANDED,
    COLLAPSED_PILL,
    DRAGGING,
    DISMISSING
}

private object UiMath {
    private var cachedGrainShader: BitmapShader? = null

    fun dp(ctx: Context, v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    // Android 11-17 / One UI edge-to-edge ekranlarda gercek fiziksel yuksekligi alir
    fun getRealScreenHeightPx(ctx: Context): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val h = wm.currentWindowMetrics.bounds.height()
                if (h > 0) return h
            } catch (_: Throwable) {}
        }
        return ctx.resources.displayMetrics.heightPixels
    }

    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    fun lerpColor(c1: Int, c2: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * f).roundToInt()
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).roundToInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).roundToInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).roundToInt()
        return Color.argb(a, r, g, b)
    }

    fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        val inv = 1f - c
        return 1f - inv * inv * inv
    }

    fun isColorLight(color: Int): Boolean {
        val lum = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return lum > 0.58
    }

    fun springSpecFor(cfg: PrefsConfig, expanding: Boolean): SpringSpec {
        return when (cfg.animProfile) {
            PrefsConfig.PROFILE_SNAPPY -> SpringSpec(
                expK = if (expanding) 410f else 310f,
                expZ = if (expanding) 0.86f else 0.94f,
                visK = if (expanding) 460f else 280f,
                visZ = 0.96f,
                volK = 560f,
                volZ = 0.92f,
                bounceKick = if (cfg.openAnimStyle == PrefsConfig.OPEN_BOUNCE) 1.5f else 0.4f
            )
            PrefsConfig.PROFILE_SOFT -> SpringSpec(
                expK = if (expanding) 195f else 150f,
                expZ = if (expanding) 0.91f else 0.96f,
                visK = if (expanding) 235f else 165f,
                visZ = 0.97f,
                volK = 310f,
                volZ = 0.94f,
                bounceKick = if (cfg.openAnimStyle == PrefsConfig.OPEN_BOUNCE) 1.2f else 0.3f
            )
            PrefsConfig.PROFILE_BOUNCY -> SpringSpec(
                expK = if (expanding) 300f else 225f,
                expZ = if (expanding) 0.62f else 0.72f,
                visK = if (expanding) 360f else 225f,
                visZ = 0.94f,
                volK = 420f,
                volZ = 0.78f,
                bounceKick = 2.8f
            )
            PrefsConfig.PROFILE_LIQUID -> SpringSpec(
                expK = if (expanding) 165f else 130f,
                expZ = if (expanding) 0.74f else 0.86f,
                visK = if (expanding) 210f else 155f,
                visZ = 0.95f,
                volK = 260f,
                volZ = 0.80f,
                bounceKick = 1.9f
            )
            PrefsConfig.PROFILE_CUSTOM -> {
                val speed = cfg.customOpenSpeedPct / 100f
                val kBase = cfg.customStiffness.toFloat() * speed
                val zBase = cfg.customDampingPct / 100f
                val kick = (cfg.customBounceAmtPct / 100f) * 3.6f
                SpringSpec(
                    expK = if (expanding) kBase else kBase * 0.76f,
                    expZ = if (expanding) zBase else (zBase + 0.08f).coerceAtMost(1.35f),
                    visK = (if (expanding) kBase * 1.25f else kBase * 0.80f).coerceAtLeast(110f),
                    visZ = 0.95f,
                    volK = (kBase * 1.45f).coerceAtLeast(140f),
                    volZ = (zBase + 0.06f).coerceIn(0.45f, 1.25f),
                    bounceKick = kick
                )
            }
            else -> { // PROFILE_IOS
                val isBounce = cfg.openAnimStyle == PrefsConfig.OPEN_BOUNCE ||
                    cfg.openAnimStyle == PrefsConfig.OPEN_ELASTIC_ACCORDION
                SpringSpec(
                    expK = if (expanding) 285f else 210f,
                    expZ = if (expanding) (if (isBounce) 0.70f else 0.88f) else (if (isBounce) 0.78f else 0.94f),
                    visK = if (expanding) 360f else 225f,
                    visZ = 0.96f,
                    volK = 460f,
                    volZ = 0.90f,
                    bounceKick = if (isBounce) 2.2f else 0.5f
                )
            }
        }
    }

    fun accentFillTopColor(cfg: PrefsConfig, isBarDark: Boolean): Int {
        if (cfg.useCustomColors) return cfg.customFillColor
        return when (cfg.accentPreset) {
            PrefsConfig.ACCENT_BLUE -> Color.rgb(10, 132, 255)
            PrefsConfig.ACCENT_EMERALD -> Color.rgb(48, 209, 88)
            PrefsConfig.ACCENT_ORANGE -> Color.rgb(255, 159, 10)
            PrefsConfig.ACCENT_PURPLE -> Color.rgb(191, 90, 242)
            PrefsConfig.ACCENT_TITANIUM -> Color.rgb(232, 232, 236)
            PrefsConfig.ACCENT_OBSIDIAN -> Color.rgb(100, 210, 255)
            else -> if (isBarDark) Color.rgb(245, 245, 247) else Color.rgb(28, 28, 30)
        }
    }

    fun accentFillBottomColor(cfg: PrefsConfig, isBarDark: Boolean): Int {
        val top = accentFillTopColor(cfg, isBarDark)
        if (!cfg.gradientFillEnabled) return top
        return when {
            cfg.useCustomColors -> lerpColor(
                top,
                if (isColorLight(top)) Color.rgb(180, 188, 200) else Color.rgb(14, 18, 28),
                0.36f
            )
            cfg.accentPreset == PrefsConfig.ACCENT_TITANIUM -> Color.rgb(162, 165, 174)
            cfg.accentPreset == PrefsConfig.ACCENT_OBSIDIAN -> Color.rgb(16, 48, 92)
            cfg.accentPreset == PrefsConfig.ACCENT_BLUE -> Color.rgb(0, 74, 198)
            cfg.accentPreset == PrefsConfig.ACCENT_EMERALD -> Color.rgb(22, 132, 62)
            cfg.accentPreset == PrefsConfig.ACCENT_ORANGE -> Color.rgb(218, 86, 12)
            cfg.accentPreset == PrefsConfig.ACCENT_PURPLE -> Color.rgb(112, 46, 198)
            else -> if (isBarDark) Color.rgb(206, 208, 214) else Color.rgb(58, 58, 64)
        }
    }

    fun trackBaseColor(cfg: PrefsConfig, isBarDark: Boolean): Int {
        if (cfg.useCustomColors) return cfg.customBgColor
        return when (cfg.accentPreset) {
            PrefsConfig.ACCENT_TITANIUM -> Color.rgb(46, 48, 54)
            PrefsConfig.ACCENT_OBSIDIAN -> Color.rgb(8, 10, 14)
            else -> if (isBarDark) Color.rgb(28, 28, 31) else Color.rgb(238, 238, 244)
        }
    }

    // Sabit 64x64 mikro gren dokusu: Samsung kilitli blur olmadan buzlu cam dokusu verir
    fun getGrainShader(): BitmapShader {
        cachedGrainShader?.let { return it }
        val size = 64
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val rng = Random(42079L)
        val pixels = IntArray(size * size)
        for (i in pixels.indices) {
            val bright = rng.nextBoolean()
            val a = rng.nextInt(38)
            pixels[i] = if (bright) Color.argb(a, 255, 255, 255) else Color.argb(a, 0, 0, 0)
        }
        bmp.setPixels(pixels, 0, size, 0, 0, size, size)
        val shader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        cachedGrainShader = shader
        return shader
    }

    fun colorToHex(color: Int): String =
        String.format(Locale.US, "#%06X", 0xFFFFFF and color)

    fun parseHexColor(raw: String): Int? {
        val cleaned = raw.trim().removePrefix("#")
        if (cleaned.length != 6 && cleaned.length != 8) return null
        return try {
            val full = if (cleaned.length == 6) "FF$cleaned" else cleaned
            Color.parseColor("#$full")
        } catch (_: Throwable) {
            null
        }
    }
}

// =========================================================================
// 3. CERCEVE SIVI DAMLA GORUNUMU (iOS 18 SAF SIYAH + OPSIYONEL KONTUR)
// =========================================================================

private class BezelDropView(context: Context) : View(context) {
    private val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 1.0f)
    }
    private val calPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 10, 132, 255)
        style = Paint.Style.FILL
    }
    private val dropPath = Path()

    var isRightSide: Boolean = true
    var screenHeightPx: Int = 2340
    var upYPercent: Int = 29
    var downYPercent: Int = 36
    var extensionPx: Float = UiMath.dp(context, 10f)
    var thicknessPx: Float = UiMath.dp(context, 50f)
    var contourEnabled: Boolean = false
    var contourColor: Int = Color.WHITE
    var contourAlphaPct: Int = 22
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

        val ca = (contourAlphaPct * 2.55f).roundToInt().coerceIn(8, 235)
        contourPaint.color = Color.argb(
            ca,
            Color.red(contourColor),
            Color.green(contourColor),
            Color.blue(contourColor)
        )

        if (calibrationPreview) {
            drawDrop(canvas, bezelX, dir, upCy, extensionPx * 0.85f, thicknessPx, calPaint, false)
            drawDrop(canvas, bezelX, dir, downCy, extensionPx * 0.85f, thicknessPx, calPaint, false)
        }
        if (upAmount > 0.008f) {
            drawDrop(
                canvas, bezelX, dir, upCy,
                extensionPx * upAmount.coerceIn(0f, 1.35f),
                thicknessPx, dropPaint, contourEnabled
            )
        }
        if (downAmount > 0.008f) {
            drawDrop(
                canvas, bezelX, dir, downCy,
                extensionPx * downAmount.coerceIn(0f, 1.35f),
                thicknessPx, dropPaint, contourEnabled
            )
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
        drawContour: Boolean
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
        if (drawContour && ext > 2.5f) {
            canvas.drawPath(dropPath, contourPaint)
        }
    }
}

// =========================================================================
// 4. KOPRU DAIRESI (3'LU ZIL MODU: SESLI / TITRESIM / SESSIZ + IKONLAR)
// =========================================================================

private class BridgeCircleView(
    context: Context,
    private val onTap: () -> Unit
) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 0.85f)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tempPath = Path()
    private val tempRect = RectF()

    var circleSizePx: Float = UiMath.dp(context, 36f)
    var revealProgress: Float = 0f
    var isBarDark: Boolean = true
    var actionType: Int = PrefsConfig.CIRCLE_ACTION_RINGER_CYCLE
    var matteOpacityPct: Int = 82
    var edgeHighlight: Boolean = true
    var grainEnabled: Boolean = true
    var grainStrengthPct: Int = 35
    var trackBaseColor: Int = Color.rgb(28, 28, 31)
    var ringerMode: Int = AudioManager.RINGER_MODE_NORMAL
    private var pressScale: Float = 1f

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (revealProgress < 0.25f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressScale = 0.88f
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                pressScale = 1f
                invalidate()
                performClick()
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
        val p = revealProgress.coerceIn(0f, 1.15f)
        if (p <= 0.01f) return
        val alphaFactor = p.coerceIn(0f, 1f)
        val eased = UiMath.easeOutCubic(alphaFactor)

        val cx = width * 0.5f
        val cy = height * 0.5f - UiMath.dp(context, 6f) * (1f - eased)
        val scale = (0.64f + 0.36f * p) * pressScale
        val r = (circleSizePx * 0.5f * scale).coerceAtLeast(1f)

        val baseAlpha = (matteOpacityPct * 2.55f).roundToInt().coerceIn(80, 248)
        shadowPaint.color = Color.argb((42 * alphaFactor).roundToInt(), 0, 0, 0)
        canvas.drawCircle(cx, cy + UiMath.dp(context, 1.6f), r + UiMath.dp(context, 0.8f), shadowPaint)

        bgPaint.color = Color.argb(
            (baseAlpha * alphaFactor).roundToInt(),
            Color.red(trackBaseColor),
            Color.green(trackBaseColor),
            Color.blue(trackBaseColor)
        )
        canvas.drawCircle(cx, cy, r, bgPaint)

        if (grainEnabled && alphaFactor > 0.2f) {
            grainPaint.shader = UiMath.getGrainShader()
            grainPaint.alpha = (grainStrengthPct * 2.1f * alphaFactor).roundToInt().coerceIn(0, 140)
            canvas.drawCircle(cx, cy, r, grainPaint)
        }

        if (edgeHighlight) {
            borderPaint.color = if (isBarDark) {
                Color.argb((58 * alphaFactor).roundToInt(), 255, 255, 255)
            } else {
                Color.argb((42 * alphaFactor).roundToInt(), 0, 0, 0)
            }
            canvas.drawCircle(cx, cy, r, borderPaint)
        }

        val fgColor = if (isBarDark) {
            Color.argb((242 * alphaFactor).roundToInt(), 255, 255, 255)
        } else {
            Color.argb((232 * alphaFactor).roundToInt(), 24, 24, 28)
        }
        val accentAlert = when (ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> Color.argb((245 * alphaFactor).roundToInt(), 255, 69, 58)
            AudioManager.RINGER_MODE_VIBRATE -> Color.argb((245 * alphaFactor).roundToInt(), 10, 132, 255)
            else -> fgColor
        }

        iconPaint.color = if (actionType == PrefsConfig.CIRCLE_ACTION_RINGER_CYCLE) accentAlert else fgColor
        iconFillPaint.color = iconPaint.color
        iconPaint.strokeWidth = max(UiMath.dp(context, 1.5f), r * 0.105f)

        val ir = r * 0.50f
        when (actionType) {
            PrefsConfig.CIRCLE_ACTION_SOUND_ASSISTANT -> drawEqualizer(canvas, cx, cy, ir)
            PrefsConfig.CIRCLE_ACTION_RINGER_CYCLE -> drawRingerModeIcon(canvas, cx, cy, ir)
            PrefsConfig.CIRCLE_ACTION_SOUND_SETTINGS -> drawGear(canvas, cx, cy, ir)
            else -> drawThreeDotsSliders(canvas, cx, cy, ir)
        }
    }

    private fun drawRingerModeIcon(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        when (ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> {
                tempRect.set(cx - ir * 0.42f, cy - ir * 0.72f, cx + ir * 0.42f, cy + ir * 0.72f)
                canvas.drawRoundRect(tempRect, ir * 0.18f, ir * 0.18f, iconPaint)
                canvas.drawLine(cx - ir * 0.78f, cy - ir * 0.40f, cx - ir * 0.88f, cy, iconPaint)
                canvas.drawLine(cx - ir * 0.88f, cy, cx - ir * 0.78f, cy + ir * 0.40f, iconPaint)
                canvas.drawLine(cx + ir * 0.78f, cy - ir * 0.40f, cx + ir * 0.88f, cy, iconPaint)
                canvas.drawLine(cx + ir * 0.88f, cy, cx + ir * 0.78f, cy + ir * 0.40f, iconPaint)
            }
            AudioManager.RINGER_MODE_SILENT -> {
                drawBell(canvas, cx, cy, ir)
                canvas.drawLine(cx - ir * 0.82f, cy - ir * 0.78f, cx + ir * 0.82f, cy + ir * 0.78f, iconPaint)
            }
            else -> {
                drawBell(canvas, cx, cy, ir)
            }
        }
    }

    private fun drawBell(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        tempPath.reset()
        tempPath.moveTo(cx, cy - ir * 0.72f)
        tempPath.cubicTo(
            cx - ir * 0.56f, cy - ir * 0.72f,
            cx - ir * 0.62f, cy - ir * 0.05f,
            cx - ir * 0.66f, cy + ir * 0.28f
        )
        tempPath.lineTo(cx - ir * 0.82f, cy + ir * 0.48f)
        tempPath.lineTo(cx + ir * 0.82f, cy + ir * 0.48f)
        tempPath.lineTo(cx + ir * 0.66f, cy + ir * 0.28f)
        tempPath.cubicTo(
            cx + ir * 0.62f, cy - ir * 0.05f,
            cx + ir * 0.56f, cy - ir * 0.72f,
            cx, cy - ir * 0.72f
        )
        tempPath.close()
        canvas.drawPath(tempPath, iconFillPaint)
        canvas.drawCircle(cx, cy + ir * 0.68f, ir * 0.16f, iconFillPaint)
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

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float, ir: Float) {
        canvas.drawCircle(cx, cy, ir * 0.52f, iconPaint)
        for (i in 0 until 6) {
            val ang = (i * 60.0) * PI / 180.0
            val sx = cx + (cos(ang) * ir * 0.68f).toFloat()
            val sy = cy + (sin(ang) * ir * 0.68f).toFloat()
            val ex = cx + (cos(ang) * ir * 1.02f).toFloat()
            val ey = cy + (sin(ang) * ir * 1.02f).toFloat()
            canvas.drawLine(sx, sy, ex, ey, iconPaint)
        }
    }
}

// =========================================================================
// 5. iOS SES BARI v2.0 (DALGA + GRADYAN + GREN + 6 ACILIS ANIMASYONU)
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
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val pillRect = RectF()
    private val shadowRect = RectF()
    private val clipPath = Path()
    private val fillPath = Path()
    private val speakerPath = Path()
    private val waveRect = RectF()
    private val perspMatrix = Matrix()
    private val srcPts = FloatArray(8)
    private val dstPts = FloatArray(8)

    // 120Hz GC-dostu Matrix shader onbellekleri
    private var cachedSheenDark = true
    private var cachedSheenShader: LinearGradient? = null
    private val sheenShaderMatrix = Matrix()

    private var cachedFillTopColor = 0
    private var cachedFillBotColor = 0
    private var cachedFillAlphaQ = -1
    private var cachedFillShader: LinearGradient? = null
    private val fillShaderMatrix = Matrix()

    private var cachedIconUnfilledRgb = 0
    private var cachedIconFilledRgb = 0
    private var cachedIconShader: LinearGradient? = null
    private val iconShaderMatrix = Matrix()

    var isRightSide: Boolean = true
    var edgeMarginPx: Float = UiMath.dp(context, 9f)
    var barHeightPx: Float = UiMath.dp(context, 168f)
    var expandedWidthPx: Float = UiMath.dp(context, 50f)
    var collapsedWidthPx: Float = UiMath.dp(context, 7f)
    var cornerRadiusPx: Float = UiMath.dp(context, 24f)
    var verticalPadPx: Float = UiMath.dp(context, 14f)

    // Fizik ciktilari
    var expandVal: Float = 0f
    var visVal: Float = 0f
    var volumeNorm: Float = 0.5f
    var stretchVal: Float = 0f
    var pulseVal: Float = 0f
    var iconBounceVal: Float = 0f
    var parallaxVal: Float = 0f
    var waveVel: Float = 0f
    var wavePhase: Float = 0f
    var verticalMorphVal: Float = 1f
    var skewVal: Float = 0f
    var glideOffsetPx: Float = 0f
    var stretchMaxPx: Float = UiMath.dp(context, 10f)

    // Ayarlar
    var openAnimStyle: Int = PrefsConfig.OPEN_BOUNCE
    var openAnchor: Int = PrefsConfig.ANCHOR_CENTER
    var isBarDark: Boolean = true
    var fillTopColor: Int = Color.rgb(245, 245, 247)
    var fillBottomColor: Int = Color.rgb(206, 208, 214)
    var trackBaseColor: Int = Color.rgb(28, 28, 31)
    var fillOpacityPct: Int = 96
    var displayMode: Int = PrefsConfig.DISPLAY_ICON_ONLY
    var iconTransitionMode: Int = PrefsConfig.TRANSITION_GRADIENT
    var blurActive: Boolean = false
    var blurTintAlphaPct: Int = 58
    var matteOpacityPct: Int = 82
    var grainEnabled: Boolean = true
    var grainStrengthPct: Int = 35
    var liquidWaveEnabled: Boolean = true
    var waveStrengthPct: Int = 55
    var gradientFillEnabled: Boolean = true
    var edgeHighlight: Boolean = true
    var isCollapsedState: Boolean = false
    var touchDragEnabled: Boolean = true
    var tightBlurWindow: Boolean = false

    private var isDraggingTouch = false
    private var lastTouchY = 0f
    private var downTouchY = 0f

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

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
                isDraggingTouch = true
                if (isCollapsedState) {
                    listener.onExpandRequested()
                }
                listener.onDragStart()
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
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        performClick()
                        if (abs(event.y - downTouchY) < UiMath.dp(context, 4f) && isCollapsedState) {
                            listener.onExpandRequested()
                        }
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

        val exp = expandVal.coerceIn(0f, 1.16f)
        val expClamped = exp.coerceIn(0f, 1f)

        val stretchPx = stretchVal * stretchMaxPx
        val widthSqueeze = abs(stretchVal) * UiMath.dp(context, 2.8f) * expClamped
        val curW = (UiMath.lerp(collapsedWidthPx, expandedWidthPx, exp) +
            pulseVal * UiMath.dp(context, 2.6f) - widthSqueeze)
            .coerceAtLeast(UiMath.dp(context, 4f))

        val baseTop = verticalPadPx
        val baseBottom = verticalPadPx + barHeightPx
        val anchorY = when (openAnchor) {
            PrefsConfig.ANCHOR_TOP -> baseTop
            PrefsConfig.ANCHOR_BOTTOM -> baseBottom
            else -> baseTop + barHeightPx * 0.5f
        }

        val vScale = when (openAnimStyle) {
            PrefsConfig.OPEN_ELASTIC_ACCORDION -> (0.28f + 0.72f * verticalMorphVal).coerceIn(0.24f, 1.12f)
            PrefsConfig.OPEN_BEZEL_MORPH -> (0.38f + 0.62f * verticalMorphVal).coerceIn(0.32f, 1.10f)
            PrefsConfig.OPEN_ANGLED_IOS26 -> (0.76f + 0.24f * expClamped).coerceIn(0.72f, 1.06f)
            else -> {
                val breathe = if (openAnimStyle == PrefsConfig.OPEN_BOUNCE && exp > 1f) {
                    1f - (exp - 1f) * 0.22f
                } else 1f
                breathe.coerceIn(0.92f, 1.08f)
            }
        }

        val halfAbove = (anchorY - baseTop) * vScale
        val halfBelow = (baseBottom - anchorY) * vScale
        val curTop = anchorY - halfAbove + glideOffsetPx - if (stretchPx > 0f) stretchPx else 0f
        val curBottom = anchorY + halfBelow + glideOffsetPx + if (stretchPx < 0f) -stretchPx else 0f
        val pillH = (curBottom - curTop).coerceAtLeast(UiMath.dp(context, 18f))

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

        canvas.save()

        // iOS 26 Tarzi Acili Perspektif
        if (openAnimStyle == PrefsConfig.OPEN_ANGLED_IOS26 && abs(skewVal) > 0.004f && curW > 4f && pillH > 12f) {
            val s = skewVal.coerceIn(-1.2f, 1.2f)
            val lagY = min(pillH * 0.16f, UiMath.dp(context, 18f)) * abs(s)
            val tiltDirY = when (openAnchor) {
                PrefsConfig.ANCHOR_TOP -> 1f
                PrefsConfig.ANCHOR_BOTTOM -> -1f
                else -> if (s >= 0f) 1f else -1f
            }
            val leadInsetX = UiMath.dp(context, 5.5f) * s

            srcPts[0] = pillRect.left; srcPts[1] = pillRect.top
            srcPts[2] = pillRect.right; srcPts[3] = pillRect.top
            srcPts[4] = pillRect.right; srcPts[5] = pillRect.bottom
            srcPts[6] = pillRect.left; srcPts[7] = pillRect.bottom

            if (isRightSide) {
                dstPts[0] = pillRect.left - leadInsetX * 0.35f
                dstPts[1] = pillRect.top + if (openAnchor == PrefsConfig.ANCHOR_BOTTOM) lagY * 0.25f else 0f
                dstPts[2] = pillRect.right
                dstPts[3] = pillRect.top + if (openAnchor == PrefsConfig.ANCHOR_BOTTOM) -lagY else lagY * 0.85f * tiltDirY.coerceAtLeast(0f)
                dstPts[4] = pillRect.right
                dstPts[5] = pillRect.bottom - if (openAnchor == PrefsConfig.ANCHOR_TOP) lagY else lagY * 0.85f * if (tiltDirY < 0f) 1f else 0.55f
                dstPts[6] = pillRect.left - leadInsetX * 0.35f
                dstPts[7] = pillRect.bottom - if (openAnchor == PrefsConfig.ANCHOR_TOP) lagY * 0.25f else 0f
            } else {
                dstPts[0] = pillRect.left
                dstPts[1] = pillRect.top + if (openAnchor == PrefsConfig.ANCHOR_BOTTOM) -lagY else lagY * 0.85f * tiltDirY.coerceAtLeast(0f)
                dstPts[2] = pillRect.right + leadInsetX * 0.35f
                dstPts[3] = pillRect.top + if (openAnchor == PrefsConfig.ANCHOR_BOTTOM) lagY * 0.25f else 0f
                dstPts[4] = pillRect.right + leadInsetX * 0.35f
                dstPts[5] = pillRect.bottom - if (openAnchor == PrefsConfig.ANCHOR_TOP) lagY * 0.25f else 0f
                dstPts[6] = pillRect.left
                dstPts[7] = pillRect.bottom - if (openAnchor == PrefsConfig.ANCHOR_TOP) lagY else lagY * 0.85f * if (tiltDirY < 0f) 1f else 0.55f
            }
            if (perspMatrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
                canvas.concat(perspMatrix)
            }
        }

        // Yumusak golge
        if (!blurActive && vis > 0.08f) {
            shadowRect.set(
                pillRect.left,
                pillRect.top + UiMath.dp(context, 2f),
                pillRect.right,
                pillRect.bottom + UiMath.dp(context, 3f)
            )
            shadowPaint.color = Color.argb((52 * vis).roundToInt(), 0, 0, 0)
            canvas.drawRoundRect(shadowRect, r, r, shadowPaint)
        }

        // Mat / cam arka plan
        val alphaPct = if (blurActive) blurTintAlphaPct else matteOpacityPct
        val bgAlpha = ((alphaPct * 2.55f) * vis).roundToInt().coerceIn(0, 250)
        trackPaint.color = Color.argb(
            bgAlpha,
            Color.red(trackBaseColor),
            Color.green(trackBaseColor),
            Color.blue(trackBaseColor)
        )

        clipPath.reset()
        clipPath.addRoundRect(pillRect, r, r, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(pillRect, trackPaint)

        // Buzlu cam gren dokusu
        if (grainEnabled && !blurActive && vis > 0.1f) {
            grainPaint.shader = UiMath.getGrainShader()
            grainPaint.alpha = (grainStrengthPct * 2.2f * vis).roundToInt().coerceIn(0, 150)
            canvas.drawRect(pillRect, grainPaint)
        }

        // Ust yuzey parlama gecisi (sifir tahsisli matrix shader)
        if (edgeHighlight && expClamped > 0.15f) {
            if (cachedSheenShader == null || cachedSheenDark != isBarDark) {
                cachedSheenDark = isBarDark
                cachedSheenShader = LinearGradient(
                    0f, 0f, 0f, 1f,
                    if (isBarDark) Color.argb(38, 255, 255, 255) else Color.argb(65, 255, 255, 255),
                    Color.TRANSPARENT,
                    Shader.TileMode.CLAMP
                )
            }
            val sheenSpan = (pillRect.bottom - pillRect.top).coerceAtLeast(1f)
            sheenShaderMatrix.reset()
            sheenShaderMatrix.setScale(1f, sheenSpan)
            sheenShaderMatrix.postTranslate(0f, pillRect.top)
            cachedSheenShader?.setLocalMatrix(sheenShaderMatrix)
            sheenPaint.shader = cachedSheenShader
            sheenPaint.alpha = (255 * vis * expClamped).roundToInt().coerceIn(0, 255)
            canvas.drawRect(pillRect, sheenPaint)
        }

        // Doluluk katmani (Sivi dalga + matrix tabanli gradyan)
        val vol = volumeNorm.coerceIn(0f, 1f)
        val fillTop = pillRect.bottom - pillH * vol
        val fillAlpha = (((fillOpacityPct * 2.55f) * vis).roundToInt()).coerceIn(0, 255)

        if (gradientFillEnabled) {
            val topBlendT = (vol * 1.4f).coerceIn(0.35f, 1f)
            val topAlphaFactor = 0.65f + 0.35f * topBlendT
            val alphaQ = (topAlphaFactor * 20f).roundToInt().coerceIn(13, 20)
            if (cachedFillShader == null ||
                cachedFillTopColor != fillTopColor ||
                cachedFillBotColor != fillBottomColor ||
                cachedFillAlphaQ != alphaQ
            ) {
                cachedFillTopColor = fillTopColor
                cachedFillBotColor = fillBottomColor
                cachedFillAlphaQ = alphaQ
                val qTopAlpha = ((alphaQ / 20f) * 255f).roundToInt().coerceIn(0, 255)
                val cTop = Color.argb(qTopAlpha, Color.red(fillTopColor), Color.green(fillTopColor), Color.blue(fillTopColor))
                val cBot = Color.argb(255, Color.red(fillBottomColor), Color.green(fillBottomColor), Color.blue(fillBottomColor))
                cachedFillShader = LinearGradient(0f, 0f, 0f, 1f, cTop, cBot, Shader.TileMode.CLAMP)
            }
            val fillSpan = (pillRect.bottom - fillTop).coerceAtLeast(1f)
            fillShaderMatrix.reset()
            fillShaderMatrix.setScale(1f, fillSpan)
            fillShaderMatrix.postTranslate(0f, fillTop)
            cachedFillShader?.setLocalMatrix(fillShaderMatrix)
            fillPaint.shader = cachedFillShader
            fillPaint.alpha = fillAlpha
        } else {
            fillPaint.shader = null
            fillPaint.color = Color.argb(
                fillAlpha,
                Color.red(fillTopColor),
                Color.green(fillTopColor),
                Color.blue(fillTopColor)
            )
        }

        if (vol > 0.002f) {
            if (liquidWaveEnabled && expClamped > 0.25f && vol < 0.992f && vol > 0.01f) {
                val maxAmp = UiMath.dp(context, 7.5f * (waveStrengthPct / 100f))
                val amp = (waveVel * UiMath.dp(context, 2.2f) * (waveStrengthPct / 100f)).coerceIn(-maxAmp, maxAmp)
                val ripple = sin(wavePhase) * min(abs(amp) * 0.45f, maxAmp * 0.35f)
                val wMid = (pillRect.left + pillRect.right) * 0.5f
                fillPath.reset()
                fillPath.moveTo(pillRect.left - 1f, pillRect.bottom + 2f)
                fillPath.lineTo(pillRect.left - 1f, fillTop)
                fillPath.cubicTo(
                    pillRect.left + curW * 0.25f, fillTop - amp + ripple,
                    wMid + curW * 0.12f, fillTop - amp - ripple,
                    pillRect.right + 1f, fillTop
                )
                fillPath.lineTo(pillRect.right + 1f, pillRect.bottom + 2f)
                fillPath.close()
                canvas.drawPath(fillPath, fillPaint)
            } else {
                canvas.drawRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom, fillPaint)
            }
        }
        fillPaint.shader = null

        // Modern SF tarzi yumusak hoparlor ikonu & yuzde
        if (expClamped > 0.28f && displayMode != PrefsConfig.DISPLAY_BAR_ONLY) {
            val contentAlpha = (((expClamped - 0.28f) / 0.52f).coerceIn(0f, 1f) * vis * 255f).roundToInt()
            val unfilledRgb = if (isBarDark) Color.rgb(245, 245, 247) else Color.rgb(28, 28, 32)
            val filledIsLight = UiMath.isColorLight(fillBottomColor)
            val filledRgb = if (filledIsLight) Color.rgb(24, 24, 28) else Color.WHITE

            val unfilledColor = Color.argb(contentAlpha, Color.red(unfilledRgb), Color.green(unfilledRgb), Color.blue(unfilledRgb))
            val filledColor = Color.argb(contentAlpha, Color.red(filledRgb), Color.green(filledRgb), Color.blue(filledRgb))

            val cx = pillRect.centerX()
            val pShift = parallaxVal * UiMath.dp(context, 3.0f)
            val iconCy = pillRect.bottom - min(UiMath.dp(context, 24f), pillH * 0.16f) + pShift
            val iconScale = (1f + iconBounceVal * 0.14f).coerceIn(0.86f, 1.22f)
            val iconSize = min(UiMath.dp(context, 19.5f), curW * 0.43f) * iconScale
            val pctY = pillRect.top + UiMath.dp(context, 22f) + pShift * 0.65f

            if (iconTransitionMode == PrefsConfig.TRANSITION_GRADIENT) {
                if (cachedIconShader == null ||
                    cachedIconUnfilledRgb != unfilledRgb ||
                    cachedIconFilledRgb != filledRgb
                ) {
                    cachedIconUnfilledRgb = unfilledRgb
                    cachedIconFilledRgb = filledRgb
                    cachedIconShader = LinearGradient(0f, 0f, 0f, 1f, unfilledRgb, filledRgb, Shader.TileMode.CLAMP)
                }
                val band = UiMath.dp(context, 11f)
                iconShaderMatrix.reset()
                iconShaderMatrix.setScale(1f, (band * 2f).coerceAtLeast(1f))
                iconShaderMatrix.postTranslate(0f, fillTop - band)
                cachedIconShader?.setLocalMatrix(iconShaderMatrix)

                iconFillPaint.shader = cachedIconShader
                iconStrokePaint.shader = cachedIconShader
                textPaint.shader = cachedIconShader
                drawSmoothSpeakerIcon(canvas, cx, iconCy, iconSize, vol, unfilledColor, useShader = true)
                if (displayMode == PrefsConfig.DISPLAY_ICON_PERCENT) {
                    drawPercentText(canvas, cx, pctY, curW, vol, unfilledColor, useShader = true)
                }
                iconFillPaint.shader = null
                iconStrokePaint.shader = null
                textPaint.shader = null
            } else {
                canvas.save()
                canvas.clipRect(pillRect.left, pillRect.top, pillRect.right, fillTop)
                drawSmoothSpeakerIcon(canvas, cx, iconCy, iconSize, vol, unfilledColor, useShader = false)
                if (displayMode == PrefsConfig.DISPLAY_ICON_PERCENT) {
                    drawPercentText(canvas, cx, pctY, curW, vol, unfilledColor, useShader = false)
                }
                canvas.restore()

                canvas.save()
                canvas.clipRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom)
                drawSmoothSpeakerIcon(canvas, cx, iconCy, iconSize, vol, filledColor, useShader = false)
                if (displayMode == PrefsConfig.DISPLAY_ICON_PERCENT) {
                    drawPercentText(canvas, cx, pctY, curW, vol, filledColor, useShader = false)
                }
                canvas.restore()
            }
        }

        canvas.restore()

        // Dis ince kenarlik
        if (edgeHighlight && expClamped > 0.15f) {
            val borderAlpha = ((if (isBarDark) 54 else 38) * vis * expClamped).roundToInt().coerceIn(0, 255)
            borderPaint.color = if (isBarDark) {
                Color.argb(borderAlpha, 255, 255, 255)
            } else {
                Color.argb(borderAlpha, 0, 0, 0)
            }
            canvas.drawRoundRect(pillRect, r, r, borderPaint)
        }

        canvas.restore()
    }

    private fun drawPercentText(
        canvas: Canvas,
        cx: Float,
        baselineY: Float,
        curW: Float,
        vol: Float,
        color: Int,
        useShader: Boolean
    ) {
        val pct = (vol * 100f).roundToInt()
        if (!useShader) {
            textPaint.color = color
        } else {
            textPaint.color = Color.WHITE
            textPaint.alpha = Color.alpha(color)
        }
        textPaint.textSize = (curW * 0.27f).coerceIn(UiMath.dp(context, 10f), UiMath.dp(context, 13.5f))
        canvas.drawText(pct.toString(), cx, baselineY, textPaint)
    }

    private fun drawSmoothSpeakerIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        vol: Float,
        color: Int,
        useShader: Boolean
    ) {
        val s = size * 0.5f
        val baseAlpha = Color.alpha(color)
        if (!useShader) {
            iconFillPaint.color = color
            iconStrokePaint.color = color
        } else {
            iconFillPaint.color = Color.WHITE
            iconStrokePaint.color = Color.WHITE
            iconFillPaint.alpha = baseAlpha
            iconStrokePaint.alpha = baseAlpha
        }
        iconStrokePaint.strokeWidth = max(UiMath.dp(context, 1.55f), size * 0.105f)

        val ox = cx - s * 0.16f
        speakerPath.reset()
        speakerPath.moveTo(ox - s * 0.56f, cy - s * 0.30f)
        speakerPath.quadTo(ox - s * 0.76f, cy - s * 0.30f, ox - s * 0.76f, cy - s * 0.10f)
        speakerPath.lineTo(ox - s * 0.76f, cy + s * 0.10f)
        speakerPath.quadTo(ox - s * 0.76f, cy + s * 0.30f, ox - s * 0.56f, cy + s * 0.30f)
        speakerPath.lineTo(ox - s * 0.30f, cy + s * 0.30f)
        speakerPath.lineTo(ox + s * 0.04f, cy + s * 0.62f)
        speakerPath.quadTo(ox + s * 0.16f, cy + s * 0.72f, ox + s * 0.16f, cy + s * 0.52f)
        speakerPath.lineTo(ox + s * 0.16f, cy - s * 0.52f)
        speakerPath.quadTo(ox + s * 0.16f, cy - s * 0.72f, ox + s * 0.04f, cy - s * 0.62f)
        speakerPath.lineTo(ox - s * 0.30f, cy - s * 0.30f)
        speakerPath.close()
        canvas.drawPath(speakerPath, iconFillPaint)

        if (vol <= 0.006f) {
            canvas.drawLine(ox + s * 0.38f, cy - s * 0.25f, ox + s * 0.84f, cy + s * 0.25f, iconStrokePaint)
            canvas.drawLine(ox + s * 0.84f, cy - s * 0.25f, ox + s * 0.38f, cy + s * 0.25f, iconStrokePaint)
            return
        }

        val thresholds = floatArrayOf(0.02f, 0.34f, 0.66f)
        for (i in 0..2) {
            val t = ((vol - thresholds[i]) / 0.24f).coerceIn(0f, 1f)
            if (t <= 0.02f) continue
            val wr = s * (0.36f + (i + 1) * 0.20f) * (0.76f + 0.24f * UiMath.easeOutCubic(t))
            val prevAlpha = iconStrokePaint.alpha
            iconStrokePaint.alpha = (prevAlpha * t).roundToInt().coerceIn(0, 255)
            waveRect.set(ox + s * 0.12f - wr, cy - wr, ox + s * 0.12f + wr, cy + wr)
            canvas.drawArc(waveRect, -40f, 80f, false, iconStrokePaint)
            iconStrokePaint.alpha = prevAlpha
        }
    }
}
// =========================================================================
// 6. ERISILEBILIRLIK SERVISI (FIZIK DONGUSU, 3'LU ZIL MODU & PENCERE)
// =========================================================================

class VolumeAccessibilityService : AccessibilityService() {

    private lateinit var store: PrefsStore
    private lateinit var audioManager: AudioManager
    private lateinit var wm: WindowManager

    private var initialized = false
    private var receiversRegistered = false
    private var cfg: PrefsConfig = PrefsConfig()
    private var state: VolumeState = VolumeState.HIDDEN
    private var activePackage: String = ""
    private var activeStream: Int = AudioManager.STREAM_MUSIC

    private var dropView: BezelDropView? = null
    private var barView: VolumeOverlayView? = null
    private var circleView: BridgeCircleView? = null

    private var dropLp: WindowManager.LayoutParams? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var circleLp: WindowManager.LayoutParams? = null

    // Fizik yaylari
    private val expandSpring = SpringState(0f, 0f)
    private val visSpring = SpringState(0f, 0f)
    private val volSpring = SpringState(0.5f, 0.5f)
    private val dropUpSpring = SpringState(0f, 0f)
    private val dropDownSpring = SpringState(0f, 0f)
    private val stretchSpring = SpringState(0f, 0f)
    private val pulseSpring = SpringState(0f, 0f)
    private val iconBounceSpring = SpringState(0f, 0f)
    private val parallaxSpring = SpringState(0f, 0f)
    private val morphSpring = SpringState(1f, 1f)
    private val skewSpring = SpringState(0f, 0f)
    private val glideSpring = SpringState(0f, 0f)
    private val circleSpring = SpringState(0f, 0f)

    private var wavePhase = 0f
    private var prevVolVal = 0.5f
    private var lastFrameNs = 0L
    private var frameRunning = false
    private var blurEnabledOnWindow = false
    private var calibrationActive = false
    private var lastDragHapticStep = -1
    private var dragAccumNorm = 0f
    private var hapticsFiredOnOpen = false

    private val handler = Handler(Looper.getMainLooper())
        private var heldKeyCode: Int = 0
    private var heldDirection: Int = 0
    private val keyRepeatRunnable = object : Runnable {
        override fun run() {
            if (!initialized || heldDirection == 0 || !cfg.enabled) return
            handleVolumeKey(heldDirection, isRepeat = true)
            handler.postDelayed(this, 75L) // Hızı buradan ayarlayabilirsin (60-90ms ideal)
        }
    }
    
    private val collapseRunnable = Runnable { enterCollapsedPill() }
    private val dismissRunnable = Runnable { beginDismiss() }
    private val circleShowRunnable = Runnable {
        if (cfg.circleEnabled && (state == VolumeState.EXPANDED || state == VolumeState.DRAGGING)) {
            circleSpring.target = 1f
            ensureAnimating()
        }
    }
    private val dropUpReleaseRunnable = Runnable {
        dropUpSpring.target = 0f
        ensureAnimating()
    }
    private val dropDownReleaseRunnable = Runnable {
        dropDownSpring.target = 0f
        ensureAnimating()
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameRunning) return
            val dt = if (lastFrameNs == 0L) 0.016f
            else ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.045f)
            lastFrameNs = frameTimeNanos

            val active = stepPhysics(dt)
            syncViews()

            if (active) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                frameRunning = false
                lastFrameNs = 0L
                if (state == VolumeState.DISMISSING && visSpring.value <= 0.01f) {
                    state = VolumeState.HIDDEN
                    setOverlayVisibility(View.GONE)
                }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!initialized) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> forceHideImmediate()
                AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                    circleView?.let {
                        it.ringerMode = safeRingerMode()
                        it.invalidate()
                    }
                }
            }
        }
    }

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!initialized) return
            when (intent?.action) {
                ACTION_RELOAD_CONFIG -> reloadConfig()
                ACTION_PREVIEW_TRIGGER -> triggerManualPreview(
                    intent.getIntExtra(EXTRA_DIRECTION, AudioManager.ADJUST_RAISE)
                )
                ACTION_CALIBRATION_PREVIEW -> {
                    calibrationActive = intent.getBooleanExtra(EXTRA_ENABLED, false)
                    updateCalibrationPreview()
                }
            }
        }
    }

    private val blurListener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Consumer<Boolean> { enabled ->
            if (!initialized) return@Consumer
            blurEnabledOnWindow = enabled
            barView?.blurActive = enabled && cfg.blurEnabled
            barView?.invalidate()
            updateWindowLayouts()
        }
    } else null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        store = PrefsStore(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        cfg = store.load()

        try {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            info.eventTypes = info.eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            serviceInfo = info
        } catch (_: Throwable) {}

        removeOverlayViews()
        unregisterReceiversSafe()
        initialized = true
        createOverlayViews()
        registerReceivers()
        applyConfigToViews()
    }

    override fun onDestroy() {
        if (instanceRef?.get() === this) instanceRef = null
        stopChoreographer()
        handler.removeCallbacksAndMessages(null)
        unregisterReceiversSafe()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurListener != null && initialized) {
            try { wm.removeCrossWindowBlurEnabledListener(blurListener) } catch (_: Throwable) {}
        }
        if (initialized) {
            removeOverlayViews()
        }
        initialized = false
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrEmpty()) activePackage = pkg
        }
    }

    override fun onInterrupt() {
        if (initialized) forceHideImmediate()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!initialized) return
        if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            cfg.landscapeMode == PrefsConfig.LANDSCAPE_HIDE
        ) {
            forceHideImmediate()
        }
        dropView?.screenHeightPx = UiMath.getRealScreenHeightPx(this)
        val isDark = isBarDarkNow()
        barView?.let {
            it.isBarDark = isDark
            it.fillTopColor = UiMath.accentFillTopColor(cfg, isDark)
            it.fillBottomColor = UiMath.accentFillBottomColor(cfg, isDark)
            it.trackBaseColor = UiMath.trackBaseColor(cfg, isDark)
            it.invalidate()
        }
        circleView?.let {
            it.isBarDark = isDark
            it.trackBaseColor = UiMath.trackBaseColor(cfg, isDark)
            it.invalidate()
        }
        updateWindowLayouts()
    }

        override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!initialized || !cfg.enabled) return false
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_UP &&
            event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            return false
        }
        if (activePackage.isNotEmpty() && cfg.disabledPackages.contains(activePackage)) {
            return false
        }
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            cfg.landscapeMode == PrefsConfig.LANDSCAPE_HIDE
        ) {
            return false
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            // Sistemin duzensiz tekrar sinyallerini yut, kendi dongumuzu calistir
            if (event.repeatCount == 0) {
                val dir = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    AudioManager.ADJUST_RAISE
                } else {
                    AudioManager.ADJUST_LOWER
                }
                heldKeyCode = event.keyCode
                heldDirection = dir
                handleVolumeKey(dir, isRepeat = false)
                handler.removeCallbacks(keyRepeatRunnable)
                handler.postDelayed(keyRepeatRunnable, 300L) // Basili tutma esigi
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == heldKeyCode) {
                heldKeyCode = 0
                heldDirection = 0
                handler.removeCallbacks(keyRepeatRunnable)
            }
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                handler.removeCallbacks(dropUpReleaseRunnable)
                handler.postDelayed(dropUpReleaseRunnable, 40L)
            } else {
                handler.removeCallbacks(dropDownReleaseRunnable)
                handler.postDelayed(dropDownReleaseRunnable, 40L)
            }
        }
        return true
        }
        

    private fun safeRingerMode(): Int = try {
        audioManager.ringerMode
    } catch (_: Throwable) {
        AudioManager.RINGER_MODE_NORMAL
    }

    private fun resolveTargetStream(): Int {
        return when (cfg.streamMode) {
            PrefsConfig.STREAM_MEDIA -> AudioManager.STREAM_MUSIC
            PrefsConfig.STREAM_RING -> AudioManager.STREAM_RING
            else -> {
                val mode = try { audioManager.mode } catch (_: Throwable) { AudioManager.MODE_NORMAL }
                if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                    AudioManager.STREAM_VOICE_CALL
                } else {
                    AudioManager.STREAM_MUSIC
                }
            }
        }
    }

    private fun handleVolumeKey(direction: Int, isRepeat: Boolean) {
        activeStream = resolveTargetStream()
        val maxVol = audioManager.getStreamMaxVolume(activeStream).coerceAtLeast(1)
        val prevVol = audioManager.getStreamVolume(activeStream)

        try {
            audioManager.adjustStreamVolume(activeStream, direction, 0)
        } catch (_: Throwable) {}

        val newVol = audioManager.getStreamVolume(activeStream)
        val atUpperLimit = direction == AudioManager.ADJUST_RAISE && newVol >= maxVol && prevVol >= maxVol
        val atLowerLimit = direction == AudioManager.ADJUST_LOWER && newVol <= 0 && prevVol <= 0
        val newNorm = (newVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)

        val wasHidden = state == VolumeState.HIDDEN || state == VolumeState.DISMISSING
        if (!isRepeat || wasHidden) {
            hapticsFiredOnOpen = false
        }

        showAndAnimate(direction, newNorm, wasHidden, atUpperLimit || atLowerLimit, isRepeat)
    }

    private fun triggerManualPreview(direction: Int) {
        activeStream = resolveTargetStream()
        val maxVol = audioManager.getStreamMaxVolume(activeStream).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(activeStream)
        val norm = (cur.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
        val targetNorm = if (direction == AudioManager.ADJUST_RAISE) {
            (norm + 0.12f).coerceAtMost(1f)
        } else {
            (norm - 0.12f).coerceAtLeast(0f)
        }
        val wasHidden = state == VolumeState.HIDDEN || state == VolumeState.DISMISSING
        showAndAnimate(direction, targetNorm, wasHidden, targetNorm <= 0.001f || targetNorm >= 0.999f, false)
    }

    private fun showAndAnimate(
        direction: Int,
        targetNorm: Float,
        wasHidden: Boolean,
        atLimit: Boolean,
        isRepeat: Boolean
    ) {
        setOverlayVisibility(View.VISIBLE)
        val spec = UiMath.springSpecFor(cfg, expanding = true)
        val motionFactor = if (cfg.stepMotionEnabled) (cfg.stepMotionPct / 100f) else 0f
        val dirSign = if (direction == AudioManager.ADJUST_RAISE) 1f else -1f

        if (wasHidden) {
            state = VolumeState.EXPANDED
            visSpring.target = 1f
            expandSpring.snapTo(0.04f)
            expandSpring.target = 1f
            expandSpring.velocity = spec.bounceKick
            volSpring.snapTo(targetNorm)
            prevVolVal = targetNorm

            when (cfg.openAnimStyle) {
                PrefsConfig.OPEN_ELASTIC_ACCORDION, PrefsConfig.OPEN_BEZEL_MORPH -> {
                    morphSpring.snapTo(0.08f)
                    morphSpring.target = 1f
                    morphSpring.velocity = spec.bounceKick * 1.15f
                }
                PrefsConfig.OPEN_ANGLED_IOS26 -> {
                    skewSpring.snapTo(1.0f * dirSign)
                    skewSpring.target = 0f
                    morphSpring.snapTo(0.85f)
                    morphSpring.target = 1f
                }
                PrefsConfig.OPEN_FLUID_GLIDE -> {
                    glideSpring.snapTo(UiMath.dp(this, 26f) * -dirSign)
                    glideSpring.target = 0f
                }
                else -> {
                    morphSpring.snapTo(1f)
                    skewSpring.snapTo(0f)
                    glideSpring.snapTo(0f)
                }
            }

            circleSpring.snapTo(0f)
            handler.removeCallbacks(circleShowRunnable)
            if (cfg.circleEnabled) {
                handler.postDelayed(circleShowRunnable, cfg.circleDelayMs.toLong())
            }
        } else {
            state = VolumeState.EXPANDED
            visSpring.target = 1f
            expandSpring.target = 1f
            morphSpring.target = 1f
            skewSpring.target = 0f
            glideSpring.target = 0f
            volSpring.target = targetNorm
            if (cfg.circleEnabled) {
                circleSpring.target = 1f
            }
        }

        // Cerceve damla tepkisi
        if (cfg.dropsEnabled) {
            if (direction == AudioManager.ADJUST_RAISE) {
                dropUpSpring.target = 1f
                dropUpSpring.velocity += 2.2f
                handler.removeCallbacks(dropUpReleaseRunnable)
                handler.postDelayed(dropUpReleaseRunnable, 230L)
            } else {
                dropDownSpring.target = 1f
                dropDownSpring.velocity += 2.2f
                handler.removeCallbacks(dropDownReleaseRunnable)
                handler.postDelayed(dropDownReleaseRunnable, 230L)
            }
        }

        // Sinir veya adim mikro-esnemesi, nabiz, ikon ziplamasi ve paralaks
        if (atLimit && cfg.stretchEnabled) {
            val strength = cfg.stretchStrengthPct / 100f
            stretchSpring.velocity += dirSign * 4.8f * strength
            iconBounceSpring.velocity += dirSign * 2.8f * strength
        } else if (cfg.stepMotionEnabled) {
            pulseSpring.velocity += 2.4f * motionFactor
            iconBounceSpring.velocity += dirSign * 2.1f * motionFactor
            parallaxSpring.velocity += dirSign * 2.6f * motionFactor
            if (cfg.stretchEnabled && !isRepeat) {
                stretchSpring.velocity += dirSign * 1.4f * motionFactor
            }
        }

        // Titresim geri bildirimi
        if (cfg.hapticsEnabled) {
            when (cfg.hapticsMode) {
                PrefsConfig.HAPTICS_LIMIT_ONLY -> if (atLimit) fireHaptic(strong = true)
                PrefsConfig.HAPTICS_INITIAL_AND_LIMIT -> {
                    if (atLimit) fireHaptic(strong = true)
                    else if (!hapticsFiredOnOpen) {
                        hapticsFiredOnOpen = true
                        fireHaptic(strong = false)
                    }
                }
                PrefsConfig.HAPTICS_ALL_STEPS -> fireHaptic(strong = atLimit)
            }
        }

        scheduleTimers()
        ensureAnimating()
    }

    private fun scheduleTimers() {
        handler.removeCallbacks(collapseRunnable)
        handler.removeCallbacks(dismissRunnable)
        if (cfg.useCollapsedPill) {
            handler.postDelayed(collapseRunnable, cfg.collapseDelayMs.toLong())
        }
        handler.postDelayed(dismissRunnable, cfg.effectiveDismissDelayMs)
    }

    private fun enterCollapsedPill() {
        if (state == VolumeState.HIDDEN || state == VolumeState.DISMISSING || state == VolumeState.DRAGGING) return
        state = VolumeState.COLLAPSED_PILL
        expandSpring.target = 0f
        circleSpring.target = 0f
        barView?.isCollapsedState = true
        ensureAnimating()
    }

    private fun beginDismiss() {
        if (state == VolumeState.HIDDEN || state == VolumeState.DRAGGING) return
        state = VolumeState.DISMISSING
        visSpring.target = 0f
        circleSpring.target = 0f
        dropUpSpring.target = 0f
        dropDownSpring.target = 0f
        if (cfg.openAnimStyle == PrefsConfig.OPEN_ELASTIC_ACCORDION ||
            cfg.openAnimStyle == PrefsConfig.OPEN_BEZEL_MORPH
        ) {
            morphSpring.target = 0.25f
        } else if (cfg.openAnimStyle == PrefsConfig.OPEN_ANGLED_IOS26) {
            skewSpring.target = 0.85f
        }
        ensureAnimating()
    }

    private fun forceHideImmediate() {
        handler.removeCallbacks(collapseRunnable)         heldKeyCode = 0
        heldDirection = 0
        handler.removeCallbacks(keyRepeatRunnable)
        
        handler.removeCallbacks(dismissRunnable)
        handler.removeCallbacks(circleShowRunnable)
        handler.removeCallbacks(dropUpReleaseRunnable)
        handler.removeCallbacks(dropDownReleaseRunnable)
        stopChoreographer()
        state = VolumeState.HIDDEN
        expandSpring.snapTo(0f)
        visSpring.snapTo(0f)
        circleSpring.snapTo(0f)
        dropUpSpring.snapTo(0f)
        dropDownSpring.snapTo(0f)
        stretchSpring.snapTo(0f)
        pulseSpring.snapTo(0f)
        iconBounceSpring.snapTo(0f)
        parallaxSpring.snapTo(0f)
        morphSpring.snapTo(1f)
        skewSpring.snapTo(0f)
        glideSpring.snapTo(0f)
        barView?.waveVel = 0f
        setOverlayVisibility(View.GONE)
    }

    private fun stepPhysics(dt: Float): Boolean {
        val expanding = state == VolumeState.EXPANDED || state == VolumeState.DRAGGING
        val spec = UiMath.springSpecFor(cfg, expanding)

        var busy = false
        if (expandSpring.step(dt, spec.expK, spec.expZ)) busy = true
        if (visSpring.step(dt, spec.visK, spec.visZ)) busy = true
        if (volSpring.step(dt, spec.volK, spec.volZ)) busy = true
        if (dropUpSpring.step(dt, 420f, 0.78f)) busy = true
        if (dropDownSpring.step(dt, 420f, 0.78f)) busy = true
        if (stretchSpring.step(dt, 310f, 0.64f)) busy = true
        if (pulseSpring.step(dt, 440f, 0.62f)) busy = true
        if (iconBounceSpring.step(dt, 360f, 0.56f)) busy = true
        if (parallaxSpring.step(dt, 280f, 0.70f)) busy = true
        if (morphSpring.step(dt, spec.expK * 0.92f, spec.expZ)) busy = true
        if (skewSpring.step(dt, 300f, 0.72f)) busy = true
        if (glideSpring.step(dt, 290f, 0.78f)) busy = true
        if (circleSpring.step(dt, 340f, 0.76f)) busy = true

        // Sivi dalga hiz hesabi
        val volVel = (volSpring.value - prevVolVal) / dt.coerceAtLeast(0.001f)
        prevVolVal = volSpring.value
        val bar = barView
        if (bar != null) {
            bar.waveVel = UiMath.lerp(bar.waveVel, volVel.coerceIn(-4f, 4f), (dt * 14f).coerceIn(0f, 1f))
            if (abs(bar.waveVel) > 0.04f) {
                wavePhase += dt * 11f
                busy = true
            } else {
                bar.waveVel = 0f
            }
        }
        return busy
    }

    private fun syncViews() {
        barView?.let { v ->
            v.expandVal = expandSpring.value
            v.visVal = visSpring.value
            v.volumeNorm = volSpring.value
            v.stretchVal = stretchSpring.value
            v.pulseVal = pulseSpring.value
            v.iconBounceVal = iconBounceSpring.value
            v.parallaxVal = parallaxSpring.value
            v.wavePhase = wavePhase
            v.verticalMorphVal = morphSpring.value
            v.skewVal = skewSpring.value
            v.glideOffsetPx = glideSpring.value
            v.isCollapsedState = state == VolumeState.COLLAPSED_PILL
            v.invalidate()
        }
        dropView?.let { d ->
            d.upAmount = dropUpSpring.value
            d.downAmount = dropDownSpring.value
            d.invalidate()
        }
        circleView?.let { c ->
            c.revealProgress = circleSpring.value * visSpring.value
            c.invalidate()
        }
    }

    private fun ensureAnimating() {
        if (!frameRunning) {
            frameRunning = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun stopChoreographer() {
        frameRunning = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun handleCircleTap() {
        fireHaptic(strong = false)
        scheduleTimers()
        when (cfg.circleAction) {
            PrefsConfig.CIRCLE_ACTION_RINGER_CYCLE -> cycleRingerMode()
            PrefsConfig.CIRCLE_ACTION_SOUND_SETTINGS -> {
                try {
                    val i = Intent(Settings.ACTION_SOUND_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(i)
                } catch (_: Throwable) {}
            }
            PrefsConfig.CIRCLE_ACTION_SOUND_ASSISTANT -> {
                val intent = packageManager.getLaunchIntentForPackage("com.samsung.android.soundassistant")
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { startActivity(intent) } catch (_: Throwable) {}
                } else {
                    openSystemVolumePanel()
                }
            }
            else -> openSystemVolumePanel()
        }
    }

    private fun cycleRingerMode() {
        val current = safeRingerMode()
        val next = when (current) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        if (next == AudioManager.RINGER_MODE_SILENT && !hasDndAccess()) {
            Toast.makeText(this, "Sessiz mod için Rahatsız Etmeyin izni gerekli", Toast.LENGTH_SHORT).show()
            try {
                val i = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
            } catch (_: Throwable) {}
            return
        }
        try {
            audioManager.ringerMode = next
        } catch (_: Throwable) {}
        val updated = safeRingerMode()
        circleView?.let {
            it.ringerMode = updated
            it.invalidate()
        }
        val label = when (updated) {
            AudioManager.RINGER_MODE_VIBRATE -> "Titreşim"
            AudioManager.RINGER_MODE_SILENT -> "Sessiz"
            else -> "Sesli"
        }
        Toast.makeText(this, "Zil Modu: $label", Toast.LENGTH_SHORT).show()
    }

    private fun hasDndAccess(): Boolean {
        return try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.isNotificationPolicyAccessGranted
        } catch (_: Throwable) {
            false
        }
    }

    private fun openSystemVolumePanel() {
        try {
            audioManager.adjustStreamVolume(activeStream, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
        } catch (_: Throwable) {}
    }

    private fun fireHaptic(strong: Boolean) {
        try {
            val amp = ((if (strong) 220f else 110f) * (cfg.hapticsIntensityPct / 100f))
                .roundToInt().coerceIn(20, 255)
            val dur = if (strong) 22L else 11L
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(dur, amp))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(dur)
            }
        } catch (_: Throwable) {}
    }

    private fun applyCutoutMode(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    @Suppress("RtlHardcoded")
    private fun createOverlayViews() {
        val realH = UiMath.getRealScreenHeightPx(this)
        val type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        dropView = BezelDropView(this).apply { visibility = View.GONE }
        dropLp = WindowManager.LayoutParams(
            UiMath.dp(this, 36f).roundToInt(),
            realH,
            type,
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            applyCutoutMode(this)
        }

        barView = VolumeOverlayView(this, object : VolumeOverlayView.InteractionListener {
            override fun onExpandRequested() {
                state = VolumeState.EXPANDED
                expandSpring.target = 1f
                if (cfg.circleEnabled) circleSpring.target = 1f
                barView?.isCollapsedState = false
                scheduleTimers()
                ensureAnimating()
            }

            override fun onDragStart() {
                activeStream = resolveTargetStream()
                state = VolumeState.DRAGGING
                handler.removeCallbacks(collapseRunnable)
                handler.removeCallbacks(dismissRunnable)
                dragAccumNorm = volSpring.target
                lastDragHapticStep = audioManager.getStreamVolume(activeStream)
            }

            override fun onDragDelta(deltaNorm: Float) {
                dragAccumNorm = (dragAccumNorm + deltaNorm).coerceIn(0f, 1f)
                volSpring.target = dragAccumNorm
                val maxVol = audioManager.getStreamMaxVolume(activeStream).coerceAtLeast(1)
                val targetStep = (dragAccumNorm * maxVol).roundToInt().coerceIn(0, maxVol)
                if (targetStep != lastDragHapticStep) {
                    try {
                        audioManager.setStreamVolume(activeStream, targetStep, 0)
                    } catch (_: Throwable) {}
                    if (cfg.hapticsEnabled && cfg.hapticsMode == PrefsConfig.HAPTICS_ALL_STEPS) {
                        fireHaptic(strong = targetStep == 0 || targetStep == maxVol)
                    }
                    lastDragHapticStep = targetStep
                }
                ensureAnimating()
            }

            override fun onDragEnd() {
                state = VolumeState.EXPANDED
                scheduleTimers()
            }
        }).apply { visibility = View.GONE }

        barLp = WindowManager.LayoutParams(
            UiMath.dp(this, 88f).roundToInt(),
            UiMath.dp(this, 210f).roundToInt(),
            type,
            baseFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            applyCutoutMode(this)
        }

        circleView = BridgeCircleView(this) { handleCircleTap() }.apply { visibility = View.GONE }
        circleLp = WindowManager.LayoutParams(
            UiMath.dp(this, 56f).roundToInt(),
            UiMath.dp(this, 56f).roundToInt(),
            type,
            baseFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            applyCutoutMode(this)
        }

        try {
            wm.addView(dropView, dropLp)
            wm.addView(barView, barLp)
            wm.addView(circleView, circleLp)
        } catch (_: Throwable) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && blurListener != null) {
            try {
                blurEnabledOnWindow = wm.isCrossWindowBlurEnabled
                wm.addCrossWindowBlurEnabledListener(mainExecutor, blurListener)
            } catch (_: Throwable) {}
        }
    }

    private fun removeOverlayViews() {
        listOf(dropView, barView, circleView).forEach { v ->
            if (v != null && v.windowToken != null) {
                try { wm.removeView(v) } catch (_: Throwable) {}
            }
        }
        dropView = null
        barView = null
        circleView = null
    }

    private fun setOverlayVisibility(vis: Int) {
        if (vis == View.VISIBLE) {
            if (cfg.dropsEnabled || calibrationActive) dropView?.visibility = View.VISIBLE
            barView?.visibility = View.VISIBLE
            if (cfg.circleEnabled) circleView?.visibility = View.VISIBLE
        } else {
            if (!calibrationActive) dropView?.visibility = View.GONE
            barView?.visibility = View.GONE
            circleView?.visibility = View.GONE
        }
    }

    private fun updateCalibrationPreview() {
        dropView?.let {
            it.calibrationPreview = calibrationActive
            it.visibility = if (calibrationActive || (cfg.dropsEnabled && state != VolumeState.HIDDEN)) {
                View.VISIBLE
            } else {
                View.GONE
            }
            it.invalidate()
        }
    }

    private fun isBarDarkNow(): Boolean {
        return when (cfg.barThemeMode) {
            PrefsConfig.BAR_THEME_DARK -> true
            PrefsConfig.BAR_THEME_LIGHT -> false
            else -> {
                val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                night == Configuration.UI_MODE_NIGHT_YES
            }
        }
    }

    private fun applyConfigToViews() {
        val isDark = isBarDarkNow()
        val isRight = cfg.side == PrefsConfig.SIDE_RIGHT

        dropView?.let { d ->
            d.isRightSide = isRight
            d.screenHeightPx = UiMath.getRealScreenHeightPx(this)
            d.upYPercent = cfg.dropUpYPercent
            d.downYPercent = cfg.dropDownYPercent
            d.extensionPx = UiMath.dp(this, cfg.dropExtensionDp.toFloat())
            d.thicknessPx = UiMath.dp(this, cfg.dropThicknessDp.toFloat())
            d.contourEnabled = cfg.dropContourEnabled
            d.contourColor = cfg.dropContourColor
            d.contourAlphaPct = cfg.dropContourAlphaPct
            d.invalidate()
        }

        barView?.let { b ->
            b.isRightSide = isRight
            b.edgeMarginPx = UiMath.dp(this, cfg.edgeMarginDp.toFloat())
            b.barHeightPx = UiMath.dp(this, cfg.barHeightDp.toFloat())
            b.expandedWidthPx = UiMath.dp(this, cfg.expandedWidthDp.toFloat())
            b.collapsedWidthPx = UiMath.dp(this, cfg.collapsedWidthDp.toFloat())
            b.cornerRadiusPx = UiMath.dp(this, cfg.cornerRadiusDp.toFloat())
            b.openAnimStyle = cfg.openAnimStyle
            b.openAnchor = cfg.openAnchor
            b.isBarDark = isDark
            b.fillTopColor = UiMath.accentFillTopColor(cfg, isDark)
            b.fillBottomColor = UiMath.accentFillBottomColor(cfg, isDark)
            b.trackBaseColor = UiMath.trackBaseColor(cfg, isDark)
            b.fillOpacityPct = cfg.fillOpacityPct
            b.displayMode = cfg.displayMode
            b.iconTransitionMode = cfg.iconTransitionMode
            b.blurActive = cfg.blurEnabled && blurEnabledOnWindow
            b.blurTintAlphaPct = cfg.blurTintAlphaPct
            b.matteOpacityPct = cfg.matteOpacityPct
            b.grainEnabled = cfg.grainEnabled
            b.grainStrengthPct = cfg.grainStrengthPct
            b.liquidWaveEnabled = cfg.liquidWaveEnabled
            b.waveStrengthPct = cfg.waveStrengthPct
            b.gradientFillEnabled = cfg.gradientFillEnabled
            b.edgeHighlight = cfg.blurEdgeHighlight
            b.touchDragEnabled = cfg.touchDragEnabled
            b.invalidate()
        }

        circleView?.let { c ->
            c.circleSizePx = UiMath.dp(this, cfg.circleSizeDp.toFloat())
            c.isBarDark = isDark
            c.actionType = cfg.circleAction
            c.matteOpacityPct = cfg.matteOpacityPct
            c.edgeHighlight = cfg.blurEdgeHighlight
            c.grainEnabled = cfg.grainEnabled
            c.grainStrengthPct = cfg.grainStrengthPct
            c.trackBaseColor = UiMath.trackBaseColor(cfg, isDark)
            c.ringerMode = safeRingerMode()
            c.invalidate()
        }

        updateWindowLayouts()
    }

        @Suppress("RtlHardcoded")
    private fun updateWindowLayouts() {
        val h = UiMath.getRealScreenHeightPx(this)
        val isRight = cfg.side == PrefsConfig.SIDE_RIGHT
        // Donanim ses tuslarina fiziksel hiza icin LEFT/RIGHT kullanilir
        val horizGravity = if (isRight) Gravity.RIGHT else Gravity.LEFT

        // Guvenli dikey sinirlar (durum cubugu/cutout ve alt navigasyon cubugu payi)
        var safeTop = UiMath.dp(this, 24f).roundToInt()
        var safeBottomPad = UiMath.dp(this, 24f).roundToInt()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val ins = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout()
                )
                safeTop = max(safeTop, ins.top + UiMath.dp(this, 8f).roundToInt())
                safeBottomPad = max(safeBottomPad, ins.bottom + UiMath.dp(this, 8f).roundToInt())
            } catch (_: Throwable) {}
        }

        val barPadY = UiMath.dp(this, 14f).roundToInt()
        val barH = UiMath.dp(this, cfg.barHeightDp.toFloat()).roundToInt()
        val cSize = UiMath.dp(this, cfg.circleSizeDp.toFloat()).roundToInt()
        val cGap = UiMath.dp(this, cfg.circleGapDp.toFloat()).roundToInt()
        val cWin = cSize + UiMath.dp(this, 18f).roundToInt()

        // Kopru dairesi aciksa onun boyunu da toplam yukseklige dahil et ki alttan tasmasin
        val totalVisualH = barH + if (cfg.circleEnabled) (cGap + cSize) else 0
        val desiredTopY = (h * (cfg.barTopPercent / 100f)).roundToInt()
        val maxTopY = (h - safeBottomPad - totalVisualH).coerceAtLeast(safeTop)
        val topY = desiredTopY.coerceIn(safeTop, maxTopY)

        dropLp?.let { lp ->
            lp.gravity = Gravity.TOP or horizGravity
            lp.width = UiMath.dp(this, (cfg.dropExtensionDp + 18).toFloat()).roundToInt()
            lp.height = h
            applyCutoutMode(lp)
            dropView?.let { v ->
                if (v.windowToken != null) {
                    try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                }
            }
        }

        val barWinH = barH + barPadY * 2
        val barWinW = UiMath.dp(this, (cfg.expandedWidthDp + cfg.edgeMarginDp + 28).toFloat()).roundToInt()

        barLp?.let { lp ->
            lp.gravity = Gravity.TOP or horizGravity
            lp.y = (topY - barPadY).coerceAtLeast(0)
            lp.width = barWinW
            lp.height = barWinH
            applyCutoutMode(lp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (cfg.blurEnabled && blurEnabledOnWindow) {
                    lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                    lp.blurBehindRadius = UiMath.dp(this, cfg.blurRadiusDp.toFloat()).roundToInt()
                } else {
                    lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                    lp.blurBehindRadius = 0
                }
            }
            barView?.let { v ->
                if (v.windowToken != null) {
                    try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                }
            }
        }

        val barCenterXOffset = UiMath.dp(this, cfg.edgeMarginDp + cfg.expandedWidthDp * 0.5f).roundToInt()

        circleLp?.let { lp ->
            lp.gravity = Gravity.TOP or horizGravity
            lp.width = cWin
            lp.height = cWin
            lp.x = (barCenterXOffset - cWin / 2).coerceAtLeast(0)
            lp.y = (topY + barH + cGap - UiMath.dp(this, 9f).roundToInt())
                .coerceIn(0, (h - cWin).coerceAtLeast(0))
            applyCutoutMode(lp)
            circleView?.let { v ->
                if (v.windowToken != null) {
                    try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                }
            }
        }
    }

        val cSize = UiMath.dp(this, cfg.circleSizeDp.toFloat()).roundToInt()
        val cGap = UiMath.dp(this, cfg.circleGapDp.toFloat()).roundToInt()
        val cWin = cSize + UiMath.dp(this, 18f).roundToInt()
        val barCenterXOffset = UiMath.dp(this, cfg.edgeMarginDp + cfg.expandedWidthDp * 0.5f).roundToInt()

        circleLp?.let { lp ->
            lp.gravity = Gravity.TOP or horizGravity
            lp.width = cWin
            lp.height = cWin
            lp.x = (barCenterXOffset - cWin / 2).coerceAtLeast(0)
            lp.y = (topY + UiMath.dp(this, cfg.barHeightDp.toFloat()).roundToInt() + cGap - UiMath.dp(this, 9f).roundToInt()).coerceAtLeast(0)
            applyCutoutMode(lp)
            circleView?.let { v ->
                if (v.windowToken != null) {
                    try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun reloadConfig() {
        if (!initialized) return
        cfg = store.load()
        applyConfigToViews()
        updateCalibrationPreview()
        if (!cfg.enabled) forceHideImmediate()
    }

    private fun registerReceivers() {
        val sf = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        val cf = IntentFilter().apply {
            addAction(ACTION_RELOAD_CONFIG)
            addAction(ACTION_PREVIEW_TRIGGER)
            addAction(ACTION_CALIBRATION_PREVIEW)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, sf, Context.RECEIVER_NOT_EXPORTED)
                registerReceiver(configReceiver, cf, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, sf)
                registerReceiver(configReceiver, cf)
            }
            receiversRegistered = true
        } catch (_: Throwable) {
            receiversRegistered = false
        }
    }

    private fun unregisterReceiversSafe() {
        if (!receiversRegistered) return
        try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        try { unregisterReceiver(configReceiver) } catch (_: Throwable) {}
        receiversRegistered = false
    }

    companion object {
        const val ACTION_RELOAD_CONFIG = "com.iosvolume.control.RELOAD_CONFIG"
        const val ACTION_PREVIEW_TRIGGER = "com.iosvolume.control.PREVIEW_TRIGGER"
        const val ACTION_CALIBRATION_PREVIEW = "com.iosvolume.control.CALIBRATION_PREVIEW"
        const val EXTRA_DIRECTION = "direction"
        const val EXTRA_ENABLED = "enabled"

        @Volatile
        private var instanceRef: WeakReference<VolumeAccessibilityService>? = null

        fun isRunning(): Boolean = instanceRef?.get() != null
    }
}

// =========================================================================
// 7. GORSEL REHBER DIYAGRAMLARI (ⓘ IKONU ICIN)
// =========================================================================

private class InfoDiagramView(
    context: Context,
    private val topic: String
) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(22, 22, 26) }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 132, 255) }
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = UiMath.dp(context, 2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dashEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
    private val rect = RectF()
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rawW = MeasureSpec.getSize(widthMeasureSpec)
        val w = if (rawW > 0) rawW else UiMath.dp(context, 240f).roundToInt()
        setMeasuredDimension(w, UiMath.dp(context, 108f).roundToInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, UiMath.dp(context, 16f), UiMath.dp(context, 16f), bgPaint)

        when (topic) {
            "spring" -> {
                path.reset()
                path.moveTo(w * 0.1f, h * 0.72f)
                path.cubicTo(w * 0.25f, h * 0.12f, w * 0.38f, h * 0.85f, w * 0.56f, h * 0.44f)
                path.cubicTo(w * 0.68f, h * 0.24f, w * 0.78f, h * 0.48f, w * 0.90f, h * 0.40f)
                linePaint.color = Color.rgb(10, 132, 255)
                canvas.drawPath(path, linePaint)
                linePaint.color = Color.argb(90, 255, 255, 255)
                linePaint.pathEffect = dashEffect
                canvas.drawLine(w * 0.1f, h * 0.40f, w * 0.9f, h * 0.40f, linePaint)
                linePaint.pathEffect = null
            }
            "drops" -> {
                linePaint.color = Color.argb(120, 255, 255, 255)
                canvas.drawLine(w * 0.68f, h * 0.12f, w * 0.68f, h * 0.88f, linePaint)
                path.reset()
                path.moveTo(w * 0.68f, h * 0.22f)
                path.cubicTo(w * 0.68f, h * 0.34f, w * 0.52f, h * 0.36f, w * 0.52f, h * 0.48f)
                path.cubicTo(w * 0.52f, h * 0.60f, w * 0.68f, h * 0.62f, w * 0.68f, h * 0.74f)
                canvas.drawPath(path, accentPaint)
                canvas.drawCircle(w * 0.34f, h * 0.50f, UiMath.dp(context, 16f), whitePaint)
            }
            else -> {
                val r = UiMath.dp(context, 14f)
                rect.set(w * 0.42f, h * 0.16f, w * 0.58f, h * 0.84f)
                linePaint.color = Color.argb(150, 255, 255, 255)
                canvas.drawRoundRect(rect, r, r, linePaint)
                rect.set(w * 0.42f, h * 0.42f, w * 0.58f, h * 0.84f)
                canvas.drawRoundRect(rect, r, r, accentPaint)
            }
        }
    }
}

// =========================================================================
// 8. CANLI TEST ALANI (UYGULAMA ICI INTERAKTIF ONIZLEME + YAY ANIMASYONU)
// =========================================================================

private class LivePreviewStageView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(26, 255, 255, 255)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(155, 255, 255, 255)
        textSize = UiMath.dp(context, 11.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val rect = RectF()
    private var bgShader: LinearGradient? = null

    private var cfg: PrefsConfig = PrefsConfig()
    private val volSpring = SpringState(0.62f, 0.62f)
    private var prevVolVal = 0.62f
    private var wavePhase = 0f
    private var animRunning = false
    private var lastFrameNs = 0L

    private val barView: VolumeOverlayView = VolumeOverlayView(
        context,
        object : VolumeOverlayView.InteractionListener {
            override fun onExpandRequested() {}
            override fun onDragStart() {
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            override fun onDragDelta(deltaNorm: Float) {
                val next = (volSpring.target + deltaNorm).coerceIn(0f, 1f)
                volSpring.target = next
                startPreviewAnim()
            }
            override fun onDragEnd() {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
    )

    private val previewFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!animRunning) return
            val dt = if (lastFrameNs == 0L) 0.016f
            else ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.045f)
            lastFrameNs = frameTimeNanos

            val spec = UiMath.springSpecFor(cfg, expanding = true)
            var busy = volSpring.step(dt, spec.volK, spec.volZ)
            val volVel = (volSpring.value - prevVolVal) / dt.coerceAtLeast(0.001f)
            prevVolVal = volSpring.value

            barView.volumeNorm = volSpring.value
            barView.waveVel = UiMath.lerp(barView.waveVel, volVel.coerceIn(-4f, 4f), (dt * 14f).coerceIn(0f, 1f))
            if (abs(barView.waveVel) > 0.035f) {
                wavePhase += dt * 11f
                barView.wavePhase = wavePhase
                busy = true
            } else {
                barView.waveVel = 0f
            }

            invalidate()
            if (busy) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                animRunning = false
                lastFrameNs = 0L
            }
        }
    }

    private fun startPreviewAnim() {
        if (!animRunning) {
            animRunning = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(previewFrameCallback)
        }
    }

    private fun stopPreviewAnim() {
        animRunning = false
        Choreographer.getInstance().removeFrameCallback(previewFrameCallback)
    }

    override fun onDetachedFromWindow() {
        stopPreviewAnim()
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = barView.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (handled) parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP -> {
                if (handled) performClick()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return handled
    }

    fun applyConfig(newCfg: PrefsConfig) {
        cfg = newCfg
        val isDark = when (cfg.barThemeMode) {
            PrefsConfig.BAR_THEME_DARK -> true
            PrefsConfig.BAR_THEME_LIGHT -> false
            else -> {
                val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                night == Configuration.UI_MODE_NIGHT_YES
            }
        }
        barView.isBarDark = isDark
        barView.isRightSide = true
        barView.expandVal = 1f
        barView.visVal = 1f
        barView.volumeNorm = volSpring.value
        barView.fillTopColor = UiMath.accentFillTopColor(cfg, isDark)
        barView.fillBottomColor = UiMath.accentFillBottomColor(cfg, isDark)
        barView.trackBaseColor = UiMath.trackBaseColor(cfg, isDark)
        barView.fillOpacityPct = cfg.fillOpacityPct
        barView.displayMode = cfg.displayMode
        barView.iconTransitionMode = cfg.iconTransitionMode
        barView.matteOpacityPct = cfg.matteOpacityPct
        barView.grainEnabled = cfg.grainEnabled
        barView.grainStrengthPct = cfg.grainStrengthPct
        barView.liquidWaveEnabled = cfg.liquidWaveEnabled
        barView.waveStrengthPct = cfg.waveStrengthPct
        barView.gradientFillEnabled = cfg.gradientFillEnabled
        barView.edgeHighlight = cfg.blurEdgeHighlight
        barView.cornerRadiusPx = UiMath.dp(context, cfg.cornerRadiusDp.toFloat())
        barView.barHeightPx = UiMath.dp(context, 118f)
        barView.expandedWidthPx = UiMath.dp(context, min(cfg.expandedWidthDp, 48).toFloat())
        barView.verticalPadPx = UiMath.dp(context, 17f)
        barView.edgeMarginPx = UiMath.dp(context, 18f)
        barView.touchDragEnabled = true
        invalidate()
    }

    fun bumpPreview(delta: Float) {
        volSpring.target = (volSpring.target + delta).coerceIn(0f, 1f)
        barView.waveVel = if (delta >= 0f) 2.4f else -2.4f
        startPreviewAnim()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rawW = MeasureSpec.getSize(widthMeasureSpec)
        val w = if (rawW > 0) rawW else UiMath.dp(context, 300f).roundToInt()
        setMeasuredDimension(w, UiMath.dp(context, 152f).roundToInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            bgShader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                Color.rgb(20, 22, 30),
                Color.rgb(12, 13, 18),
                Shader.TileMode.CLAMP
            )
            val specW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val specH = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
            barView.measure(specW, specH)
            barView.layout(0, 0, w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        bgPaint.shader = bgShader
        canvas.drawRoundRect(rect, UiMath.dp(context, 18f), UiMath.dp(context, 18f), bgPaint)
        bgPaint.shader = null

        canvas.drawCircle(w * 0.18f, h * 0.34f, UiMath.dp(context, 28f), cardPaint)
        canvas.drawCircle(w * 0.38f, h * 0.68f, UiMath.dp(context, 38f), cardPaint)

        canvas.drawText(
            "CANLI ÖNİZLEME  •  %${(volSpring.value * 100f).roundToInt()}",
            UiMath.dp(context, 16f),
            UiMath.dp(context, 26f),
            labelPaint
        )

        barView.draw(canvas)
    }
}

// =========================================================================
// 9. iOS AYARLAR TEMALI ANA EKRAN (MainActivity - ANDROID 17 / ONE UI 9.0)
// =========================================================================

class MainActivity : Activity() {

    private lateinit var store: PrefsStore
    private var cfg: PrefsConfig = PrefsConfig()
    private var scrollView: ScrollView? = null
    private var previewStage: LivePreviewStageView? = null
    private lateinit var rootContainer: LinearLayout

    // onResume sirasinda tum UI'yi yeniden kurmadan canli guncellenen durum satiri
    private var statusSubView: TextView? = null
    private var statusSwitch: Switch? = null
    private var updatingStatusUi = false

    // Tema paleti
    private var bgColor = Color.rgb(12, 12, 14)
    private var cardColor = Color.rgb(24, 24, 28)
    private var textPrimary = Color.WHITE
    private var textSecondary = Color.rgb(160, 160, 168)
    private var dividerColor = Color.argb(28, 255, 255, 255)
    private val iosBlue = Color.rgb(10, 132, 255)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 15-17 edge-to-edge hazirligi (DecorView kurulmadan insetsController cagrilmaz)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { window.setDecorFitsSystemWindows(false) } catch (_: Throwable) {}
        }
        store = PrefsStore(this)
        cfg = store.load()
        computeAppThemePalette()
        buildUi()
        scheduleSystemBarAppearance()
    }

    override fun onResume() {
        super.onResume()
        cfg = store.load()
        refreshAccessibilityStatus()
        previewStage?.applyConfig(cfg)
    }

    private fun computeAppThemePalette() {
        when (cfg.appTheme) {
            PrefsConfig.APP_THEME_AMOLED -> {
                bgColor = Color.BLACK
                cardColor = Color.rgb(18, 18, 20)
                textPrimary = Color.WHITE
                textSecondary = Color.rgb(142, 142, 147)
                dividerColor = Color.argb(34, 255, 255, 255)
            }
            PrefsConfig.APP_THEME_LIGHT -> {
                bgColor = Color.rgb(242, 242, 247)
                cardColor = Color.WHITE
                textPrimary = Color.rgb(28, 28, 30)
                textSecondary = Color.rgb(110, 110, 115)
                dividerColor = Color.argb(24, 0, 0, 0)
            }
            else -> {
                bgColor = Color.rgb(14, 14, 18)
                cardColor = Color.rgb(28, 28, 33)
                textPrimary = Color.WHITE
                textSecondary = Color.rgb(162, 162, 170)
                dividerColor = Color.argb(28, 255, 255, 255)
            }
        }
    }

    private fun scheduleSystemBarAppearance() {
        val decor = window?.decorView ?: return
        decor.post { applySystemBarAppearance() }
    }

    private fun applySystemBarAppearance() {
        try {
            val isLight = cfg.appTheme == PrefsConfig.APP_THEME_LIGHT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val ctrl = window.insetsController
                val appearance = if (isLight) {
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                } else {
                    0
                }
                ctrl?.setSystemBarsAppearance(
                    appearance,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                var sysFlags = window.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                sysFlags = if (isLight) {
                    sysFlags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                } else {
                    sysFlags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    sysFlags = if (isLight) {
                        sysFlags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    } else {
                        sysFlags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    }
                }
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = sysFlags
            }

            // API 35+ (Android 15/16/17) uzerinde sistem cubuklari otomatik seffaf/edge-to-edge olur
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                window.statusBarColor = bgColor
                @Suppress("DEPRECATION")
                window.navigationBarColor = bgColor
            }
        } catch (_: Throwable) {}
    }

    private fun updateCfg(newCfg: PrefsConfig, rebuild: Boolean = false) {
        cfg = newCfg
        store.save(cfg)
        previewStage?.applyConfig(cfg)
        sendBroadcast(Intent(VolumeAccessibilityService.ACTION_RELOAD_CONFIG).setPackage(packageName))
        if (rebuild) {
            computeAppThemePalette()
            buildUi()
            scheduleSystemBarAppearance()
        }
    }

    private fun refreshAccessibilityStatus() {
        val running = isAccessibilityEnabled()
        statusSubView?.text = if (running) "Aktif — tuşlar yakalanıyor" else "Kapalı — açmak için dokun"
        val sw = statusSwitch ?: return
        updatingStatusUi = true
        sw.isChecked = running
        sw.trackTintList = ColorStateList.valueOf(if (running) iosBlue else Color.rgb(90, 90, 96))
        updatingStatusUi = false
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Throwable) {
            Toast.makeText(this, "Erişilebilirlik ayarları açılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildUi() {
        val prevScrollY = scrollView?.scrollY ?: 0

        val basePadH = UiMath.dp(this, 16f).roundToInt()
        val basePadTop = UiMath.dp(this, 18f).roundToInt()
        val basePadBot = UiMath.dp(this, 36f).roundToInt()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            isFillViewport = true
            clipToPadding = false
        }
        scrollView = scroll

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, basePadTop, basePadH, basePadBot)
        }
        scroll.addView(rootContainer)

        // Android 15-17 / One UI 9.0 kamera deligi ve navigasyon cubugu guvenli bosluklari
        scroll.setOnApplyWindowInsetsListener { _, insets ->
            val insLeft: Int
            val insTop: Int
            val insRight: Int
            val insBottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                insLeft = sys.left
                insTop = sys.top
                insRight = sys.right
                insBottom = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                insLeft = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                insTop = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                insRight = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                insBottom = insets.systemWindowInsetBottom
            }
            rootContainer.setPadding(
                basePadH + insLeft,
                basePadTop + insTop,
                basePadH + insRight,
                basePadBot + insBottom
            )
            insets
        }

        // Baslik
        rootContainer.addView(TextView(this).apply {
            text = "iOS Volume"
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textPrimary)
        })
        rootContainer.addView(TextView(this).apply {
            text = "${PrefsConfig.APP_VERSION}  •  Fizik & Tasarım Kontrol Merkezi"
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, UiMath.dp(this@MainActivity, 2f).roundToInt(), 0, UiMath.dp(this@MainActivity, 14f).roundToInt())
        })

        // Servis durumu karti
        val statusCard = makeCard()
        val running = isAccessibilityEnabled()
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiMath.dp(this@MainActivity, 4f).roundToInt(), 0, UiMath.dp(this@MainActivity, 4f).roundToInt())
            setOnClickListener { openAccessibilitySettings() }
        }
        val statusTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTexts.addView(TextView(this).apply {
            text = "Erişilebilirlik Servisi"
            textSize = 15f
            setTextColor(textPrimary)
        })
        val subTv = TextView(this).apply {
            text = if (running) "Aktif — tuşlar yakalanıyor" else "Kapalı — açmak için dokun"
            textSize = 12f
            setTextColor(textSecondary)
        }
        statusSubView = subTv
        statusTexts.addView(subTv)

        val swStatus = Switch(this).apply {
            isChecked = running
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList.valueOf(if (running) iosBlue else Color.rgb(90, 90, 96))
            setOnCheckedChangeListener { _, _ ->
                if (updatingStatusUi) return@setOnCheckedChangeListener
                refreshAccessibilityStatus()
                openAccessibilitySettings()
            }
        }
        statusSwitch = swStatus
        statusRow.addView(statusTexts)
        statusRow.addView(swStatus)
        statusCard.addView(statusRow)

        addDivider(statusCard)
        statusCard.addView(makeSwitchRow("iOS Ses Barını Etkinleştir", "Sistem barı yerine özel fizik barı", cfg.enabled) { on ->
            updateCfg(cfg.copy(enabled = on))
        })
        rootContainer.addView(statusCard)

        // Canli test alani
        addSectionHeader("CANLI TEST ALANI", null)
        val stageCard = makeCard()
        previewStage = LivePreviewStageView(this).apply { applyConfig(cfg) }
        stageCard.addView(previewStage)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiMath.dp(this@MainActivity, 10f).roundToInt(), 0, 0)
        }
        btnRow.addView(makeActionButton("Ses −", 1f) {
            previewStage?.bumpPreview(-0.15f)
            sendBroadcast(
                Intent(VolumeAccessibilityService.ACTION_PREVIEW_TRIGGER)
                    .setPackage(packageName)
                    .putExtra(VolumeAccessibilityService.EXTRA_DIRECTION, AudioManager.ADJUST_LOWER)
            )
        })
        btnRow.addView(makeSpacer(8))
        btnRow.addView(makeActionButton("Ses +", 1f) {
            previewStage?.bumpPreview(0.15f)
            sendBroadcast(
                Intent(VolumeAccessibilityService.ACTION_PREVIEW_TRIGGER)
                    .setPackage(packageName)
                    .putExtra(VolumeAccessibilityService.EXTRA_DIRECTION, AudioManager.ADJUST_RAISE)
            )
        })
        stageCard.addView(btnRow)
        rootContainer.addView(stageCard)

        // Yay fizigi & acilis animasyonu
        addSectionHeader("YAY FİZİĞİ & AÇILIŞ", "spring")
        val animCard = makeCard()
        animCard.addView(makeSegmentRow(
            "Fizik Profili",
            listOf("iOS", "Seri", "Yumuşak", "Yaylı", "Sıvı", "Özel"),
            cfg.animProfile
        ) { idx ->
            val toggleCustom = (cfg.animProfile == PrefsConfig.PROFILE_CUSTOM) != (idx == PrefsConfig.PROFILE_CUSTOM)
            updateCfg(cfg.copy(animProfile = idx), rebuild = toggleCustom)
        })

        if (cfg.animProfile == PrefsConfig.PROFILE_CUSTOM) {
            addDivider(animCard)
            animCard.addView(makeSliderRow("Sertlik (Stiffness)", cfg.customStiffness, 120, 600, "") { v ->
                updateCfg(cfg.copy(customStiffness = v))
            })
            animCard.addView(makeSliderRow("Sönümleme (Damping)", cfg.customDampingPct, 35, 110, "%") { v ->
                updateCfg(cfg.copy(customDampingPct = v))
            })
            animCard.addView(makeSliderRow("Açılış Hızı", cfg.customOpenSpeedPct, 50, 160, "%") { v ->
                updateCfg(cfg.copy(customOpenSpeedPct = v))
            })
            animCard.addView(makeSliderRow("Sekme Gücü", cfg.customBounceAmtPct, 0, 100, "%") { v ->
                updateCfg(cfg.copy(customBounceAmtPct = v))
            })
        }

        addDivider(animCard)
        animCard.addView(makeSegmentRow(
            "Açılış Animasyonu",
            listOf("Standart", "Bounce", "iOS 26", "Morph", "Akordeon", "Süzül"),
            cfg.openAnimStyle
        ) { idx -> updateCfg(cfg.copy(openAnimStyle = idx)) })
        addDivider(animCard)
        animCard.addView(makeSegmentRow(
            "Çıkış Noktası",
            listOf("Üst", "Orta", "Alt"),
            cfg.openAnchor
        ) { idx -> updateCfg(cfg.copy(openAnchor = idx)) })
        addDivider(animCard)
        animCard.addView(makeSwitchRow("Sınır Esnemesi", "0% / 100% ucunda mikro lastik tepki", cfg.stretchEnabled) { on ->
            updateCfg(cfg.copy(stretchEnabled = on))
        })
        animCard.addView(makeSwitchRow("Sıvı Dalga Efekti", "Hızlı değişimde yüzey dalgalanması", cfg.liquidWaveEnabled) { on ->
            updateCfg(cfg.copy(liquidWaveEnabled = on))
        })
        rootContainer.addView(animCard)

        // Gorunum & renk
        addSectionHeader("GÖRÜNÜM & MAT CAM", "visual")
        val visCard = makeCard()
        visCard.addView(makeSegmentRow(
            "Bar Teması",
            listOf("Otomatik", "Koyu", "Açık"),
            cfg.barThemeMode
        ) { idx -> updateCfg(cfg.copy(barThemeMode = idx)) })
        addDivider(visCard)
        visCard.addView(makeSegmentRow(
            "Vurgu Rengi",
            listOf("Beyaz", "Mavi", "Zümrüt", "Turuncu", "Mor", "Titanyum", "Obsidyen"),
            cfg.accentPreset
        ) { idx -> updateCfg(cfg.copy(accentPreset = idx, useCustomColors = false)) })
        addDivider(visCard)
        visCard.addView(makeSegmentRow(
            "İkon Geçişi",
            listOf("Keskin", "Gradyan"),
            cfg.iconTransitionMode
        ) { idx -> updateCfg(cfg.copy(iconTransitionMode = idx)) })
        addDivider(visCard)
        visCard.addView(makeSwitchRow("Grenli Mat Cam", "Blur olmadan buzlu cam dokusu", cfg.grainEnabled) { on ->
            updateCfg(cfg.copy(grainEnabled = on))
        })
        visCard.addView(makeSliderRow("Mat Opaklık", cfg.matteOpacityPct, 30, 98, "%") { v ->
            updateCfg(cfg.copy(matteOpacityPct = v))
        })
        visCard.addView(makeSliderRow("Köşe Yarıçapı", cfg.cornerRadiusDp, 10, 34, "dp") { v ->
            updateCfg(cfg.copy(cornerRadiusDp = v))
        })
        rootContainer.addView(visCard)

        // Cerceve damla efekti & kopru dairesi
        addSectionHeader("DAMLA EFEKTİ & KÖPRÜ DAİRESİ", "drops")
        val extraCard = makeCard()
        extraCard.addView(makeSwitchRow("Çerçeve Damla Efekti", "Tuş hizasında siyah sıvı çıkıntı", cfg.dropsEnabled) { on ->
            updateCfg(cfg.copy(dropsEnabled = on))
        })
        extraCard.addView(makeSwitchRow("Damla Kontürü", "İnce dış çizgi vurgusu", cfg.dropContourEnabled) { on ->
            updateCfg(cfg.copy(dropContourEnabled = on))
        })
        extraCard.addView(makeSliderRow("Ses Açma Y Konumu", cfg.dropUpYPercent, 10, 75, "%") { v ->
            updateCfg(cfg.copy(dropUpYPercent = v))
        })
        extraCard.addView(makeSliderRow("Ses Kısma Y Konumu", cfg.dropDownYPercent, 10, 82, "%") { v ->
            updateCfg(cfg.copy(dropDownYPercent = v))
        })
        addDivider(extraCard)
        extraCard.addView(makeSwitchRow("Köprü Dairesi", "Bar altında hızlı aksiyon dairesi", cfg.circleEnabled) { on ->
            updateCfg(cfg.copy(circleEnabled = on))
        })
        extraCard.addView(makeSegmentRow(
            "Daire Aksiyonu",
            listOf("Panel", "Asistan", "Zil Modu", "Ayarlar"),
            cfg.circleAction
        ) { idx -> updateCfg(cfg.copy(circleAction = idx)) })
        rootContainer.addView(extraCard)

        // Uygulama temasi & JSON yedek
        addSectionHeader("UYGULAMA & YEDEK", null)
        val sysCard = makeCard()
        sysCard.addView(makeSegmentRow(
            "Arayüz Teması",
            listOf("AMOLED", "Grafit", "Açık"),
            cfg.appTheme
        ) { idx -> updateCfg(cfg.copy(appTheme = idx), rebuild = true) })
        addDivider(sysCard)
        val ioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiMath.dp(this@MainActivity, 8f).roundToInt(), 0, UiMath.dp(this@MainActivity, 4f).roundToInt())
        }
        ioRow.addView(makeActionButton("JSON Kopyala", 1f) {
            val json = store.exportJson(cfg)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("iOS Volume Config", json))
            Toast.makeText(this, "Ayarlar JSON olarak kopyalandı", Toast.LENGTH_SHORT).show()
        })
        ioRow.addView(makeSpacer(8))
        ioRow.addView(makeActionButton("JSON İçe Aktar", 1f) { showImportDialog() })
        sysCard.addView(ioRow)
        sysCard.addView(makeSpacer(8))
        sysCard.addView(makeActionButton("Varsayılanlara Sıfırla", 0f) {
            val reset = store.reset(cfg.appTheme)
            updateCfg(reset, rebuild = true)
            Toast.makeText(this, "Tüm ayarlar sıfırlandı", Toast.LENGTH_SHORT).show()
        })
        rootContainer.addView(sysCard)

        setContentView(scroll)
        scroll.requestApplyInsets()
        if (prevScrollY > 0) {
            scroll.post { scroll.scrollTo(0, prevScrollY) }
        }
    }

    private fun makeDialogBuilder(): AlertDialog.Builder {
        val themeRes = if (cfg.appTheme == PrefsConfig.APP_THEME_LIGHT) {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        }
        return AlertDialog.Builder(this, themeRes)
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "JSON metnini buraya yapıştır"
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
        }
        makeDialogBuilder()
            .setTitle("JSON İçe Aktar")
            .setView(input)
            .setPositiveButton("Uygula") { _, _ ->
                val restored = store.importJson(input.text?.toString() ?: "", cfg)
                if (restored != null) {
                    updateCfg(restored, rebuild = true)
                    Toast.makeText(this, "Ayarlar geri yüklendi", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Geçersiz JSON formatı", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun showInfoDialog(title: String, topic: String, desc: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = UiMath.dp(this@MainActivity, 16f).roundToInt()
            setPadding(p, p, p, p)
        }
        box.addView(InfoDiagramView(this, topic))
        box.addView(TextView(this).apply {
            text = desc
            textSize = 14f
            setTextColor(textPrimary)
            setPadding(0, UiMath.dp(this@MainActivity, 12f).roundToInt(), 0, 0)
        })
        makeDialogBuilder()
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (VolumeAccessibilityService.isRunning()) return true
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val cn = ComponentName(this, VolumeAccessibilityService::class.java)
        val fullName = cn.flattenToString()
        val shortName = cn.flattenToShortString()
        return enabled.split(':').any {
            it.equals(fullName, ignoreCase = true) || it.equals(shortName, ignoreCase = true)
        }
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val p = UiMath.dp(this@MainActivity, 14f).roundToInt()
        setPadding(p, p, p, p)
        background = GradientDrawable().apply {
            setColor(cardColor)
            cornerRadius = UiMath.dp(this@MainActivity, 18f)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = UiMath.dp(this@MainActivity, 14f).roundToInt()
        }
    }

    private fun addSectionHeader(title: String, infoTopic: String?) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiMath.dp(this@MainActivity, 6f).roundToInt(),
                UiMath.dp(this@MainActivity, 6f).roundToInt(),
                0,
                UiMath.dp(this@MainActivity, 6f).roundToInt()
            )
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textSecondary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (infoTopic != null) {
            row.addView(TextView(this).apply {
                text = "ⓘ"
                textSize = 15f
                setTextColor(iosBlue)
                setPadding(
                    UiMath.dp(this@MainActivity, 8f).roundToInt(),
                    0,
                    UiMath.dp(this@MainActivity, 6f).roundToInt(),
                    0
                )
                setOnClickListener {
                    val desc = when (infoTopic) {
                        "spring" -> "Yay eğrisi: Düşük sönümlemede bar hedefi hafifçe aşar ve yumuşakça geri oturur."
                        "drops" -> "Çerçeve damlası: Ses tuşuna bastığında ekran kenarından çıkan siyah sıvı tepkisidir."
                        else -> "Grenli mat cam: Sistem pencere bulanıklığı kapalı olsa bile buzlu cam dokusu sunar."
                    }
                    showInfoDialog(title, infoTopic, desc)
                }
            })
        }
        rootContainer.addView(row)
    }

    private fun addDivider(parent: LinearLayout) {
        parent.addView(View(this).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                max(1, UiMath.dp(this@MainActivity, 0.7f).roundToInt())
            ).apply {
                topMargin = UiMath.dp(this@MainActivity, 8f).roundToInt()
                bottomMargin = UiMath.dp(this@MainActivity, 8f).roundToInt()
            }
        })
    }

    private fun makeSpacer(dpVal: Int): View = View(this).apply {
        val px = UiMath.dp(this@MainActivity, dpVal.toFloat()).roundToInt()
        layoutParams = LinearLayout.LayoutParams(px, px)
    }

    private fun makeActionButton(label: String, weight: Float, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13.5f
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.WHITE)
        val pV = UiMath.dp(this@MainActivity, 11f).roundToInt()
        setPadding(0, pV, 0, pV)
        background = GradientDrawable().apply {
            setColor(iosBlue)
            cornerRadius = UiMath.dp(this@MainActivity, 12f)
        }
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setOnClickListener { onClick() }
    }

    private fun makeSwitchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiMath.dp(this@MainActivity, 4f).roundToInt(), 0, UiMath.dp(this@MainActivity, 4f).roundToInt())
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(textPrimary)
        })
        texts.addView(TextView(this).apply {
            text = subtitle
            textSize = 12f
            setTextColor(textSecondary)
        })
        val sw = Switch(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList.valueOf(if (checked) iosBlue else Color.rgb(90, 90, 96))
            setOnCheckedChangeListener { _, isChecked ->
                trackTintList = ColorStateList.valueOf(if (isChecked) iosBlue else Color.rgb(90, 90, 96))
                onToggle(isChecked)
            }
        }
        row.setOnClickListener { sw.toggle() }
        row.addView(texts)
        row.addView(sw)
        return row
    }

    private fun makeSliderRow(
        title: String,
        value: Int,
        minVal: Int,
        maxVal: Int,
        unit: String,
        onChanged: (Int) -> Unit
    ): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiMath.dp(this@MainActivity, 6f).roundToInt(), 0, UiMath.dp(this@MainActivity, 2f).roundToInt())
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val valView = TextView(this).apply {
            text = "$value$unit"
            textSize = 13f
            setTextColor(iosBlue)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        top.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        top.addView(valView)

        val seek = SeekBar(this).apply {
            max = (maxVal - minVal).coerceAtLeast(1)
            progress = (value - minVal).coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(iosBlue)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val real = minVal + p
                    valView.text = "$real$unit"
                    if (fromUser) onChanged(real)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        col.addView(top)
        col.addView(seek)
        return col
    }

    private fun makeSegmentRow(
        title: String,
        options: List<String>,
        selected: Int,
        onSelect: (Int) -> Unit
    ): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(textPrimary)
            setPadding(0, 0, 0, UiMath.dp(this@MainActivity, 6f).roundToInt())
        })
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.argb(24, 128, 128, 140))
                cornerRadius = UiMath.dp(this@MainActivity, 10f)
            }
            val p = UiMath.dp(this@MainActivity, 3f).roundToInt()
            setPadding(p, p, p, p)
        }
        val chips = ArrayList<TextView>(options.size)
        var currentSelected = selected

        fun styleChips() {
            chips.forEachIndexed { idx, chip ->
                val active = idx == currentSelected
                chip.setTextColor(if (active) Color.WHITE else textSecondary)
                chip.typeface = Typeface.create(Typeface.DEFAULT, if (active) Typeface.BOLD else Typeface.NORMAL)
                chip.background = if (active) GradientDrawable().apply {
                    setColor(iosBlue)
                    cornerRadius = UiMath.dp(this@MainActivity, 8f)
                } else null
            }
        }

        options.forEachIndexed { idx, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = if (options.size > 5) 10.5f else 12f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(
                    UiMath.dp(this@MainActivity, 4f).roundToInt(),
                    UiMath.dp(this@MainActivity, 7f).roundToInt(),
                    UiMath.dp(this@MainActivity, 4f).roundToInt(),
                    UiMath.dp(this@MainActivity, 7f).roundToInt()
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentSelected != idx) {
                        currentSelected = idx
                        styleChips()
                    }
                    onSelect(idx)
                }
            }
            chips.add(chip)
            bar.addView(chip)
        }
        styleChips()
        col.addView(bar)
        return col
    }
}
