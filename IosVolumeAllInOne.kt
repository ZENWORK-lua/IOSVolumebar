package com.iosvolume.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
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
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

// ============================================================================
// 1. SESSİZ HATA İZOLASYONU VE DESTEK RAPORU
// ============================================================================

enum class DiagLevel { INFO, WARN, ERROR, CRASH }

data class DiagEntry(
    val timestamp: String,
    val level: DiagLevel,
    val module: String,
    val message: String,
    val stackPreview: String = ""
)

object DiagnosticEngine {
    private const val TAG = "IosVolDiag"
    private const val MAX_RING_ENTRIES = 160
    private const val PREF_NAME = "ios_vol_diag_meta"
    private const val KEY_CRASH_STREAK = "crash_streak"
    private const val KEY_SAFE_FALLBACK = "safe_fallback"
    private const val KEY_LAST_CRASH_TIME = "last_crash_ms"
    private const val CRASH_WINDOW_MS = 25_000L
    private const val CRASH_FILE_NAME = "last_crash_report.txt"

    private val lock = Any()
    private val ringBuffer = ArrayDeque<DiagEntry>(MAX_RING_ENTRIES + 4)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile private var installed = false
    @Volatile private var safeFallbackActive = false
    @Volatile private var autoRecoveryCount = 0
    @Volatile private var lastIssueSummary = "Sorun yok"
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun install(context: Context) {
        val ctx = context.applicationContext
        if (installed) return
        synchronized(lock) {
            if (installed) return
            val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            safeFallbackActive = meta.getBoolean(KEY_SAFE_FALLBACK, false)
            previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching { recordCrashSync(ctx, "Thread:${thread.name}", throwable) }
                previousHandler?.uncaughtException(thread, throwable)
            }
            installed = true
            log(DiagLevel.INFO, "Boot", "Hazır (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})")
        }
    }

    fun markBootStart(context: Context) {
        val ctx = context.applicationContext
        val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCrash = meta.getLong(KEY_LAST_CRASH_TIME, 0L)
        val prevStreak = if (now - lastCrash < CRASH_WINDOW_MS) meta.getInt(KEY_CRASH_STREAK, 0) else 0
        if (prevStreak >= 2 && !meta.getBoolean(KEY_SAFE_FALLBACK, false)) {
            safeFallbackActive = true
            meta.edit().putBoolean(KEY_SAFE_FALLBACK, true).apply()
            recordAutoRecovery("Boot", "Ardışık çökme sonrası koruma modu açıldı")
        }
    }

    fun markBootSuccess(context: Context) {
        val meta = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (meta.getInt(KEY_CRASH_STREAK, 0) != 0) meta.edit().putInt(KEY_CRASH_STREAK, 0).apply()
    }

    fun isSafeFallbackActive(): Boolean = safeFallbackActive

    fun clearSafeFallback(context: Context) {
        safeFallbackActive = false
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SAFE_FALLBACK, false).putInt(KEY_CRASH_STREAK, 0).apply()
        log(DiagLevel.INFO, "Boot", "Koruma modu kapatıldı")
    }

    fun recordAutoRecovery(module: String, reason: String) {
        autoRecoveryCount += 1
        log(DiagLevel.WARN, module, "Otomatik düzeltme (#$autoRecoveryCount): $reason")
    }

    inline fun <T> safeRun(module: String, fallback: T, countRecovery: Boolean = true, block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            if (countRecovery) recordAutoRecovery(module, t.message ?: t.javaClass.simpleName)
            log(if (countRecovery) DiagLevel.ERROR else DiagLevel.WARN, module, "${t.javaClass.simpleName}: ${t.message}", t)
            fallback
        }
    }

    inline fun safeRunUnit(module: String, countRecovery: Boolean = true, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            if (countRecovery) recordAutoRecovery(module, t.message ?: t.javaClass.simpleName)
            log(if (countRecovery) DiagLevel.ERROR else DiagLevel.WARN, module, "${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    fun log(level: DiagLevel, module: String, message: String, tr: Throwable? = null) {
        val stack = if (tr != null && (level == DiagLevel.ERROR || level == DiagLevel.CRASH)) {
            val sw = StringWriter()
            tr.printStackTrace(PrintWriter(sw))
            sw.toString().lineSequence().take(10).joinToString("\n")
        } else ""
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        synchronized(lock) {
            if (ringBuffer.size >= MAX_RING_ENTRIES) ringBuffer.removeFirst()
            ringBuffer.addLast(DiagEntry(ts, level, module, message, stack))
            if (level == DiagLevel.ERROR || level == DiagLevel.CRASH) lastIssueSummary = "[$module] $message"
        }
        when (level) {
            DiagLevel.INFO -> Log.i(TAG, "[$module] $message")
            DiagLevel.WARN -> Log.w(TAG, "[$module] $message")
            DiagLevel.ERROR, DiagLevel.CRASH -> Log.e(TAG, "[$module] $message", tr)
        }
    }

    private fun recordCrashSync(ctx: Context, module: String, tr: Throwable) {
        log(DiagLevel.CRASH, module, "${tr.javaClass.simpleName}: ${tr.message}", tr)
        val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val prevCrash = meta.getLong(KEY_LAST_CRASH_TIME, 0L)
        val streak = if (now - prevCrash < CRASH_WINDOW_MS) meta.getInt(KEY_CRASH_STREAK, 0) + 1 else 1
        meta.edit().putLong(KEY_LAST_CRASH_TIME, now).putInt(KEY_CRASH_STREAK, streak).putBoolean(KEY_SAFE_FALLBACK, streak >= 2).commit()
        File(ctx.filesDir, CRASH_FILE_NAME).writeText(buildReport(ctx), Charsets.UTF_8)
    }

    fun buildReport(context: Context): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val sb = StringBuilder(2048)
        sb.append("=== iOS Volume Control Final Destek Raporu ===\n")
        sb.append("Cihaz: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})\n")
        sb.append("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("Bellek: ${usedMb}MB / ${maxMb}MB | Koruma: $safeFallbackActive | Kurtarma: $autoRecoveryCount\n")
        sb.append("Son Kayıt: $lastIssueSummary\n\n")
        val entries = synchronized(lock) { ringBuffer.toList() }
        entries.takeLast(50).forEach { e ->
            sb.append("${e.timestamp} [${e.level.name}] [${e.module}] ${e.message}\n")
            if (e.stackPreview.isNotEmpty()) sb.append(e.stackPreview).append('\n')
        }
        return sb.toString()
    }
}

// ============================================================================
// 2. RENK, GECE MODU, YENİ MODELLER (BEZEL NOTCH, SIVI/BUZLU CAM, LABORATUVAR)
// ============================================================================

object ColorHelper {
    fun withAlpha(color: Int, alphaFloat: Float): Int {
        val a = (alphaFloat.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    fun opaque(color: Int): Int = Color.rgb(Color.red(color), Color.green(color), Color.blue(color))

    fun luminance(color: Int): Float {
        val r = Color.red(color) / 255f
        val g = Color.green(color) / 255f
        val b = Color.blue(color) / 255f
        return (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
    }

    fun blend(c1: Int, c2: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val a = (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * f).roundToInt().coerceIn(0, 255)
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).roundToInt().coerceIn(0, 255)
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).roundToInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    fun ensureContrastFill(bgColor: Int, bgAlpha: Float, preferredFill: Int): Int {
        val effLum = if (bgAlpha < 0.25f) 0.20f else luminance(bgColor)
        val fillLum = luminance(preferredFill)
        return when {
            effLum > 0.62f && fillLum > 0.65f -> Color.rgb(22, 26, 34)
            effLum < 0.28f && fillLum < 0.26f -> Color.rgb(248, 250, 255)
            else -> preferredFill
        }
    }

    fun toHexRgb(color: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and color)
}

object NightModeHelper {
    fun isNightActive(cfg: PrefsConfig): Boolean {
        if (!cfg.nightModeEnabled) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val start = cfg.nightStartHour.coerceIn(0, 23)
        val end = cfg.nightEndHour.coerceIn(0, 23)
        if (start == end) return true
        return if (start < end) hour in start until end else (hour >= start || hour < end)
    }

    fun resolveDimFactor(cfg: PrefsConfig): Float =
        if (isNightActive(cfg)) cfg.nightDimFactor.coerceIn(0.35f, 0.90f) else 1f
}

enum class OverlaySide(val label: String) {
    LEFT("Sol Kenar"),
    RIGHT("Sağ Kenar")
}

enum class BarLayoutStyle(val label: String, val desc: String) {
    IOS_CAPSULE("iOS Kapsül", "Klasik tok cam kapsül + ince şerit"),
    BEZEL_NOTCH("Bezel Notch", "Çerçeveden uzayan saf siyah minimalist çentik")
}

enum class GlassMaterial(val label: String, val desc: String) {
    LIQUID_GLASS("Sıvı Cam", "Çift speküler rim + kayan optik yansıma bandı"),
    FROSTED_GLASS("Buzlu Cam", "Mat, kadifemsi ve düşük yansımalı tok cam")
}

enum class SignatureAnimPreset(val label: String, val desc: String) {
    OPTIC_FLIP("Optik Flip (3D)", "Kenar menteşesinden 3B dönüp parlayarak oturur"),
    SURFACE_TENSION("Sıvı Gerilim", "Damla gibi şişip akışkan biçimde uzar"),
    CAMERA_ZOOM("Derinlik Odaklı", "Arka plandan lens odağıyla öne fırlar"),
    MOMENTUM_RIBBON("İvme Kayışı", "Önce çerçeve, ardından dolgu gecikmeli gelir"),
    BEZEL_TEAR("Çerçeve Yırtılması", "Bezelle bütünleşik uzar, bıçak gibi toplanır"),
    CUSTOM_LAB("Laboratuvar", "Giriş ve kapanış katmanlarını kendin miksle")
}

enum class BezelExitStyle(val label: String, val desc: String) {
    BEZEL_STRETCH("Sıvı Çekme", "Lastik gibi uzayıp çerçeveye geri emilir"),
    FLUSH_SLIDE("Mekanik Kayma", "Sıfır yaylanma, keskin düz çizgide kaybolur"),
    TAB_UNFOLD("Kulakçık Kapanış", "İçeriden incelip çizgi halinde kapanır")
}

enum class SmartBrakeLevel(val label: String, val extraMs: Long, val maxMs: Long) {
    OFF("Kapalı", 0L, 260L),
    LIGHT("Hafif", 35L, 285L),
    BALANCED("Dengeli", 65L, 320L),
    STRONG("Sert", 105L, 360L)
}

enum class SpringPreset(val label: String, val desc: String, val stiffness: Float, val damping: Float, val stretch: Float) {
    TIGHT("Sıkı", "Net ve hızlı tepki", 520f, 38f, 0.55f),
    BALANCED("Dengeli", "iOS hissine en yakın", 370f, 27f, 0.90f),
    SOFT("Yumuşak", "Rahat ve akıcı", 265f, 23f, 0.95f),
    ELASTIC("Lastik", "Belirgin yaylanma", 400f, 19f, 1.25f)
}

enum class VisualThemePreset(val label: String, val desc: String) {
    IOS_LIQUID("Sıvı Cam", "Speküler yansımalı koyu iOS camı"),
    FROSTED_DARK("Buzlu Koyu", "Mat, sakin, yüksek okunurluk"),
    CRYSTAL_LIGHT("Kristal Açık", "Açık gövde ve koyu dolgu"),
    PERFORMANCE("Pil Dostu", "Hafif katmanlar, maksimum akıcılık")
}

enum class RenderMode(val label: String, val desc: String) {
    HIGH_QUALITY_GLASS("Zengin Cam", "Yansıma, mikro doku ve kenar ışığı açık"),
    LIGHT_FAST("Hafif / Hızlı", "En düşük pil tüketimi, sade görünüm")
}

enum class OverlayPhase {
    HIDDEN,
    ENTERING,
    CAPSULE_IDLE,
    SLIM_ACTIVE,
    EXPANDED_MENU,
    EXITING
}

data class LabAnimConfig(
    val scaleFrom: Float = 0.78f,
    val tiltDegX: Float = 14f,
    val tiltDegY: Float = 18f,
    val slideDp: Float = 26f,
    val fadeSharpness: Float = 1.1f,
    val followDelayMs: Int = 28
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("scaleFrom", scaleFrom.toDouble())
        put("tiltDegX", tiltDegX.toDouble())
        put("tiltDegY", tiltDegY.toDouble())
        put("slideDp", slideDp.toDouble())
        put("fadeSharpness", fadeSharpness.toDouble())
        put("followDelayMs", followDelayMs)
    }

    companion object {
        fun fromJson(o: JSONObject?, def: LabAnimConfig): LabAnimConfig {
            if (o == null) return def
            return LabAnimConfig(
                scaleFrom = o.optDouble("scaleFrom", def.scaleFrom.toDouble()).toFloat().coerceIn(0.55f, 1.0f),
                tiltDegX = o.optDouble("tiltDegX", def.tiltDegX.toDouble()).toFloat().coerceIn(0f, 38f),
                tiltDegY = o.optDouble("tiltDegY", def.tiltDegY.toDouble()).toFloat().coerceIn(0f, 38f),
                slideDp = o.optDouble("slideDp", def.slideDp.toDouble()).toFloat().coerceIn(0f, 72f),
                fadeSharpness = o.optDouble("fadeSharpness", def.fadeSharpness.toDouble()).toFloat().coerceIn(0.5f, 2.4f),
                followDelayMs = o.optInt("followDelayMs", def.followDelayMs).coerceIn(0, 60)
            )
        }
    }
}

data class PrefsConfig(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val onboardingCompleted: Boolean = false,
    // Düzen & Konum
    val barLayoutStyle: BarLayoutStyle = BarLayoutStyle.IOS_CAPSULE,
    val glassMaterial: GlassMaterial = GlassMaterial.LIQUID_GLASS,
    val overlaySide: OverlaySide = OverlaySide.RIGHT,
    val verticalPositionRatio: Float = 0.40f,
    val capsuleWidthDp: Float = 56f,
    val capsuleHeightDp: Float = 176f,
    val slimWidthDp: Float = 13f,
    val slimHeightDp: Float = 204f,
    val landscapeWidthDp: Float = 188f,
    val landscapeHeightDp: Float = 11f,
    val cornerRadiusRatio: Float = 0.50f,
    // Bezel Notch özel ayarları
    val bezelThicknessDp: Float = 22f,
    val bezelLengthDp: Float = 184f,
    val bezelFillColor: Int = Color.rgb(255, 255, 255),
    val bezelExitStyle: BezelExitStyle = BezelExitStyle.BEZEL_STRETCH,
    // Süreler
    val capsuleIdleTimeoutMs: Long = 1900L,
    val slimIdleTimeoutMs: Long = 2600L,
    // Hız & Tepki (APK derlemeden canlı ayar)
    val holdDelayMs: Int = 430,
    val repeatSpeedMs: Int = 145,
    val smartBrake: SmartBrakeLevel = SmartBrakeLevel.BALANCED,
    // Animasyon & Fizik
    val animPreset: SignatureAnimPreset = SignatureAnimPreset.OPTIC_FLIP,
    val enterLab: LabAnimConfig = LabAnimConfig(0.76f, 12f, 22f, 28f, 1.0f, 28),
    val exitLab: LabAnimConfig = LabAnimConfig(0.84f, 10f, 16f, 22f, 1.3f, 14),
    val springPreset: SpringPreset = SpringPreset.BALANCED,
    val stretchEnabled: Boolean = true,
    val stretchIntensity: Float = 0.92f,
    val directionalStretchSensitivity: Float = 1.15f,
    val springStiffness: Float = 370f,
    val springDamping: Float = 27f,
    val animationSpeedMultiplier: Float = 1.0f,
    val velocityStretchEnabled: Boolean = true,
    val wallCollisionEnabled: Boolean = true,
    val liquidSloshEnabled: Boolean = true,
    // Dokunuş davranışları
    val magneticSnapEnabled: Boolean = true,
    val singleTapIconCycleMode: Boolean = true,
    val outsideTouchDismissEnabled: Boolean = true,
    // Renkler
    val barBodyColor: Int = Color.rgb(24, 28, 36),
    val barBodyAlpha: Float = 0.80f,
    val fillColor: Int = Color.rgb(255, 255, 255),
    val fillAlpha: Float = 0.94f,
    val blurEdgeHighlight: Float = 0.52f,
    val glassFrostedIntensity: Float = 0.36f,
    val glassGrainIntensity: Float = 0.04f,
    val glassSheenEnabled: Boolean = true,
    val autoContrastGuard: Boolean = true,
    val thresholdFeedbackEnabled: Boolean = true,
    // Gece Modu
    val nightModeEnabled: Boolean = false,
    val nightStartHour: Int = 23,
    val nightEndHour: Int = 7,
    val nightDimFactor: Float = 0.62f,
    // Tema-kilitli bağımsız mod ikon renkleri
    val iconNormalColor: Int = DEFAULT_ICON_NORMAL,
    val iconVibrateColor: Int = DEFAULT_ICON_VIBRATE,
    val iconSilentColor: Int = DEFAULT_ICON_SILENT,
    // Ses & Performans
    val hapticTickEnabled: Boolean = true,
    val smoothVisualTracking: Boolean = true,
    val btVolumeMemoryEnabled: Boolean = false,
    val headsetSafeVolumeRatio: Float = 0.45f,
    val renderMode: RenderMode = RenderMode.HIGH_QUALITY_GLASS,
    val uiBackdropBlurEnabled: Boolean = false
) {
    fun applySpringPreset(preset: SpringPreset): PrefsConfig = copy(
        springPreset = preset,
        springStiffness = preset.stiffness,
        springDamping = preset.damping,
        stretchIntensity = preset.stretch
    )

    fun applyVisualPreset(preset: VisualThemePreset): PrefsConfig = when (preset) {
        VisualThemePreset.IOS_LIQUID -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            glassMaterial = GlassMaterial.LIQUID_GLASS,
            barBodyColor = Color.rgb(24, 28, 36), barBodyAlpha = 0.80f,
            fillColor = Color.rgb(255, 255, 255), fillAlpha = 0.94f,
            glassFrostedIntensity = 0.36f, glassGrainIntensity = 0.04f,
            blurEdgeHighlight = 0.56f, glassSheenEnabled = true, stretchEnabled = true
        )
        VisualThemePreset.FROSTED_DARK -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            glassMaterial = GlassMaterial.FROSTED_GLASS,
            barBodyColor = Color.rgb(18, 20, 26), barBodyAlpha = 0.90f,
            fillColor = Color.rgb(235, 240, 248), fillAlpha = 0.96f,
            glassFrostedIntensity = 0.45f, glassGrainIntensity = 0.02f,
            blurEdgeHighlight = 0.28f, glassSheenEnabled = false
        )
        VisualThemePreset.CRYSTAL_LIGHT -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            glassMaterial = GlassMaterial.LIQUID_GLASS,
            barBodyColor = Color.rgb(232, 238, 248), barBodyAlpha = 0.80f,
            fillColor = Color.rgb(20, 24, 34), fillAlpha = 0.92f,
            glassFrostedIntensity = 0.42f, glassGrainIntensity = 0.04f,
            blurEdgeHighlight = 0.65f, glassSheenEnabled = true, autoContrastGuard = true
        )
        VisualThemePreset.PERFORMANCE -> copy(
            renderMode = RenderMode.LIGHT_FAST,
            glassMaterial = GlassMaterial.FROSTED_GLASS,
            barBodyColor = Color.rgb(22, 26, 34), barBodyAlpha = 0.90f,
            fillColor = Color.rgb(255, 255, 255), fillAlpha = 0.95f,
            glassFrostedIntensity = 0f, glassGrainIntensity = 0f, glassSheenEnabled = false
        )
    }

    fun resetModeIconColors(): PrefsConfig = copy(
        iconNormalColor = DEFAULT_ICON_NORMAL,
        iconVibrateColor = DEFAULT_ICON_VIBRATE,
        iconSilentColor = DEFAULT_ICON_SILENT
    )

    fun resolveIconColor(ringerMode: Int, isMutedZero: Boolean): Int = when {
        ringerMode == AudioManager.RINGER_MODE_SILENT || isMutedZero -> iconSilentColor
        ringerMode == AudioManager.RINGER_MODE_VIBRATE -> iconVibrateColor
        else -> iconNormalColor
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", CURRENT_SCHEMA_VERSION)
        put("onboardingCompleted", onboardingCompleted)
        put("barLayoutStyle", barLayoutStyle.name)
        put("glassMaterial", glassMaterial.name)
        put("overlaySide", overlaySide.name)
        put("verticalPositionRatio", verticalPositionRatio.toDouble())
        put("capsuleWidthDp", capsuleWidthDp.toDouble())
        put("capsuleHeightDp", capsuleHeightDp.toDouble())
        put("slimWidthDp", slimWidthDp.toDouble())
        put("slimHeightDp", slimHeightDp.toDouble())
        put("landscapeWidthDp", landscapeWidthDp.toDouble())
        put("landscapeHeightDp", landscapeHeightDp.toDouble())
        put("cornerRadiusRatio", cornerRadiusRatio.toDouble())
        put("bezelThicknessDp", bezelThicknessDp.toDouble())
        put("bezelLengthDp", bezelLengthDp.toDouble())
        put("bezelFillColor", bezelFillColor)
        put("bezelExitStyle", bezelExitStyle.name)
        put("capsuleIdleTimeoutMs", capsuleIdleTimeoutMs)
        put("slimIdleTimeoutMs", slimIdleTimeoutMs)
        put("holdDelayMs", holdDelayMs)
        put("repeatSpeedMs", repeatSpeedMs)
        put("smartBrake", smartBrake.name)
        put("animPreset", animPreset.name)
        put("enterLab", enterLab.toJson())
        put("exitLab", exitLab.toJson())
        put("springPreset", springPreset.name)
        put("stretchEnabled", stretchEnabled)
        put("stretchIntensity", stretchIntensity.toDouble())
        put("directionalStretchSensitivity", directionalStretchSensitivity.toDouble())
        put("springStiffness", springStiffness.toDouble())
        put("springDamping", springDamping.toDouble())
        put("animationSpeedMultiplier", animationSpeedMultiplier.toDouble())
        put("velocityStretchEnabled", velocityStretchEnabled)
        put("wallCollisionEnabled", wallCollisionEnabled)
        put("liquidSloshEnabled", liquidSloshEnabled)
        put("magneticSnapEnabled", magneticSnapEnabled)
        put("singleTapIconCycleMode", singleTapIconCycleMode)
        put("outsideTouchDismissEnabled", outsideTouchDismissEnabled)
        put("barBodyColor", barBodyColor)
        put("barBodyAlpha", barBodyAlpha.toDouble())
        put("fillColor", fillColor)
        put("fillAlpha", fillAlpha.toDouble())
        put("blurEdgeHighlight", blurEdgeHighlight.toDouble())
        put("glassFrostedIntensity", glassFrostedIntensity.toDouble())
        put("glassGrainIntensity", glassGrainIntensity.toDouble())
        put("glassSheenEnabled", glassSheenEnabled)
        put("autoContrastGuard", autoContrastGuard)
        put("thresholdFeedbackEnabled", thresholdFeedbackEnabled)
        put("nightModeEnabled", nightModeEnabled)
        put("nightStartHour", nightStartHour)
        put("nightEndHour", nightEndHour)
        put("nightDimFactor", nightDimFactor.toDouble())
        put("iconNormalColor", iconNormalColor)
        put("iconVibrateColor", iconVibrateColor)
        put("iconSilentColor", iconSilentColor)
        put("hapticTickEnabled", hapticTickEnabled)
        put("smoothVisualTracking", smoothVisualTracking)
        put("btVolumeMemoryEnabled", btVolumeMemoryEnabled)
        put("headsetSafeVolumeRatio", headsetSafeVolumeRatio.toDouble())
        put("renderMode", renderMode.name)
        put("uiBackdropBlurEnabled", uiBackdropBlurEnabled)
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 5
        val DEFAULT_ICON_NORMAL: Int = Color.rgb(10, 132, 255)
        val DEFAULT_ICON_VIBRATE: Int = Color.rgb(255, 214, 10)
        val DEFAULT_ICON_SILENT: Int = Color.rgb(255, 69, 58)

        private inline fun <reified T : Enum<T>> optEnum(j: JSONObject, key: String, fallback: T): T =
            runCatching { enumValueOf<T>(j.optString(key, fallback.name)) }.getOrDefault(fallback)

        private fun optFloatSafe(j: JSONObject, key: String, fallback: Float, minV: Float, maxV: Float): Float {
            val d = j.optDouble(key, fallback.toDouble())
            return (if (d.isFinite()) d.toFloat() else fallback).coerceIn(minV, maxV)
        }

        fun fromJson(j: JSONObject): PrefsConfig {
            val d = PrefsConfig()
            return PrefsConfig(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                onboardingCompleted = j.optBoolean("onboardingCompleted", d.onboardingCompleted),
                barLayoutStyle = optEnum(j, "barLayoutStyle", d.barLayoutStyle),
                glassMaterial = optEnum(j, "glassMaterial", d.glassMaterial),
                overlaySide = optEnum(j, "overlaySide", d.overlaySide),
                verticalPositionRatio = optFloatSafe(j, "verticalPositionRatio", d.verticalPositionRatio, 0.16f, 0.78f),
                capsuleWidthDp = optFloatSafe(j, "capsuleWidthDp", d.capsuleWidthDp, 42f, 78f),
                capsuleHeightDp = optFloatSafe(j, "capsuleHeightDp", d.capsuleHeightDp, 128f, 232f),
                slimWidthDp = optFloatSafe(j, "slimWidthDp", d.slimWidthDp, 8f, 22f),
                slimHeightDp = optFloatSafe(j, "slimHeightDp", d.slimHeightDp, 144f, 260f),
                landscapeWidthDp = optFloatSafe(j, "landscapeWidthDp", d.landscapeWidthDp, 128f, 280f),
                landscapeHeightDp = optFloatSafe(j, "landscapeHeightDp", d.landscapeHeightDp, 8f, 18f),
                cornerRadiusRatio = optFloatSafe(j, "cornerRadiusRatio", d.cornerRadiusRatio, 0.18f, 0.50f),
                bezelThicknessDp = optFloatSafe(j, "bezelThicknessDp", d.bezelThicknessDp, 14f, 40f),
                bezelLengthDp = optFloatSafe(j, "bezelLengthDp", d.bezelLengthDp, 120f, 260f),
                bezelFillColor = ColorHelper.opaque(j.optInt("bezelFillColor", d.bezelFillColor)),
                bezelExitStyle = optEnum(j, "bezelExitStyle", d.bezelExitStyle),
                capsuleIdleTimeoutMs = j.optLong("capsuleIdleTimeoutMs", d.capsuleIdleTimeoutMs).coerceIn(700L, 6000L),
                slimIdleTimeoutMs = j.optLong("slimIdleTimeoutMs", d.slimIdleTimeoutMs).coerceIn(900L, 7000L),
                holdDelayMs = j.optInt("holdDelayMs", d.holdDelayMs).coerceIn(250, 650),
                repeatSpeedMs = j.optInt("repeatSpeedMs", d.repeatSpeedMs).coerceIn(70, 300),
                smartBrake = optEnum(j, "smartBrake", d.smartBrake),
                animPreset = optEnum(j, "animPreset", d.animPreset),
                enterLab = LabAnimConfig.fromJson(j.optJSONObject("enterLab"), d.enterLab),
                exitLab = LabAnimConfig.fromJson(j.optJSONObject("exitLab"), d.exitLab),
                springPreset = optEnum(j, "springPreset", d.springPreset),
                stretchEnabled = j.optBoolean("stretchEnabled", d.stretchEnabled),
                stretchIntensity = optFloatSafe(j, "stretchIntensity", d.stretchIntensity, 0f, 1.5f),
                directionalStretchSensitivity = optFloatSafe(j, "directionalStretchSensitivity", d.directionalStretchSensitivity, 0.3f, 2.0f),
                springStiffness = optFloatSafe(j, "springStiffness", d.springStiffness, 140f, 760f),
                springDamping = optFloatSafe(j, "springDamping", d.springDamping, 10f, 52f),
                animationSpeedMultiplier = optFloatSafe(j, "animationSpeedMultiplier", d.animationSpeedMultiplier, 0.5f, 1.9f),
                velocityStretchEnabled = j.optBoolean("velocityStretchEnabled", d.velocityStretchEnabled),
                wallCollisionEnabled = j.optBoolean("wallCollisionEnabled", d.wallCollisionEnabled),
                liquidSloshEnabled = j.optBoolean("liquidSloshEnabled", d.liquidSloshEnabled),
                magneticSnapEnabled = j.optBoolean("magneticSnapEnabled", d.magneticSnapEnabled),
                singleTapIconCycleMode = j.optBoolean("singleTapIconCycleMode", d.singleTapIconCycleMode),
                outsideTouchDismissEnabled = j.optBoolean("outsideTouchDismissEnabled", d.outsideTouchDismissEnabled),
                barBodyColor = ColorHelper.opaque(j.optInt("barBodyColor", d.barBodyColor)),
                barBodyAlpha = optFloatSafe(j, "barBodyAlpha", d.barBodyAlpha, 0.16f, 1.0f),
                fillColor = ColorHelper.opaque(j.optInt("fillColor", d.fillColor)),
                fillAlpha = optFloatSafe(j, "fillAlpha", d.fillAlpha, 0.35f, 1.0f),
                blurEdgeHighlight = optFloatSafe(j, "blurEdgeHighlight", d.blurEdgeHighlight, 0f, 1.0f),
                glassFrostedIntensity = optFloatSafe(j, "glassFrostedIntensity", d.glassFrostedIntensity, 0f, 0.90f),
                glassGrainIntensity = optFloatSafe(j, "glassGrainIntensity", d.glassGrainIntensity, 0f, 0.35f),
                glassSheenEnabled = j.optBoolean("glassSheenEnabled", d.glassSheenEnabled),
                autoContrastGuard = j.optBoolean("autoContrastGuard", d.autoContrastGuard),
                thresholdFeedbackEnabled = j.optBoolean("thresholdFeedbackEnabled", d.thresholdFeedbackEnabled),
                nightModeEnabled = j.optBoolean("nightModeEnabled", d.nightModeEnabled),
                nightStartHour = j.optInt("nightStartHour", d.nightStartHour).coerceIn(0, 23),
                nightEndHour = j.optInt("nightEndHour", d.nightEndHour).coerceIn(0, 23),
                nightDimFactor = optFloatSafe(j, "nightDimFactor", d.nightDimFactor, 0.35f, 0.90f),
                iconNormalColor = ColorHelper.opaque(j.optInt("iconNormalColor", d.iconNormalColor)),
                iconVibrateColor = ColorHelper.opaque(j.optInt("iconVibrateColor", d.iconVibrateColor)),
                iconSilentColor = ColorHelper.opaque(j.optInt("iconSilentColor", d.iconSilentColor)),
                hapticTickEnabled = j.optBoolean("hapticTickEnabled", d.hapticTickEnabled),
                smoothVisualTracking = j.optBoolean("smoothVisualTracking", d.smoothVisualTracking),
                btVolumeMemoryEnabled = j.optBoolean("btVolumeMemoryEnabled", d.btVolumeMemoryEnabled),
                headsetSafeVolumeRatio = optFloatSafe(j, "headsetSafeVolumeRatio", d.headsetSafeVolumeRatio, 0.10f, 1.0f),
                renderMode = optEnum(j, "renderMode", d.renderMode),
                uiBackdropBlurEnabled = j.optBoolean("uiBackdropBlurEnabled", d.uiBackdropBlurEnabled)
            )
        }
    }
}

