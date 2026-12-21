package com.iosvolume.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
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
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

// ============================================================
// 1. AYARLAR, HAZIR PROFİLLER VE JSON YEDEKLEME
// ============================================================

data class PrefsConfig(
    val enabled: Boolean = true,
    // Konum & Geometri
    val rightSide: Boolean = true,          // Galaxy A56 tuşları sağda
    val edgeMarginDp: Int = 12,
    val pillYPercent: Int = 36,
    val landscapeMode: Int = 1,             // 0: Aynı, 1: İnce şerit, 2: Güvenli kaydır
    // Siyah Bezier Damla (Fiziksel Tuş Hizası)
    val dropsEnabled: Boolean = true,
    val volUpYPercent: Int = 31,
    val volDownYPercent: Int = 41,
    val dropReachDp: Int = 12,
    val dropHeightDp: Int = 44,
    // Görünüm & Cam
    val themeMode: Int = 0,                 // 0: Oto, 1: Koyu, 2: Açık, 3: Saf AMOLED
    val blurEnabled: Boolean = true,
    val blurRadiusPx: Int = 36,
    val rimAlphaPercent: Int = 28,
    val cornerRadiusDp: Int = 23,
    val expandedWidthDp: Int = 50,
    val collapsedWidthDp: Int = 7,
    val pillHeightDp: Int = 168,
    val showSpeakerIcon: Boolean = true,
    val speakerBold: Boolean = false,
    // Bağımsız Samsung Ayar Dairesi
    val circleEnabled: Boolean = true,
    val circleDelayMs: Int = 75,
    val circleSizeDp: Int = 38,
    val circleTarget: Int = 0,              // 0: Samsung Panel, 1: Sound Assistant, 2: Ses Ayarları
    // Fizik & Zamanlayıcı
    val springPreset: Int = 0,              // 0: iOS Dengeli, 1: Ekstra Esnek, 2: Keskin, 3: Özel
    val springStiffness: Int = 360,
    val springDampingRatio: Int = 78,       // 78 -> 0.78f sönümleme
    val rubberBandLevel: Int = 2,           // 0: Kapalı, 1: Hafif, 2: Normal
    val collapseDelayMs: Int = 650,
    val dismissDelayMs: Int = 1850,
    val hapticsMode: Int = 1,               // 0: Kapalı, 1: Uçlar (%0/%100), 2: Her kademe
    // Ses Kanalı & Uygulama Kuralları
    val streamMode: Int = 0,                // 0: Oto (Medya/Arama), 1: Her zaman Medya, 2: Zil
    val appRules: Map<String, Int> = emptyMap() // 1: Hafif Mod (Blur kapalı), 2: Devre dışı
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("enabled", enabled)
        obj.put("rightSide", rightSide)
        obj.put("edgeMarginDp", edgeMarginDp)
        obj.put("pillYPercent", pillYPercent)
        obj.put("landscapeMode", landscapeMode)
        obj.put("dropsEnabled", dropsEnabled)
        obj.put("volUpYPercent", volUpYPercent)
        obj.put("volDownYPercent", volDownYPercent)
        obj.put("dropReachDp", dropReachDp)
        obj.put("dropHeightDp", dropHeightDp)
        obj.put("themeMode", themeMode)
        obj.put("blurEnabled", blurEnabled)
        obj.put("blurRadiusPx", blurRadiusPx)
        obj.put("rimAlphaPercent", rimAlphaPercent)
        obj.put("cornerRadiusDp", cornerRadiusDp)
        obj.put("expandedWidthDp", expandedWidthDp)
        obj.put("collapsedWidthDp", collapsedWidthDp)
        obj.put("pillHeightDp", pillHeightDp)
        obj.put("showSpeakerIcon", showSpeakerIcon)
        obj.put("speakerBold", speakerBold)
        obj.put("circleEnabled", circleEnabled)
        obj.put("circleDelayMs", circleDelayMs)
        obj.put("circleSizeDp", circleSizeDp)
        obj.put("circleTarget", circleTarget)
        obj.put("springPreset", springPreset)
        obj.put("springStiffness", springStiffness)
        obj.put("springDampingRatio", springDampingRatio)
        obj.put("rubberBandLevel", rubberBandLevel)
        obj.put("collapseDelayMs", collapseDelayMs)
        obj.put("dismissDelayMs", dismissDelayMs)
        obj.put("hapticsMode", hapticsMode)
        obj.put("streamMode", streamMode)

        val rulesObj = JSONObject()
        appRules.forEach { (pkg, mode) -> rulesObj.put(pkg, mode) }
        obj.put("appRules", rulesObj)
        return obj.toString(2)
    }

    companion object {
        const val RULE_NORMAL = 0
        const val RULE_LITE = 1
        const val RULE_DISABLE = 2

        fun fromJson(raw: String): PrefsConfig? {
            return try {
                val o = JSONObject(raw)
                val rulesMap = mutableMapOf<String, Int>()
                val ro = o.optJSONObject("appRules")
                if (ro != null) {
                    val keys = ro.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = ro.optInt(k, 0)
                        if (v == RULE_LITE || v == RULE_DISABLE) {
                            rulesMap[k] = v
                        }
                    }
                }
                PrefsConfig(
                    enabled = o.optBoolean("enabled", true),
                    rightSide = o.optBoolean("rightSide", true),
                    edgeMarginDp = o.optInt("edgeMarginDp", 12).coerceIn(2, 40),
                    pillYPercent = o.optInt("pillYPercent", 36).coerceIn(15, 80),
                    landscapeMode = o.optInt("landscapeMode", 1).coerceIn(0, 2),
                    dropsEnabled = o.optBoolean("dropsEnabled", true),
                    volUpYPercent = o.optInt("volUpYPercent", 31).coerceIn(10, 85),
                    volDownYPercent = o.optInt("volDownYPercent", 41).coerceIn(10, 90),
                    dropReachDp = o.optInt("dropReachDp", 12).coerceIn(4, 26),
                    dropHeightDp = o.optInt("dropHeightDp", 44).coerceIn(24, 80),
                    themeMode = o.optInt("themeMode", 0).coerceIn(0, 3),
                    blurEnabled = o.optBoolean("blurEnabled", true),
                    blurRadiusPx = o.optInt("blurRadiusPx", 36).coerceIn(8, 80),
                    rimAlphaPercent = o.optInt("rimAlphaPercent", 28).coerceIn(0, 100),
                    cornerRadiusDp = o.optInt("cornerRadiusDp", 23).coerceIn(10, 34),
                    expandedWidthDp = o.optInt("expandedWidthDp", 50).coerceIn(36, 70),
                    collapsedWidthDp = o.optInt("collapsedWidthDp", 7).coerceIn(4, 14),
                    pillHeightDp = o.optInt("pillHeightDp", 168).coerceIn(110, 240),
                    showSpeakerIcon = o.optBoolean("showSpeakerIcon", true),
                    speakerBold = o.optBoolean("speakerBold", false),
                    circleEnabled = o.optBoolean("circleEnabled", true),
                    circleDelayMs = o.optInt("circleDelayMs", 75).coerceIn(0, 180),
                    circleSizeDp = o.optInt("circleSizeDp", 38).coerceIn(28, 52),
                    circleTarget = o.optInt("circleTarget", 0).coerceIn(0, 2),
                    springPreset = o.optInt("springPreset", 0).coerceIn(0, 3),
                    springStiffness = o.optInt("springStiffness", 360).coerceIn(140, 750),
                    springDampingRatio = o.optInt("springDampingRatio", 78).coerceIn(35, 115),
                    rubberBandLevel = o.optInt("rubberBandLevel", 2).coerceIn(0, 2),
                    collapseDelayMs = o.optInt("collapseDelayMs", 650).coerceIn(250, 2500),
                    dismissDelayMs = o.optInt("dismissDelayMs", 1850).coerceIn(900, 4500),
                    hapticsMode = o.optInt("hapticsMode", 1).coerceIn(0, 2),
                    streamMode = o.optInt("streamMode", 0).coerceIn(0, 2),
                    appRules = rulesMap
                )
            } catch (_: Exception) {
                null
            }
        }

        fun presetIosOriginal(base: PrefsConfig): PrefsConfig = base.copy(
            themeMode = 0,
            blurEnabled = true,
            blurRadiusPx = 36,
            rimAlphaPercent = 28,
            cornerRadiusDp = 23,
            expandedWidthDp = 50,
            collapsedWidthDp = 7,
            pillHeightDp = 168,
            springPreset = 0,
            springStiffness = 360,
            springDampingRatio = 78,
            rubberBandLevel = 2,
            dropsEnabled = true,
            circleEnabled = true,
            circleDelayMs = 75
        )

        fun presetGamingLite(base: PrefsConfig): PrefsConfig = base.copy(
            themeMode = 1,
            blurEnabled = false,
            rimAlphaPercent = 18,
            expandedWidthDp = 42,
            collapsedWidthDp = 6,
            pillHeightDp = 148,
            springPreset = 2,
            springStiffness = 540,
            springDampingRatio = 90,
            rubberBandLevel = 1,
            collapseDelayMs = 450,
            dismissDelayMs = 1200,
            dropsEnabled = false
        )

        fun presetAmoledBlack(base: PrefsConfig): PrefsConfig = base.copy(
            themeMode = 3,
            blurEnabled = false,
            rimAlphaPercent = 35,
            dropsEnabled = true,
            circleEnabled = true,
            springPreset = 0,
            rubberBandLevel = 2
        )
    }
}

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("ios_volume_prefs", Context.MODE_PRIVATE)

    fun load(): PrefsConfig {
        val raw = prefs.getString(KEY_JSON, null) ?: return PrefsConfig()
        return PrefsConfig.fromJson(raw) ?: PrefsConfig()
    }

    fun save(config: PrefsConfig) {
        prefs.edit().putString(KEY_JSON, config.toJson()).apply()
    }

    fun reset(): PrefsConfig {
        val def = PrefsConfig()
        save(def)
        return def
    }

    companion object {
        private const val KEY_JSON = "config_json"
        const val ACTION_RELOAD_PREFS = "com.iosvolume.control.ACTION_RELOAD_PREFS"
        const val ACTION_PREVIEW_SHOW = "com.iosvolume.control.ACTION_PREVIEW_SHOW"
        const val ACTION_PREVIEW_DROP_UP = "com.iosvolume.control.ACTION_PREVIEW_DROP_UP"
        const val ACTION_PREVIEW_DROP_DOWN = "com.iosvolume.control.ACTION_PREVIEW_DROP_DOWN"
        const val ACTION_CALIBRATE_MODE = "com.iosvolume.control.ACTION_CALIBRATE_MODE"
        const val EXTRA_CALIBRATE_ENABLED = "calibrate_enabled"
    }
}