object PrefsStore {
    private const val FILE_NAME = "ios_volume_prefs_v5.json"
    private const val TMP_FILE_NAME = "ios_volume_prefs_v5.json.tmp"
    private const val MIRROR_PREFS = "ios_volume_prefs_mirror"
    private const val KEY_JSON = "json_blob"
    private const val KEY_LAST_SPEAKER_RATIO = "last_speaker_ratio"
    private const val KEY_LAST_HEADSET_RATIO = "last_headset_ratio"
    const val ACTION_PREFS_UPDATED = "com.iosvolume.control.ACTION_PREFS_UPDATED"

    private val writeHandler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null
    @Volatile private var cachedConfig: PrefsConfig? = null

    fun load(context: Context): PrefsConfig {
        cachedConfig?.let { return it }
        val ctx = context.applicationContext
        val cfg = DiagnosticEngine.safeRun("Prefs", PrefsConfig()) {
            val file = File(ctx.filesDir, FILE_NAME)
            val rawText = if (file.exists() && file.length() > 2L) file.readText(Charsets.UTF_8)
            else ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null)
            if (rawText.isNullOrBlank()) PrefsConfig() else PrefsConfig.fromJson(JSONObject(rawText))
        }
        cachedConfig = cfg
        return cfg
    }

    fun save(context: Context, config: PrefsConfig, immediate: Boolean = false) {
        val ctx = context.applicationContext
        cachedConfig = config
        val writeBlock = {
            DiagnosticEngine.safeRunUnit("Prefs") {
                val serialized = config.toJson().toString()
                val tmp = File(ctx.filesDir, TMP_FILE_NAME)
                val target = File(ctx.filesDir, FILE_NAME)
                tmp.writeText(serialized, Charsets.UTF_8)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeText(serialized, Charsets.UTF_8)
                    tmp.delete()
                }
                ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_JSON, serialized).apply()
                ctx.sendBroadcast(Intent(ACTION_PREFS_UPDATED).setPackage(ctx.packageName))
            }
        }
        pendingRunnable?.let { writeHandler.removeCallbacks(it) }
        if (immediate) {
            pendingRunnable = null
            writeBlock()
        } else {
            val r = Runnable { pendingRunnable = null; writeBlock() }
            pendingRunnable = r
            writeHandler.postDelayed(r, 110L)
        }
    }

    fun saveLastSpeakerRatio(context: Context, ratio: Float) {
        context.applicationContext.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_LAST_SPEAKER_RATIO, ratio.coerceIn(0f, 1f)).apply()
    }

    fun loadLastSpeakerRatio(context: Context, fallback: Float = 0.40f): Float =
        context.applicationContext.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_LAST_SPEAKER_RATIO, fallback).coerceIn(0f, 1f)

    fun saveLastHeadsetRatio(context: Context, ratio: Float) {
        context.applicationContext.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
            .edit().putFloat(KEY_LAST_HEADSET_RATIO, ratio.coerceIn(0f, 1f)).apply()
    }

    fun exportJson(config: PrefsConfig): String = config.toJson().toString(2)

    fun importJson(context: Context, raw: String): Result<PrefsConfig> = runCatching {
        val parsed = PrefsConfig.fromJson(JSONObject(raw.trim()))
        save(context, parsed, immediate = true)
        parsed
    }

    fun resetAll(context: Context): PrefsConfig {
        val fresh = PrefsConfig(onboardingCompleted = true)
        save(context, fresh, immediate = true)
        return fresh
    }
}

// ============================================================================
// 3. YAY MOTORU, SES MATEMATİĞİ, HAPTİK, BLUETOOTH & KISAYOLLAR
// ============================================================================

class SpringChannel(
    var value: Float = 0f,
    var stiffness: Float = 370f,
    var damping: Float = 27f
) {
    var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = if (v.isFinite()) v else 0f
        velocity = 0f
    }

    fun impulse(deltaVelocity: Float) {
        if (deltaVelocity.isFinite()) velocity = (velocity + deltaVelocity).coerceIn(-68f, 68f)
    }

    fun step(dtSec: Float, target: Float, speedScale: Float = 1f): Boolean {
        val safeTarget = if (target.isFinite()) target else value
        if (!value.isFinite() || !velocity.isFinite()) { snapTo(safeTarget); return true }
        val clampedDt = dtSec.coerceIn(0f, 0.05f) * speedScale.coerceIn(0.4f, 2.2f)
        if (clampedDt <= 0f) return isSettled(safeTarget)
        var remaining = clampedDt
        val maxSubStep = 0.008f
        while (remaining > 0f) {
            val h = min(remaining, maxSubStep)
            velocity += (-stiffness * (value - safeTarget) - damping * velocity) * h
            value += velocity * h
            remaining -= h
        }
        if (!value.isFinite() || !velocity.isFinite()) { snapTo(safeTarget); return true }
        if (isSettled(safeTarget)) { value = safeTarget; velocity = 0f; return true }
        return false
    }

    fun isSettled(target: Float, epsPos: Float = 0.0012f, epsVel: Float = 0.012f): Boolean =
        abs(value - target) <= epsPos && abs(velocity) <= epsVel
}

data class VolumeApplyResult(val step: Int, val maxStep: Int, val appliedRatio: Float, val changed: Boolean)

object VolumeMath {
    fun getMaxMediaStep(audioManager: AudioManager): Int =
        DiagnosticEngine.safeRun("AudioBridge", 15, countRecovery = false) {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        }

    fun getCurrentMediaStep(audioManager: AudioManager): Int =
        DiagnosticEngine.safeRun("AudioBridge", 0, countRecovery = false) {
            val maxV = getMaxMediaStep(audioManager)
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxV)
        }

    fun effectiveMuteDeadzone(maxVol: Int): Float = if (maxVol >= 50) 0.005f else 0.015f

    fun ratioToStep(ratio: Float, maxVol: Int): Int {
        val safeMax = maxVol.coerceAtLeast(1)
        val clamped = if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 0f
        if (clamped <= effectiveMuteDeadzone(safeMax)) return 0
        if (clamped >= 0.985f) return safeMax
        return (clamped * safeMax).roundToInt().coerceIn(1, safeMax)
    }

    fun stepToRatio(step: Int, maxVol: Int): Float =
        (step.toFloat() / maxVol.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)

    fun applyMediaRatio(audioManager: AudioManager, ratio: Float, lastAppliedStep: Int): VolumeApplyResult {
        val maxV = getMaxMediaStep(audioManager)
        val targetStep = ratioToStep(ratio, maxV)
        var changed = false
        if (targetStep != lastAppliedStep) {
            DiagnosticEngine.safeRunUnit("AudioBridge", countRecovery = false) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                changed = true
            }
        }
        return VolumeApplyResult(targetStep, maxV, stepToRatio(targetStep, maxV), changed)
    }

    fun setStreamStepSafe(audioManager: AudioManager, streamType: Int, step: Int) {
        DiagnosticEngine.safeRunUnit("AudioBridge", countRecovery = false) {
            val maxV = audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
            audioManager.setStreamVolume(streamType, step.coerceIn(0, maxV), 0)
        }
    }

    fun getStreamMaxSafe(audioManager: AudioManager, streamType: Int): Int =
        DiagnosticEngine.safeRun("AudioBridge", 15, countRecovery = false) {
            audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
        }

    fun getStreamStepSafe(audioManager: AudioManager, streamType: Int): Int =
        DiagnosticEngine.safeRun("AudioBridge", 0, countRecovery = false) {
            val maxV = audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
            audioManager.getStreamVolume(streamType).coerceIn(0, maxV)
        }

    fun dispatchMediaKey(audioManager: AudioManager, keyCode: Int) {
        DiagnosticEngine.safeRunUnit("MediaKey", countRecovery = false) {
            val now = SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now + 8L, KeyEvent.ACTION_UP, keyCode, 0))
        }
    }

    fun resolveAssistantStream(): Int = 11
}

object HapticHelper {
    fun tick(context: Context, view: View?, strong: Boolean = false) {
        DiagnosticEngine.safeRunUnit("Haptic", countRecovery = false) {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    vibrator.vibrate(VibrationEffect.createPredefined(if (strong) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(if (strong) 16L else 7L)
                }
            } else {
                view?.performHapticFeedback(if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }
}

data class BtRouteResult(val success: Boolean, val message: String)

class BluetoothOutputController(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && type == AudioDeviceInfo.TYPE_BLE_BROADCAST)

    fun isWiredHeadsetType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && type == AudioDeviceInfo.TYPE_USB_HEADSET)

    fun isAnyHeadsetConnected(): Boolean = DiagnosticEngine.safeRun("Bluetooth", false, countRecovery = false) {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isBluetoothType(it.type) || isWiredHeadsetType(it.type) }
    }

    fun getConnectedBtDevices(): List<AudioDeviceInfo> = DiagnosticEngine.safeRun("Bluetooth", emptyList(), countRecovery = false) {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isBluetoothType(it.type) }
    }

    fun getPrimaryBtLabel(): String? = getConnectedBtDevices().firstOrNull()?.productName?.toString()?.takeIf { it.isNotBlank() }
    fun isBtConnected(): Boolean = getConnectedBtDevices().isNotEmpty()

    fun switchOutput(toBluetooth: Boolean): BtRouteResult = DiagnosticEngine.safeRun("Bluetooth", BtRouteResult(false, "Sistem çıkışı değiştirmedi"), countRecovery = false) {
        if (toBluetooth && !isBtConnected()) return@safeRun BtRouteResult(false, "Bağlı Bluetooth cihaz yok")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val target = if (toBluetooth) audioManager.availableCommunicationDevices.firstOrNull { isBluetoothType(it.type) }
            else audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (target != null && audioManager.setCommunicationDevice(target)) {
                return@safeRun BtRouteResult(true, "Aktif çıkış: ${if (toBluetooth) (getPrimaryBtLabel() ?: "Bluetooth") else "Hoparlör"}")
            }
            BtRouteResult(false, "Medya çıkışı için sistem paneli açılıyor")
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = !toBluetooth
            BtRouteResult(true, if (toBluetooth) "Bluetooth seçildi" else "Hoparlör seçildi")
        }
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            DiagnosticEngine.safeRunUnit("Bluetooth", countRecovery = false) { audioManager.clearCommunicationDevice() }
        }
    }
}