// ============================================================
// 2. DURUM MAKİNESİ (FSM) VE SÖNÜMLÜ YAY FİZİĞİ
// ============================================================

enum class VolumeState {
    HIDDEN,
    EXPANDED,
    COLLAPSED_PILL,
    DRAGGING,
    DISMISSING
}

class SpringState(initial: Float = 0f) {
    var value: Float = initial
    var velocity: Float = 0f
    var target: Float = initial

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun step(dtSec: Float, stiffness: Float, dampingRatio: Float): Boolean {
        val safeDt = dtSec.coerceIn(0.0005f, 0.032f)
        val damping = 2f * dampingRatio * sqrt(stiffness)
        val steps = if (safeDt > 0.016f) 2 else 1
        val h = safeDt / steps
        for (i in 0 until steps) {
            val accel = stiffness * (target - value) - damping * velocity
            velocity += accel * h
            value += velocity * h
        }

        val settled = abs(target - value) < 0.001f && abs(velocity) < 0.005f
        if (settled) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }

    companion object {
        fun paramsFor(cfg: PrefsConfig): Pair<Float, Float> = when (cfg.springPreset) {
            0 -> 360f to 0.78f // iOS Dengeli
            1 -> 290f to 0.56f // Ekstra Esnek
            2 -> 540f to 0.90f // Keskin / Hızlı
            else -> cfg.springStiffness.coerceIn(140, 750).toFloat() to
                (cfg.springDampingRatio.coerceIn(35, 115) / 100f)
        }
    }
}

// ============================================================
// 3. ANA SES BARI (SQUIRCLE, CAM KIRILMASI, ÇİFT-GEÇİŞLİ İKON)
// ============================================================

class VolumeOverlayView(context: Context) : View(context) {

    interface InteractionListener {
        fun onDragStart()
        fun onDragDelta(deltaNorm: Float)
        fun onDragEnd()
    }

    var listener: InteractionListener? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var cfg = PrefsConfig()
    private var isSystemDark = true
    private var isLiteMode = false
    private var expandProgress = 1f
    private var visProgress = 0f
    private var volumeNorm = 0.5f
    private var stretchAmount = 0f
    private var iconPulse = 0f
    private var isLandscape = false

    private val pillPath = Path()
    private val pillRect = RectF()
    private val waveRect = RectF()
    private val speakerPath = Path()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var lastSheenLeft = -1f
    private var lastSheenTop = -1f
    private var lastSheenRight = -1f
    private var lastSheenBottom = -1f
    private var lastSheenDark = true

    private var lastTouchY = 0f
    private var isDragging = false

    fun applyConfig(config: PrefsConfig, dark: Boolean, lite: Boolean, landscape: Boolean) {
        cfg = config
        isSystemDark = dark
        isLiteMode = lite
        isLandscape = landscape
        invalidate()
    }

    fun updateFrame(
        expand: Float,
        visibility: Float,
        volume: Float,
        stretch: Float,
        pulse: Float
    ) {
        expandProgress = expand
        visProgress = visibility
        volumeNorm = volume.coerceIn(0f, 1f)
        stretchAmount = stretch.coerceIn(-1f, 1f)
        iconPulse = pulse.coerceIn(0f, 1f)
        invalidate()
    }

    fun effectivePillHeightPx(): Float {
        val base = dp(cfg.pillHeightDp.toFloat())
        return if (isLandscape && cfg.landscapeMode == 2) base * 0.85f else base
    }

    fun effectiveExpandedWidthPx(): Float = dp(cfg.expandedWidthDp.toFloat())

    private fun resolveDark(): Boolean = when (cfg.themeMode) {
        1, 3 -> true
        2 -> false
        else -> isSystemDark
    }

    override fun onDraw(canvas: Canvas) {
        if (visProgress <= 0.005f || width <= 0 || height <= 0) return

        val clampedExpand = expandProgress.coerceAtLeast(0f)
        val dark = resolveDark()
        val hasBlur = cfg.blurEnabled && !isLiteMode && cfg.themeMode != 3

        val expW = effectiveExpandedWidthPx()
        val colW = dp(cfg.collapsedWidthDp.toFloat())
        val baseH = effectivePillHeightPx()

        val stretchFactor = when (cfg.rubberBandLevel) {
            0 -> 0f
            1 -> 0.038f
            else -> 0.072f
        }
        val absStretch = abs(stretchAmount) * stretchFactor
        val scaleY = 1f + absStretch
        val scaleX = 1f / sqrt(scaleY)

        val currentW = (colW + (expW - colW) * clampedExpand) * scaleX
        val currentH = baseH * scaleY

        val centerY = height * 0.5f
        val extraH = currentH - baseH
        val anchorShiftY = when {
            stretchAmount > 0f -> -extraH * 0.5f
            stretchAmount < 0f -> extraH * 0.5f
            else -> 0f
        }
        val top = centerY - currentH * 0.5f + anchorShiftY
        val bottom = top + currentH

        val sidePad = dp(8f)
        val slideOffset = (1f - visProgress) * dp(18f)
        val right: Float
        val left: Float
        if (cfg.rightSide) {
            right = width - sidePad + slideOffset
            left = right - currentW
        } else {
            left = sidePad - slideOffset
            right = left + currentW
        }

        pillRect.set(left, top, right, bottom)
        val radius = dp(cfg.cornerRadiusDp.toFloat()) *
            (0.45f + 0.55f * clampedExpand.coerceIn(0f, 1f))
        buildSquirclePath(pillPath, pillRect, radius)

        canvas.save()
        val alphaInt = (visProgress.coerceIn(0f, 1f) * 255).toInt()

        if (cfg.themeMode != 3 && clampedExpand > 0.1f) {
            shadowPaint.color = Color.argb((alphaInt * 0.20f * clampedExpand).toInt(), 0, 0, 0)
            canvas.save()
            canvas.translate(0f, dp(3f))
            canvas.drawPath(pillPath, shadowPaint)
            canvas.restore()
        }

        val bgColor: Int
        val fillColor: Int
        val rimBaseAlpha: Int
        val iconOnBg: Int
        val iconOnFill: Int

        when {
            cfg.themeMode == 3 -> {
                bgColor = Color.argb((0.96f * alphaInt).toInt(), 0, 0, 0)
                fillColor = Color.argb(alphaInt, 255, 255, 255)
                rimBaseAlpha = 255
                iconOnBg = Color.argb((0.90f * alphaInt).toInt(), 255, 255, 255)
                iconOnFill = Color.argb((0.90f * alphaInt).toInt(), 18, 18, 20)
            }
            dark -> {
                val bgA = if (hasBlur) 0.52f else 0.78f
                bgColor = Color.argb((bgA * alphaInt).toInt(), 30, 30, 34)
                fillColor = Color.argb((0.94f * alphaInt).toInt(), 255, 255, 255)
                rimBaseAlpha = 255
                iconOnBg = Color.argb((0.88f * alphaInt).toInt(), 255, 255, 255)
                iconOnFill = Color.argb((0.92f * alphaInt).toInt(), 22, 22, 26)
            }
            else -> {
                val bgA = if (hasBlur) 0.58f else 0.84f
                bgColor = Color.argb((bgA * alphaInt).toInt(), 226, 226, 232)
                fillColor = Color.argb((0.97f * alphaInt).toInt(), 255, 255, 255)
                rimBaseAlpha = 180
                iconOnBg = Color.argb((0.72f * alphaInt).toInt(), 28, 28, 32)
                iconOnFill = Color.argb((0.88f * alphaInt).toInt(), 28, 28, 32)
            }
        }

        canvas.save()
        canvas.clipPath(pillPath)

        bgPaint.color = bgColor
        canvas.drawRect(pillRect, bgPaint)

        // Önbellekli dikey ışık kırılması (onDraw içinde GC tahsisi sıfır)
        if (cfg.themeMode != 3) {
            if (pillRect.left != lastSheenLeft || pillRect.top != lastSheenTop ||
                pillRect.right != lastSheenRight || pillRect.bottom != lastSheenBottom ||
                dark != lastSheenDark
            ) {
                lastSheenLeft = pillRect.left
                lastSheenTop = pillRect.top
                lastSheenRight = pillRect.right
                lastSheenBottom = pillRect.bottom
                lastSheenDark = dark
                sheenPaint.shader = LinearGradient(
                    pillRect.left, pillRect.top, pillRect.right, pillRect.bottom,
                    Color.argb(if (dark) 36 else 77, 255, 255, 255),
                    Color.argb(0, 255, 255, 255),
                    Shader.TileMode.CLAMP
                )
            }
            sheenPaint.alpha = alphaInt
            canvas.drawRect(pillRect, sheenPaint)
        }

        val fillTop = pillRect.bottom - pillRect.height() * volumeNorm
        fillPaint.color = fillColor
        canvas.drawRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom, fillPaint)

        val iconAlpha = ((clampedExpand - 0.35f) / 0.65f).coerceIn(0f, 1f)
        if (cfg.showSpeakerIcon && iconAlpha > 0.02f) {
            val iconCx = pillRect.centerX()
            val iconCy = pillRect.bottom - dp(24f)
            val iconScale = iconAlpha * (1f + iconPulse * 0.13f)

            canvas.save()
            canvas.clipRect(pillRect.left, pillRect.top, pillRect.right, fillTop)
            drawSpeakerIcon(canvas, iconCx, iconCy, iconScale, iconOnBg)
            canvas.restore()

            canvas.save()
            canvas.clipRect(pillRect.left, fillTop, pillRect.right, pillRect.bottom)
            drawSpeakerIcon(canvas, iconCx, iconCy, iconScale, iconOnFill)
            canvas.restore()
        }

        canvas.restore()

        if (cfg.rimAlphaPercent > 0) {
            val strokeAlpha = ((cfg.rimAlphaPercent / 100f) * alphaInt * (rimBaseAlpha / 255f)).toInt()
            val rimColor = if (!dark && cfg.themeMode == 2) {
                Color.argb((strokeAlpha * 0.5f).toInt(), 0, 0, 0)
            } else {
                Color.argb(strokeAlpha, 255, 255, 255)
            }
            rimPaint.strokeWidth = dp(0.9f)
            rimPaint.color = rimColor
            canvas.drawPath(pillPath, rimPaint)
        }