object SystemShortcuts {
    private fun startSafe(context: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    }.getOrDefault(false)

    fun openSoundAssistant(context: Context) {
        val ok = runCatching {
            val i = context.packageManager.getLaunchIntentForPackage("com.samsung.android.soundassistant")
            if (i != null) startSafe(context, i) else false
        }.getOrDefault(false)
        if (!ok) {
            Toast.makeText(context, "Sound Assistant yüklü değil, Ses ayarları açılıyor", Toast.LENGTH_SHORT).show()
            startSafe(context, Intent(Settings.ACTION_SOUND_SETTINGS))
        }
    }

    fun openSamsungEqualizer(context: Context) {
        val panel = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL).apply {
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
            putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
        }
        if (startSafe(context, panel)) return
        val soundAlive = Intent().apply {
            component = ComponentName("com.sec.android.app.soundalive", "com.sec.android.app.soundalive.activity.SoundCraftActivity")
        }
        if (startSafe(context, soundAlive)) return
        val launch = context.packageManager.getLaunchIntentForPackage("com.sec.android.app.soundalive")
        if (launch != null && startSafe(context, launch)) return
        startSafe(context, Intent(Settings.ACTION_SOUND_SETTINGS))
    }

    fun openBluetoothPanel(context: Context) {
        if (!startSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) {
            startSafe(context, Intent("android.settings.panel.action.VOLUME"))
        }
    }

    fun openAccessibilitySettings(context: Context) {
        startSafe(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    fun openDndAccessSettings(context: Context) {
        startSafe(context, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
    }
}

// ============================================================================
// 4. SIVI CAM / BUZLU CAM / BEZEL NOTCH & İKON ÇİZİM MOTORU
// ============================================================================

class IconAndGlassRenderer(context: Context) {
    private val density = context.resources.displayMetrics.density
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val frostTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val meniscusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thresholdGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.BLACK }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
        pathEffect = CornerPathEffect(3.0f * density)
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }

    private val clipPath = Path()
    private val bezelPath = Path()
    private val iconPath = Path()
    private val waveArcRect = RectF()
    private val innerBarRect = RectF()
    private val shaderMatrix = Matrix()

    private var grainBitmap: Bitmap? = null
    private var grainShader: BitmapShader? = null
    private var lastBodyW = -1f; private var lastBodyH = -1f; private var lastBodyColor = 0; private var lastBodyAlpha = -1f
    private var bodyGradient: LinearGradient? = null
    private var lastSheenW = -1f; private var lastSheenH = -1f; private var sheenGradient: LinearGradient? = null
    private var lastRimH = -1f; private var lastRimAlpha = -1f; private var rimGradient: LinearGradient? = null
    private var lastGlowTop = -1f; private var lastGlowW = -1f; private var glowGradient: RadialGradient? = null

    init { ensureGrainTexture() }

    private fun ensureGrainTexture() {
        if (grainBitmap != null && grainShader != null) return
        DiagnosticEngine.safeRunUnit("GlassRender", countRecovery = false) {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            val rnd = Random(1580L)
            for (i in pixels.indices) {
                val lum = if (rnd.nextBoolean()) 255 else 0
                pixels[i] = Color.argb(10 + rnd.nextInt(30), lum, lum, lum)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            grainBitmap = bmp
            grainShader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            grainPaint.shader = grainShader
        }
    }

    private fun updateBodyGradient(rect: RectF, baseColor: Int, alpha: Float, isLiquid: Boolean) {
        if (bodyGradient == null || abs(rect.width() - lastBodyW) > 0.5f || abs(rect.height() - lastBodyH) > 0.5f || baseColor != lastBodyColor || abs(alpha - lastBodyAlpha) > 0.01f) {
            lastBodyW = rect.width(); lastBodyH = rect.height(); lastBodyColor = baseColor; lastBodyAlpha = alpha
            val topTint = ColorHelper.blend(baseColor, Color.WHITE, if (isLiquid) 0.16f else 0.06f)
            val botTint = ColorHelper.blend(baseColor, Color.BLACK, if (isLiquid) 0.18f else 0.10f)
            bodyGradient = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(
                    ColorHelper.withAlpha(topTint, (alpha * 1.04f).coerceIn(0f, 1f)),
                    ColorHelper.withAlpha(baseColor, alpha),
                    ColorHelper.withAlpha(botTint, (alpha * 1.06f).coerceIn(0f, 1f))
                ),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
            bodyPaint.shader = bodyGradient
        }
    }

    private fun updateSheen(rect: RectF) {
        if (sheenGradient == null || abs(rect.width() - lastSheenW) > 0.5f || abs(rect.height() - lastSheenH) > 0.5f) {
            lastSheenW = rect.width(); lastSheenH = rect.height()
            sheenGradient = LinearGradient(
                0f, 0f, rect.width(), rect.height() * 0.44f,
                intArrayOf(Color.argb(0, 255, 255, 255), Color.argb(62, 224, 240, 255), Color.argb(14, 255, 255, 255), Color.argb(0, 255, 255, 255)),
                floatArrayOf(0f, 0.36f, 0.62f, 1f), Shader.TileMode.CLAMP
            )
            sheenPaint.shader = sheenGradient
        }
    }

    private fun updateRim(rect: RectF, edgeHighlight: Float, isLiquid: Boolean) {
        if (rimGradient == null || abs(rect.height() - lastRimH) > 0.5f || abs(edgeHighlight - lastRimAlpha) > 0.01f) {
            lastRimH = rect.height(); lastRimAlpha = edgeHighlight
            val hi = (edgeHighlight * (if (isLiquid) 195f else 95f)).roundToInt().coerceIn(0, 255)
            val mid = (edgeHighlight * (if (isLiquid) 62f else 32f)).roundToInt().coerceIn(0, 255)
            rimGradient = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(Color.argb(hi, 255, 255, 255), Color.argb(mid, 195, 220, 255), Color.argb((hi * 0.64f).roundToInt(), 255, 255, 255)),
                floatArrayOf(0f, 0.50f, 1f), Shader.TileMode.CLAMP
            )
            rimPaint.shader = rimGradient
        }
    }

    // YENİ: Saf siyah, çerçeveden kopmayan Bezel Notch çizimi
    fun drawBezelNotch(
        canvas: Canvas,
        rect: RectF,
        side: OverlaySide,
        volumeRatio: Float,
        accentColor: Int,
        overallAlpha: Float,
        dimFactor: Float
    ) {
        if (rect.width() <= 1f || rect.height() <= 1f || overallAlpha <= 0.01f) return
        val rad = (rect.width() * 0.58f).coerceAtMost(18f * density)
        val radii = if (side == OverlaySide.RIGHT) {
            floatArrayOf(rad, rad, 0f, 0f, 0f, 0f, rad, rad)
        } else {
            floatArrayOf(0f, 0f, rad, rad, rad, rad, 0f, 0f)
        }
        bezelPath.reset()
        bezelPath.addRoundRect(rect, radii, Path.Direction.CW)
        bezelPaint.color = Color.argb((overallAlpha * 252f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawPath(bezelPath, bezelPaint)

        // İç minimalist çubuk
        val padH = (rect.width() * 0.28f).coerceAtLeast(3f * density)
        val padV = 12f * density
        innerBarRect.set(rect.left + padH, rect.top + padV, rect.right - padH, rect.bottom - padV)
        val innerRad = innerBarRect.width() * 0.5f
        frostTintPaint.color = Color.argb((overallAlpha * 56f).roundToInt(), 255, 255, 255)
        canvas.drawRoundRect(innerBarRect, innerRad, innerRad, frostTintPaint)

        val ratio = volumeRatio.coerceIn(0f, 1f)
        if (ratio > 0.005f) {
            val fillTop = innerBarRect.bottom - innerBarRect.height() * ratio
            val col = if (dimFactor < 0.99f) ColorHelper.blend(Color.BLACK, accentColor, dimFactor) else accentColor
            fillPaint.color = ColorHelper.withAlpha(col, overallAlpha)
            canvas.drawRoundRect(RectF(innerBarRect.left, fillTop, innerBarRect.right, innerBarRect.bottom), innerRad, innerRad, fillPaint)
        }
    }

    fun drawLiquidGlassBar(
        canvas: Canvas,
        rect: RectF,
        cornerRadius: Float,
        volumeRatio: Float,
        cfg: PrefsConfig,
        overallAlpha: Float,
        sheenShift01: Float,
        highQuality: Boolean,
        drawFill: Boolean = true,
        horizontal: Boolean = false,
        dimFactor: Float = 1f,
        sloshOffsetPx: Float = 0f
    ) {
        if (rect.width() <= 1f || rect.height() <= 1f || overallAlpha <= 0.01f) return
        val a = overallAlpha.coerceIn(0f, 1f)
        val dim = dimFactor.coerceIn(0.35f, 1f)
        val ratio = volumeRatio.coerceIn(0f, 1f)
        val isLiquid = cfg.glassMaterial == GlassMaterial.LIQUID_GLASS
        val zeroMuteDim = if (cfg.thresholdFeedbackEnabled && ratio <= 0.002f) 0.84f else 1f
        val effBodyAlpha = (cfg.barBodyAlpha * a * zeroMuteDim).coerceIn(0f, 1f)

        clipPath.reset()
        clipPath.addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)

        if (highQuality) {
            val bodyBase = if (dim < 0.99f) ColorHelper.blend(Color.BLACK, cfg.barBodyColor, dim) else cfg.barBodyColor
            updateBodyGradient(rect, bodyBase, effBodyAlpha, isLiquid)
            bodyPaint.shader = bodyGradient
            canvas.drawRect(rect, bodyPaint)
            val frostMult = if (isLiquid) 0.16f else 0.34f
            if (cfg.glassFrostedIntensity > 0.02f) {
                frostTintPaint.color = ColorHelper.withAlpha(
                    ColorHelper.blend(bodyBase, Color.rgb(218, 228, 245), 0.45f),
                    (cfg.glassFrostedIntensity * frostMult * a * dim).coerceIn(0f, 0.34f)
                )
                canvas.drawRect(rect, frostTintPaint)
            }
            if (cfg.glassGrainIntensity > 0.01f && grainShader != null) {
                grainPaint.alpha = (cfg.glassGrainIntensity * 255f * a * dim).roundToInt().coerceIn(0, 95)
                canvas.drawRect(rect, grainPaint)
            }
        } else {
            bodyPaint.shader = null
            bodyPaint.color = ColorHelper.withAlpha(cfg.barBodyColor, effBodyAlpha)
            canvas.drawRect(rect, bodyPaint)
        }

        if (drawFill && ratio > 0.001f) {
            val rawFill = if (cfg.autoContrastGuard) ColorHelper.ensureContrastFill(cfg.barBodyColor, cfg.barBodyAlpha, cfg.fillColor) else cfg.fillColor
            val fillCol = if (dim < 0.99f) ColorHelper.blend(Color.BLACK, rawFill, dim) else rawFill
            fillPaint.color = ColorHelper.withAlpha(fillCol, (cfg.fillAlpha * a).coerceIn(0f, 1f))
            if (horizontal) {
                val fillRight = (rect.left + rect.width() * ratio + sloshOffsetPx).coerceIn(rect.left, rect.right)
                canvas.drawRect(rect.left, rect.top, fillRight, rect.bottom, fillPaint)
            } else {
                val fillTop = (rect.bottom - rect.height() * ratio + sloshOffsetPx).coerceIn(rect.top, rect.bottom)
                canvas.drawRect(rect.left, fillTop, rect.right, rect.bottom, fillPaint)
                if (highQuality && isLiquid && ratio < 0.99f && rect.width() > 20f * density) {
                    meniscusPaint.color = Color.argb((a * 92f * dim).roundToInt(), 255, 255, 255)
                    canvas.drawRect(rect.left, fillTop, rect.right, fillTop + 1.8f * density, meniscusPaint)
                }
            }
        }

        if (highQuality && drawFill && !horizontal && cfg.thresholdFeedbackEnabled && ratio >= 0.992f) {
            if (glowGradient == null || abs(rect.top - lastGlowTop) > 1f || abs(rect.width() - lastGlowW) > 1f) {
                lastGlowTop = rect.top; lastGlowW = rect.width()
                glowGradient = RadialGradient(
                    rect.centerX(), rect.top + rect.width() * 0.25f, max(rect.width() * 1.1f, 16f),
                    intArrayOf(Color.argb((96 * dim).roundToInt(), 255, 255, 255), Color.argb(0, 255, 255, 255)),
                    null, Shader.TileMode.CLAMP
                )
                thresholdGlowPaint.shader = glowGradient
            }
            thresholdGlowPaint.alpha = (a * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + rect.width() * 1.25f, thresholdGlowPaint)
        }

        if (highQuality && isLiquid && cfg.glassSheenEnabled && !horizontal) {
            updateSheen(rect)
            shaderMatrix.reset()
            shaderMatrix.setTranslate(rect.left, rect.top + (sheenShift01 - 0.5f) * rect.height() * 0.52f)
            sheenGradient?.setLocalMatrix(shaderMatrix)
            sheenPaint.alpha = (a * 225f * dim).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect, sheenPaint)
        }
        canvas.restoreToCount(save)

        val rimStr = (if (highQuality) cfg.blurEdgeHighlight else cfg.blurEdgeHighlight * 0.45f) * dim
        if (rimStr > 0.02f) {
            updateRim(rect, rimStr, isLiquid)
            rimPaint.strokeWidth = (if (isLiquid) 1.25f else 0.95f) * density
            rimPaint.alpha = (a * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, rimPaint)
        }
    }

    fun drawSoftSpeakerIcon(
        canvas: Canvas, cx: Float, cy: Float, sizePx: Float,
        volumeRatio: Float, ringerMode: Int, iconColor: Int, alpha: Float
    ) {
        if (sizePx < 6f || alpha <= 0.02f) return
        val a = alpha.coerceIn(0f, 1f)
        val r = sizePx * 0.5f
        val isSilent = ringerMode == AudioManager.RINGER_MODE_SILENT || volumeRatio <= 0.002f
        val isVibrate = ringerMode == AudioManager.RINGER_MODE_VIBRATE && !isSilent
        val col = ColorHelper.withAlpha(iconColor, a)

        iconFillPaint.color = col; iconStrokePaint.color = col
        iconStrokePaint.strokeWidth = max(1.45f * density, sizePx * 0.09f)

        val bodyLeft = cx - r * 0.72f; val bodyRight = cx - r * 0.30f; val coneRight = cx + r * 0.16f
        iconPath.reset()
        iconPath.moveTo(bodyLeft, cy - r * 0.28f); iconPath.lineTo(bodyRight, cy - r * 0.28f)
        iconPath.lineTo(coneRight, cy - r * 0.60f); iconPath.lineTo(coneRight, cy + r * 0.60f)
        iconPath.lineTo(bodyRight, cy + r * 0.28f); iconPath.lineTo(bodyLeft, cy + r * 0.28f)
        iconPath.close()
        canvas.drawPath(iconPath, iconFillPaint)

        if (isSilent) {
            canvas.drawLine(cx + r * 0.36f, cy - r * 0.26f, cx + r * 0.78f, cy + r * 0.26f, iconStrokePaint)
            canvas.drawLine(cx + r * 0.78f, cy - r * 0.26f, cx + r * 0.36f, cy + r * 0.26f, iconStrokePaint)
        } else {
            val waveCount = when { volumeRatio < 0.33f -> 1; volumeRatio < 0.68f -> 2; else -> 3 }
            for (i in 1..waveCount) {
                val rad = r * (0.24f + i * 0.21f)
                val ox = coneRight - r * 0.04f
                waveArcRect.set(ox - rad, cy - rad, ox + rad, cy + rad)
                canvas.drawArc(waveArcRect, -42f, 84f, false, iconStrokePaint)
            }
            if (isVibrate) {
                val vRad = r * 0.33f
                waveArcRect.set(bodyLeft - vRad * 0.85f, cy - vRad, bodyLeft + vRad * 0.25f, cy + vRad)
                canvas.drawArc(waveArcRect, 145f, 70f, false, iconStrokePaint)
            }
        }
    }

    fun release() {
        grainShader = null; grainPaint.shader = null; grainBitmap?.recycle(); grainBitmap = null
        bodyGradient = null; sheenGradient = null; rimGradient = null; glowGradient = null
    }
}

// ============================================================================
// 5. MODERN UI BİLEŞENLERİ (SWITCH, DİKEY SÜTUN, RENK ÇEMBERİ)
// ============================================================================

class ModernSwitchView(context: Context, initialChecked: Boolean = false) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var animator: ValueAnimator? = null
    private var progress = if (initialChecked) 1f else 0f
    var isChecked: Boolean = initialChecked; private set
    var onCheckedChange: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            setChecked(!isChecked, animate = true)
            onCheckedChange?.invoke(isChecked)
        }
    }

    fun setChecked(checked: Boolean, animate: Boolean = false) {
        isChecked = checked
        val target = if (checked) 1f else 0f
        animator?.cancel()
        if (!animate) { progress = target; invalidate(); return }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 190L; interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) = setMeasuredDimension((50f * density).roundToInt(), (29f * density).roundToInt())

    override fun onDraw(canvas: Canvas) {
        val alphaFactor = if (isEnabled) 1f else 0.42f
        val pad = 1.5f * density
        rect.set(pad, pad, width - pad, height - pad)
        val rad = rect.height() * 0.5f
        trackPaint.color = ColorHelper.withAlpha(ColorHelper.blend(Color.rgb(58, 67, 84), Color.rgb(10, 132, 255), progress), alphaFactor)
        canvas.drawRoundRect(rect, rad, rad, trackPaint)
        borderPaint.strokeWidth = 1f * density
        borderPaint.color = Color.argb((alphaFactor * (65 - 25 * progress)).roundToInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, rad, rad, borderPaint)
        val thumbRad = rad - 2.6f * density
        val minCx = rect.left + 2.6f * density + thumbRad
        val maxCx = rect.right - 2.6f * density - thumbRad
        thumbPaint.color = ColorHelper.withAlpha(Color.WHITE, alphaFactor)
        canvas.drawCircle(minCx + (maxCx - minCx) * progress, rect.centerY(), thumbRad, thumbPaint)
    }

    override fun onDetachedFromWindow() { animator?.cancel(); super.onDetachedFromWindow() }
}

class VerticalVolumePillView(
    context: Context, private val accentColor: Int, private val labelText: String,
    initialRatio: Float, private val onRatioChanged: (Float) -> Unit
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(238, 240, 244, 255); textAlign = Paint.Align.CENTER; textSize = 10.5f * density; typeface = Typeface.DEFAULT_BOLD }
    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 206, 218, 242); textAlign = Paint.Align.CENTER; textSize = 9.5f * density }
    private val trackRect = RectF(); private val clipPath = Path()
    private var ratio = initialRatio.coerceIn(0f, 1f)

    fun setRatio(newRatio: Float) { ratio = newRatio.coerceIn(0f, 1f); invalidate() }
    override fun onMeasure(wSpec: Int, hSpec: Int) = setMeasuredDimension(View.resolveSize((58f * density).roundToInt(), wSpec), View.resolveSize((140f * density).roundToInt(), hSpec))

    override fun onDraw(canvas: Canvas) {
        val labelZone = 32f * density; val trackW = min(width * 0.72f, 44f * density)
        val left = (width - trackW) * 0.5f; val top = 4f * density; val bottom = height - labelZone
        trackRect.set(left, top, left + trackW, bottom)
        val rad = trackW * 0.36f
        bgPaint.color = Color.argb(66, 255, 255, 255)
        canvas.drawRoundRect(trackRect, rad, rad, bgPaint)
        clipPath.reset(); clipPath.addRoundRect(trackRect, rad, rad, Path.Direction.CW)
        val save = canvas.save(); canvas.clipPath(clipPath)
        fillPaint.color = ColorHelper.withAlpha(accentColor, 0.96f)
        canvas.drawRect(trackRect.left, trackRect.bottom - trackRect.height() * ratio, trackRect.right, trackRect.bottom, fillPaint)
        canvas.restoreToCount(save)
        canvas.drawText("${(ratio * 100f).roundToInt()}%", width * 0.5f, bottom + 13f * density, pctPaint)
        canvas.drawText(labelText, width * 0.5f, bottom + 26f * density, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val top = 4f * density; val trackH = max(height - 32f * density - top, 24f)
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                ratio = (1f - ((event.y - top) / trackH)).coerceIn(0f, 1f)
                invalidate(); onRatioChanged(ratio); true
            }
            else -> super.onTouchEvent(event)
        }
    }
}

class ColorWheelPickerView(context: Context, initialColor: Int, private val onColorChanged: (Int) -> Unit) : View(context) {
    private val hsv = FloatArray(3)
    private var wheelRadius = 90f; private var cx = 100f; private var cy = 100f
    private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG); private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f * context.resources.displayMetrics.density; color = Color.WHITE }
    private val thumbFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init { Color.colorToHSV(ColorHelper.opaque(initialColor), hsv) }
    fun setValueBrightness(v: Float) { hsv[2] = v.coerceIn(0f, 1f); invalidate(); onColorChanged(Color.HSVToColor(hsv)) }
    fun setColorDirect(c: Int) { Color.colorToHSV(ColorHelper.opaque(c), hsv); invalidate() }
    fun getCurrentBrightness(): Float = hsv[2]

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w * 0.5f; cy = h * 0.5f; wheelRadius = (min(w, h) * 0.44f).coerceAtLeast(30f)
        huePaint.shader = SweepGradient(cx, cy, intArrayOf(Color.RED, Color.MAGENTA, Color.BLUE, Color.CYAN, Color.GREEN, Color.YELLOW, Color.RED), null)
        satPaint.shader = RadialGradient(cx, cy, wheelRadius, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, wheelRadius, huePaint); canvas.drawCircle(cx, cy, wheelRadius, satPaint)
        val darkA = ((1f - hsv[2]) * 210f).roundToInt().coerceIn(0, 210)
        if (darkA > 0) { thumbFill.color = Color.argb(darkA, 0, 0, 0); canvas.drawCircle(cx, cy, wheelRadius, thumbFill) }
        val radAngle = Math.toRadians(hsv[0].toDouble()); val dist = hsv[1] * wheelRadius
        val tx = (cx + cos(radAngle) * dist).toFloat(); val ty = (cy + sin(radAngle) * dist).toFloat()
        val r = 11f * resources.displayMetrics.density
        thumbFill.color = Color.HSVToColor(hsv); canvas.drawCircle(tx, ty, r, thumbFill); canvas.drawCircle(tx, ty, r, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            val dx = event.x - cx; val dy = event.y - cy
            hsv[0] = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat() % 360f) + 360f) % 360f
            hsv[1] = (hypot(dx.toDouble(), dy.toDouble()).toFloat() / max(wheelRadius, 1f)).coerceIn(0f, 1f)
            invalidate(); onColorChanged(Color.HSVToColor(hsv)); return true
        }
        return super.onTouchEvent(event)
    }
}
// ============================================================================
// 6. FİZİK MOTORU, BEZEL NOTCH, 5 İMZA ANİMASYON & VOLUME OVERLAY VIEW
// ============================================================================