        canvas.restore()
    }

    private fun buildSquirclePath(out: Path, r: RectF, desiredRadius: Float) {
        out.reset()
        val hw = r.width() * 0.5f
        val hh = r.height() * 0.5f
        val maxR = min(hw, hh)
        val rad = desiredRadius.coerceIn(0f, maxR)
        val s = min(rad * 1.28f, maxR)
        val handle = s * 0.42f

        out.moveTo(r.left + s, r.top)
        out.lineTo(r.right - s, r.top)
        out.cubicTo(r.right - handle, r.top, r.right, r.top + handle, r.right, r.top + s)
        out.lineTo(r.right, r.bottom - s)
        out.cubicTo(r.right, r.bottom - handle, r.right - handle, r.bottom, r.right - s, r.bottom)
        out.lineTo(r.left + s, r.bottom)
        out.cubicTo(r.left + handle, r.bottom, r.left, r.bottom - handle, r.left, r.bottom - s)
        out.lineTo(r.left, r.top + s)
        out.cubicTo(r.left, r.top + handle, r.left + handle, r.top, r.left + s, r.top)
        out.close()
    }

    private fun drawSpeakerIcon(canvas: Canvas, cx: Float, cy: Float, scale: Float, color: Int) {
        if (scale <= 0.05f) return
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(scale, scale)

        iconFillPaint.color = color
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = dp(if (cfg.speakerBold) 2.2f else 1.6f)

        speakerPath.reset()
        speakerPath.moveTo(dp(-9f), dp(-3.2f))
        speakerPath.lineTo(dp(-5.2f), dp(-3.2f))
        speakerPath.lineTo(dp(-0.8f), dp(-7.2f))
        speakerPath.lineTo(dp(-0.8f), dp(7.2f))
        speakerPath.lineTo(dp(-5.2f), dp(3.2f))
        speakerPath.lineTo(dp(-9f), dp(3.2f))
        speakerPath.close()
        canvas.drawPath(speakerPath, iconFillPaint)

        when {
            volumeNorm <= 0.005f -> {
                canvas.drawLine(dp(2.6f), dp(-3.2f), dp(8.2f), dp(3.2f), iconStrokePaint)
                canvas.drawLine(dp(8.2f), dp(-3.2f), dp(2.6f), dp(3.2f), iconStrokePaint)
            }
            else -> {
                val waves = when {
                    volumeNorm <= 0.34f -> 1
                    volumeNorm <= 0.67f -> 2
                    else -> 3
                }
                for (i in 1..waves) {
                    val rad = dp(2.6f + i * 2.5f)
                    waveRect.set(-rad, -rad, rad, rad)
                    canvas.drawArc(waveRect, -42f, 84f, false, iconStrokePaint)
                }
            }
        }
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visProgress < 0.1f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchY = event.y
                isDragging = true
                listener?.onDragStart()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    val dy = lastTouchY - event.y
                    lastTouchY = event.y
                    val dragHeight = effectivePillHeightPx().coerceAtLeast(1f)
                    listener?.onDragDelta(dy / dragHeight)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    isDragging = false
                    listener?.onDragEnd()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

// ============================================================
// 4. BAĞIMSIZ GECİKMELİ SAMSUNG AYAR DAİRESİ
// ============================================================

class BridgeCircleView(context: Context) : View(context) {

    var onCircleClick: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var cfg = PrefsConfig()
    private var isSystemDark = true
    private var isLiteMode = false
    private var revealProgress = 0f
    private var pressScale = 1f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun applyConfig(config: PrefsConfig, dark: Boolean, lite: Boolean) {
        cfg = config
        isSystemDark = dark
        isLiteMode = lite
        invalidate()
    }

    fun updateFrame(progress: Float) {
        revealProgress = progress
        invalidate()
    }

    private fun resolveDark(): Boolean = when (cfg.themeMode) {
        1, 3 -> true
        2 -> false
        else -> isSystemDark
    }

    override fun onDraw(canvas: Canvas) {
        val alphaFactor = revealProgress.coerceIn(0f, 1f)
        if (alphaFactor <= 0.01f) return

        val cx = width * 0.5f
        val cy = height * 0.5f
        val baseRadius = dp(cfg.circleSizeDp.toFloat()) * 0.5f
        val animScale = (0.62f + 0.38f * revealProgress).coerceAtLeast(0.1f) * pressScale
        val alphaInt = (alphaFactor * 255).toInt()

        val dark = resolveDark()
        val hasBlur = cfg.blurEnabled && !isLiteMode && cfg.themeMode != 3

        canvas.save()
        val offsetY = (1f - revealProgress) * dp(-8f)
        canvas.translate(cx, cy + offsetY)
        canvas.scale(animScale, animScale)

        if (cfg.themeMode != 3) {
            shadowPaint.color = Color.argb((alphaInt * 0.22f).toInt(), 0, 0, 0)
            canvas.drawCircle(0f, dp(2.5f), baseRadius, shadowPaint)
        }

        val bgColor = when {
            cfg.themeMode == 3 -> Color.argb((0.96f * alphaInt).toInt(), 0, 0, 0)
            dark -> Color.argb(((if (hasBlur) 0.54f else 0.80f) * alphaInt).toInt(), 30, 30, 34)
            else -> Color.argb(((if (hasBlur) 0.62f else 0.88f) * alphaInt).toInt(), 234, 234, 240)
        }
        bgPaint.color = bgColor
        canvas.drawCircle(0f, 0f, baseRadius, bgPaint)

        if (cfg.rimAlphaPercent > 0) {
            val rimA = ((cfg.rimAlphaPercent / 100f) * alphaInt).toInt()
            rimPaint.strokeWidth = dp(0.9f)
            rimPaint.color = if (!dark && cfg.themeMode == 2) {
                Color.argb((rimA * 0.55f).toInt(), 0, 0, 0)
            } else {
                Color.argb(rimA, 255, 255, 255)
            }
            canvas.drawCircle(0f, 0f, baseRadius - dp(0.5f), rimPaint)
        }

        val fgColor = if (dark || cfg.themeMode == 3) {
            Color.argb((0.92f * alphaInt).toInt(), 255, 255, 255)
        } else {
            Color.argb((0.85f * alphaInt).toInt(), 28, 28, 32)
        }
        iconPaint.color = fgColor
        iconPaint.strokeWidth = dp(1.6f)
        knobPaint.color = fgColor

        val lineHalf = dp(7.2f)
        val rowGap = dp(4.8f)
        val knobOffsets = floatArrayOf(-dp(2.6f), dp(3.0f), -dp(0.8f))
        for (i in -1..1) {
            val y = i * rowGap
            canvas.drawLine(-lineHalf, y, lineHalf, y, iconPaint)
            canvas.drawCircle(knobOffsets[i + 1], y, dp(2.0f), knobPaint)
        }

        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (revealProgress < 0.2f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressScale = 0.88f
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                pressScale = 1f
                invalidate()
                onCircleClick?.invoke()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressScale = 1f
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

// ============================================================
// 5. FİZİKSEL TUŞ HİZASI SİYAH BEZIER DAMLA EFEKTİ
// ============================================================

class BezelDropView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var cfg = PrefsConfig()
    private var upProgress = 0f
    private var downProgress = 0f
    private var calibrationMode = false

    private val dropPath = Path()
    private val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0A84FF")
        style = Paint.Style.STROKE
        strokeWidth = dp(1.4f)
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
    }

    fun applyConfig(config: PrefsConfig, calibrate: Boolean) {
        cfg = config
        calibrationMode = calibrate
        invalidate()
    }

    fun updateDrops(up: Float, down: Float) {
        upProgress = up
        downProgress = down
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!cfg.dropsEnabled && !calibrationMode) return
        if (width <= 0 || height <= 0) return

        val upVal = if (calibrationMode) 1f else upProgress
        val downVal = if (calibrationMode) 1f else downProgress

        if (upVal > 0.005f) {
            drawDrop(canvas, height * (cfg.volUpYPercent / 100f), upVal)
        }
        if (downVal > 0.005f) {
            drawDrop(canvas, height * (cfg.volDownYPercent / 100f), downVal)
        }
    }

    private fun drawDrop(canvas: Canvas, centerY: Float, progress: Float) {
        val reach = dp(cfg.dropReachDp.toFloat()) * progress.coerceAtLeast(0f)
        if (reach <= 0.2f) return

        val hh = dp(cfg.dropHeightDp.toFloat()) * 0.5f
        val edgeX = if (cfg.rightSide) width.toFloat() else 0f
        val dir = if (cfg.rightSide) 1f else -1f

        dropPath.reset()
        dropPath.moveTo(edgeX, centerY - hh * 1.15f)
        dropPath.cubicTo(
            edgeX, centerY - hh * 0.55f,
            edgeX - dir * reach, centerY - hh * 0.42f,
            edgeX - dir * reach, centerY
        )
        dropPath.cubicTo(
            edgeX - dir * reach, centerY + hh * 0.42f,
            edgeX, centerY + hh * 0.55f,
            edgeX, centerY + hh * 1.15f
        )
        dropPath.close()

        canvas.drawPath(dropPath, dropPaint)

        if (calibrationMode) {
            canvas.drawLine(0f, centerY, width.toFloat(), centerY, guidePaint)
        }
    }
}

// ============================================================
// 6. ANA ERİŞİLEBİLİRLİK SERVİSİ (CHOREOGRAPHER + 3 OVERLAY)
// ============================================================

class VolumeAccessibilityService : AccessibilityService(),
    Choreographer.FrameCallback,
    VolumeOverlayView.InteractionListener {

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
    private var lastAppRulesNonEmpty: Boolean? = null

    private var screenW = 1080
    private var screenH = 2340
    private var isLandscape = false
    private var isSystemDark = true

    private var state = VolumeState.HIDDEN
    private var activePackage: String = ""
    private var calibrationMode = false
    private var lastSelfAdjustTimeMs = 0L

    private val expandSpring = SpringState(0f)
    private val visSpring = SpringState(0f)
    private val volumeSpring = SpringState(0.5f)
    private val stretchSpring = SpringState(0f)
    private val pulseSpring = SpringState(0f)
    private val circleSpring = SpringState(0f)
    private val dropUpSpring = SpringState(0f)
    private val dropDownSpring = SpringState(0f)

    private var circleDelayRemainingSec = 0f
    private var circlePendingShow = false

    private var dragAccumulator = 0f
    private var lastDragStreamVol = -1

    private var repeatDir = 0
    private val repeatRunnable = object : Runnable {
        override fun run() {
            if (repeatDir != 0 && powerManager.isInteractive) {
                stepVolume(repeatDir, isInitialPress = false)
                handler.postDelayed(this, 65L)
            } else {
                repeatDir = 0
            }
        }
    }

    private val collapseRunnable = Runnable {
        if (state == VolumeState.EXPANDED && !calibrationMode) {
            state = VolumeState.COLLAPSED_PILL
            expandSpring.target = 0f
            hideCircle()
            ensureAnimating()
            handler.postDelayed(
                dismissRunnable,
                (cfg.dismissDelayMs - cfg.collapseDelayMs).coerceAtLeast(500).toLong()
            )
        }
    }

    private val dismissRunnable = Runnable {
        if (state != VolumeState.DRAGGING && !calibrationMode) {
            state = VolumeState.DISMISSING
            visSpring.target = 0f
            hideCircle()
            ensureAnimating()
        }
    }

    private val previewReleaseUpRunnable = Runnable {
        dropUpSpring.target = 0f
        stretchSpring.target = 0f
        ensureAnimating()
    }

    private val previewReleaseDownRunnable = Runnable {
        dropDownSpring.target = 0f
        stretchSpring.target = 0f
        ensureAnimating()
    }

    // Dahili uygulama komutları (sadece kendi APK'mızdan gelir)
    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PrefsStore.ACTION_RELOAD_PREFS -> reloadConfigAndApply()
                PrefsStore.ACTION_PREVIEW_SHOW -> {
                    syncVolumeSpringFromSystem()
                    showExpanded()
                }
                PrefsStore.ACTION_PREVIEW_DROP_UP -> {
                    syncVolumeSpringFromSystem()
                    showExpanded()
                    updateBezelVisibility(true)
                    dropUpSpring.target = 1f
                    stretchSpring.target = 0.85f
                    handler.removeCallbacks(previewReleaseUpRunnable)
                    handler.postDelayed(previewReleaseUpRunnable, 420L)
                    ensureAnimating()
                }
                PrefsStore.ACTION_PREVIEW_DROP_DOWN -> {
                    syncVolumeSpringFromSystem()
                    showExpanded()
                    updateBezelVisibility(true)
                    dropDownSpring.target = 1f
                    stretchSpring.target = -0.85f
                    handler.removeCallbacks(previewReleaseDownRunnable)
                    handler.postDelayed(previewReleaseDownRunnable, 420L)
                    ensureAnimating()
                }
                PrefsStore.ACTION_CALIBRATE_MODE -> {
                    calibrationMode = intent.getBooleanExtra(PrefsStore.EXTRA_CALIBRATE_ENABLED, false)
                    bezelView.applyConfig(cfg, calibrationMode)
                    if (calibrationMode) {
                        updateBezelVisibility(true)
                        clearTimers()
                        ensureAnimating()
                    } else {
                        if (dropUpSpring.value <= 0.005f && dropDownSpring.value <= 0.005f) {
                            updateBezelVisibility(false)
                        }
                        scheduleTimers()
                        ensureAnimating()
                    }
                }
            }
        }
    }

    // Sistem ses değişim yayını (Android 14+ için ayrı RECEIVER_EXPORTED alıcısı)
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != VOLUME_CHANGED_ACTION) return
            if (System.currentTimeMillis() - lastSelfAdjustTimeMs < 180L) return
            if (state != VolumeState.HIDDEN && state != VolumeState.DRAGGING) {
                syncVolumeSpringFromSystem()
                ensureAnimating()
            }
        }
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceRunning = true

        prefsStore = PrefsStore(this)
        cfg = prefsStore.load()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        vibrator = (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator

        updateScreenMetrics()
        updateDynamicEventTypes()
        createOverlayViews()
        syncVolumeSpringFromSystem(snap = true)
        registerReceivers()
    }

    private fun updateScreenMetrics() {
        val bounds = wm.currentWindowMetrics.bounds
        screenW = bounds.width()
        screenH = bounds.height()
        isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        isSystemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun updateDynamicEventTypes() {
        val hasRules = cfg.appRules.isNotEmpty()
        if (lastAppRulesNonEmpty == hasRules) return
        lastAppRulesNonEmpty = hasRules

        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = if (hasRules) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
        info.flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        info.notificationTimeout = 50L
        serviceInfo = info
    }

    private fun registerReceivers() {
        val controlFilter = IntentFilter().apply {
            addAction(PrefsStore.ACTION_RELOAD_PREFS)
            addAction(PrefsStore.ACTION_PREVIEW_SHOW)
            addAction(PrefsStore.ACTION_PREVIEW_DROP_UP)
            addAction(PrefsStore.ACTION_PREVIEW_DROP_DOWN)
            addAction(PrefsStore.ACTION_CALIBRATE_MODE)
        }
        val volFilter = IntentFilter(VOLUME_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(controlReceiver, controlFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(volumeReceiver, volFilter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(controlReceiver, controlFilter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(volumeReceiver, volFilter)
        }
    }

    private fun currentRule(): Int = cfg.appRules[activePackage] ?: PrefsConfig.RULE_NORMAL

    private fun isLiteMode(): Boolean = currentRule() == PrefsConfig.RULE_LITE

    private fun baseOverlayFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun createOverlayViews() {
        pillView = VolumeOverlayView(this).apply {
            listener = this@VolumeAccessibilityService
            visibility = View.INVISIBLE
        }
        circleView = BridgeCircleView(this).apply {
            visibility = View.INVISIBLE
            onCircleClick = { handleBridgeCircleTap() }
        }
        bezelView = BezelDropView(this).apply {
            visibility = View.INVISIBLE
        }

        pillLp = WindowManager.LayoutParams(
            dp(cfg.expandedWidthDp + 16f),
            dp(cfg.pillHeightDp + 24f),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        circleLp = WindowManager.LayoutParams(
            dp(cfg.circleSizeDp + 14f),
            dp(cfg.circleSizeDp + 18f),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        bezelLp = WindowManager.LayoutParams(
            dp(cfg.dropReachDp + 8f),
            screenH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            baseOverlayFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        layoutAllWindows()
        try {
            wm.addView(bezelView, bezelLp)
            wm.addView(pillView, pillLp)
            wm.addView(circleView, circleLp)
            viewsAttached = true
        } catch (_: Exception) {
            viewsAttached = false
        }
    }

    private fun layoutAllWindows() {
        val sideGravity = if (cfg.rightSide) Gravity.END else Gravity.START
        val lite = isLiteMode()
        pillView.applyConfig(cfg, isSystemDark, lite, isLandscape)
        circleView.applyConfig(cfg, isSystemDark, lite)
        bezelView.applyConfig(cfg, calibrationMode)

        val pillH = pillView.effectivePillHeightPx().toInt()
        val pillW = pillView.effectiveExpandedWidthPx().toInt()
        val pillWinW = pillW + dp(16f)
        val pillWinH = pillH + dp(24f)

        var centerY = (screenH * (cfg.pillYPercent / 100f)).toInt()
        if (isLandscape && cfg.landscapeMode == 2) {
            val minY = pillWinH / 2 + dp(24f)
            val maxY = (screenH - pillWinH / 2 - dp(60f)).coerceAtLeast(minY)
            centerY = centerY.coerceIn(minY, maxY)
        }

        pillLp.gravity = Gravity.TOP or sideGravity
        pillLp.x = dp(cfg.edgeMarginDp.toFloat())
        pillLp.y = (centerY - pillWinH / 2).coerceAtLeast(0)
        pillLp.width = if (state == VolumeState.COLLAPSED_PILL) dp(cfg.collapsedWidthDp + 22f) else pillWinW
        pillLp.height = pillWinH
        applyWindowBlur(pillLp, state != VolumeState.HIDDEN && state != VolumeState.DISMISSING && !lite)

        val circleSize = dp(cfg.circleSizeDp.toFloat())
        val circleWinW = circleSize + dp(14f)
        val circleWinH = circleSize + dp(18f)
        circleLp.gravity = Gravity.TOP or sideGravity
        circleLp.x = (dp(cfg.edgeMarginDp.toFloat()) + (pillWinW - circleWinW) / 2).coerceAtLeast(0)
        circleLp.y = centerY + pillH / 2 + dp(10f)
        circleLp.width = circleWinW
        circleLp.height = circleWinH
        applyWindowBlur(circleLp, circleSpring.target > 0.5f && !lite)

        bezelLp.gravity = Gravity.TOP or sideGravity
        bezelLp.x = 0
        bezelLp.y = 0
        bezelLp.width = dp(cfg.dropReachDp + 8f)
        bezelLp.height = screenH

        safeUpdateLayout(bezelView, bezelLp)
        safeUpdateLayout(pillView, pillLp)
        safeUpdateLayout(circleView, circleLp)
    }

    private fun applyWindowBlur(lp: WindowManager.LayoutParams, active: Boolean) {
        val canBlur = cfg.blurEnabled && active && cfg.themeMode != 3 &&
            runCatching { wm.isCrossWindowBlurEnabled }.getOrDefault(false)
        if (canBlur) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = cfg.blurRadiusPx
        } else {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            lp.blurBehindRadius = 0
        }
    }

    private fun safeUpdateLayout(view: View, lp: WindowManager.LayoutParams) {
        if (!viewsAttached) return
        try {
            wm.updateViewLayout(view, lp)
        } catch (_: Exception) {
        }
    }

    private fun reloadConfigAndApply() {
        cfg = prefsStore.load()
        updateScreenMetrics()
        updateDynamicEventTypes()
        layoutAllWindows()
        if (state != VolumeState.HIDDEN) {
            ensureAnimating()
        }
    }

    private fun activeStream(): Int = when (cfg.streamMode) {
        1 -> AudioManager.STREAM_MUSIC
        2 -> AudioManager.STREAM_RING
        else -> {
            val mode = audioManager.mode
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                AudioManager.STREAM_VOICE_CALL
            } else {
                AudioManager.STREAM_MUSIC
            }
        }
    }

    private fun syncVolumeSpringFromSystem(snap: Boolean = false) {
        val stream = activeStream()
        val minV = audioManager.getStreamMinVolume(stream)
        val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minV + 1)
        val curV = audioManager.getStreamVolume(stream)
        val norm = ((curV - minV).toFloat() / (maxV - minV)).coerceIn(0f, 1f)
        if (snap) volumeSpring.snapTo(norm) else volumeSpring.target = norm
    }

    private fun stepVolume(dir: Int, isInitialPress: Boolean) {
        val stream = activeStream()
        val minV = audioManager.getStreamMinVolume(stream)
        val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minV + 1)
        val curV = audioManager.getStreamVolume(stream)
        val targetV = (curV + dir).coerceIn(minV, maxV)

        val startCollapsed = isLandscape && cfg.landscapeMode == 1 && state == VolumeState.HIDDEN
        if (startCollapsed) {
            showCollapsed()
        } else {
            showExpanded()
        }

        if (targetV != curV) {
            lastSelfAdjustTimeMs = System.currentTimeMillis()
            audioManager.setStreamVolume(stream, targetV, 0)
            volumeSpring.target = ((targetV - minV).toFloat() / (maxV - minV)).coerceIn(0f, 1f)
            if (targetV == minV || targetV == maxV) {
                pulseSpring.velocity = 5.5f
                fireHaptic(heavy = true)
            } else if (cfg.hapticsMode == 2) {
                fireHaptic(heavy = false)
            }
        } else {
            stretchSpring.target = if (dir > 0) 0.9f else -0.9f
            if (isInitialPress) {
                pulseSpring.velocity = 6.5f
                fireHaptic(heavy = true)
            }
        }
        ensureAnimating()
    }

    private fun showExpanded() {
        val wasHidden = state == VolumeState.HIDDEN || state == VolumeState.DISMISSING
        state = VolumeState.EXPANDED

        pillLp.flags = pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        pillLp.width = pillView.effectiveExpandedWidthPx().toInt() + dp(16f)
        applyWindowBlur(pillLp, !isLiteMode())
        pillView.visibility = View.VISIBLE
        safeUpdateLayout(pillView, pillLp)

        visSpring.target = 1f
        expandSpring.target = 1f

        if (cfg.circleEnabled) {
            if (wasHidden && circleSpring.value < 0.05f) {
                circlePendingShow = true
                circleDelayRemainingSec = cfg.circleDelayMs / 1000f
            } else if (circleSpring.target < 1f && !circlePendingShow) {
                showCircleNow()
            }
        }
        scheduleTimers()
        ensureAnimating()
    }

    private fun showCollapsed() {
        state = VolumeState.COLLAPSED_PILL
        pillLp.flags = pillLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        pillLp.width = dp(cfg.collapsedWidthDp + 22f)
        applyWindowBlur(pillLp, !isLiteMode())
        pillView.visibility = View.VISIBLE
        safeUpdateLayout(pillView, pillLp)

        visSpring.target = 1f
        expandSpring.target = 0f
        hideCircle()
        clearTimers()
        handler.postDelayed(dismissRunnable, cfg.dismissDelayMs.toLong())
        ensureAnimating()
    }

    private fun showCircleNow() {
        circlePendingShow = false
        circleLp.flags = circleLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        applyWindowBlur(circleLp, !isLiteMode())
        circleView.visibility = View.VISIBLE
        safeUpdateLayout(circleView, circleLp)
        circleSpring.target = 1f
        ensureAnimating()
    }

    private fun hideCircle() {
        circlePendingShow = false
        circleDelayRemainingSec = 0f
        circleSpring.target = 0f
        circleLp.flags = circleLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        applyWindowBlur(circleLp, false)
        safeUpdateLayout(circleView, circleLp)
    }

    private fun updateBezelVisibility(show: Boolean) {
        bezelView.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }

    private fun clearTimers() {
        handler.removeCallbacks(collapseRunnable)
        handler.removeCallbacks(dismissRunnable)
    }

    private fun scheduleTimers() {
        clearTimers()
        if (calibrationMode || state == VolumeState.DRAGGING) return
        handler.postDelayed(collapseRunnable, cfg.collapseDelayMs.toLong())
    }

    private fun handleBridgeCircleTap() {
        clearTimers()
        hideCircle()
        state = VolumeState.DISMISSING
        visSpring.target = 0f
        ensureAnimating()

        val stream = activeStream()
        when (cfg.circleTarget) {
            1 -> {
                val intent = packageManager.getLaunchIntentForPackage("com.samsung.android.soundassistant")
                    ?: packageManager.getLaunchIntentForPackage("com.samsung.android.goodlock")
                    ?: Intent(Settings.ACTION_SOUND_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(intent) }
            }
            2 -> {
                val intent = Intent(Settings.ACTION_SOUND_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { startActivity(intent) }
            }
            else -> {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
            }
        }
    }

    private fun fireHaptic(heavy: Boolean) {
        if (cfg.hapticsMode == 0 || !vibrator.hasVibrator()) return
        try {
            val effect = if (heavy) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK
            vibrator.vibrate(VibrationEffect.createPredefined(effect))
        } catch (_: Exception) {
        }
    }

    override fun onDragStart() {
        clearTimers()
        state = VolumeState.DRAGGING
        showExpanded()
        dragAccumulator = volumeSpring.value
        val stream = activeStream()
        lastDragStreamVol = audioManager.getStreamVolume(stream)
    }

    override fun onDragDelta(deltaNorm: Float) {
        dragAccumulator += deltaNorm
        when {
            dragAccumulator > 1f -> {
                volumeSpring.target = 1f
                stretchSpring.target = ((dragAccumulator - 1f) * 3.2f).coerceIn(0f, 1f)
            }
            dragAccumulator < 0f -> {
                volumeSpring.target = 0f
                stretchSpring.target = (dragAccumulator * 3.2f).coerceIn(-1f, 0f)
            }
            else -> {
                volumeSpring.target = dragAccumulator
                stretchSpring.target = 0f
            }
        }

        val stream = activeStream()
        val minV = audioManager.getStreamMinVolume(stream)
        val maxV = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minV + 1)
        val clamped = dragAccumulator.coerceIn(0f, 1f)
        val step = minV + (clamped * (maxV - minV) + 0.5f).toInt()
        if (step != lastDragStreamVol) {
            lastSelfAdjustTimeMs = System.currentTimeMillis()
            audioManager.setStreamVolume(stream, step, 0)
            lastDragStreamVol = step
            if (step == minV || step == maxV) {
                pulseSpring.velocity = 5.5f
                fireHaptic(heavy = true)
            } else if (cfg.hapticsMode == 2) {
                fireHaptic(heavy = false)
            }
        }
        ensureAnimating()
    }

    override fun onDragEnd() {
        dragAccumulator = dragAccumulator.coerceIn(0f, 1f)
        stretchSpring.target = 0f
        state = VolumeState.EXPANDED
        scheduleTimers()
        ensureAnimating()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!viewsAttached || !::cfg.isInitialized || !cfg.enabled || !powerManager.isInteractive) return false
        if (currentRule() == PrefsConfig.RULE_DISABLE) return false

        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }

        val dir = if (code == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    repeatDir = dir
                    if (cfg.dropsEnabled) {
                        updateBezelVisibility(true)
                        if (dir > 0) dropUpSpring.target = 1f else dropDownSpring.target = 1f
                    }
                    stepVolume(dir, isInitialPress = true)
                    handler.removeCallbacks(repeatRunnable)
                    handler.postDelayed(repeatRunnable, 320L)
                }
                return true
            }
            KeyEvent.ACTION_UP, KeyEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(repeatRunnable)
                repeatDir = 0
                if (dir > 0) dropUpSpring.target = 0f else dropDownSpring.target = 0f
                stretchSpring.target = 0f
                ensureAnimating()
                return true
            }
        }
        return false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::cfg.isInitialized || !viewsAttached) return
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: return
            if (pkg.isBlank() || pkg == packageName || pkg == "com.android.systemui") return
            if (pkg != activePackage) {
                activePackage = pkg
                val lite = isLiteMode()
                pillView.applyConfig(cfg, isSystemDark, lite, isLandscape)
                circleView.applyConfig(cfg, isSystemDark, lite)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::cfg.isInitialized || !viewsAttached) return
        updateScreenMetrics()
        layoutAllWindows()
    }

    private fun ensureAnimating() {
        if (!animRunning && viewsAttached) {
            animRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        val dt = if (lastFrameNanos == 0L) 0.016f
        else ((frameTimeNanos - lastFrameNanos) * 1e-9f).coerceIn(0.0005f, 0.032f)
        lastFrameNanos = frameTimeNanos

        if (circlePendingShow) {
            circleDelayRemainingSec -= dt
            if (circleDelayRemainingSec <= 0f) {
                showCircleNow()
            }
        }

        val (k, zeta) = SpringState.paramsFor(cfg)
        var moving = false

        moving = expandSpring.step(dt, k, zeta) || moving
        moving = visSpring.step(dt, k * 1.1f, (zeta + 0.08f).coerceAtMost(1f)) || moving
        moving = volumeSpring.step(dt, 480f, 0.96f) || moving
        moving = stretchSpring.step(dt, 420f, 0.62f) || moving
        moving = pulseSpring.step(dt, 460f, 0.55f) || moving
        moving = circleSpring.step(dt, k * 0.85f, (zeta - 0.14f).coerceAtLeast(0.42f)) || moving
        moving = dropUpSpring.step(dt, 520f, 0.68f) || moving
        moving = dropDownSpring.step(dt, 520f, 0.68f) || moving

        pillView.updateFrame(
            expand = expandSpring.value,
            visibility = visSpring.value,
            volume = volumeSpring.value,
            stretch = stretchSpring.value,
            pulse = pulseSpring.value
        )
        circleView.updateFrame(circleSpring.value)
        bezelView.updateDrops(dropUpSpring.value, dropDownSpring.value)

        if (!calibrationMode && dropUpSpring.value <= 0.005f && dropDownSpring.value <= 0.005f &&
            dropUpSpring.target == 0f && dropDownSpring.target == 0f
        ) {
            updateBezelVisibility(false)
        }

        if (circleSpring.value <= 0.005f && circleSpring.target == 0f && !circlePendingShow &&
            circleView.visibility == View.VISIBLE
        ) {
            circleView.visibility = View.INVISIBLE
        }

        if (state == VolumeState.COLLAPSED_PILL && abs(expandSpring.value) < 0.01f) {
            val targetW = dp(cfg.collapsedWidthDp + 22f)
            if (pillLp.width != targetW) {
                pillLp.width = targetW
                safeUpdateLayout(pillView, pillLp)
            }
        }

        if (state == VolumeState.DISMISSING && visSpring.value <= 0.005f && visSpring.target == 0f) {
            state = VolumeState.HIDDEN
            pillView.visibility = View.INVISIBLE
            pillLp.flags = pillLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            applyWindowBlur(pillLp, false)
            safeUpdateLayout(pillView, pillLp)
        }

        if (moving || circlePendingShow) {
            choreographer.postFrameCallback(this)
        } else {
            animRunning = false
            lastFrameNanos = 0L
        }
    }

    override fun onInterrupt() {
        handler.removeCallbacks(repeatRunnable)
        repeatDir = 0
        clearTimers()
    }

    override fun onDestroy() {
        isServiceRunning = false
        handler.removeCallbacksAndMessages(null)
        if (::cfg.isInitialized) {
            choreographer.removeFrameCallback(this)
        }
        runCatching { unregisterReceiver(controlReceiver) }
        runCatching { unregisterReceiver(volumeReceiver) }
        if (viewsAttached) {
            runCatching { wm.removeView(bezelView) }
            runCatching { wm.removeView(pillView) }
            runCatching { wm.removeView(circleView) }
            viewsAttached = false
        }
        super.onDestroy()
    }

    companion object {
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        @Volatile
        var isServiceRunning: Boolean = false
    }
}