class VolumeOverlayView(
    context: Context,
    private val callbacks: Callbacks
) : View(context) {

    interface Callbacks {
        fun onPhaseChanged(phase: OverlayPhase, baseRect: RectF, cardRect: RectF, isLandscape: Boolean)
        fun onOverlayFullyHidden()
        fun onMorphCardOpened(cardRect: RectF)
        fun onMorphCardClosing()
        fun getRingerMode(): Int
        fun getSafeTopPx(): Float
        fun getSafeBottomPx(): Float
    }

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()
    private val renderer = IconAndGlassRenderer(context)

    private val camera3D = Camera()
    private val matrix3D = Matrix()

    private val drawRect = RectF()
    private val baseBarRect = RectF()
    private val capsuleRefRect = RectF()
    private val menuCardRect = RectF()
    private val exitDarkenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var cfg: PrefsConfig = PrefsStore.load(context)
    var phase: OverlayPhase = OverlayPhase.HIDDEN
        private set

    private var forceLandscapePreview = false

    // 120 Hz alt adımlı yay kanalları
    private val showSpring = SpringChannel(0f, 370f, 27f)
    private val slimSpring = SpringChannel(0f, 390f, 28f)
    private val morphSpring = SpringChannel(0f, 340f, 26f)
    private val volVisualSpring = SpringChannel(0.5f, 460f, 34f)
    private val sloshSpring = SpringChannel(0f, 310f, 17f) // Sıvı dolgu ataleti
    private val stretchTopSpring = SpringChannel(0f, 320f, 18f)
    private val stretchBotSpring = SpringChannel(0f, 320f, 18f)
    private val stretchSideSpring = SpringChannel(0f, 320f, 20f)
    private val tiltSpring = SpringChannel(0f, 290f, 22f)
    private val exitSpring = SpringChannel(0f, 410f, 34f)
    private val sheenSpring = SpringChannel(0.5f, 180f, 18f)

    private var targetVolumeRatio = 0.5f
    private var isDraggingTouch = false
    private var isVolumeKeyHeld = false
    private var lastReportedPhase: OverlayPhase = OverlayPhase.HIDDEN
    private var lastReportedLandscape = false
    private var morphCardSignaled = false

    private var choreographerRunning = false
    private var lastFrameNanos = 0L

    private val idleDismissRunnable = Runnable {
        DiagnosticEngine.safeRunUnit("OverlayTimer", countRecovery = false) {
            if (!isDraggingTouch && !isVolumeKeyHeld &&
                (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE)
            ) {
                beginExit()
            }
        }
    }

    private val keyHoldWatchdogRunnable = Runnable {
        DiagnosticEngine.safeRunUnit("OverlayWatchdog", countRecovery = false) {
            if (isVolumeKeyHeld) {
                isVolumeKeyHeld = false
                if (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE || phase == OverlayPhase.ENTERING) {
                    scheduleIdleDismiss(if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs)
                }
                startLoopIfNeeded()
            }
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            choreographerRunning = false
            DiagnosticEngine.safeRunUnit("SpringFrame", countRecovery = false) {
                val rawDt = if (lastFrameNanos == 0L) 0.0083f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                lastFrameNanos = frameTimeNanos
                stepPhysicsAndDraw(rawDt.coerceIn(0.001f, 0.05f))
            }
        }
    }

    init {
        isClickable = false
        isFocusable = false
        applyConfig(cfg)
    }

    fun applyConfig(newCfg: PrefsConfig) {
        cfg = newCfg
        val stiff = if (cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) cfg.springStiffness else cfg.springPreset.stiffness
        val damp = if (cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) cfg.springDamping else cfg.springPreset.damping
        showSpring.stiffness = stiff
        showSpring.damping = damp
        slimSpring.stiffness = stiff * 1.06f
        slimSpring.damping = damp * 1.04f
        morphSpring.stiffness = stiff * 0.92f
        morphSpring.damping = (damp * 0.96f).coerceAtLeast(18f)
        sloshSpring.stiffness = (stiff * 0.84f).coerceAtLeast(160f)
        sloshSpring.damping = (damp * 0.66f).coerceAtLeast(12f)
        stretchTopSpring.stiffness = stiff * 0.88f
        stretchTopSpring.damping = (damp * 0.72f).coerceAtLeast(10f)
        stretchBotSpring.stiffness = stiff * 0.88f
        stretchBotSpring.damping = (damp * 0.72f).coerceAtLeast(10f)
        stretchSideSpring.stiffness = stiff * 0.90f
        stretchSideSpring.damping = (damp * 0.76f).coerceAtLeast(12f)
        tiltSpring.stiffness = stiff * 0.85f
        tiltSpring.damping = (damp * 0.88f).coerceAtLeast(12f)
        invalidate()
    }

    fun clearLandscapePreviewFlag() {
        forceLandscapePreview = false
    }

    private fun resolveDisplaySize(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val w = if (width > 10) width.toFloat() else dm.widthPixels.toFloat()
        val h = if (height > 10) height.toFloat() else dm.heightPixels.toFloat()
        return w to h
    }

    fun isLandscapeActive(): Boolean {
        if (forceLandscapePreview) return true
        val (w, h) = resolveDisplaySize()
        return if (w > 10f && h > 10f) w > h else resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    fun computeStableReferenceRects(forSlim: Boolean) {
        val (viewW, viewH) = resolveDisplaySize()
        val safeTop = callbacks.getSafeTopPx()
        val safeBottom = callbacks.getSafeBottomPx()
        val land = isLandscapeActive()

        if (land) {
            val stripW = (cfg.landscapeWidthDp * density).coerceAtMost(viewW - 48f * density)
            val stripH = cfg.landscapeHeightDp * density
            val cx = viewW * 0.5f
            val top = safeTop + 10f * density
            capsuleRefRect.set(cx - stripW * 0.5f, top, cx + stripW * 0.5f, top + stripH)
            baseBarRect.set(capsuleRefRect)

            val cardW = min(352f * density, viewW - 36f * density)
            val cardH = min(328f * density, max(220f * density, viewH - safeTop - safeBottom - 26f * density))
            val cardTop = (safeTop + 14f * density).coerceAtMost(viewH - safeBottom - cardH - 10f * density)
            menuCardRect.set(cx - cardW * 0.5f, cardTop, cx + cardW * 0.5f, cardTop + cardH)
            return
        }

        if (cfg.barLayoutStyle == BarLayoutStyle.BEZEL_NOTCH) {
            val bW = cfg.bezelThicknessDp * density
            val bH = cfg.bezelLengthDp * density
            val usableH = max(viewH - safeTop - safeBottom, bH + 36f * density)
            val cy = (safeTop + usableH * cfg.verticalPositionRatio.coerceIn(0.16f, 0.78f))
                .coerceIn(safeTop + bH * 0.5f + 10f * density, viewH - safeBottom - bH * 0.5f - 10f * density)
            val right = if (cfg.overlaySide == OverlaySide.RIGHT) viewW else bW
            val left = right - bW
            capsuleRefRect.set(left, cy - bH * 0.5f, right, cy + bH * 0.5f)
            baseBarRect.set(capsuleRefRect)

            val cardW = min(304f * density, viewW - 28f * density)
            val cardH = min(450f * density, max(280f * density, viewH - safeTop - safeBottom - 26f * density))
            val cardLeft = if (cfg.overlaySide == OverlaySide.RIGHT) viewW - 14f * density - cardW else 14f * density
            val cardCy = cy.coerceIn(safeTop + cardH * 0.5f + 10f * density, viewH - safeBottom - cardH * 0.5f - 10f * density)
            menuCardRect.set(cardLeft, cardCy - cardH * 0.5f, cardLeft + cardW, cardCy + cardH * 0.5f)
            return
        }

        val margin = 10f * density
        val capW = cfg.capsuleWidthDp * density
        val capH = cfg.capsuleHeightDp * density
        val slimW = cfg.slimWidthDp * density
        val slimH = cfg.slimHeightDp * density

        val usableH = max(viewH - safeTop - safeBottom, capH + 40f * density)
        val centerY = (safeTop + usableH * cfg.verticalPositionRatio.coerceIn(0.16f, 0.78f))
            .coerceIn(
                safeTop + max(capH, slimH) * 0.5f + 12f * density,
                viewH - safeBottom - max(capH, slimH) * 0.5f - 12f * density
            )

        val capRight = if (cfg.overlaySide == OverlaySide.RIGHT) viewW - margin else margin + capW
        val capLeft = capRight - capW
        capsuleRefRect.set(capLeft, centerY - capH * 0.5f, capRight, centerY + capH * 0.5f)

        val activeW = if (forSlim) slimW else capW
        val activeH = if (forSlim) slimH else capH
        val activeRight = if (cfg.overlaySide == OverlaySide.RIGHT) viewW - margin else margin + activeW
        val activeLeft = activeRight - activeW
        baseBarRect.set(activeLeft, centerY - activeH * 0.5f, activeRight, centerY + activeH * 0.5f)

        val cardW = min(304f * density, viewW - 28f * density)
        val cardH = min(450f * density, max(280f * density, viewH - safeTop - safeBottom - 26f * density))
        val cardLeft = if (cfg.overlaySide == OverlaySide.RIGHT) viewW - 12f * density - cardW else 12f * density
        val cardCy = centerY.coerceIn(
            safeTop + cardH * 0.5f + 10f * density,
            viewH - safeBottom - cardH * 0.5f - 10f * density
        )
        menuCardRect.set(cardLeft, cardCy - cardH * 0.5f, cardLeft + cardW, cardCy + cardH * 0.5f)
    }

    fun getCurrentBaseBarRect(): RectF {
        computeStableReferenceRects(forSlim = phase == OverlayPhase.SLIM_ACTIVE || isLandscapeActive())
        return RectF(baseBarRect)
    }

    fun getCurrentCardRect(): RectF {
        computeStableReferenceRects(forSlim = false)
        return RectF(menuCardRect)
    }

    fun setVolumeExternal(ratio: Float, snapVisual: Boolean = false) {
        val prev = targetVolumeRatio
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        if (snapVisual) {
            volVisualSpring.snapTo(targetVolumeRatio)
            sloshSpring.snapTo(0f)
        } else if (cfg.liquidSloshEnabled) {
            val delta = targetVolumeRatio - prev
            if (abs(delta) > 0.01f) sloshSpring.impulse(-delta * 16f)
        }
        startLoopIfNeeded()
    }

    fun triggerWallCollision(atMax: Boolean) {
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        if (safeMode || !cfg.wallCollisionEnabled) return
        if (isLandscapeActive()) {
            stretchSideSpring.impulse(if (atMax) 9.5f else -9.5f)
        } else {
            if (atMax) stretchTopSpring.impulse(13f) else stretchBotSpring.impulse(13f)
        }
        if (cfg.liquidSloshEnabled) sloshSpring.impulse(if (atMax) 5.5f else -5.5f)
        startLoopIfNeeded()
    }

    fun setTouchDragging(active: Boolean) {
        isDraggingTouch = active
        if (active) {
            mainHandler.removeCallbacks(idleDismissRunnable)
        } else if (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE) {
            scheduleIdleDismiss(if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs)
        }
        startLoopIfNeeded()
    }

    fun applyDragRatio(rawRatio: Float, deltaPrimary: Float) {
        val clamped = rawRatio.coerceIn(0f, 1f)
        val deltaVol = clamped - targetVolumeRatio
        targetVolumeRatio = clamped
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        if (!safeMode && cfg.velocityStretchEnabled && abs(deltaPrimary) > 0.35f) {
            val edgeBoost = if (clamped <= 0.005f || clamped >= 0.995f) 1.75f else 1.0f
            if (isLandscapeActive()) {
                val mag = (deltaPrimary / max(baseBarRect.width(), 100f * density)) * 22f * edgeBoost * cfg.stretchIntensity
                stretchSideSpring.impulse(mag.coerceIn(-12f, 12f))
            } else {
                val mag = (abs(deltaPrimary) / max(baseBarRect.height(), 80f * density)) * 26f * edgeBoost * cfg.directionalStretchSensitivity * cfg.stretchIntensity
                if (deltaPrimary > 0f) stretchTopSpring.impulse(mag.coerceIn(0f, 14f))
                else stretchBotSpring.impulse(mag.coerceIn(0f, 14f))
            }
        }
        if (!safeMode && cfg.liquidSloshEnabled && abs(deltaVol) > 0.004f) {
            sloshSpring.impulse((-deltaVol * 24f).coerceIn(-9f, 9f))
        }
        if (!safeMode && !isLandscapeActive() && cfg.animPreset == SignatureAnimPreset.OPTIC_FLIP && abs(deltaPrimary) > 0.5f) {
            tiltSpring.impulse(((deltaPrimary / 160f) * 4.5f).coerceIn(-2.2f, 2.2f))
        }
        startLoopIfNeeded()
    }

    private fun armKeyHoldWatchdog() {
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        mainHandler.postDelayed(keyHoldWatchdogRunnable, 560L)
    }

    fun showLandscapeStrip(ratio: Float, fromVolumeKey: Boolean, keyIsUp: Boolean = true, previewOverride: Boolean = false) {
        mainHandler.removeCallbacks(idleDismissRunnable)
        forceLandscapePreview = previewOverride
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        morphCardSignaled = false
        exitSpring.snapTo(0f)
        morphSpring.snapTo(0f)
        slimSpring.snapTo(1f)
        val wasHidden = phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING
        if (wasHidden) {
            showSpring.snapTo(0.18f)
            volVisualSpring.snapTo(targetVolumeRatio)
        }
        phase = OverlayPhase.SLIM_ACTIVE
        if (fromVolumeKey) {
            isVolumeKeyHeld = true
            armKeyHoldWatchdog()
            triggerDirectionalStretch(up = keyIsUp, atEdge = (ratio <= 0.005f || ratio >= 0.995f))
        } else {
            isVolumeKeyHeld = false
            mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        }
        notifyPhaseIfNeeded(forceNotify = true)
        scheduleIdleDismiss(cfg.slimIdleTimeoutMs)
        startLoopIfNeeded()
    }

    fun showCapsuleFromIdle(ratio: Float, fromVolumeKey: Boolean, keyIsUp: Boolean = true) {
        if (isLandscapeActive()) {
            showLandscapeStrip(ratio, fromVolumeKey = fromVolumeKey, keyIsUp = keyIsUp, previewOverride = false)
            return
        }
        forceLandscapePreview = false
        mainHandler.removeCallbacks(idleDismissRunnable)
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        morphCardSignaled = false
        computeStableReferenceRects(forSlim = false)

        val wasHidden = phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING
        if (wasHidden) {
            phase = OverlayPhase.ENTERING
            exitSpring.snapTo(0f)
            slimSpring.snapTo(0f)
            morphSpring.snapTo(0f)
            sloshSpring.snapTo(0f)
            volVisualSpring.snapTo(targetVolumeRatio)
            when (cfg.animPreset) {
                SignatureAnimPreset.OPTIC_FLIP -> {
                    showSpring.snapTo(0.12f)
                    tiltSpring.snapTo(if (cfg.overlaySide == OverlaySide.RIGHT) 1f else -1f)
                    tiltSpring.impulse(if (cfg.overlaySide == OverlaySide.RIGHT) -4.5f else 4.5f)
                }
                SignatureAnimPreset.SURFACE_TENSION -> {
                    showSpring.snapTo(0.08f)
                    showSpring.impulse(7.4f)
                }
                SignatureAnimPreset.CAMERA_ZOOM -> {
                    showSpring.snapTo(0.10f)
                    showSpring.impulse(6.2f)
                }
                SignatureAnimPreset.MOMENTUM_RIBBON -> {
                    showSpring.snapTo(0.14f)
                    val delayMs = if (cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) cfg.enterLab.followDelayMs else 28
                    sloshSpring.snapTo(if (keyIsUp) -0.18f else 0.18f)
                    sloshSpring.impulse((if (keyIsUp) 4.5f else -4.5f) * (1f + delayMs / 40f))
                }
                SignatureAnimPreset.BEZEL_TEAR -> {
                    showSpring.snapTo(0.12f)
                    stretchTopSpring.impulse(5.5f)
                }
                SignatureAnimPreset.CUSTOM_LAB -> {
                    showSpring.snapTo(0.10f)
                    tiltSpring.snapTo(if (cfg.overlaySide == OverlaySide.RIGHT) 1f else -1f)
                    sloshSpring.snapTo(if (keyIsUp) -0.14f else 0.14f)
                }
            }
        } else {
            phase = OverlayPhase.CAPSULE_IDLE
        }

        if (fromVolumeKey) {
            isVolumeKeyHeld = true
            armKeyHoldWatchdog()
            triggerDirectionalStretch(up = keyIsUp, atEdge = (ratio <= 0.005f || ratio >= 0.995f))
        } else {
            isVolumeKeyHeld = false
            mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        }
        notifyPhaseIfNeeded()
        scheduleIdleDismiss(cfg.capsuleIdleTimeoutMs)
        startLoopIfNeeded()
    }

    fun showSlimDirectly(ratio: Float, fromVolumeKey: Boolean, keyIsUp: Boolean = true) {
        if (isLandscapeActive()) {
            showLandscapeStrip(ratio, fromVolumeKey = fromVolumeKey, keyIsUp = keyIsUp, previewOverride = false)
            return
        }
        forceLandscapePreview = false
        mainHandler.removeCallbacks(idleDismissRunnable)
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        exitSpring.snapTo(0f)
        morphSpring.snapTo(0f)
        morphCardSignaled = false
        computeStableReferenceRects(forSlim = true)
        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) {
            showSpring.snapTo(0.92f)
            volVisualSpring.snapTo(targetVolumeRatio)
        }
        phase = OverlayPhase.SLIM_ACTIVE
        if (fromVolumeKey) {
            isVolumeKeyHeld = true
            armKeyHoldWatchdog()
            triggerDirectionalStretch(up = keyIsUp, atEdge = (ratio <= 0.005f || ratio >= 0.995f))
        } else {
            isVolumeKeyHeld = false
            mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        }
        notifyPhaseIfNeeded()
        scheduleIdleDismiss(cfg.slimIdleTimeoutMs)
        startLoopIfNeeded()
    }

    fun morphToExpandedMenu() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        isDraggingTouch = false
        isVolumeKeyHeld = false
        morphCardSignaled = false
        exitSpring.snapTo(0f)
        slimSpring.snapTo(0f)
        if (showSpring.value < 0.7f) showSpring.snapTo(1f)
        computeStableReferenceRects(forSlim = false)
        phase = OverlayPhase.EXPANDED_MENU
        morphSpring.impulse(3.2f)
        notifyPhaseIfNeeded(forceNotify = true)
        startLoopIfNeeded()
    }

    fun collapseExpandedMenuToCapsule(andExit: Boolean = false) {
        if (phase != OverlayPhase.EXPANDED_MENU) return
        callbacks.onMorphCardClosing()
        morphCardSignaled = false
        if (andExit || isLandscapeActive()) {
            beginExit()
        } else {
            phase = OverlayPhase.CAPSULE_IDLE
            notifyPhaseIfNeeded(forceNotify = true)
            scheduleIdleDismiss(cfg.capsuleIdleTimeoutMs)
            startLoopIfNeeded()
        }
    }

    fun pulseVolumeKeyStep(ratio: Float, isUp: Boolean) {
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        isVolumeKeyHeld = true
        armKeyHoldWatchdog()
        triggerDirectionalStretch(up = isUp, atEdge = (ratio <= 0.005f || ratio >= 0.995f))
        startLoopIfNeeded()
    }

    fun onVolumeKeyReleased() {
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        isVolumeKeyHeld = false
        if (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE || phase == OverlayPhase.ENTERING) {
            scheduleIdleDismiss(if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs)
        }
        startLoopIfNeeded()
    }

    fun notifyRingerModeChanged() {
        invalidate()
        startLoopIfNeeded()
    }

    fun resetIdleTimerNow() {
        if (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE) {
            scheduleIdleDismiss(if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs)
        }
    }

    fun beginExit() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) return
        if (phase == OverlayPhase.EXPANDED_MENU) callbacks.onMorphCardClosing()
        isDraggingTouch = false
        isVolumeKeyHeld = false
        morphCardSignaled = false
        phase = OverlayPhase.EXITING
        if (cfg.animPreset == SignatureAnimPreset.OPTIC_FLIP || cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) {
            tiltSpring.impulse(if (cfg.overlaySide == OverlaySide.RIGHT) 3.8f else -3.8f)
        }
        notifyPhaseIfNeeded()
        startLoopIfNeeded()
    }

    fun hideImmediately() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        stopLoop()
        isDraggingTouch = false
        isVolumeKeyHeld = false
        morphCardSignaled = false
        forceLandscapePreview = false
        phase = OverlayPhase.HIDDEN
        showSpring.snapTo(0f)
        exitSpring.snapTo(0f)
        slimSpring.snapTo(0f)
        morphSpring.snapTo(0f)
        sloshSpring.snapTo(0f)
        stretchTopSpring.snapTo(0f)
        stretchBotSpring.snapTo(0f)
        stretchSideSpring.snapTo(0f)
        tiltSpring.snapTo(0f)
        visibility = GONE
        notifyPhaseIfNeeded(forceNotify = true)
    }

    private fun notifyPhaseIfNeeded(forceNotify: Boolean = false) {
        val land = isLandscapeActive()
        if (forceNotify || phase != lastReportedPhase || land != lastReportedLandscape) {
            lastReportedPhase = phase
            lastReportedLandscape = land
            computeStableReferenceRects(forSlim = phase == OverlayPhase.SLIM_ACTIVE || land)
            callbacks.onPhaseChanged(phase, RectF(baseBarRect), RectF(menuCardRect), land)
        }
    }

    private fun triggerDirectionalStretch(up: Boolean, atEdge: Boolean) {
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        if (!cfg.stretchEnabled || safeMode) return
        val mult = (if (atEdge) 1.65f else 1.0f) * cfg.directionalStretchSensitivity * cfg.stretchIntensity
        if (isLandscapeActive()) {
            stretchSideSpring.impulse(((if (up) 9.5f else -9.5f) * mult).coerceIn(-16f, 16f))
        } else {
            if (up) stretchTopSpring.impulse((10.5f * mult).coerceIn(0f, 20f))
            else stretchBotSpring.impulse((10.5f * mult).coerceIn(0f, 20f))
            if (cfg.animPreset == SignatureAnimPreset.OPTIC_FLIP || cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) {
                tiltSpring.impulse(if (up) 2.2f else -2.2f)
            }
        }
        if (cfg.liquidSloshEnabled) sloshSpring.impulse(if (up) -4.2f else 4.2f)
        sheenSpring.impulse(if (up) 2.8f else -2.8f)
    }

    private fun scheduleIdleDismiss(delayMs: Long) {
        mainHandler.removeCallbacks(idleDismissRunnable)
        if (!isDraggingTouch && !isVolumeKeyHeld && phase != OverlayPhase.EXPANDED_MENU) {
            mainHandler.postDelayed(idleDismissRunnable, delayMs.coerceIn(650L, 7500L))
        }
    }

    private fun startLoopIfNeeded() {
        if (visibility != VISIBLE) visibility = VISIBLE
        if (!choreographerRunning) {
            choreographerRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun stopLoop() {
        if (choreographerRunning) {
            choreographerRunning = false
            choreographer.removeFrameCallback(frameCallback)
        }
        lastFrameNanos = 0L
    }

    private fun stepPhysicsAndDraw(dt: Float) {
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        val speed = cfg.animationSpeedMultiplier
        val land = isLandscapeActive()

        val targetShow = if (phase == OverlayPhase.EXITING || phase == OverlayPhase.HIDDEN) 0f else 1f
        val targetSlim = when {
            land -> 1f
            cfg.barLayoutStyle == BarLayoutStyle.BEZEL_NOTCH -> 0f
            phase == OverlayPhase.SLIM_ACTIVE -> 1f
            else -> 0f
        }
        val targetMorph = if (phase == OverlayPhase.EXPANDED_MENU) 1f else 0f
        val targetExit = if (phase == OverlayPhase.EXITING) 1f else 0f
        val targetSheen = (0.25f + targetVolumeRatio * 0.50f).coerceIn(0f, 1f)

        val s1 = showSpring.step(dt, targetShow, speed)
        val s2 = slimSpring.step(dt, targetSlim, speed)
        val s3 = morphSpring.step(dt, targetMorph, speed)
        val s4 = volVisualSpring.step(dt, targetVolumeRatio, speed * 1.18f)
        val s5 = sloshSpring.step(dt, 0f, speed)
        val s7 = stretchTopSpring.step(dt, 0f, speed)
        val s8 = stretchBotSpring.step(dt, 0f, speed)
        val s9 = stretchSideSpring.step(dt, 0f, speed)
        val s10 = tiltSpring.step(dt, 0f, speed)
        val s11 = exitSpring.step(dt, targetExit, speed * 1.25f)
        val s12 = sheenSpring.step(dt, targetSheen, speed)

        if (!land && phase == OverlayPhase.ENTERING && showSpring.value >= 0.85f) {
            phase = OverlayPhase.CAPSULE_IDLE
            notifyPhaseIfNeeded()
        }

        if (phase == OverlayPhase.EXPANDED_MENU && !morphCardSignaled && morphSpring.value >= 0.72f) {
            morphCardSignaled = true
            computeStableReferenceRects(forSlim = false)
            callbacks.onMorphCardOpened(RectF(menuCardRect))
        }

        invalidate()

        val allSettled = s1 && s2 && s3 && s4 && s5 && s7 && s8 && s9 && s10 && s11 && s12
        if (phase == OverlayPhase.EXITING && exitSpring.value >= 0.96f && showSpring.value <= 0.04f) {
            hideImmediately()
            callbacks.onOverlayFullyHidden()
            return
        }

        if (!allSettled || isDraggingTouch || isVolumeKeyHeld || phase == OverlayPhase.ENTERING || phase == OverlayPhase.EXITING) {
            choreographerRunning = true
            choreographer.postFrameCallback(frameCallback)
        } else {
            lastFrameNanos = 0L
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (phase == OverlayPhase.HIDDEN) return
        val (viewW, _) = resolveDisplaySize()
        if (viewW <= 2f) return

        val land = isLandscapeActive()
        val highQuality = !DiagnosticEngine.isSafeFallbackActive() && cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        val dimFactor = NightModeHelper.resolveDimFactor(cfg)

        val showT = showSpring.value.coerceIn(0f, 1.22f)
        val slimT = slimSpring.value.coerceIn(0f, 1.12f)
        val morphT = morphSpring.value.coerceIn(0f, 1.08f)
        val exitT = exitSpring.value.coerceIn(0f, 1f)

        val sharpness = when {
            phase == OverlayPhase.EXITING && cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB -> cfg.exitLab.fadeSharpness
            phase == OverlayPhase.ENTERING && cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB -> cfg.enterLab.fadeSharpness
            else -> 1.0f
        }
        val rawAlpha = if (phase == OverlayPhase.EXITING) (1f - exitT) else showT
        val overallAlpha = (rawAlpha.coerceIn(0f, 1f).let { if (sharpness != 1f) it.toDouble().pow(sharpness.toDouble()).toFloat() else it }).coerceIn(0f, 1f)
        if (overallAlpha <= 0.01f) return

        computeStableReferenceRects(forSlim = false)

        if (land) {
            drawLandscapeFrame(canvas, viewW, highQuality, safeMode, dimFactor, showT, morphT, exitT, overallAlpha)
            return
        }

        // YENİ DÜZEN: BEZEL NOTCH (Saf siyah, çerçeveden kopmayan çentik)
        if (cfg.barLayoutStyle == BarLayoutStyle.BEZEL_NOTCH && morphT < 0.15f) {
            val bWBase = capsuleRefRect.width()
            val bHBase = capsuleRefRect.height()
            val topPull = if (!safeMode && cfg.velocityStretchEnabled) (stretchTopSpring.value * 14f * density).coerceIn(0f, 28f * density) else 0f
            val botPull = if (!safeMode && cfg.velocityStretchEnabled) (stretchBotSpring.value * 14f * density).coerceIn(0f, 28f * density) else 0f

            var curW = bWBase
            var curH = bHBase + topPull + botPull
            var outFactor = showT.coerceIn(0f, 1.08f)
            if (phase == OverlayPhase.EXITING) {
                when (cfg.bezelExitStyle) {
                    BezelExitStyle.BEZEL_STRETCH -> {
                        curW *= (1f + exitT * 0.25f)
                        outFactor = (1f - exitT).coerceIn(0f, 1f)
                    }
                    BezelExitStyle.FLUSH_SLIDE -> {
                        outFactor = (1f - exitT).coerceIn(0f, 1f)
                    }
                    BezelExitStyle.TAB_UNFOLD -> {
                        curH *= (1f - exitT * 0.72f).coerceAtLeast(0.18f)
                        outFactor = (1f - exitT).coerceIn(0f, 1f)
                    }
                }
            }

            val visibleW = (curW * outFactor).coerceAtLeast(1f)
            val cy = capsuleRefRect.centerY() + (botPull - topPull) * 0.35f
            val right = if (cfg.overlaySide == OverlaySide.RIGHT) viewW else visibleW
            val left = right - visibleW
            drawRect.set(left, cy - curH * 0.5f, right, cy + curH * 0.5f)
            val drawVol = if (cfg.smoothVisualTracking) volVisualSpring.value else targetVolumeRatio
            val sloshPx = if (!safeMode && cfg.liquidSloshEnabled) (sloshSpring.value * 18f * density).coerceIn(-16f * density, 16f * density) else 0f

            renderer.drawBezelNotch(
                canvas = canvas,
                rect = drawRect,
                side = cfg.overlaySide,
                volumeRatio = (drawVol + sloshPx / max(drawRect.height(), 1f)).coerceIn(0f, 1f),
                accentColor = cfg.bezelFillColor,
                overallAlpha = overallAlpha,
                dimFactor = dimFactor
            )
            return
        }

        // KLASİK / SIVI / BUZLU CAM KAPSÜL & İNCE ŞERİT
        val capW = capsuleRefRect.width()
        val capH = capsuleRefRect.height()
        val slimW = cfg.slimWidthDp * density
        val slimH = cfg.slimHeightDp * density

        var barW = capW + (slimW - capW) * slimT.coerceIn(0f, 1f)
        var barH = capH + (slimH - capH) * slimT.coerceIn(0f, 1f)

        val topPullPx = if (cfg.stretchEnabled && !safeMode && morphT < 0.08f) {
            (stretchTopSpring.value * 16f * density).coerceIn(-10f * density, 34f * density)
        } else 0f
        val botPullPx = if (cfg.stretchEnabled && !safeMode && morphT < 0.08f) {
            (stretchBotSpring.value * 16f * density).coerceIn(-10f * density, 34f * density)
        } else 0f
        val totalPullRatio = ((topPullPx + botPullPx) / max(barH, 40f)).coerceIn(-0.14f, 0.28f)
        if (cfg.velocityStretchEnabled) {
            barW *= (1f - totalPullRatio * 0.26f).coerceIn(0.82f, 1.08f)
        }

        // 5 İmza Animasyon + Laboratuvar giriş geometrisi
        if (phase == OverlayPhase.ENTERING) {
            when (cfg.animPreset) {
                SignatureAnimPreset.SURFACE_TENSION -> {
                    val grow = (0.42f + 0.58f * showT).coerceIn(0.32f, 1.12f)
                    barW *= grow
                    barH *= (0.52f + 0.48f * showT).coerceIn(0.42f, 1.08f)
                }
                SignatureAnimPreset.CAMERA_ZOOM -> {
                    val z = (0.72f + 0.28f * showT).coerceIn(0.60f, 1.10f)
                    barW *= z
                    barH *= z
                }
                SignatureAnimPreset.CUSTOM_LAB -> {
                    val s = cfg.enterLab.scaleFrom + (1f - cfg.enterLab.scaleFrom) * showT.coerceIn(0f, 1.06f)
                    barW *= s
                    barH *= s
                }
                else -> Unit
            }
        }

        // Çıkış geometrisi
        var bladeYOffset = 0f
        if (phase == OverlayPhase.EXITING) {
            when (cfg.animPreset) {
                SignatureAnimPreset.BEZEL_TEAR -> {
                    barW = max(3f * density, barW * (1f - exitT * 0.90f))
                    barH *= (1f + exitT * 0.14f)
                    bladeYOffset = -exitT * 16f * density
                }
                SignatureAnimPreset.CAMERA_ZOOM -> {
                    val zOut = (1f - exitT * 0.34f).coerceAtLeast(0.55f)
                    barW *= zOut
                    barH *= zOut
                }
                SignatureAnimPreset.CUSTOM_LAB -> {
                    val sOut = 1f - (1f - cfg.exitLab.scaleFrom) * exitT
                    barW *= sOut
                    barH *= sOut
                }
                else -> {
                    barW *= (1f - exitT * 0.42f).coerceAtLeast(0.32f)
                    barH *= (1f - exitT * 0.25f).coerceAtLeast(0.58f)
                }
            }
        }

        val baseMargin = 10f * density
        val labEnterSlide = if (phase == OverlayPhase.ENTERING && cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) {
            cfg.enterLab.slideDp * density
        } else (barW * 0.85f + baseMargin)
        val entrySlide = (1f - showT.coerceIn(0f, 1f)) * labEnterSlide
        val exitSlide = if (phase == OverlayPhase.EXITING) exitT * (barW + baseMargin * 1.4f) else 0f

        val cy = capsuleRefRect.centerY() + bladeYOffset
        val barTop = cy - barH * 0.5f - topPullPx
        val barBot = cy + barH * 0.5f + botPullPx
        val barLeft: Float
        val barRight: Float
        if (cfg.overlaySide == OverlaySide.RIGHT) {
            barRight = viewW - baseMargin + entrySlide + exitSlide
            barLeft = barRight - barW
        } else {
            barLeft = baseMargin - entrySlide - exitSlide
            barRight = barLeft + barW
        }

        val m = morphT.coerceIn(0f, 1.08f)
        drawRect.set(
            barLeft + (menuCardRect.left - barLeft) * m,
            barTop + (menuCardRect.top - barTop) * m,
            barRight + (menuCardRect.right - barRight) * m,
            barBot + (menuCardRect.bottom - barBot) * m
        )
        val baseCorner = min(barW, barH) * cfg.cornerRadiusRatio
        val menuCorner = 26f * density
        val cornerRadius = baseCorner + (menuCorner - baseCorner) * m.coerceIn(0f, 1f)

        // 3B Optik Flip / Perspektif dönüşümü
        val savePersp = canvas.save()
        val use3D = highQuality && morphT < 0.1f && (
            cfg.animPreset == SignatureAnimPreset.OPTIC_FLIP ||
                cfg.animPreset == SignatureAnimPreset.CAMERA_ZOOM ||
                cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB
            )
        if (use3D) {
            val sideSign = if (cfg.overlaySide == OverlaySide.RIGHT) 1f else -1f
            val yaw = when (cfg.animPreset) {
                SignatureAnimPreset.OPTIC_FLIP -> {
                    val enterYaw = if (phase == OverlayPhase.ENTERING) (1f - showT.coerceIn(0f, 1f)) * 34f * sideSign else 0f
                    val exitYaw = if (phase == OverlayPhase.EXITING) exitT * 28f * sideSign else 0f
                    (enterYaw + exitYaw + tiltSpring.value * 12f).coerceIn(-42f, 42f)
                }
                SignatureAnimPreset.CUSTOM_LAB -> {
                    val activeLab = if (phase == OverlayPhase.EXITING) cfg.exitLab else cfg.enterLab
                    val factor = if (phase == OverlayPhase.EXITING) exitT else (1f - showT.coerceIn(0f, 1f))
                    (factor * activeLab.tiltDegY * sideSign + tiltSpring.value * 8f).coerceIn(-40f, 40f)
                }
                else -> (tiltSpring.value * 10f).coerceIn(-30f, 30f)
            }
            val pitch = if (cfg.animPreset == SignatureAnimPreset.CUSTOM_LAB) {
                val activeLab = if (phase == OverlayPhase.EXITING) cfg.exitLab else cfg.enterLab
                val factor = if (phase == OverlayPhase.EXITING) exitT else (1f - showT.coerceIn(0f, 1f))
                (factor * activeLab.tiltDegX * 0.5f).coerceIn(-25f, 25f)
            } else 0f

            if (abs(yaw) > 0.25f || abs(pitch) > 0.25f) {
                val pivotX = if (cfg.overlaySide == OverlaySide.RIGHT) drawRect.right else drawRect.left
                val pivotY = drawRect.centerY()
                camera3D.save()
                camera3D.setLocation(0f, 0f, -9f * density)
                if (abs(pitch) > 0.25f) camera3D.rotateX(pitch)
                if (abs(yaw) > 0.25f) camera3D.rotateY(yaw)
                camera3D.getMatrix(matrix3D)
                camera3D.restore()
                matrix3D.preTranslate(-pivotX, -pivotY)
                matrix3D.postTranslate(pivotX, pivotY)
                canvas.concat(matrix3D)
            }
        }

        val drawVol = if (cfg.smoothVisualTracking) volVisualSpring.value else targetVolumeRatio
        val sloshPx = if (!safeMode && cfg.liquidSloshEnabled && m < 0.08f) {
            (sloshSpring.value * 20f * density).coerceIn(-18f * density, 18f * density)
        } else 0f
        val barContentFade = (1f - morphT * 2.8f).coerceIn(0f, 1f)
        val drawCfg = if (m > 0.04f) {
            val targetColor = ColorHelper.blend(cfg.barBodyColor, Color.rgb(16, 20, 28), (m * 0.88f).coerceIn(0f, 0.88f))
            cfg.copy(barBodyColor = targetColor, barBodyAlpha = max(cfg.barBodyAlpha, 0.92f + 0.04f * m.coerceIn(0f, 1f)))
        } else cfg

        renderer.drawLiquidGlassBar(
            canvas = canvas,
            rect = drawRect,
            cornerRadius = cornerRadius,
            volumeRatio = drawVol,
            cfg = drawCfg,
            overallAlpha = overallAlpha,
            sheenShift01 = sheenSpring.value,
            highQuality = highQuality,
            drawFill = barContentFade > 0.04f,
            horizontal = false,
            dimFactor = dimFactor,
            sloshOffsetPx = sloshPx
        )

        if (phase == OverlayPhase.EXITING && exitT > 0.05f) {
            exitDarkenPaint.color = Color.argb((exitT * 120f).roundToInt().coerceIn(0, 150), 0, 0, 0)
            canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, exitDarkenPaint)
        }

        val iconAlpha = overallAlpha * (1f - slimT * 1.45f).coerceIn(0f, 1f) * barContentFade
        if (iconAlpha > 0.04f && drawRect.width() > 26f * density) {
            val ringer = callbacks.getRingerMode()
            val rawIconCol = cfg.resolveIconColor(ringer, targetVolumeRatio <= 0.002f)
            val iconCol = if (dimFactor < 0.99f) ColorHelper.blend(Color.BLACK, rawIconCol, dimFactor) else rawIconCol
            val iconSize = (drawRect.width() * 0.44f).coerceIn(14f * density, 26f * density)
            renderer.drawSoftSpeakerIcon(
                canvas = canvas,
                cx = drawRect.centerX(),
                cy = drawRect.bottom - drawRect.width() * 0.48f,
                sizePx = iconSize,
                volumeRatio = drawVol,
                ringerMode = ringer,
                iconColor = iconCol,
                alpha = iconAlpha
            )
        }

        canvas.restoreToCount(savePersp)
    }

    private fun drawLandscapeFrame(
        canvas: Canvas, viewW: Float, highQuality: Boolean, safeMode: Boolean,
        dimFactor: Float, showT: Float, morphT: Float, exitT: Float, overallAlpha: Float
    ) {
        val m = morphT.coerceIn(0f, 1.08f)
        val stripWBase = capsuleRefRect.width()
        val stripHBase = capsuleRefRect.height()
        val sidePull = if (cfg.stretchEnabled && !safeMode && m < 0.08f) {
            (stretchSideSpring.value * 11f * density).coerceIn(-16f * density, 16f * density)
        } else 0f

        val curW = stripWBase + abs(sidePull) * 0.8f
        val curH = stripHBase
        val slideY = (1f - showT.coerceIn(0f, 1f)) * -(stripHBase + 24f * density) -
            (if (phase == OverlayPhase.EXITING) exitT * (stripHBase + 22f * density) else 0f)

        val cx = capsuleRefRect.centerX() + sidePull * 0.35f
        val barTop = capsuleRefRect.top + slideY
        val barLeft = cx - curW * 0.5f
        val barRight = barLeft + curW
        val barBot = barTop + curH

        drawRect.set(
            barLeft + (menuCardRect.left - barLeft) * m,
            barTop + (menuCardRect.top - barTop) * m,
            barRight + (menuCardRect.right - barRight) * m,
            barBot + (menuCardRect.bottom - barBot) * m
        )
        val baseCorner = min(curW, curH) * 0.5f
        val menuCorner = 26f * density
        val cornerRadius = baseCorner + (menuCorner - baseCorner) * m.coerceIn(0f, 1f)

        val drawVol = if (cfg.smoothVisualTracking) volVisualSpring.value else targetVolumeRatio
        val sloshPx = if (!safeMode && cfg.liquidSloshEnabled && m < 0.08f) {
            (sloshSpring.value * 16f * density).coerceIn(-14f * density, 14f * density)
        } else 0f
        val barContentFade = (1f - m * 2.8f).coerceIn(0f, 1f)
        val drawCfg = if (m > 0.04f) {
            val targetColor = ColorHelper.blend(cfg.barBodyColor, Color.rgb(16, 20, 28), (m * 0.88f).coerceIn(0f, 0.88f))
            cfg.copy(barBodyColor = targetColor, barBodyAlpha = max(cfg.barBodyAlpha, 0.92f + 0.04f * m.coerceIn(0f, 1f)))
        } else cfg

        renderer.drawLiquidGlassBar(
            canvas = canvas, rect = drawRect, cornerRadius = cornerRadius, volumeRatio = drawVol,
            cfg = drawCfg, overallAlpha = overallAlpha, sheenShift01 = sheenSpring.value,
            highQuality = highQuality, drawFill = barContentFade > 0.04f, horizontal = (m < 0.25f),
            dimFactor = dimFactor, sloshOffsetPx = sloshPx
        )
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(keyHoldWatchdogRunnable)
        stopLoop()
        super.onDetachedFromWindow()
    }

    fun release() {
        hideImmediately()
        renderer.release()
    }
}
// ============================================================================
// 7. MORPH KART İÇERİĞİ (BARLA %100 AYNI CAM & RENK DİLİ)
// ============================================================================

class CompactMorphCardContent(
    context: Context,
    private val cfg: PrefsConfig,
    private val audioManager: AudioManager,
    private val btController: BluetoothOutputController,
    private val onUserInteract: () -> Unit,
    private val onRequestClose: (Boolean) -> Unit,
    private val onOpenFullApp: () -> Unit,
    private val onQuickConfigChanged: (PrefsConfig) -> Unit
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentCfg = cfg
    private val pillViews = mutableMapOf<Int, VerticalVolumePillView>()
    private val trackedStreams = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_RING,
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_ALARM,
        AudioManager.STREAM_VOICE_CALL,
        VolumeMath.resolveAssistantStream()
    )

    private val volumeObserver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION" ||
                intent?.action == AudioManager.RINGER_MODE_CHANGED_ACTION
            ) {
                refreshAllValues()
            }
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshAllValues()
            mainHandler.postDelayed(this, 420L)
        }
    }

    init {
        clipToOutline = true
        background = createCardDrawable(currentCfg)
        buildLayout()
    }

    fun updateConfig(newCfg: PrefsConfig) {
        currentCfg = newCfg
        background = createCardDrawable(newCfg)
        invalidate()
    }

    private fun createCardDrawable(c: PrefsConfig): GradientDrawable {
        val dim = NightModeHelper.resolveDimFactor(c)
        val isLiquid = c.glassMaterial == GlassMaterial.LIQUID_GLASS
        val base = if (dim < 0.99f) ColorHelper.blend(Color.BLACK, c.barBodyColor, dim) else c.barBodyColor
        val topTint = ColorHelper.blend(base, Color.WHITE, if (isLiquid) 0.14f else 0.05f)
        val botTint = ColorHelper.blend(base, Color.BLACK, if (isLiquid) 0.18f else 0.08f)
        val alphaByte = (max(c.barBodyAlpha, if (isLiquid) 0.86f else 0.92f) * 255f * dim).roundToInt().coerceIn(140, 255)
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                ColorHelper.withAlpha(topTint, alphaByte / 255f),
                ColorHelper.withAlpha(base, alphaByte / 255f),
                ColorHelper.withAlpha(botTint, alphaByte / 255f)
            )
        ).apply {
            cornerRadius = 26f * density
            setStroke(
                (if (isLiquid) 1.3f else 0.9f) * density,
                Color.argb(
                    (c.blurEdgeHighlight * (if (isLiquid) 145f else 75f) * dim).roundToInt().coerceIn(18, 190),
                    255, 255, 255
                )
            )
        }
    }

    private fun buildLayout() {
        removeAllViews()
        pillViews.clear()

        val accent = if (currentCfg.autoContrastGuard) {
            ColorHelper.ensureContrastFill(currentCfg.barBodyColor, currentCfg.barBodyAlpha, currentCfg.fillColor)
        } else currentCfg.fillColor

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14f * density).roundToInt(), (12f * density).roundToInt(), (14f * density).roundToInt(), (12f * density).roundToInt())
        }

        // Üst satır: Durum + Kısayollar + Tam Ayarlar
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val statusTv = TextView(context).apply {
            val btName = btController.getPrimaryBtLabel()
            text = if (btName != null) "BT: $btName" else "Ses Kanalları"
            setTextColor(Color.argb(242, 244, 248, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(statusTv)

        val quickRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        quickRow.addView(makeChipButton("EQ") { onUserInteract(); SystemShortcuts.openSamsungEqualizer(context) })
        quickRow.addView(makeChipButton("SA") { onUserInteract(); SystemShortcuts.openSoundAssistant(context) })
        quickRow.addView(makeChipButton("BT") { onUserInteract(); SystemShortcuts.openBluetoothPanel(context) })
        topRow.addView(quickRow)

        val settingsBtn = TextView(context).apply {
            text = "Ayar"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding((10f * density).roundToInt(), (5f * density).roundToInt(), (10f * density).roundToInt(), (5f * density).roundToInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(ColorHelper.withAlpha(accent, 0.90f))
            }
            setOnClickListener {
                onUserInteract()
                onRequestClose(true)
                onOpenFullApp()
            }
        }
        topRow.addView(settingsBtn)
        root.addView(topRow)

        // Alt satır: Dikey ses sütunları (sadece cam + vurgu rengi, ekolayzır yok)
        val colsScroll = ScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10f * density).roundToInt() }
        }

        val colsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val labels = mapOf(
            AudioManager.STREAM_MUSIC to "Medya",
            AudioManager.STREAM_RING to "Zil",
            AudioManager.STREAM_NOTIFICATION to "Bildirim",
            AudioManager.STREAM_ALARM to "Alarm",
            AudioManager.STREAM_VOICE_CALL to "Arama",
            VolumeMath.resolveAssistantStream() to "Asistan"
        )

        trackedStreams.forEach { st ->
            val maxV = VolumeMath.getStreamMaxSafe(audioManager, st)
            val curV = VolumeMath.getStreamStepSafe(audioManager, st)
            val ratio = VolumeMath.stepToRatio(curV, maxV)
            val pill = VerticalVolumePillView(context, accent, labels[st] ?: "Ses", ratio) { newR ->
                onUserInteract()
                val step = VolumeMath.ratioToStep(newR, maxV)
                VolumeMath.setStreamStepSafe(audioManager, st, step)
                if (st == AudioManager.STREAM_MUSIC && currentCfg.btVolumeMemoryEnabled) {
                    if (btController.isAnyHeadsetConnected()) PrefsStore.saveLastHeadsetRatio(context, newR)
                    else PrefsStore.saveLastSpeakerRatio(context, newR)
                }
                if (currentCfg.hapticTickEnabled) HapticHelper.tick(context, this, strong = false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    (58f * density).roundToInt(),
                    (144f * density).roundToInt()
                ).apply { marginEnd = (6f * density).roundToInt() }
            }
            pillViews[st] = pill
            colsRow.addView(pill)
        }

        colsScroll.addView(colsRow)
        root.addView(colsScroll)
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun makeChipButton(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.argb(235, 240, 244, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding((7f * density).roundToInt(), (4f * density).roundToInt(), (7f * density).roundToInt(), (4f * density).roundToInt())
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (5f * density).roundToInt()
        }
        background = GradientDrawable().apply {
            cornerRadius = 9f * density
            setColor(Color.argb(58, 255, 255, 255))
        }
        setOnClickListener { onClick() }
    }

    fun refreshAllValues() {
        trackedStreams.forEach { st ->
            val maxV = VolumeMath.getStreamMaxSafe(audioManager, st)
            val curV = VolumeMath.getStreamStepSafe(audioManager, st)
            pillViews[st]?.setRatio(VolumeMath.stepToRatio(curV, maxV))
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshAllValues()
        runCatching {
            val filter = IntentFilter().apply {
                addAction("android.media.VOLUME_CHANGED_ACTION")
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(volumeObserver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(volumeObserver, filter)
            }
        }
        mainHandler.postDelayed(pollRunnable, 420L)
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(pollRunnable)
        runCatching { context.unregisterReceiver(volumeObserver) }
        super.onDetachedFromWindow()
    }
}

// ============================================================================
// 8. ACCESSIBILITY OVERLAY SERVİSİ (TEMİZLENMİŞ, CANLI HIZLI, BT HAFIZALI)
// ============================================================================

class VolumeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var activeInstance: VolumeAccessibilityService? = null
            private set

        private const val PREF_STATUS = "ios_vol_service_status"
        private const val KEY_CONNECTED = "service_connected"
        private const val KEY_LAST_EVENT_TIME = "last_event_time"
        private const val KEY_LAST_KEY_CODE = "last_key_code"
        private const val KEY_KEY_COUNT = "key_event_count"
        const val ACTION_SERVICE_STATE_CHANGED = "com.iosvolume.control.ACTION_SERVICE_STATE_CHANGED"

        fun isServiceEnabledInSystem(context: Context): Boolean {
            if (activeInstance != null) return true
            return DiagnosticEngine.safeRun("A11yCheck", false, countRecovery = false) {
                val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                if (enabled != 1) return@safeRun false
                val settingValue = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    ?: return@safeRun false
                val expectedShort = "${context.packageName}/${VolumeAccessibilityService::class.java.name}"
                val expectedCanonical = "${context.packageName}/.VolumeAccessibilityService"
                settingValue.split(':').any {
                    it.equals(expectedShort, ignoreCase = true) ||
                        it.equals(expectedCanonical, ignoreCase = true) ||
                        it.endsWith(".VolumeAccessibilityService", ignoreCase = true)
                }
            }
        }

        fun getStatusSnapshot(context: Context): JSONObject {
            val sp = context.getSharedPreferences(PREF_STATUS, Context.MODE_PRIVATE)
            return JSONObject().apply {
                put("activeInstance", activeInstance != null)
                put("systemEnabled", isServiceEnabledInSystem(context))
                put("connected", sp.getBoolean(KEY_CONNECTED, false))
                put("lastEventTime", sp.getLong(KEY_LAST_EVENT_TIME, 0L))
                put("lastKeyCode", sp.getInt(KEY_LAST_KEY_CODE, 0))
                put("keyCount", sp.getInt(KEY_KEY_COUNT, 0))
            }
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var btController: BluetoothOutputController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cfg: PrefsConfig = PrefsConfig()
    private var overlayView: VolumeOverlayView? = null
    private var barWindowParams: WindowManager.LayoutParams? = null
    private var barWindowAdded = false

    private var morphCardContainer: FrameLayout? = null
    private var morphCardContent: CompactMorphCardContent? = null
    private var morphCardParams: WindowManager.LayoutParams? = null
    private var morphCardAdded = false

    private var lastAppliedStep = -1
    private var lastReportedRatio = -1f
    private var lastRingerMode = AudioManager.RINGER_MODE_NORMAL
    private var lastHeadsetState: Boolean? = null
    private var headsetWarningShownForSession = false
    private var holdStartElapsedMs = 0L
    private var lastStepElapsedMs = 0L
    private var activeHeldKeyCode = 0
    private var keyEventCounter = 0

    private var touchStartX = 0f; private var touchStartY = 0f; private var touchLastX = 0f; private var touchLastY = 0f
    private var touchStartTimeMs = 0L; private var touchMovedPastSlop = false; private var touchDraggingVolume = false
    private var dragStartRatio = 0.5f; private var dragStartY = 0f; private var dragStartX = 0f

    private val repeatKeyRunnable = object : Runnable {
        override fun run() {
            DiagnosticEngine.safeRunUnit("KeyRepeat", countRecovery = false) {
                val kc = activeHeldKeyCode
                if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    val now = SystemClock.elapsedRealtime()
                    val elapsedHold = now - holdStartElapsedMs
                    val isUp = kc == KeyEvent.KEYCODE_VOLUME_UP
                    val curStep = VolumeMath.getCurrentMediaStep(audioManager)
                    val maxStep = VolumeMath.getMaxMediaStep(audioManager)
                    val nearBoundary = (isUp && curStep >= maxStep) || (!isUp && curStep <= 0) ||
                        (isUp && curStep >= maxStep - 1) || (!isUp && curStep <= 1)

                    // Canlı hız ve Akıllı Fren ayarı
                    val baseDelay = cfg.repeatSpeedMs.toLong().coerceIn(70L, 300L)
                    val accelDelay = when {
                        elapsedHold < 900L -> baseDelay
                        elapsedHold < 1800L -> (baseDelay * 0.78f).roundToLong().coerceAtLeast(55L)
                        else -> (baseDelay * 0.62f).roundToLong().coerceAtLeast(45L)
                    }
                    val effectiveDelay = if (nearBoundary && cfg.smartBrake != SmartBrakeLevel.OFF) {
                        (accelDelay + cfg.smartBrake.extraMs).coerceAtMost(cfg.smartBrake.maxMs)
                    } else accelDelay

                    if (now - lastStepElapsedMs >= effectiveDelay) {
                        lastStepElapsedMs = now
                        val nextStep = if (isUp) (curStep + 1).coerceAtMost(maxStep) else (curStep - 1).coerceAtLeast(0)
                        if (nextStep != curStep) {
                            VolumeMath.setStreamStepSafe(audioManager, AudioManager.STREAM_MUSIC, nextStep)
                            lastAppliedStep = nextStep
                            val ratio = VolumeMath.stepToRatio(nextStep, maxStep)
                            saveVolumeMemoryIfNeeded(ratio)
                            overlayView?.pulseVolumeKeyStep(ratio, isUp = isUp)
                            if (cfg.hapticTickEnabled) HapticHelper.tick(this@VolumeAccessibilityService, overlayView, strong = false)
                        } else {
                            overlayView?.triggerWallCollision(atMax = isUp)
                            if (cfg.hapticTickEnabled) HapticHelper.tick(this@VolumeAccessibilityService, overlayView, strong = true)
                        }
                    }
                    mainHandler.postDelayed(this, 36L)
                }
            }
        }
    }

    private val prefsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PrefsStore.ACTION_PREFS_UPDATED) reloadConfigAndApply()
        }
    }

    private val audioRouteCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            mainHandler.post { handleAudioDeviceChanged() }
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            mainHandler.post { handleAudioDeviceChanged() }
        }
    }

    private val overlayCallbacks = object : VolumeOverlayView.Callbacks {
        override fun onPhaseChanged(phase: OverlayPhase, baseRect: RectF, cardRect: RectF, isLandscape: Boolean) {
            if (phase == OverlayPhase.HIDDEN) {
                removeMorphCard()
                setWindowTouchThrough(true)
            } else {
                ensureBarWindowAttached()
                syncWindowGeometry(phase, baseRect, cardRect, isLandscape)
            }
        }

        override fun onOverlayFullyHidden() {
            removeMorphCard()
            setWindowTouchThrough(true)
        }

        override fun onMorphCardOpened(cardRect: RectF) {
            showMorphCard(cardRect)
        }

        override fun onMorphCardClosing() {
            removeMorphCard()
        }

        override fun getRingerMode(): Int = lastRingerMode
        override fun getSafeTopPx(): Float = resolveSystemBarInsets().first
        override fun getSafeBottomPx(): Float = resolveSystemBarInsets().second
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticEngine.install(this)
        DiagnosticEngine.markBootStart(this)
        activeInstance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        btController = BluetoothOutputController(this)
        cfg = PrefsStore.load(this)
        lastRingerMode = DiagnosticEngine.safeRun("A11yRinger", AudioManager.RINGER_MODE_NORMAL, countRecovery = false) { audioManager.ringerMode }
        lastHeadsetState = btController.isAnyHeadsetConnected()

        overlayView = VolumeOverlayView(this, overlayCallbacks)
        overlayView?.applyConfig(cfg)
        overlayView?.visibility = View.GONE

        runCatching {
            val f = IntentFilter(PrefsStore.ACTION_PREFS_UPDATED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(prefsReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(prefsReceiver, f)
        }
        runCatching { audioManager.registerAudioDeviceCallback(audioRouteCallback, mainHandler) }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DiagnosticEngine.markBootSuccess(this)
        activeInstance = this
        cfg = PrefsStore.load(this)
        lastRingerMode = DiagnosticEngine.safeRun("A11yRinger", AudioManager.RINGER_MODE_NORMAL, countRecovery = false) { audioManager.ringerMode }
        lastHeadsetState = btController.isAnyHeadsetConnected()
        writeStatusSnapshot(connected = true)

        runCatching {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.flags = info.flags or
                AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            info.notificationTimeout = 100L
            serviceInfo = info
        }
        ensureBarWindowAttached()
        sendBroadcast(Intent(ACTION_SERVICE_STATE_CHANGED).setPackage(packageName))
    }

    private fun writeStatusSnapshot(connected: Boolean, keyCode: Int = 0, incrementCount: Boolean = false) {
        val sp = getSharedPreferences(PREF_STATUS, Context.MODE_PRIVATE)
        val newCount = if (incrementCount) sp.getInt(KEY_KEY_COUNT, 0) + 1 else sp.getInt(KEY_KEY_COUNT, 0)
        sp.edit()
            .putBoolean(KEY_CONNECTED, connected)
            .putLong(KEY_LAST_EVENT_TIME, System.currentTimeMillis())
            .apply { if (keyCode != 0) putInt(KEY_LAST_KEY_CODE, keyCode); if (incrementCount) putInt(KEY_KEY_COUNT, newCount) }
            .apply()
    }

    private fun handleAudioDeviceChanged() {
        val nowHeadset = btController.isAnyHeadsetConnected()
        if (lastHeadsetState == nowHeadset) return
        lastHeadsetState = nowHeadset
        if (!cfg.btVolumeMemoryEnabled) return
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        if (nowHeadset) {
            val safeRatio = cfg.headsetSafeVolumeRatio.coerceIn(0.10f, 1.0f)
            val step = VolumeMath.ratioToStep(safeRatio, maxV)
            VolumeMath.setStreamStepSafe(audioManager, AudioManager.STREAM_MUSIC, step)
            lastAppliedStep = step
            if (!headsetWarningShownForSession) {
                headsetWarningShownForSession = true
                Toast.makeText(this, "Kulaklık bağlandı: güvenli seviye ${(safeRatio * 100f).roundToInt()}%", Toast.LENGTH_SHORT).show()
            }
        } else {
            headsetWarningShownForSession = false
            val savedRatio = PrefsStore.loadLastSpeakerRatio(this, 0.40f)
            val step = VolumeMath.ratioToStep(savedRatio, maxV)
            VolumeMath.setStreamStepSafe(audioManager, AudioManager.STREAM_MUSIC, step)
            lastAppliedStep = step
        }
    }

    private fun saveVolumeMemoryIfNeeded(ratio: Float) {
        if (!cfg.btVolumeMemoryEnabled) return
        if (btController.isAnyHeadsetConnected()) PrefsStore.saveLastHeadsetRatio(this, ratio)
        else PrefsStore.saveLastSpeakerRatio(this, ratio)
    }

    fun reloadConfigAndApply() {
        cfg = PrefsStore.load(this)
        overlayView?.applyConfig(cfg)
        morphCardContent?.updateConfig(cfg)
        val view = overlayView ?: return
        if (view.phase != OverlayPhase.HIDDEN) {
            val forSlim = view.phase == OverlayPhase.SLIM_ACTIVE || view.isLandscapeActive()
            view.computeStableReferenceRects(forSlim = forSlim)
            syncWindowGeometry(view.phase, view.getCurrentBaseBarRect(), view.getCurrentCardRect(), view.isLandscapeActive())
            view.invalidate()
        }
    }

    fun showPreview(mode: String) {
        cfg = PrefsStore.load(this)
        overlayView?.applyConfig(cfg)
        ensureBarWindowAttached()
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        val curStep = VolumeMath.getCurrentMediaStep(audioManager)
        val ratio = if (curStep <= 0) 0.58f else VolumeMath.stepToRatio(curStep, maxV)
        val v = overlayView ?: return
        when (mode) {
            "slim" -> { v.clearLandscapePreviewFlag(); v.showSlimDirectly(ratio, fromVolumeKey = false) }
            "landscape" -> v.showLandscapeStrip(ratio, fromVolumeKey = false, previewOverride = true)
            "menu" -> { v.clearLandscapePreviewFlag(); v.showCapsuleFromIdle(ratio, fromVolumeKey = false); v.morphToExpandedMenu() }
            else -> { v.clearLandscapePreviewFlag(); v.showCapsuleFromIdle(ratio, fromVolumeKey = false) }
        }
    }

    fun dismissPreview() {
        removeMorphCard()
        overlayView?.hideImmediately()
        setWindowTouchThrough(true)
    }

    private fun resolveSystemBarInsets(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val defaultTop = (28f * dm.density).coerceAtLeast(48f)
        val defaultBot = (20f * dm.density).coerceAtLeast(36f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val bounds = windowManager.currentWindowMetrics.bounds
                val insets = windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.navigationBars()
                )
                return insets.top.toFloat().coerceAtLeast(defaultTop) to (bounds.height() - insets.bottom).let {
                    insets.bottom.toFloat().coerceAtLeast(defaultBot)
                }
            }
        }
        return defaultTop to defaultBot
    }

    private fun createBaseOverlayParams(touchThrough: Boolean): WindowManager.LayoutParams {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val flags = if (touchThrough) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setBlurBehindEnabled(false)
            }
        }
    }

    private fun ensureBarWindowAttached() {
        val v = overlayView ?: return
        if (barWindowAdded && v.isAttachedToWindow) return
        DiagnosticEngine.safeRunUnit("WindowAdd", countRecovery = false) {
            val params = barWindowParams ?: createBaseOverlayParams(touchThrough = true).also { barWindowParams = it }
            if (v.parent != null) runCatching { windowManager.removeViewImmediate(v) }
            windowManager.addView(v, params)
            barWindowAdded = true
            v.setOnTouchListener { _, event -> handleBarTouch(event) }
        }
    }

    private fun setWindowTouchThrough(touchThrough: Boolean) {
        val v = overlayView ?: return
        if (!barWindowAdded || !v.isAttachedToWindow) return
        val params = barWindowParams ?: createBaseOverlayParams(touchThrough)
        val wantNotTouchable = if (touchThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0
        val curNotTouchable = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (wantNotTouchable != curNotTouchable) {
            params.flags = if (touchThrough) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            DiagnosticEngine.safeRunUnit("WindowTouchFlags", countRecovery = false) {
                windowManager.updateViewLayout(v, params)
            }
        }
    }

    private fun syncWindowGeometry(phase: OverlayPhase, baseRect: RectF, cardRect: RectF, isLandscape: Boolean) {
        val touchable = phase != OverlayPhase.HIDDEN && phase != OverlayPhase.EXITING
        setWindowTouchThrough(!touchable)
        if (phase == OverlayPhase.EXPANDED_MENU && morphCardAdded) positionMorphCardWindow(cardRect)
    }

    private fun handleBarTouch(event: MotionEvent): Boolean {
        val v = overlayView ?: return false
        if (v.phase == OverlayPhase.HIDDEN || v.phase == OverlayPhase.EXITING) return false
        val x = event.x
        val y = event.y
        val land = v.isLandscapeActive()
        val barRect = v.getCurrentBaseBarRect()
        val hitPad = 14f * resources.displayMetrics.density
        val insideBar = x >= barRect.left - hitPad && x <= barRect.right + hitPad &&
            y >= barRect.top - hitPad && y <= barRect.bottom + hitPad

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!insideBar) {
                    if (v.phase == OverlayPhase.EXPANDED_MENU) {
                        if (cfg.outsideTouchDismissEnabled) v.collapseExpandedMenuToCapsule(andExit = false)
                        return true
                    }
                    if (cfg.outsideTouchDismissEnabled) v.beginExit()
                    return false
                }
                touchStartX = x; touchStartY = y; touchLastX = x; touchLastY = y
                touchStartTimeMs = SystemClock.elapsedRealtime()
                touchMovedPastSlop = false; touchDraggingVolume = false
                val maxV = VolumeMath.getMaxMediaStep(audioManager)
                val curV = VolumeMath.getCurrentMediaStep(audioManager)
                dragStartRatio = VolumeMath.stepToRatio(curV, maxV)
                dragStartY = y; dragStartX = x
                v.setTouchDragging(true)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = x - touchLastX; val dy = y - touchLastY
                touchLastX = x; touchLastY = y
                val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat() * 0.7f
                if (!touchMovedPastSlop && hypot((x - touchStartX).toDouble(), (y - touchStartY).toDouble()) > slop) {
                    touchMovedPastSlop = true
                    if (v.phase == OverlayPhase.CAPSULE_IDLE && !land && cfg.barLayoutStyle == BarLayoutStyle.IOS_CAPSULE) {
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        v.showSlimDirectly(VolumeMath.stepToRatio(VolumeMath.getCurrentMediaStep(audioManager), maxV), fromVolumeKey = false)
                    }
                    touchDraggingVolume = true
                }
                if (touchDraggingVolume) {
                    val deltaPrimary = if (land) (x - dragStartX) else (dragStartY - y)
                    val span = if (land) max(barRect.width() * 1.15f, 120f * resources.displayMetrics.density)
                    else max(barRect.height() * 0.85f, 96f * resources.displayMetrics.density)
                    val newRatio = (dragStartRatio + deltaPrimary / span).coerceIn(0f, 1f)
                    v.applyDragRatio(newRatio, if (land) dx else -dy)
                    val applied = VolumeMath.applyMediaRatio(audioManager, newRatio, lastAppliedStep)
                    if (applied.changed) {
                        lastAppliedStep = applied.step
                        saveVolumeMemoryIfNeeded(applied.appliedRatio)
                        if (cfg.hapticTickEnabled) HapticHelper.tick(this, v, strong = false)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.setTouchDragging(false)
                val duration = SystemClock.elapsedRealtime() - touchStartTimeMs
                if (!touchMovedPastSlop && event.actionMasked == MotionEvent.ACTION_UP && duration < 520L) {
                    handleBarSingleTap(v)
                }
                touchDraggingVolume = false; touchMovedPastSlop = false
                return true
            }
        }
        return false
    }

    private fun handleBarSingleTap(v: VolumeOverlayView) {
        if (cfg.singleTapIconCycleMode) {
            DiagnosticEngine.safeRunUnit("RingerCycle", countRecovery = false) {
                val nextMode = when (lastRingerMode) {
                    AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
                    AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
                    else -> AudioManager.RINGER_MODE_NORMAL
                }
                audioManager.ringerMode = nextMode
                lastRingerMode = nextMode
                v.notifyRingerModeChanged()
                if (cfg.hapticTickEnabled) HapticHelper.tick(this, v, strong = true)
            }
        } else {
            if (cfg.hapticTickEnabled) HapticHelper.tick(this, v, strong = true)
            v.morphToExpandedMenu()
        }
    }

    private fun showMorphCard(cardRect: RectF) {
        removeMorphCard()
        val content = CompactMorphCardContent(
            context = this,
            cfg = cfg,
            audioManager = audioManager,
            btController = btController,
            onUserInteract = { overlayView?.resetIdleTimerNow() },
            onRequestClose = { andExit -> overlayView?.collapseExpandedMenuToCapsule(andExit = andExit) },
            onOpenFullApp = {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(i) }
            },
            onQuickConfigChanged = { updated ->
                cfg = updated
                PrefsStore.save(this, updated, immediate = true)
                overlayView?.applyConfig(updated)
                content.updateConfig(updated)
            }
        )
        val container = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener { overlayView?.collapseExpandedMenuToCapsule(andExit = false) }
            addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        val params = WindowManager.LayoutParams(
            cardRect.width().roundToInt().coerceAtLeast(240),
            cardRect.height().roundToInt().coerceAtLeast(260),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cardRect.left.roundToInt()
            y = cardRect.top.roundToInt()
        }
        DiagnosticEngine.safeRunUnit("MorphAdd", countRecovery = false) {
            windowManager.addView(container, params)
            morphCardContainer = container
            morphCardContent = content
            morphCardParams = params
            morphCardAdded = true
        }
    }

    private fun positionMorphCardWindow(cardRect: RectF) {
        val c = morphCardContainer; val p = morphCardParams
        if (!morphCardAdded || c == null || p == null || !c.isAttachedToWindow) return
        p.x = cardRect.left.roundToInt(); p.y = cardRect.top.roundToInt()
        p.width = cardRect.width().roundToInt().coerceAtLeast(240)
        p.height = cardRect.height().roundToInt().coerceAtLeast(260)
        DiagnosticEngine.safeRunUnit("MorphMove", countRecovery = false) { windowManager.updateViewLayout(c, p) }
    }

    private fun removeMorphCard() {
        val c = morphCardContainer
        morphCardContainer = null; morphCardContent = null; morphCardParams = null; morphCardAdded = false
        if (c != null) DiagnosticEngine.safeRunUnit("MorphRemove", countRecovery = false) {
            if (c.isAttachedToWindow) windowManager.removeViewImmediate(c)
        }
    }

    // ========================================================================
    // passThrough TAMAMEN KALDIRILDI: Basılı tutmayı bozan ve Instagram/TikTok'a
    // ses açma ileten mekanizma silindi. Tek kademeli ve basılı tutma tek hat.
    // ========================================================================
    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ev = event ?: return super.onKeyEvent(event)
        val kc = ev.keyCode
        if (kc != KeyEvent.KEYCODE_VOLUME_UP && kc != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }

        val isUp = kc == KeyEvent.KEYCODE_VOLUME_UP
        val now = SystemClock.elapsedRealtime()
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        val curV = VolumeMath.getCurrentMediaStep(audioManager)
        val holdThresholdMs = cfg.holdDelayMs.toLong().coerceIn(250L, 650L)

        return when (ev.action) {
            KeyEvent.ACTION_DOWN -> {
                keyEventCounter += 1
                writeStatusSnapshot(connected = true, keyCode = kc, incrementCount = true)
                ensureBarWindowAttached()

                if (ev.repeatCount == 0) {
                    holdStartElapsedMs = now
                    lastStepElapsedMs = now
                    activeHeldKeyCode = kc

                    val nextStep = if (isUp) (curV + 1).coerceAtMost(maxV) else (curV - 1).coerceAtLeast(0)
                    if (nextStep != curV) {
                        VolumeMath.setStreamStepSafe(audioManager, AudioManager.STREAM_MUSIC, nextStep)
                        lastAppliedStep = nextStep
                    } else {
                        lastAppliedStep = curV
                    }
                    val ratio = VolumeMath.stepToRatio(lastAppliedStep, maxV)
                    saveVolumeMemoryIfNeeded(ratio)
                    if (cfg.hapticTickEnabled) HapticHelper.tick(this, overlayView, strong = false)

                    val v = overlayView
                    if (v != null) {
                        if (v.phase == OverlayPhase.HIDDEN || v.phase == OverlayPhase.EXITING) {
                            v.showCapsuleFromIdle(ratio, fromVolumeKey = true, keyIsUp = isUp)
                        } else {
                            v.pulseVolumeKeyStep(ratio, isUp = isUp)
                        }
                    }
                    mainHandler.removeCallbacks(repeatKeyRunnable)
                    mainHandler.postDelayed(repeatKeyRunnable, holdThresholdMs)
                } else {
                    if (now - holdStartElapsedMs >= holdThresholdMs) {
                        val v = overlayView
                        if (v != null && v.phase == OverlayPhase.CAPSULE_IDLE && !v.isLandscapeActive() && cfg.barLayoutStyle == BarLayoutStyle.IOS_CAPSULE) {
                            v.showSlimDirectly(VolumeMath.stepToRatio(VolumeMath.getCurrentMediaStep(audioManager), maxV), fromVolumeKey = true, keyIsUp = isUp)
                        }
                        if (!mainHandler.hasCallbacks(repeatKeyRunnable)) {
                            mainHandler.post(repeatKeyRunnable)
                        }
                    }
                }
                true
            }

            KeyEvent.ACTION_UP -> {
                activeHeldKeyCode = 0
                mainHandler.removeCallbacks(repeatKeyRunnable)
                val finalStep = VolumeMath.getCurrentMediaStep(audioManager)
                lastAppliedStep = finalStep
                val ratio = VolumeMath.stepToRatio(finalStep, maxV)
                saveVolumeMemoryIfNeeded(ratio)
                overlayView?.setVolumeExternal(ratio, snapVisual = false)
                overlayView?.onVolumeKeyReleased()
                true
            }

            else -> true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return
        if (ev.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val newRinger = DiagnosticEngine.safeRun("A11yRinger", lastRingerMode, countRecovery = false) { audioManager.ringerMode }
        if (newRinger != lastRingerMode) {
            lastRingerMode = newRinger
            overlayView?.notifyRingerModeChanged()
        }
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        val curV = VolumeMath.getCurrentMediaStep(audioManager)
        val ratio = VolumeMath.stepToRatio(curV, maxV)
        if (abs(ratio - lastReportedRatio) > 0.004f) {
            lastReportedRatio = ratio
            lastAppliedStep = curV
            overlayView?.setVolumeExternal(ratio, snapVisual = false)
        }
    }

    override fun onInterrupt() {
        activeHeldKeyCode = 0
        mainHandler.removeCallbacks(repeatKeyRunnable)
    }

    override fun onDestroy() {
        activeHeldKeyCode = 0
        mainHandler.removeCallbacks(repeatKeyRunnable)
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(prefsReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(audioRouteCallback) }
        btController.release()
        removeMorphCard()
        overlayView?.release()
        val v = overlayView
        overlayView = null
        if (barWindowAdded && v != null) {
            DiagnosticEngine.safeRunUnit("WindowRemove", countRecovery = false) {
                if (v.isAttachedToWindow) windowManager.removeViewImmediate(v)
            }
        }
        barWindowAdded = false
        writeStatusSnapshot(connected = false)
        if (activeInstance === this) activeInstance = null
        sendBroadcast(Intent(ACTION_SERVICE_STATE_CHANGED).setPackage(packageName))
        super.onDestroy()
    }
}
// ============================================================================
// 9. CANLI BAR ÖNİZLEME & MAINACTIVITY (KARŞILAMA + ORTADA ALT ALTA 4 SEKME)
// ============================================================================