// ============================================================
// 7. iOS AYARLAR TARZI KONTROL VE KALİBRASYON EKRANI
// ============================================================

class MainActivity : Activity() {

    private lateinit var store: PrefsStore
    private lateinit var cfg: PrefsConfig
    private lateinit var contentContainer: LinearLayout

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()
    private fun dpF(v: Float) = v * density

    private val cBg = Color.parseColor("#000000")
    private val cCard = Color.parseColor("#1C1C1E")
    private val cCardLight = Color.parseColor("#2C2C2E")
    private val cBlue = Color.parseColor("#0A84FF")
    private val cGreen = Color.parseColor("#30D158")
    private val cRed = Color.parseColor("#FF453A")
    private val cText = Color.parseColor("#FFFFFF")
    private val cSub = Color.parseColor("#8E8E93")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PrefsStore(this)
        cfg = store.load()

        val root = ScrollView(this).apply {
            setBackgroundColor(cBg)
            isVerticalScrollBarEnabled = false
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(dp(16), sys.top + dp(12), dp(16), sys.bottom + dp(28))
            insets
        }

        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(contentContainer)
        setContentView(root)
        rebuildUi()
    }

    override fun onResume() {
        super.onResume()
        cfg = store.load()
        rebuildUi()
    }

    override fun onPause() {
        super.onPause()
        sendCalibration(false)
    }

    private fun saveAndNotify(newCfg: PrefsConfig, reloadUi: Boolean = false) {
        cfg = newCfg
        store.save(cfg)
        sendServiceAction(PrefsStore.ACTION_RELOAD_PREFS)
        if (reloadUi) rebuildUi()
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(action).apply { setPackage(packageName) }
        sendBroadcast(intent)
    }

    private fun sendCalibration(enabled: Boolean) {
        val intent = Intent(PrefsStore.ACTION_CALIBRATE_MODE).apply {
            setPackage(packageName)
            putExtra(PrefsStore.EXTRA_CALIBRATE_ENABLED, enabled)
        }
        sendBroadcast(intent)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val fullName = "$packageName/${VolumeAccessibilityService::class.java.name}"
        val shortName = "$packageName/.${VolumeAccessibilityService::class.java.simpleName}"
        return enabledServices.contains(fullName) || enabledServices.contains(shortName)
    }

    private fun isBatteryUnrestricted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isBlurSupported(): Boolean {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return runCatching { wm.isCrossWindowBlurEnabled }.getOrDefault(false)
    }

    private fun rebuildUi() {
        contentContainer.removeAllViews()

        contentContainer.addView(TextView(this).apply {
            text = "iOS Volume"
            textSize = 30f
            setTextColor(cText)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(4), dp(4), dp(4), dp(2))
        })
        contentContainer.addView(TextView(this).apply {
            text = "Samsung One UI için özel ses barı ve çerçeve damla motoru"
            textSize = 13f
            setTextColor(cSub)
            setPadding(dp(4), 0, dp(4), dp(14))
        })

        // 1. Durum & İzin Kartı
        val statusCard = createCard()
        val accOk = isAccessibilityEnabled()
        val batOk = isBatteryUnrestricted()
        val blurOk = isBlurSupported()

        addStatusRow(statusCard, "Erişilebilirlik Servisi", if (accOk) "Aktif" else "Kapalı (Dokun)", accOk) {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        addDivider(statusCard)
        addStatusRow(statusCard, "Pil Kısıtlaması", if (batOk) "Kısıtlanmamış" else "İzin Ver (Önerilen)", batOk) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }
                .onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
        }
        addDivider(statusCard)
        addStatusRow(statusCard, "Geliştirici Pencere Blur", if (blurOk) "Açık" else "Kapalı (Mat Cam)", blurOk) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        }
        contentContainer.addView(statusCard)

        // Önizleme & Hızlı Profiller
        addSectionHeader("CANLI TEST & PROFİLLER")
        val testCard = createCard()
        addActionRow(testCard, "Ana Anahtar: ${if (cfg.enabled) "Açık" else "Kapalı"}") {
            saveAndNotify(cfg.copy(enabled = !cfg.enabled), reloadUi = true)
        }
        addDivider(testCard)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        btnRow.addView(createChipButton("Bar Test") {
            sendServiceAction(PrefsStore.ACTION_PREVIEW_SHOW)
        }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(createChipButton("Damla +") {
            sendServiceAction(PrefsStore.ACTION_PREVIEW_DROP_UP)
        }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        btnRow.addView(createChipButton("Damla -") {
            sendServiceAction(PrefsStore.ACTION_PREVIEW_DROP_DOWN)
        }, LinearLayout.LayoutParams(0, dp(38), 1f))
        testCard.addView(btnRow)
        addDivider(testCard)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        presetRow.addView(createChipButton("iOS Orijinal", cBlue) {
            saveAndNotify(PrefsConfig.presetIosOriginal(cfg), reloadUi = true)
        }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        presetRow.addView(createChipButton("Oyun/Hafif") {
            saveAndNotify(PrefsConfig.presetGamingLite(cfg), reloadUi = true)
        }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        presetRow.addView(createChipButton("AMOLED") {
            saveAndNotify(PrefsConfig.presetAmoledBlack(cfg), reloadUi = true)
        }, LinearLayout.LayoutParams(0, dp(38), 1f))
        testCard.addView(presetRow)
        contentContainer.addView(testCard)

        // 2. Konum & Siyah Damla Kalibrasyonu
        addSectionHeader("KONUM & SİYAH DAMLA KALİBRASYONU")
        val posCard = createCard()
        addSwitchRow(posCard, "Sağ Kenar (Galaxy A56)", cfg.rightSide) {
            saveAndNotify(cfg.copy(rightSide = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Kenar Boşluğu", cfg.edgeMarginDp, 2, 40, "dp") {
            saveAndNotify(cfg.copy(edgeMarginDp = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Bar Dikey Konum", cfg.pillYPercent, 15, 80, "%") {
            saveAndNotify(cfg.copy(pillYPercent = it))
        }
        addDivider(posCard)
        addChoiceRow(posCard, "Yatay Mod", listOf("Aynı", "İnce Şerit", "Güvenli Kaydır"), cfg.landscapeMode) {
            saveAndNotify(cfg.copy(landscapeMode = it), reloadUi = true)
        }
        addDivider(posCard)
        addSwitchRow(posCard, "Siyah Sıvı Damla Efekti", cfg.dropsEnabled) {
            saveAndNotify(cfg.copy(dropsEnabled = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Ses Açma Damlası (Y)", cfg.volUpYPercent, 10, 85, "%", calibrate = true) {
            saveAndNotify(cfg.copy(volUpYPercent = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Ses Kısma Damlası (Y)", cfg.volDownYPercent, 10, 90, "%", calibrate = true) {
            saveAndNotify(cfg.copy(volDownYPercent = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Damla Uzaması", cfg.dropReachDp, 4, 26, "dp", calibrate = true) {
            saveAndNotify(cfg.copy(dropReachDp = it))
        }
        addDivider(posCard)
        addSliderRow(posCard, "Damla Yüksekliği", cfg.dropHeightDp, 24, 80, "dp", calibrate = true) {
            saveAndNotify(cfg.copy(dropHeightDp = it))
        }
        contentContainer.addView(posCard)

        // 3. Görünüm & Optik Cam
        addSectionHeader("GÖRÜNÜM & CAM OPTİĞİ")
        val visCard = createCard()
        addChoiceRow(visCard, "Tema", listOf("Otomatik", "Koyu Cam", "Açık Cam", "Saf AMOLED"), cfg.themeMode) {
            saveAndNotify(cfg.copy(themeMode = it), reloadUi = true)
        }
        addDivider(visCard)
        addSwitchRow(visCard, "Canlı Window Blur (Deneysel)", cfg.blurEnabled) {
            saveAndNotify(cfg.copy(blurEnabled = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "Blur Şiddeti", cfg.blurRadiusPx, 8, 80, "px") {
            saveAndNotify(cfg.copy(blurRadiusPx = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "Kenar Işığı (Rim)", cfg.rimAlphaPercent, 0, 100, "%") {
            saveAndNotify(cfg.copy(rimAlphaPercent = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "Squircle Köşe Yarıçapı", cfg.cornerRadiusDp, 10, 34, "dp") {
            saveAndNotify(cfg.copy(cornerRadiusDp = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "Geniş Bar Kalınlığı", cfg.expandedWidthDp, 36, 70, "dp") {
            saveAndNotify(cfg.copy(expandedWidthDp = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "İnce Şerit Kalınlığı", cfg.collapsedWidthDp, 4, 14, "dp") {
            saveAndNotify(cfg.copy(collapsedWidthDp = it))
        }
        addDivider(visCard)
        addSliderRow(visCard, "Bar Yüksekliği", cfg.pillHeightDp, 110, 240, "dp") {
            saveAndNotify(cfg.copy(pillHeightDp = it))
        }
        addDivider(visCard)
        addSwitchRow(visCard, "Hoparlör İkonu", cfg.showSpeakerIcon) {
            saveAndNotify(cfg.copy(showSpeakerIcon = it))
        }
        addDivider(visCard)
        addSwitchRow(visCard, "Kalın İkon Çizgisi", cfg.speakerBold) {
            saveAndNotify(cfg.copy(speakerBold = it))
        }
        contentContainer.addView(visCard)

        // 4. Samsung Yüzen Ayar Dairesi
        addSectionHeader("SAMSUNG AYAR DAİRESİ")
        val circleCard = createCard()
        addSwitchRow(circleCard, "Yüzen Daire Aktif", cfg.circleEnabled) {
            saveAndNotify(cfg.copy(circleEnabled = it))
        }
        addDivider(circleCard)
        addSliderRow(circleCard, "Gecikmeli Çıkış", cfg.circleDelayMs, 0, 180, "ms") {
            saveAndNotify(cfg.copy(circleDelayMs = it))
        }
        addDivider(circleCard)
        addSliderRow(circleCard, "Daire Boyutu", cfg.circleSizeDp, 28, 52, "dp") {
            saveAndNotify(cfg.copy(circleSizeDp = it))
        }
        addDivider(circleCard)
        addChoiceRow(circleCard, "Dokunma Hedefi", listOf("Samsung Ses Paneli", "Sound Assistant", "Ses Ayarları"), cfg.circleTarget) {
            saveAndNotify(cfg.copy(circleTarget = it), reloadUi = true)
        }
        contentContainer.addView(circleCard)

        // 5. Fizik & Haptics
        addSectionHeader("FİZİK MOTORU & TİTREŞİM")
        val phyCard = createCard()
        addChoiceRow(phyCard, "Yay Profili", listOf("iOS Dengeli", "Ekstra Esnek", "Keskin / Hızlı", "Özel"), cfg.springPreset) {
            saveAndNotify(cfg.copy(springPreset = it), reloadUi = true)
        }
        if (cfg.springPreset == 3) {
            addDivider(phyCard)
            addSliderRow(phyCard, "Yay Sertliği", cfg.springStiffness, 140, 750, "") {
                saveAndNotify(cfg.copy(springStiffness = it))
            }
            addDivider(phyCard)
            addSliderRow(phyCard, "Sönümleme", cfg.springDampingRatio, 35, 115, "%") {
                saveAndNotify(cfg.copy(springDampingRatio = it))
            }
        }
        addDivider(phyCard)
        addChoiceRow(phyCard, "Lastik Esneme (Rubber-Band)", listOf("Kapalı", "Hafif", "Normal"), cfg.rubberBandLevel) {
            saveAndNotify(cfg.copy(rubberBandLevel = it), reloadUi = true)
        }
        addDivider(phyCard)
        addSliderRow(phyCard, "İnce Şeride Geçiş", cfg.collapseDelayMs, 250, 2500, "ms") {
            saveAndNotify(cfg.copy(collapseDelayMs = it))
        }
        addDivider(phyCard)
        addSliderRow(phyCard, "Kaybolma Süresi", cfg.dismissDelayMs, 900, 4500, "ms") {
            saveAndNotify(cfg.copy(dismissDelayMs = it))
        }
        addDivider(phyCard)
        addChoiceRow(phyCard, "Titreşim (Haptics)", listOf("Kapalı", "Sadece %0 ve %100", "Her Kademe"), cfg.hapticsMode) {
            saveAndNotify(cfg.copy(hapticsMode = it), reloadUi = true)
        }
        contentContainer.addView(phyCard)

        // 6. Performans, Kurallar & Yedekleme
        addSectionHeader("PERFORMANS & YEDEKLEME")
        val perfCard = createCard()
        addChoiceRow(perfCard, "Ses Kanalı", listOf("Otomatik (Medya/Arama)", "Her Zaman Medya", "Zil Sesi"), cfg.streamMode) {
            saveAndNotify(cfg.copy(streamMode = it), reloadUi = true)
        }
        addDivider(perfCard)
        addActionRow(perfCard, "Uygulama Bazlı Kurallar (${cfg.appRules.size} kural)") {
            openAppRulesDialog()
        }
        addDivider(perfCard)
        addActionRow(perfCard, "Ayarları JSON Olarak Kopyala") {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("iOSVolumeConfig", cfg.toJson()))
            Toast.makeText(this, "Ayarlar panoya kopyalandı", Toast.LENGTH_SHORT).show()
        }
        addDivider(perfCard)
        addActionRow(perfCard, "JSON Yedeğinden İçe Aktar") {
            openImportDialog()
        }
        addDivider(perfCard)
        addActionRow(perfCard, "Fabrika Ayarlarına Dön", cRed) {
            AlertDialog.Builder(this)
                .setTitle("Sıfırla")
                .setMessage("Tüm konum, damla kalibrasyonu ve görünüm ayarları sıfırlansın mı?")
                .setPositiveButton("Sıfırla") { _, _ ->
                    cfg = store.reset()
                    sendServiceAction(PrefsStore.ACTION_RELOAD_PREFS)
                    rebuildUi()
                }
                .setNegativeButton("İptal", null)
                .show()
        }
        contentContainer.addView(perfCard)
    }

    private fun openAppRulesDialog() {
        Toast.makeText(this, "Uygulamalar yükleniyor...", Toast.LENGTH_SHORT).show()
        Thread {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = packageManager.queryIntentActivities(mainIntent, 0)
                .filter { it.activityInfo.packageName != packageName }
                .distinctBy { it.activityInfo.packageName }
                .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
                .sortedBy { it.first.lowercase() }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val labels = resolved.map { (name, pkg) ->
                    val tag = when (cfg.appRules[pkg]) {
                        PrefsConfig.RULE_LITE -> " [Hafif Mod]"
                        PrefsConfig.RULE_DISABLE -> " [Kapalı]"
                        else -> ""
                    }
                    "$name$tag"
                }.toTypedArray()

                AlertDialog.Builder(this)
                    .setTitle("Uygulama Kuralı Seç")
                    .setItems(labels) { _, which ->
                        val (name, pkg) = resolved[which]
                        val current = cfg.appRules[pkg] ?: 0
                        AlertDialog.Builder(this)
                            .setTitle(name)
                            .setSingleChoiceItems(
                                arrayOf("Normal (Tam Özellik)", "Hafif Mod (Blur Kapalı)", "Tamamen Devre Dışı"),
                                current
                            ) { d, mode ->
                                val map = cfg.appRules.toMutableMap()
                                if (mode == 0) map.remove(pkg) else map[pkg] = mode
                                saveAndNotify(cfg.copy(appRules = map), reloadUi = true)
                                d.dismiss()
                            }
                            .show()
                    }
                    .setNegativeButton("Kapat", null)
                    .show()
            }
        }.start()
    }

    private fun openImportDialog() {
        val input = EditText(this).apply {
            hint = "JSON metnini buraya yapıştır"
            minLines = 5
            setTextColor(cText)
            setHintTextColor(cSub)
        }
        AlertDialog.Builder(this)
            .setTitle("JSON İçe Aktar")
            .setView(input)
            .setPositiveButton("Yükle") { _, _ ->
                val parsed = PrefsConfig.fromJson(input.text.toString())
                if (parsed != null) {
                    saveAndNotify(parsed, reloadUi = true)
                    Toast.makeText(this, "Yedek yüklendi", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Geçersiz JSON verisi", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun createCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(cCard)
            cornerRadius = dpF(16f)
        }
    }

    private fun addSectionHeader(title: String) {
        contentContainer.addView(TextView(this).apply {
            text = title
            textSize = 11.5f
            setTextColor(cSub)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(18), dp(12), dp(6))
        })
    }

    private fun addDivider(card: LinearLayout) {
        card.addView(View(this).apply {
            setBackgroundColor(cCardLight)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(16)
            }
        })
    }

    private fun addStatusRow(card: LinearLayout, title: String, status: String, ok: Boolean, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setOnClickListener { onClick() }
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(cText)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = status
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (ok) cGreen else cRed)
        })
        card.addView(row)
    }

    private fun addSwitchRow(card: LinearLayout, title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(cText)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(cGreen, Color.parseColor("#39393D"))
            )
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw)
        card.addView(row)
    }

    private fun addSliderRow(
        card: LinearLayout,
        title: String,
        value: Int,
        min: Int,
        max: Int,
        unit: String,
        calibrate: Boolean = false,
        onChange: (Int) -> Unit
    ) {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lblTitle = TextView(this).apply {
            text = title
            textSize = 14.5f
            setTextColor(cText)
        }
        val lblVal = TextView(this).apply {
            text = "$value $unit".trim()
            textSize = 13.5f
            setTextColor(cBlue)
            setTypeface(null, Typeface.BOLD)
        }
        header.addView(lblTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(lblVal)
        wrap.addView(header)

        val seek = SeekBar(this).apply {
            this.max = max - min
            progress = (value - min).coerceIn(0, max - min)
            progressTintList = ColorStateList.valueOf(cBlue)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + min
                    lblVal.text = "$v $unit".trim()
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    if (calibrate) sendCalibration(true)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    if (calibrate) sendCalibration(false)
                }
            })
        }
        wrap.addView(seek)
        card.addView(wrap)
    }

    private fun addChoiceRow(card: LinearLayout, title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(title)
                    .setSingleChoiceItems(options.toTypedArray(), selected) { d, which ->
                        onPick(which)
                        d.dismiss()
                    }
                    .show()
            }
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(cText)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = options.getOrElse(selected) { options.first() } + "  >"
            textSize = 13.5f
            setTextColor(cSub)
        })
        card.addView(row)
    }

    private fun addActionRow(card: LinearLayout, title: String, color: Int = cBlue, onClick: () -> Unit) {
        card.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(color)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { onClick() }
        })
    }

    private fun createChipButton(label: String, bgColor: Int = cCardLight, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12.5f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dpF(12f)
            }
            setOnClickListener { onClick() }
        }
    }
}