class BarPreviewView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val renderer = IconAndGlassRenderer(context)
    private var cfg = PrefsStore.load(context)
    private var previewRatio = 0.72f
    private val rect = RectF()

    fun setConfig(newCfg: PrefsConfig, ratio: Float = previewRatio) {
        cfg = newCfg
        previewRatio = ratio.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = (92f * density).roundToInt()
        val h = (212f * density).roundToInt()
        setMeasuredDimension(View.resolveSize(w, wSpec), View.resolveSize(h, hSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val dim = NightModeHelper.resolveDimFactor(cfg)
        val highQuality = !DiagnosticEngine.isSafeFallbackActive() && cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS

        if (cfg.barLayoutStyle == BarLayoutStyle.BEZEL_NOTCH) {
            val bW = (cfg.bezelThicknessDp * density).coerceAtMost(width * 0.75f)
            val bH = (cfg.bezelLengthDp * density * 0.85f).coerceAtMost(height - 16f * density)
            val left = if (cfg.overlaySide == OverlaySide.RIGHT) width - bW else 0f
            val top = (height - bH) * 0.5f
            rect.set(left, top, left + bW, top + bH)
            renderer.drawBezelNotch(
                canvas = canvas,
                rect = rect,
                side = cfg.overlaySide,
                volumeRatio = previewRatio,
                accentColor = cfg.bezelFillColor,
                overallAlpha = 1f,
                dimFactor = dim
            )
            return
        }

        val barW = (cfg.capsuleWidthDp * density).coerceAtMost(width - 16f * density)
        val barH = (cfg.capsuleHeightDp * density).coerceAtMost(height - 16f * density)
        val left = (width - barW) * 0.5f
        val top = (height - barH) * 0.5f
        rect.set(left, top, left + barW, top + barH)
        val rad = min(barW, barH) * cfg.cornerRadiusRatio

        renderer.drawLiquidGlassBar(
            canvas = canvas,
            rect = rect,
            cornerRadius = rad,
            volumeRatio = previewRatio,
            cfg = cfg,
            overallAlpha = 1f,
            sheenShift01 = 0.52f,
            highQuality = highQuality,
            drawFill = true,
            horizontal = false,
            dimFactor = dim
        )

        if (barW >= 28f * density) {
            val iconCol = cfg.resolveIconColor(AudioManager.RINGER_MODE_NORMAL, previewRatio <= 0.002f)
            renderer.drawSoftSpeakerIcon(
                canvas = canvas,
                cx = rect.centerX(),
                cy = rect.bottom - barW * 0.48f,
                sizePx = (barW * 0.44f).coerceIn(14f * density, 24f * density),
                volumeRatio = previewRatio,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                iconColor = iconCol,
                alpha = 0.95f
            )
        }
    }

    override fun onDetachedFromWindow() {
        renderer.release()
        super.onDetachedFromWindow()
    }
}

class MainActivity : Activity() {

    private lateinit var prefs: PrefsConfig
    private lateinit var audioManager: AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootContainer: FrameLayout? = null
    private var contentArea: LinearLayout? = null
    private var livePreviewView: BarPreviewView? = null
    private var activeTab = 0 // 0: Tasarım & Cam, 1: Animasyon & Fizik, 2: Hız & Tepki, 3: Sistem & Tanı

    private val tabLabels = listOf(
        "01 · Cam, Çentik ve Renk",
        "02 · İmza Animasyon & Fizik",
        "03 · Basılı Tutma & Hız",
        "04 · Erişilebilirlik & Tanı"
    )

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == VolumeAccessibilityService.ACTION_SERVICE_STATE_CHANGED) {
                if (activeTab == 3 && prefs.onboardingCompleted) renderMainApp()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticEngine.install(this)
        DiagnosticEngine.markBootStart(this)
        DiagnosticEngine.markBootSuccess(this)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = PrefsStore.load(this)

        runCatching {
            val f = IntentFilter(VolumeAccessibilityService.ACTION_SERVICE_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(stateReceiver, f)
            }
        }

        if (!prefs.onboardingCompleted) renderOnboardingShowcase() else renderMainApp()
    }

    override fun onResume() {
        super.onResume()
        prefs = PrefsStore.load(this)
        livePreviewView?.setConfig(prefs)
        if (prefs.onboardingCompleted && activeTab == 3) renderMainApp()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(stateReceiver) }
        super.onDestroy()
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun glassCardDrawable(accentTint: Int? = null, selected: Boolean = false): GradientDrawable {
        val isLiquid = prefs.glassMaterial == GlassMaterial.LIQUID_GLASS
        val base = if (selected) Color.rgb(28, 38, 56) else Color.rgb(20, 24, 34)
        val top = ColorHelper.blend(base, accentTint ?: Color.WHITE, if (selected) 0.24f else if (isLiquid) 0.10f else 0.04f)
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(if (selected) 235 else 210, Color.red(top), Color.green(top), Color.blue(top)),
                Color.argb(220, Color.red(base), Color.green(base), Color.blue(base))
            )
        ).apply {
            cornerRadius = dp(20f).toFloat()
            setStroke(
                dp(if (selected) 1.6f else 1f),
                if (selected) Color.argb(210, 120, 185, 255) else Color.argb(65, 255, 255, 255)
            )
        }
    }

    private fun screenBackgroundDrawable(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(
            Color.rgb(9, 12, 20),
            Color.rgb(15, 20, 32),
            Color.rgb(10, 13, 21)
        )
    )

    // ========================================================================
    // KARŞILAMA / SHOWCASE EKRANI (İLK AÇILIŞTA VEYA İSTENDİĞİNDE)
    // ========================================================================
    private fun renderOnboardingShowcase() {
        val root = FrameLayout(this).apply { background = screenBackgroundDrawable() }
        val scroll = ScrollView(this).apply {
            setPadding(dp(18f), dp(28f), dp(18f), dp(24f))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        col.addView(TextView(this).apply {
            text = "Sıvı Cam Ses Deneyimi"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.DEFAULT_BOLD
        })
        col.addView(TextView(this).apply {
            text = "Donanım tuşlarına gerçek cam, Bezel Notch ve 120 Hz fizik kazandır. 5-bant EQ ve tuş sızıntısı tamamen temizlendi."
            setTextColor(Color.argb(210, 198, 212, 236))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6f), 0, dp(16f))
        })

        // Canlı Vitrin Kutusu
        val showcaseBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassCardDrawable(Color.rgb(10, 132, 255), selected = true)
            setPadding(dp(16f), dp(16f), dp(16f), dp(16f))
        }
        val preview = BarPreviewView(this).apply { setConfig(prefs, 0.75f) }
        livePreviewView = preview
        showcaseBox.addView(preview)

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(14f)
            }
        }
        infoCol.addView(TextView(this).apply {
            text = "Canlı Vitrin"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); typeface = Typeface.DEFAULT_BOLD
        })
        infoCol.addView(TextView(this).apply {
            text = "• Sıvı Cam & Buzlu Cam materyal farkı\n• Çerçeveye yapışık Bezel Notch\n• 5 imza animasyon + Laboratuvar\n• Canlı basılı tutma & tekrar hızı"
            setTextColor(Color.argb(220, 214, 226, 246))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(6f), 0, 0)
        })
        showcaseBox.addView(infoCol)
        col.addView(showcaseBox)

        // İzin Durum Kartları
        val a11yOk = VolumeAccessibilityService.isServiceEnabledInSystem(this)
        val dndOk = (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted

        col.addView(makePermissionCard(
            title = "1. Erişilebilirlik Servisi",
            subtitle = if (a11yOk) "Aktif — Ses tuşları dinleniyor" else "Kapalı — Ses tuşlarını yakalamak için aç",
            granted = a11yOk
        ) { SystemShortcuts.openAccessibilitySettings(this) })

        col.addView(makePermissionCard(
            title = "2. Rahatsız Etmeyin (Sessiz Mod) İzni",
            subtitle = if (dndOk) "İzin verildi — Sessiz moda geçiş hazır" else "İsteğe bağlı — Tek dokunuş sessiz mod için",
            granted = dndOk
        ) { SystemShortcuts.openDndAccessSettings(this) })

        val startBtn = TextView(this).apply {
            text = "Kontrol Merkezine Geç"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(15f), 0, dp(15f))
            background = GradientDrawable().apply {
                cornerRadius = dp(18f).toFloat()
                setColor(Color.rgb(10, 132, 255))
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18f)
            }
            setOnClickListener {
                prefs = prefs.copy(onboardingCompleted = true)
                PrefsStore.save(this@MainActivity, prefs, immediate = true)
                renderMainApp()
            }
        }
        col.addView(startBtn)

        scroll.addView(col)
        root.addView(scroll)
        rootContainer = root
        setContentView(root)
    }

    private fun makePermissionCard(title: String, subtitle: String, granted: Boolean, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassCardDrawable(if (granted) Color.rgb(52, 199, 89) else Color.rgb(255, 159, 10))
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply { text = title; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); typeface = Typeface.DEFAULT_BOLD })
                addView(TextView(context).apply { text = subtitle; setTextColor(Color.argb(210, 210, 222, 242)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) })
            })
            addView(TextView(this@MainActivity).apply {
                text = if (granted) "Hazır" else "Aç"
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10f).toFloat()
                    setColor(if (granted) Color.argb(120, 48, 209, 88) else Color.argb(210, 10, 132, 255))
                }
                setOnClickListener { onClick() }
            })
        }
    }

    // ========================================================================
    // ANA EKRAN: ORTADA ALT ALTA 4 SEKME (LIQUID GLASS)
    // ========================================================================
    private fun renderMainApp() {
        val root = FrameLayout(this).apply { background = screenBackgroundDrawable() }
        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(22f), dp(16f), dp(16f))
        }

        // Üst başlık + Canlı Bar Önizleme
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBox.addView(TextView(this).apply {
            text = "iOS Volume Control"
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f); typeface = Typeface.DEFAULT_BOLD
        })
        titleBox.addView(TextView(this).apply {
            text = "${prefs.glassMaterial.label} · ${prefs.barLayoutStyle.label} · ${prefs.animPreset.label}"
            setTextColor(Color.argb(200, 168, 194, 232))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        headerRow.addView(titleBox)

        val preview = BarPreviewView(this).apply { setConfig(prefs) }
        livePreviewView = preview
        headerRow.addView(preview)
        mainCol.addView(headerRow)

        // ORTADA ALT ALTA 4 SEKME MENÜSÜ
        val tabStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f); bottomMargin = dp(12f)
            }
        }
        tabLabels.forEachIndexed { idx, label ->
            val selected = activeTab == idx
            val tabBtn = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (selected) Color.WHITE else Color.argb(215, 204, 218, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = glassCardDrawable(Color.rgb(10, 132, 255), selected = selected)
                setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dp(6f)
                }
                setOnClickListener {
                    activeTab = idx
                    renderMainApp()
                }
            }
            tabStack.addView(tabBtn)
        }
        mainCol.addView(tabStack)

        // Aktif Sekme İçeriği
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        contentArea = body

        when (activeTab) {
            0 -> buildTab0DesignAndGlass(body)
            1 -> buildTab1AnimAndPhysics(body)
            2 -> buildTab2SpeedAndResponse(body)
            else -> buildTab3SystemAndDiag(body)
        }

        scroll.addView(body)
        mainCol.addView(scroll)
        root.addView(mainCol)
        rootContainer = root
        setContentView(root)
    }

    private fun updatePrefs(immediate: Boolean = false, mutate: PrefsConfig.() -> PrefsConfig) {
        prefs = prefs.mutate()
        PrefsStore.save(this, prefs, immediate = immediate)
        livePreviewView?.setConfig(prefs)
        VolumeAccessibilityService.activeInstance?.reloadConfigAndApply()
    }

    private fun sectionTitle(parent: LinearLayout, text: String) {
        parent.addView(TextView(this).apply {
            this.text = text
            setTextColor(Color.argb(235, 130, 190, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(12f), 0, dp(6f))
        })
    }

    private fun addSwitchRow(parent: LinearLayout, title: String, subtitle: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = glassCardDrawable()
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(7f)
            }
        }
        row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply { text = title; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); typeface = Typeface.DEFAULT_BOLD })
            addView(TextView(context).apply { text = subtitle; setTextColor(Color.argb(195, 196, 210, 234)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f) })
        })
        row.addView(ModernSwitchView(this, checked).apply { onCheckedChange = onToggle })
        parent.addView(row)
    }

    private fun addSliderRow(parent: LinearLayout, label: String, valueText: String, progress: Int, max: Int, onChange: (Int, TextView) -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCardDrawable()
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(7f)
            }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tvLabel = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvVal = TextView(this).apply {
            text = valueText; setTextColor(Color.argb(230, 125, 200, 255)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); typeface = Typeface.DEFAULT_BOLD
        }
        top.addView(tvLabel); top.addView(tvVal)
        card.addView(top)

        val sb = SeekBar(this).apply {
            this.max = max
            this.progress = progress.coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(Color.rgb(10, 132, 255))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6f)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onChange(p, tvVal)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    PrefsStore.save(this@MainActivity, prefs, immediate = true)
                }
            })
        }
        card.addView(sb)
        parent.addView(card)
    }

    private fun <T> addChoiceChips(parent: LinearLayout, options: List<T>, labelOf: (T) -> String, isSelected: (T) -> Boolean, onSelect: (T) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }
        options.forEachIndexed { i, opt ->
            val sel = isSelected(opt)
            val chip = TextView(this).apply {
                text = labelOf(opt)
                gravity = Gravity.CENTER
                setTextColor(if (sel) Color.WHITE else Color.argb(210, 200, 214, 236))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = glassCardDrawable(Color.rgb(10, 132, 255), selected = sel)
                setPadding(dp(8f), dp(9f), dp(8f), dp(9f))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(6f)
                }
                setOnClickListener {
                    onSelect(opt)
                    renderMainApp()
                }
            }
            row.addView(chip)
        }
        parent.addView(row)
    }

    private fun buildTab0DesignAndGlass(parent: LinearLayout) {
        sectionTitle(parent, "Cam Materyali (Sıvı Cam vs Buzlu Cam)")
        addChoiceChips(parent, GlassMaterial.entries, { it.label }, { prefs.glassMaterial == it }) { mat ->
            updatePrefs(immediate = true) { copy(glassMaterial = mat) }
        }

        sectionTitle(parent, "Bar Düzeni & Kenar")
        addChoiceChips(parent, BarLayoutStyle.entries, { it.label }, { prefs.barLayoutStyle == it }) { st ->
            updatePrefs(immediate = true) { copy(barLayoutStyle = st) }
        }
        addChoiceChips(parent, OverlaySide.entries, { it.label }, { prefs.overlaySide == it }) { sd ->
            updatePrefs(immediate = true) { copy(overlaySide = sd) }
        }

        if (prefs.barLayoutStyle == BarLayoutStyle.BEZEL_NOTCH) {
            sectionTitle(parent, "Bezel Notch Ayarları")
            addSliderRow(parent, "Çentik Kalınlığı", "${prefs.bezelThicknessDp.roundToInt()} dp", (prefs.bezelThicknessDp - 14f).roundToInt(), 26) { p, tv ->
                val v = 14f + p; tv.text = "${v.roundToInt()} dp"; updatePrefs { copy(bezelThicknessDp = v) }
            }
            addSliderRow(parent, "Çentik Uzunluğu", "${prefs.bezelLengthDp.roundToInt()} dp", (prefs.bezelLengthDp - 120f).roundToInt(), 140) { p, tv ->
                val v = 120f + p; tv.text = "${v.roundToInt()} dp"; updatePrefs { copy(bezelLengthDp = v) }
            }
            addChoiceChips(parent, BezelExitStyle.entries, { it.label }, { prefs.bezelExitStyle == it }) { ex ->
                updatePrefs(immediate = true) { copy(bezelExitStyle = ex) }
            }
        } else {
            addSliderRow(parent, "Kapsül Genişliği", "${prefs.capsuleWidthDp.roundToInt()} dp", (prefs.capsuleWidthDp - 42f).roundToInt(), 36) { p, tv ->
                val v = 42f + p; tv.text = "${v.roundToInt()} dp"; updatePrefs { copy(capsuleWidthDp = v) }
            }
            addSliderRow(parent, "Kapsül Yüksekliği", "${prefs.capsuleHeightDp.roundToInt()} dp", (prefs.capsuleHeightDp - 128f).roundToInt(), 104) { p, tv ->
                val v = 128f + p; tv.text = "${v.roundToInt()} dp"; updatePrefs { copy(capsuleHeightDp = v) }
            }
        }

        addSliderRow(parent, "Dikey Konum", "${(prefs.verticalPositionRatio * 100f).roundToInt()}%", ((prefs.verticalPositionRatio - 0.16f) * 100f).roundToInt(), 62) { p, tv ->
            val v = (0.16f + p / 100f).coerceIn(0.16f, 0.78f); tv.text = "${(v * 100f).roundToInt()}%"; updatePrefs { copy(verticalPositionRatio = v) }
        }
        addSliderRow(parent, "Gövde Opaklığı", "${(prefs.barBodyAlpha * 100f).roundToInt()}%", ((prefs.barBodyAlpha - 0.16f) * 100f).roundToInt(), 84) { p, tv ->
            val v = (0.16f + p / 100f).coerceIn(0.16f, 1.0f); tv.text = "${(v * 100f).roundToInt()}%"; updatePrefs { copy(barBodyAlpha = v) }
        }
    }

    private fun buildTab1AnimAndPhysics(parent: LinearLayout) {
        sectionTitle(parent, "5 İmza Animasyon & Laboratuvar")
        SignatureAnimPreset.entries.chunked(2).forEach { chunk ->
            addChoiceChips(parent, chunk, { it.label }, { prefs.animPreset == it }) { pr ->
                updatePrefs(immediate = true) { copy(animPreset = pr) }
            }
        }

        if (prefs.animPreset == SignatureAnimPreset.CUSTOM_LAB) {
            sectionTitle(parent, "Animasyon Laboratuvarı (Giriş / Çıkış)")
            addSliderRow(parent, "Giriş 3B Eğim (Y)", "${prefs.enterLab.tiltDegY.roundToInt()}°", prefs.enterLab.tiltDegY.roundToInt(), 38) { p, tv ->
                val v = p.toFloat(); tv.text = "${v.roundToInt()}°"; updatePrefs { copy(enterLab = enterLab.copy(tiltDegY = v)) }
            }
            addSliderRow(parent, "Giriş Kayma Mesafesi", "${prefs.enterLab.slideDp.roundToInt()} dp", prefs.enterLab.slideDp.roundToInt(), 72) { p, tv ->
                val v = p.toFloat(); tv.text = "${v.roundToInt()} dp"; updatePrefs { copy(enterLab = enterLab.copy(slideDp = v)) }
            }
            addSliderRow(parent, "Çıkış Hızlanma / Keskinlik", String.format(Locale.US, "%.1fx", prefs.exitLab.fadeSharpness), ((prefs.exitLab.fadeSharpness - 0.5f) * 10f).roundToInt(), 19) { p, tv ->
                val v = 0.5f + p / 10f; tv.text = String.format(Locale.US, "%.1fx", v); updatePrefs { copy(exitLab = exitLab.copy(fadeSharpness = v)) }
            }
        }

        sectionTitle(parent, "Gerçek Hayat Fiziği")
        addSwitchRow(parent, "Hız Esnemesi", "Hızlı harekette kapsülü esnetir", prefs.velocityStretchEnabled) {
            updatePrefs(immediate = true) { copy(velocityStretchEnabled = it) }
        }
        addSwitchRow(parent, "Sınır Çarpması", "0% ve 100% sınırında tepki verir", prefs.wallCollisionEnabled) {
            updatePrefs(immediate = true) { copy(wallCollisionEnabled = it) }
        }
        addSwitchRow(parent, "Sıvı Çalkalanma", "Dolgu seviyesinde atalet dalgası oluşturur", prefs.liquidSloshEnabled) {
            updatePrefs(immediate = true) { copy(liquidSloshEnabled = it) }
        }
        addSliderRow(parent, "Animasyon Hız Çarpanı", String.format(Locale.US, "%.1fx", prefs.animationSpeedMultiplier), ((prefs.animationSpeedMultiplier - 0.5f) * 10f).roundToInt(), 14) { p, tv ->
            val v = 0.5f + p / 10f; tv.text = String.format(Locale.US, "%.1fx", v); updatePrefs { copy(animationSpeedMultiplier = v) }
        }
    }

    private fun buildTab2SpeedAndResponse(parent: LinearLayout) {
        sectionTitle(parent, "Canlı Basılı Tutma & Tekrar Hızı")
        addSliderRow(parent, "Basılı Tutma Gecikmesi", "${prefs.holdDelayMs} ms", prefs.holdDelayMs - 250, 400) { p, tv ->
            val v = 250 + p; tv.text = "$v ms"; updatePrefs { copy(holdDelayMs = v) }
        }
        addSliderRow(parent, "Tekrar Adım Hızı", "${prefs.repeatSpeedMs} ms", prefs.repeatSpeedMs - 70, 230) { p, tv ->
            val v = 70 + p; tv.text = "$v ms"; updatePrefs { copy(repeatSpeedMs = v) }
        }

        sectionTitle(parent, "Akıllı Fren (Sınır Yakınında Yumuşatma)")
        SmartBrakeLevel.entries.chunked(2).forEach { chunk ->
            addChoiceChips(parent, chunk, { it.label }, { prefs.smartBrake == it }) { br ->
                updatePrefs(immediate = true) { copy(smartBrake = br) }
            }
        }

        sectionTitle(parent, "Dokunuş & Ses Hafızası")
        addSwitchRow(parent, "Tek Dokunuşta Zil Modu Döngüsü", "Açıkken normal/titreşim/sessiz döner; kapalıysa menü açar", prefs.singleTapIconCycleMode) {
            updatePrefs(immediate = true) { copy(singleTapIconCycleMode = it) }
        }
        addSwitchRow(parent, "Dışarı Dokununca Kapat", "Bar dışına dokununca kapsülü gizler", prefs.outsideTouchDismissEnabled) {
            updatePrefs(immediate = true) { copy(outsideTouchDismissEnabled = it) }
        }
        addSwitchRow(parent, "Haptik Titreşim", "Her adımda hassas dokunsal geri bildirim", prefs.hapticTickEnabled) {
            updatePrefs(immediate = true) { copy(hapticTickEnabled = it) }
        }
        addSwitchRow(parent, "Kulaklık / Hoparlör Ses Hafızası", "Kulaklıkta güvenli ses, hoparlörde son seviyeyi hatırlar", prefs.btVolumeMemoryEnabled) {
            updatePrefs(immediate = true) { copy(btVolumeMemoryEnabled = it) }
        }
    }

    private fun buildTab3SystemAndDiag(parent: LinearLayout) {
        val snap = VolumeAccessibilityService.getStatusSnapshot(this)
        sectionTitle(parent, "Servis & Hızlı Test")
        addSwitchRow(parent, "Erişilebilirlik Servisi", if (snap.optBoolean("systemEnabled")) "Sistemde aktif" else "Sistem ayarlarından açılmalı", snap.optBoolean("systemEnabled")) {
            SystemShortcuts.openAccessibilitySettings(this)
        }

        addChoiceChips(parent, listOf("Kapsül", "İnce", "Yatay", "Menü"), { it }, { false }) { mode ->
            val code = when (mode) { "İnce" -> "slim"; "Yatay" -> "landscape"; "Menü" -> "menu"; else -> "capsule" }
            VolumeAccessibilityService.activeInstance?.showPreview(code)
                ?: Toast.makeText(this, "Önce Erişilebilirlik Servisini aç", Toast.LENGTH_SHORT).show()
        }

        sectionTitle(parent, "Tanı & Sıfırlama")
        val report = DiagnosticEngine.buildReport(this)
        parent.addView(TextView(this).apply {
            text = report
            setTextColor(Color.argb(215, 200, 218, 244))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            background = glassCardDrawable()
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("IosVolumeDiag", report))
                Toast.makeText(this@MainActivity, "Tanı raporu panoya kopyalandı", Toast.LENGTH_SHORT).show()
            }
        })

        addChoiceChips(parent, listOf("Karşılama Ekranı", "Varsayılana Dön"), { it }, { false }) { act ->
            if (act == "Karşılama Ekranı") {
                prefs = prefs.copy(onboardingCompleted = false)
                PrefsStore.save(this, prefs, immediate = true)
                renderOnboardingShowcase()
            } else {
                prefs = PrefsStore.resetAll(this)
                VolumeAccessibilityService.activeInstance?.reloadConfigAndApply()
                renderMainApp()
                Toast.makeText(this, "Ayarlar sıfırlandı", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
