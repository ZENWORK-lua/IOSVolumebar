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
import android.media.audiofx.Equalizer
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
import android.view.ViewGroup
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
import org.json.JSONArray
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
// 1. SESSİZ HATA İZOLASYONU VE İSTEĞE BAĞLI DESTEK RAPORU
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

    @Volatile
    private var installed = false
    @Volatile
    private var safeFallbackActive = false
    @Volatile
    private var autoRecoveryCount = 0
    @Volatile
    private var lastIssueSummary = "Sorun yok"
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
        if (meta.getInt(KEY_CRASH_STREAK, 0) != 0) {
            meta.edit().putInt(KEY_CRASH_STREAK, 0).apply()
        }
    }

    fun isSafeFallbackActive(): Boolean = safeFallbackActive

    fun clearSafeFallback(context: Context) {
        safeFallbackActive = false
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SAFE_FALLBACK, false)
            .putInt(KEY_CRASH_STREAK, 0)
            .apply()
        log(DiagLevel.INFO, "Boot", "Koruma modu kapatıldı")
    }

    fun getAutoRecoveryCount(): Int = autoRecoveryCount
    fun getLastIssueSummary(): String = lastIssueSummary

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
            if (level == DiagLevel.ERROR || level == DiagLevel.CRASH) {
                lastIssueSummary = "[$module] $message"
            }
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
        meta.edit()
            .putLong(KEY_LAST_CRASH_TIME, now)
            .putInt(KEY_CRASH_STREAK, streak)
            .putBoolean(KEY_SAFE_FALLBACK, streak >= 2)
            .commit()
        File(ctx.filesDir, CRASH_FILE_NAME).writeText(buildReport(ctx), Charsets.UTF_8)
    }

    fun buildReport(context: Context): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val sb = StringBuilder(2048)
        sb.append("=== iOS Volume Control Destek Raporu ===\n")
        sb.append("Cihaz: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})\n")
        sb.append("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("Mimari: os.arch=${System.getProperty("os.arch") ?: "?"} (saf Kotlin/View)\n")
        sb.append("Bellek: ${usedMb}MB / ${maxMb}MB\n")
        sb.append("Koruma Modu: $safeFallbackActive | Kurtarma: $autoRecoveryCount\n")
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
// 2. RENK, GECE MODU, ENUM'LAR, HAZIR PAKETLER VE PREFS v4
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
        return if (start < end) {
            hour in start until end
        } else {
            hour >= start || hour < end
        }
    }

    fun resolveDimFactor(cfg: PrefsConfig): Float =
        if (isNightActive(cfg)) cfg.nightDimFactor.coerceIn(0.35f, 0.90f) else 1f
}

enum class OverlaySide(val label: String) {
    LEFT("Sol Kenar"),
    RIGHT("Sağ Kenar")
}

// Giriş temaları SADECE ilk belirme hissini değiştirir; bekleme kuralı kilitlidir.
enum class EntryStyle(val label: String, val desc: String) {
    EDGE_BULGE("Kenardan Kabarma", "Siyah dalga itmesiyle belirir"),
    LIQUID_MERGE("Sıvı Damla Birleşmesi", "Siyah damla kopar, bar içinden akar"),
    SPRING_POP("Yaylı Açılma", "Hafif büyüme esnemesiyle oturur"),
    CENTER_EXPAND("Merkezden Büyüme", "Ortadan iki yana açılır"),
    SMOOTH_SLIDE("Sade Kayma", "Yumuşakça kenardan kayar")
}

enum class ExitStyle(val label: String, val desc: String) {
    PINCH_SLIDE_DARKEN("Uç Daralma", "Daralıp karararak kenara çekilir"),
    BLADE_RETRACT("İnce Çizgiye Çekilme", "Jilet gibi incelip kenara süzülür"),
    SLIM_MELT("İncele + Sön", "İnce şeride dönüşüp kaybolur"),
    CENTER_RETRACT("Merkeze Toplanma", "Küçülerek kenara saklanır"),
    FAST_FADE("Hızlı Kapanış", "Kısa ve net sönüm")
}

enum class SpringPreset(
    val label: String,
    val desc: String,
    val stiffness: Float,
    val damping: Float,
    val stretch: Float
) {
    TIGHT("Sıkı", "Net ve hızlı tepki", 520f, 38f, 0.55f),
    BALANCED("Dengeli", "iOS hissine en yakın", 370f, 27f, 0.90f),
    SOFT("Yumuşak", "Rahat ve akıcı", 265f, 23f, 0.95f),
    ELASTIC("Lastik", "Belirgin yaylanma", 400f, 19f, 1.25f)
}

// Hazır görünüm paketleri (İkon mod renklerine ve kilitli bekleme süresine ASLA dokunmaz!)
enum class VisualThemePreset(val label: String, val desc: String) {
    IOS_GLASS("iOS Cam", "Dengeli koyu cam ve beyaz dolgu"),
    DARK_MATTE("Koyu Mat", "Sade, az parlama, yüksek okunurluk"),
    CRYSTAL_LIGHT("Kristal Açık", "Açık gövde ve koyu dolgu"),
    PERFORMANCE("Pil Dostu", "Ağır katmanlar kapalı, en akıcı mod")
}

enum class RenderMode(val label: String, val desc: String) {
    HIGH_QUALITY_GLASS("Zengin Cam", "Yansıma, mikro doku ve kenar ışığı açık"),
    LIGHT_FAST("Hafif / Hızlı", "En düşük pil tüketimi, sade temiz görünüm")
}

enum class OverlayPhase {
    HIDDEN,
    ENTERING,
    CAPSULE_IDLE,
    SLIM_ACTIVE,
    EXPANDED_MENU,
    EXITING
}

data class PrefsConfig(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    // Konum ve ölçüler
    val overlaySide: OverlaySide = OverlaySide.RIGHT,
    val verticalPositionRatio: Float = 0.40f,
    val capsuleWidthDp: Float = 56f,
    val capsuleHeightDp: Float = 176f,
    val slimWidthDp: Float = 13f,
    val slimHeightDp: Float = 204f,
    val landscapeWidthDp: Float = 188f,
    val landscapeHeightDp: Float = 11f,
    val cornerRadiusRatio: Float = 0.50f,
    // Kilitli süre kuralı
    val capsuleIdleTimeoutMs: Long = 1900L,
    val slimIdleTimeoutMs: Long = 2600L,
    // Animasyon & Fizik (8214 alanları korundu)
    val entryStyle: EntryStyle = EntryStyle.EDGE_BULGE,
    val exitStyle: ExitStyle = ExitStyle.PINCH_SLIDE_DARKEN,
    val springPreset: SpringPreset = SpringPreset.BALANCED,
    val stretchEnabled: Boolean = true,
    val stretchIntensity: Float = 0.92f,
    val directionalStretchSensitivity: Float = 1.15f,
    val springStiffness: Float = 370f,
    val springDamping: Float = 27f,
    val animationSpeedMultiplier: Float = 1.0f,
    // Siyah çerçeve damla efekti (rengi tema ile ASLA değişmez)
    val dropsEnabled: Boolean = true,
    val dropExtensionDp: Float = 14f,
    val dropContourEnabled: Boolean = false,
    val dropPushForceDp: Float = 11f,
    val dropYOffsetRatio: Float = 0.42f,
    // 3B Eğim (varsayılan kapalı)
    val perspectiveEnabled: Boolean = false,
    val perspectiveAngleDeg: Float = 10f,
    val perspectiveIntensity: Float = 0.65f,
    // Akıllı dokunuş ve kapanış davranışları
    val magneticSnapEnabled: Boolean = true,
    val singleTapIconCycleMode: Boolean = true,
    val outsideTouchDismissEnabled: Boolean = true,
    // Renkler
    val barBodyColor: Int = Color.rgb(24, 28, 36),
    val barBodyAlpha: Float = 0.80f,
    val fillColor: Int = Color.rgb(255, 255, 255),
    val fillAlpha: Float = 0.94f,
    // Mevcut cam illüzyon katmanları (8214 korunan alanlar)
    val blurRadiusDp: Float = 16f,
    val blurEdgeHighlight: Float = 0.46f,
    val glassFrostedIntensity: Float = 0.36f,
    val glassGrainIntensity: Float = 0.05f,
    val glassSheenEnabled: Boolean = true,
    val autoContrastGuard: Boolean = true,
    val thresholdFeedbackEnabled: Boolean = true,
    val windowBlurEnabled: Boolean = false,
    // İsteğe bağlı Gece Modu kısma
    val nightModeEnabled: Boolean = false,
    val nightStartHour: Int = 23,
    val nightEndHour: Int = 7,
    val nightDimFactor: Float = 0.62f,
    // Tema-kilitli bağımsız mod ikon renkleri
    val iconNormalColor: Int = DEFAULT_ICON_NORMAL,
    val iconVibrateColor: Int = DEFAULT_ICON_VIBRATE,
    val iconSilentColor: Int = DEFAULT_ICON_SILENT,
    // Ses ve dokunsal tepki
    val hapticTickEnabled: Boolean = true,
    val smoothVisualTracking: Boolean = true,
    // Bluetooth / Kablolu kulaklık ses hafızası (varsayılan kapalı, kullanıcı açar)
    val btVolumeMemoryEnabled: Boolean = false,
    val headsetSafeVolumeRatio: Float = 0.45f,
    // Uygulama bazlı ses tuşu geçişi (Instagram Reels sessizden çıkma vb.)
    val appPassThroughEnabled: Boolean = true,
    val passThroughPackages: List<String> = DEFAULT_PASSTHROUGH_PACKAGES,
    // İsteğe bağlı EQ (Error: -3 önlemek için varsayılan kapalı!)
    val eqEnabled: Boolean = false,
    val eqBandLevels: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
    // Performans & Arayüz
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
        VisualThemePreset.IOS_GLASS -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            barBodyColor = Color.rgb(24, 28, 36),
            barBodyAlpha = 0.80f,
            fillColor = Color.rgb(255, 255, 255),
            fillAlpha = 0.94f,
            glassFrostedIntensity = 0.36f,
            glassGrainIntensity = 0.05f,
            blurEdgeHighlight = 0.46f,
            glassSheenEnabled = true,
            perspectiveEnabled = false,
            stretchEnabled = true,
            dropsEnabled = true
        )
        VisualThemePreset.DARK_MATTE -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            barBodyColor = Color.rgb(16, 18, 22),
            barBodyAlpha = 0.92f,
            fillColor = Color.rgb(235, 240, 248),
            fillAlpha = 0.96f,
            glassFrostedIntensity = 0.08f,
            glassGrainIntensity = 0.0f,
            blurEdgeHighlight = 0.28f,
            glassSheenEnabled = false,
            perspectiveEnabled = false
        )
        VisualThemePreset.CRYSTAL_LIGHT -> copy(
            renderMode = RenderMode.HIGH_QUALITY_GLASS,
            barBodyColor = Color.rgb(232, 238, 248),
            barBodyAlpha = 0.80f,
            fillColor = Color.rgb(20, 24, 34),
            fillAlpha = 0.92f,
            glassFrostedIntensity = 0.42f,
            glassGrainIntensity = 0.04f,
            blurEdgeHighlight = 0.62f,
            glassSheenEnabled = true,
            autoContrastGuard = true
        )
        VisualThemePreset.PERFORMANCE -> copy(
            renderMode = RenderMode.LIGHT_FAST,
            barBodyColor = Color.rgb(22, 26, 34),
            barBodyAlpha = 0.90f,
            fillColor = Color.rgb(255, 255, 255),
            fillAlpha = 0.95f,
            glassFrostedIntensity = 0f,
            glassGrainIntensity = 0f,
            glassSheenEnabled = false,
            perspectiveEnabled = false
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

    fun toJson(): JSONObject {
        val j = JSONObject()
        j.put("schemaVersion", CURRENT_SCHEMA_VERSION)
        j.put("overlaySide", overlaySide.name)
        j.put("verticalPositionRatio", verticalPositionRatio.toDouble())
        j.put("capsuleWidthDp", capsuleWidthDp.toDouble())
        j.put("capsuleHeightDp", capsuleHeightDp.toDouble())
        j.put("slimWidthDp", slimWidthDp.toDouble())
        j.put("slimHeightDp", slimHeightDp.toDouble())
        j.put("landscapeWidthDp", landscapeWidthDp.toDouble())
        j.put("landscapeHeightDp", landscapeHeightDp.toDouble())
        j.put("cornerRadiusRatio", cornerRadiusRatio.toDouble())
        j.put("capsuleIdleTimeoutMs", capsuleIdleTimeoutMs)
        j.put("slimIdleTimeoutMs", slimIdleTimeoutMs)
        j.put("entryStyle", entryStyle.name)
        j.put("exitStyle", exitStyle.name)
        j.put("springPreset", springPreset.name)
        j.put("stretchEnabled", stretchEnabled)
        j.put("stretchIntensity", stretchIntensity.toDouble())
        j.put("directionalStretchSensitivity", directionalStretchSensitivity.toDouble())
        j.put("springStiffness", springStiffness.toDouble())
        j.put("springDamping", springDamping.toDouble())
        j.put("animationSpeedMultiplier", animationSpeedMultiplier.toDouble())
        j.put("dropsEnabled", dropsEnabled)
        j.put("dropExtensionDp", dropExtensionDp.toDouble())
        j.put("dropContourEnabled", dropContourEnabled)
        j.put("dropPushForceDp", dropPushForceDp.toDouble())
        j.put("dropYOffsetRatio", dropYOffsetRatio.toDouble())
        j.put("perspectiveEnabled", perspectiveEnabled)
        j.put("perspectiveAngleDeg", perspectiveAngleDeg.toDouble())
        j.put("perspectiveIntensity", perspectiveIntensity.toDouble())
        j.put("magneticSnapEnabled", magneticSnapEnabled)
        j.put("singleTapIconCycleMode", singleTapIconCycleMode)
        j.put("outsideTouchDismissEnabled", outsideTouchDismissEnabled)
        j.put("barBodyColor", barBodyColor)
        j.put("barBodyAlpha", barBodyAlpha.toDouble())
        j.put("fillColor", fillColor)
        j.put("fillAlpha", fillAlpha.toDouble())
        j.put("blurRadiusDp", blurRadiusDp.toDouble())
        j.put("blurEdgeHighlight", blurEdgeHighlight.toDouble())
        j.put("glassFrostedIntensity", glassFrostedIntensity.toDouble())
        j.put("glassGrainIntensity", glassGrainIntensity.toDouble())
        j.put("glassSheenEnabled", glassSheenEnabled)
        j.put("autoContrastGuard", autoContrastGuard)
        j.put("thresholdFeedbackEnabled", thresholdFeedbackEnabled)
        j.put("windowBlurEnabled", windowBlurEnabled)
        j.put("nightModeEnabled", nightModeEnabled)
        j.put("nightStartHour", nightStartHour)
        j.put("nightEndHour", nightEndHour)
        j.put("nightDimFactor", nightDimFactor.toDouble())
        j.put("iconNormalColor", iconNormalColor)
        j.put("iconVibrateColor", iconVibrateColor)
        j.put("iconSilentColor", iconSilentColor)
        j.put("hapticTickEnabled", hapticTickEnabled)
        j.put("smoothVisualTracking", smoothVisualTracking)
        j.put("btVolumeMemoryEnabled", btVolumeMemoryEnabled)
        j.put("headsetSafeVolumeRatio", headsetSafeVolumeRatio.toDouble())
        j.put("appPassThroughEnabled", appPassThroughEnabled)
        val pkgArr = JSONArray()
        passThroughPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { pkgArr.put(it) }
        j.put("passThroughPackages", pkgArr)
        j.put("eqEnabled", eqEnabled)
        val arr = JSONArray()
        eqBandLevels.forEach { arr.put(it.coerceIn(-1f, 1f).toDouble()) }
        j.put("eqBandLevels", arr)
        j.put("renderMode", renderMode.name)
        j.put("uiBackdropBlurEnabled", uiBackdropBlurEnabled)
        return j
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 4
        val DEFAULT_ICON_NORMAL: Int = Color.rgb(10, 132, 255)   // Standart Mavi
        val DEFAULT_ICON_VIBRATE: Int = Color.rgb(255, 214, 10)  // Titreşim Sarı
        val DEFAULT_ICON_SILENT: Int = Color.rgb(255, 69, 58)    // Sessiz Kırmızı
        val DEFAULT_PASSTHROUGH_PACKAGES: List<String> = listOf(
            "com.instagram.android",
            "com.instagram.lite",
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.twitter.android"
        )

        private inline fun <reified T : Enum<T>> optEnum(j: JSONObject, key: String, fallback: T): T {
            val raw = j.optString(key, fallback.name)
            return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
        }

        private fun optFloatSafe(j: JSONObject, key: String, fallback: Float, minV: Float, maxV: Float): Float {
            val d = j.optDouble(key, fallback.toDouble())
            return (if (d.isFinite()) d.toFloat() else fallback).coerceIn(minV, maxV)
        }

        fun migrateJson(src: JSONObject): JSONObject {
            val out = JSONObject(src.toString())
            val version = out.optInt("schemaVersion", 1)
            if (version < 2) {
                if (!out.has("barBodyColor") && out.has("panelColor")) {
                    out.put("barBodyColor", out.optInt("panelColor", Color.rgb(24, 28, 36)))
                }
                if (!out.has("capsuleIdleTimeoutMs") && out.has("dismissDelayMs")) {
                    out.put("capsuleIdleTimeoutMs", out.optLong("dismissDelayMs", 1900L))
                }
                if (!out.has("slimIdleTimeoutMs") && out.has("slimDismissMs")) {
                    out.put("slimIdleTimeoutMs", out.optLong("slimDismissMs", 2600L))
                }
            }
            if (version < 3) {
                if (out.optString("springPreset") == "FLUID") {
                    out.put("springPreset", SpringPreset.BALANCED.name)
                }
                when (out.optString("entryStyle")) {
                    "LAYERED_CASCADE", "SMOOTH_FADE_SLIDE" -> out.put("entryStyle", EntryStyle.SMOOTH_SLIDE.name)
                }
                when (out.optString("exitStyle")) {
                    "PERSPECTIVE_TILT_OUT", "FAST_FADE_SHRINK" -> out.put("exitStyle", ExitStyle.FAST_FADE.name)
                }
                val oldY = out.optDouble("verticalPositionRatio", 0.40)
                if (oldY < 0.18 || oldY > 0.78) out.put("verticalPositionRatio", 0.40)
            }
            if (version < 4) {
                out.put("windowBlurEnabled", false)
                out.put("schemaVersion", CURRENT_SCHEMA_VERSION)
            }
            return out
        }

        fun fromJson(rawJson: JSONObject): PrefsConfig {
            val j = migrateJson(rawJson)
            val d = PrefsConfig()

            val eqList = mutableListOf<Float>()
            val eqArr = j.optJSONArray("eqBandLevels")
            if (eqArr != null && eqArr.length() > 0) {
                for (i in 0 until eqArr.length()) {
                    val v = eqArr.optDouble(i, 0.0)
                    eqList.add((if (v.isFinite()) v.toFloat() else 0f).coerceIn(-1f, 1f))
                }
            }
            if (eqList.isEmpty()) eqList.addAll(d.eqBandLevels)

            val pkgList = mutableListOf<String>()
            val pkgArr = j.optJSONArray("passThroughPackages")
            if (pkgArr != null) {
                for (i in 0 until pkgArr.length()) {
                    val pkg = pkgArr.optString(i, "").trim()
                    if (pkg.isNotEmpty() && !pkgList.contains(pkg)) pkgList.add(pkg)
                }
            } else {
                pkgList.addAll(DEFAULT_PASSTHROUGH_PACKAGES)
            }

            return PrefsConfig(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                overlaySide = optEnum(j, "overlaySide", d.overlaySide),
                verticalPositionRatio = optFloatSafe(j, "verticalPositionRatio", d.verticalPositionRatio, 0.18f, 0.76f),
                capsuleWidthDp = optFloatSafe(j, "capsuleWidthDp", d.capsuleWidthDp, 42f, 78f),
                capsuleHeightDp = optFloatSafe(j, "capsuleHeightDp", d.capsuleHeightDp, 128f, 232f),
                slimWidthDp = optFloatSafe(j, "slimWidthDp", d.slimWidthDp, 8f, 22f),
                slimHeightDp = optFloatSafe(j, "slimHeightDp", d.slimHeightDp, 144f, 260f),
                landscapeWidthDp = optFloatSafe(j, "landscapeWidthDp", d.landscapeWidthDp, 128f, 280f),
                landscapeHeightDp = optFloatSafe(j, "landscapeHeightDp", d.landscapeHeightDp, 8f, 18f),
                cornerRadiusRatio = optFloatSafe(j, "cornerRadiusRatio", d.cornerRadiusRatio, 0.18f, 0.50f),
                capsuleIdleTimeoutMs = j.optLong("capsuleIdleTimeoutMs", d.capsuleIdleTimeoutMs).coerceIn(700L, 6000L),
                slimIdleTimeoutMs = j.optLong("slimIdleTimeoutMs", d.slimIdleTimeoutMs).coerceIn(900L, 7000L),
                entryStyle = optEnum(j, "entryStyle", d.entryStyle),
                exitStyle = optEnum(j, "exitStyle", d.exitStyle),
                springPreset = optEnum(j, "springPreset", d.springPreset),
                stretchEnabled = j.optBoolean("stretchEnabled", d.stretchEnabled),
                stretchIntensity = optFloatSafe(j, "stretchIntensity", d.stretchIntensity, 0f, 1.5f),
                directionalStretchSensitivity = optFloatSafe(j, "directionalStretchSensitivity", d.directionalStretchSensitivity, 0.3f, 2.0f),
                springStiffness = optFloatSafe(j, "springStiffness", d.springStiffness, 140f, 760f),
                springDamping = optFloatSafe(j, "springDamping", d.springDamping, 10f, 52f),
                animationSpeedMultiplier = optFloatSafe(j, "animationSpeedMultiplier", d.animationSpeedMultiplier, 0.5f, 1.9f),
                dropsEnabled = j.optBoolean("dropsEnabled", d.dropsEnabled),
                dropExtensionDp = optFloatSafe(j, "dropExtensionDp", d.dropExtensionDp, 4f, 28f),
                dropContourEnabled = j.optBoolean("dropContourEnabled", d.dropContourEnabled),
                dropPushForceDp = optFloatSafe(j, "dropPushForceDp", d.dropPushForceDp, 0f, 22f),
                dropYOffsetRatio = optFloatSafe(j, "dropYOffsetRatio", d.dropYOffsetRatio, 0.20f, 0.80f),
                perspectiveEnabled = j.optBoolean("perspectiveEnabled", d.perspectiveEnabled),
                perspectiveAngleDeg = optFloatSafe(j, "perspectiveAngleDeg", d.perspectiveAngleDeg, 0f, 24f),
                perspectiveIntensity = optFloatSafe(j, "perspectiveIntensity", d.perspectiveIntensity, 0f, 1.4f),
                magneticSnapEnabled = j.optBoolean("magneticSnapEnabled", d.magneticSnapEnabled),
                singleTapIconCycleMode = j.optBoolean("singleTapIconCycleMode", d.singleTapIconCycleMode),
                outsideTouchDismissEnabled = j.optBoolean("outsideTouchDismissEnabled", d.outsideTouchDismissEnabled),
                barBodyColor = ColorHelper.opaque(j.optInt("barBodyColor", d.barBodyColor)),
                barBodyAlpha = optFloatSafe(j, "barBodyAlpha", d.barBodyAlpha, 0.16f, 1.0f),
                fillColor = ColorHelper.opaque(j.optInt("fillColor", d.fillColor)),
                fillAlpha = optFloatSafe(j, "fillAlpha", d.fillAlpha, 0.35f, 1.0f),
                blurRadiusDp = optFloatSafe(j, "blurRadiusDp", d.blurRadiusDp, 0f, 34f),
                blurEdgeHighlight = optFloatSafe(j, "blurEdgeHighlight", d.blurEdgeHighlight, 0f, 1.0f),
                glassFrostedIntensity = optFloatSafe(j, "glassFrostedIntensity", d.glassFrostedIntensity, 0f, 0.90f),
                glassGrainIntensity = optFloatSafe(j, "glassGrainIntensity", d.glassGrainIntensity, 0f, 0.35f),
                glassSheenEnabled = j.optBoolean("glassSheenEnabled", d.glassSheenEnabled),
                autoContrastGuard = j.optBoolean("autoContrastGuard", d.autoContrastGuard),
                thresholdFeedbackEnabled = j.optBoolean("thresholdFeedbackEnabled", d.thresholdFeedbackEnabled),
                windowBlurEnabled = j.optBoolean("windowBlurEnabled", d.windowBlurEnabled),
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
                appPassThroughEnabled = j.optBoolean("appPassThroughEnabled", d.appPassThroughEnabled),
                passThroughPackages = pkgList,
                eqEnabled = j.optBoolean("eqEnabled", d.eqEnabled),
                eqBandLevels = eqList,
                renderMode = optEnum(j, "renderMode", d.renderMode),
                uiBackdropBlurEnabled = j.optBoolean("uiBackdropBlurEnabled", d.uiBackdropBlurEnabled)
            )
        }
    }
}

object PrefsStore {
    private const val FILE_NAME = "ios_volume_prefs_v2.json"
    private const val TMP_FILE_NAME = "ios_volume_prefs_v2.json.tmp"
    private const val MIRROR_PREFS = "ios_volume_prefs_mirror"
    private const val KEY_JSON = "json_blob"
    private const val KEY_LAST_SPEAKER_RATIO = "last_speaker_ratio"
    private const val KEY_LAST_HEADSET_RATIO = "last_headset_ratio"
    const val ACTION_PREFS_UPDATED = "com.iosvolume.control.ACTION_PREFS_UPDATED"

    private val writeHandler = Handler(Looper.getMainLooper())
    private var pendingRunnable: Runnable? = null

    @Volatile
    private var cachedConfig: PrefsConfig? = null

    fun load(context: Context): PrefsConfig {
        cachedConfig?.let { return it }
        val ctx = context.applicationContext
        val cfg = DiagnosticEngine.safeRun("Prefs", PrefsConfig()) {
            val file = File(ctx.filesDir, FILE_NAME)
            val rawText = when {
                file.exists() && file.length() > 2L -> file.readText(Charsets.UTF_8)
                else -> ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null)
            }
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
                ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_JSON, serialized)
                    .apply()
                ctx.sendBroadcast(Intent(ACTION_PREFS_UPDATED).setPackage(ctx.packageName))
            }
        }
        pendingRunnable?.let { writeHandler.removeCallbacks(it) }
        if (immediate) {
            pendingRunnable = null
            writeBlock()
        } else {
            val r = Runnable {
                pendingRunnable = null
                writeBlock()
            }
            pendingRunnable = r
            writeHandler.postDelayed(r, 120L)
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

    fun loadLastHeadsetRatio(context: Context, fallback: Float): Float =
        context.applicationContext.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
            .getFloat(KEY_LAST_HEADSET_RATIO, fallback).coerceIn(0f, 1f)

    fun exportJson(config: PrefsConfig): String = config.toJson().toString(2)

    fun importJson(context: Context, raw: String): Result<PrefsConfig> = runCatching {
        val parsed = PrefsConfig.fromJson(JSONObject(raw.trim()))
        save(context, parsed, immediate = true)
        parsed
    }

    fun resetAll(context: Context): PrefsConfig {
        val fresh = PrefsConfig()
        save(context, fresh, immediate = true)
        return fresh
    }
}

// ============================================================================
// 3. YAY MOTORU, HASSAS SES MATEMATİĞİ, SESSİZ EQ, KULAKLIK & KISAYOLLAR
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
        if (deltaVelocity.isFinite()) {
            velocity = (velocity + deltaVelocity).coerceIn(-68f, 68f)
        }
    }

    fun step(dtSec: Float, target: Float, speedScale: Float = 1f): Boolean {
        val safeTarget = if (target.isFinite()) target else value
        if (!value.isFinite() || !velocity.isFinite()) {
            snapTo(safeTarget)
            return true
        }
        val clampedDt = dtSec.coerceIn(0f, 0.05f) * speedScale.coerceIn(0.4f, 2.2f)
        if (clampedDt <= 0f) return isSettled(safeTarget)

        var remaining = clampedDt
        val maxSubStep = 0.008f
        while (remaining > 0f) {
            val h = min(remaining, maxSubStep)
            val force = -stiffness * (value - safeTarget)
            val dampForce = -damping * velocity
            velocity += (force + dampForce) * h
            value += velocity * h
            remaining -= h
        }
        if (!value.isFinite() || !velocity.isFinite()) {
            snapTo(safeTarget)
            return true
        }
        if (isSettled(safeTarget)) {
            value = safeTarget
            velocity = 0f
            return true
        }
        return false
    }

    fun isSettled(target: Float, epsPos: Float = 0.0012f, epsVel: Float = 0.012f): Boolean =
        abs(value - target) <= epsPos && abs(velocity) <= epsVel
}

data class VolumeApplyResult(
    val step: Int,
    val maxStep: Int,
    val appliedRatio: Float,
    val changed: Boolean
)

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
                    vibrator.vibrate(
                        VibrationEffect.createPredefined(
                            if (strong) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK
                        )
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(if (strong) 16L else 7L)
                }
            } else {
                view?.performHapticFeedback(
                    if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK
                )
            }
        }
    }
}

// Android 17 / One UI 9 global mix Error: -3 kısıtını çökmeden yönetir (parametresiz constructor!)
class RealEqualizerController {
    private var equalizer: Equalizer? = null
    private var unsupportedOnDevice = false
    private var statusText: String = "İsteğe bağlı (kapalı)"
    private var minDb: Short = -1500
    private var maxDb: Short = 1500
    private var bandCount: Int = 5
    private var labels: List<String> = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")

    fun attachAndApply(cfg: PrefsConfig, forceAttempt: Boolean = false): Boolean {
        if (!cfg.eqEnabled && !forceAttempt) {
            statusText = if (unsupportedOnDevice) "Bu cihazda Samsung EQ önerilir" else "Kapalı"
            return false
        }
        if (unsupportedOnDevice && !forceAttempt) return false

        return DiagnosticEngine.safeRun("Equalizer", false, countRecovery = false) {
            if (equalizer == null) {
                equalizer = Equalizer(0, 0)
            }
            val eq = equalizer ?: return@safeRun false
            val range = eq.bandLevelRange
            if (range != null && range.size >= 2) {
                minDb = range[0]
                maxDb = range[1]
            }
            bandCount = eq.numberOfBands.toInt().coerceIn(1, 8)
            val found = mutableListOf<String>()
            for (i in 0 until bandCount) {
                val hz = eq.getCenterFreq(i.toShort()) / 1000
                found.add(if (hz >= 1000) String.format(Locale.US, "%.1f kHz", hz / 1000f) else "$hz Hz")
            }
            labels = found
            eq.enabled = cfg.eqEnabled
            for (i in 0 until bandCount) {
                eq.setBandLevel(i.toShort(), normToLevel(cfg.eqBandLevels.getOrElse(i) { 0f }))
            }
            unsupportedOnDevice = false
            statusText = if (cfg.eqEnabled) "Aktif ($bandCount bant)" else "Hazır"
            true
        }.also { ok ->
            if (!ok) {
                unsupportedOnDevice = true
                equalizer = null
                statusText = "Genel EQ kısıtlı — Samsung EQ kullan"
            }
        }
    }

    private fun normToLevel(norm: Float): Short {
        val mid = (minDb + maxDb) / 2f
        val half = (maxDb - minDb) / 2f
        return (mid + norm.coerceIn(-1f, 1f) * half).roundToInt()
            .coerceIn(minDb.toInt(), maxDb.toInt())
            .toShort()
    }

    fun setEnabled(enabled: Boolean, cfg: PrefsConfig): Boolean {
        if (!enabled) {
            DiagnosticEngine.safeRunUnit("Equalizer", countRecovery = false) { equalizer?.enabled = false }
            statusText = "Kapalı"
            return true
        }
        return attachAndApply(cfg.copy(eqEnabled = true), forceAttempt = true)
    }

    fun setBandNormalized(index: Int, norm: Float): Boolean {
        val eq = equalizer ?: return false
        return DiagnosticEngine.safeRun("Equalizer", false, countRecovery = false) {
            if (index !in 0 until bandCount) return@safeRun false
            eq.setBandLevel(index.toShort(), normToLevel(norm))
            true
        }
    }

    fun isSupported(): Boolean = !unsupportedOnDevice
    fun getBandLabels(): List<String> = labels
    fun getBandCount(): Int = bandCount
    fun getStatusText(): String = statusText

    fun release() {
        DiagnosticEngine.safeRunUnit("Equalizer", countRecovery = false) { equalizer?.release() }
        equalizer = null
    }
}

data class BtRouteResult(val success: Boolean, val message: String)

class BluetoothOutputController(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun isBluetoothType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && type == AudioDeviceInfo.TYPE_BLE_BROADCAST)

    fun isWiredHeadsetType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && type == AudioDeviceInfo.TYPE_USB_HEADSET)

    fun isAnyHeadsetConnected(): Boolean =
        DiagnosticEngine.safeRun("Bluetooth", false, countRecovery = false) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                isBluetoothType(it.type) || isWiredHeadsetType(it.type)
            }
        }

    fun getConnectedBtDevices(): List<AudioDeviceInfo> =
        DiagnosticEngine.safeRun("Bluetooth", emptyList(), countRecovery = false) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isBluetoothType(it.type) }
        }

    fun getPrimaryBtLabel(): String? =
        getConnectedBtDevices().firstOrNull()?.productName?.toString()?.takeIf { it.isNotBlank() }

    fun isBtConnected(): Boolean = getConnectedBtDevices().isNotEmpty()

    fun switchOutput(toBluetooth: Boolean): BtRouteResult =
        DiagnosticEngine.safeRun("Bluetooth", BtRouteResult(false, "Sistem çıkışı değiştirmedi"), countRecovery = false) {
            if (toBluetooth && !isBtConnected()) return@safeRun BtRouteResult(false, "Bağlı Bluetooth cihaz yok")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = if (toBluetooth) {
                    audioManager.availableCommunicationDevices.firstOrNull { isBluetoothType(it.type) }
                } else {
                    audioManager.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                }
                if (target != null && audioManager.setCommunicationDevice(target)) {
                    val label = if (toBluetooth) (getPrimaryBtLabel() ?: "Bluetooth") else "Hoparlör"
                    return@safeRun BtRouteResult(true, "Aktif çıkış: $label")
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
            component = ComponentName(
                "com.sec.android.app.soundalive",
                "com.sec.android.app.soundalive.activity.SoundCraftActivity"
            )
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
// 4. SIFIR-TAHSİSATLI CAM, SİMSİYAH DAMLA (YAN + ÜST) VE İKON ÇİZİM MOTORU
// ============================================================================

class IconAndGlassRenderer(context: Context) {
    private val density = context.resources.displayMetrics.density

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val frostTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val meniscusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thresholdGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        pathEffect = CornerPathEffect(3.0f * density)
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val clipPath = Path()
    private val wavePath = Path()
    private val iconPath = Path()
    private val waveArcRect = RectF()
    private val shaderMatrix = Matrix()

    private var grainBitmap: Bitmap? = null
    private var grainShader: BitmapShader? = null

    private var lastBodyW = -1f
    private var lastBodyH = -1f
    private var lastBodyColor = 0
    private var lastBodyAlpha = -1f
    private var bodyGradient: LinearGradient? = null

    private var lastSheenW = -1f
    private var lastSheenH = -1f
    private var sheenGradient: LinearGradient? = null

    private var lastRimH = -1f
    private var lastRimAlpha = -1f
    private var rimGradient: LinearGradient? = null

    private var lastGlowTop = -1f
    private var lastGlowW = -1f
    private var glowGradient: RadialGradient? = null

    init {
        ensureGrainTexture()
    }

    private fun ensureGrainTexture() {
        if (grainBitmap != null && grainShader != null) return
        DiagnosticEngine.safeRunUnit("GlassRender", countRecovery = false) {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            val rnd = Random(1580L)
            for (i in pixels.indices) {
                val lum = if (rnd.nextBoolean()) 255 else 0
                val a = 10 + rnd.nextInt(32)
                pixels[i] = Color.argb(a, lum, lum, lum)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            grainBitmap = bmp
            grainShader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            grainPaint.shader = grainShader
        }
    }

    private fun updateBodyGradient(rect: RectF, baseColor: Int, alpha: Float) {
        if (bodyGradient == null || abs(rect.width() - lastBodyW) > 0.5f ||
            abs(rect.height() - lastBodyH) > 0.5f || baseColor != lastBodyColor ||
            abs(alpha - lastBodyAlpha) > 0.01f
        ) {
            lastBodyW = rect.width()
            lastBodyH = rect.height()
            lastBodyColor = baseColor
            lastBodyAlpha = alpha
            val topTint = ColorHelper.blend(baseColor, Color.WHITE, 0.10f)
            val botTint = ColorHelper.blend(baseColor, Color.BLACK, 0.16f)
            bodyGradient = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(
                    ColorHelper.withAlpha(topTint, (alpha * 1.04f).coerceIn(0f, 1f)),
                    ColorHelper.withAlpha(baseColor, alpha),
                    ColorHelper.withAlpha(botTint, (alpha * 1.05f).coerceIn(0f, 1f))
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            bodyPaint.shader = bodyGradient
        }
    }

    private fun updateSheen(rect: RectF) {
        if (sheenGradient == null || abs(rect.width() - lastSheenW) > 0.5f || abs(rect.height() - lastSheenH) > 0.5f) {
            lastSheenW = rect.width()
            lastSheenH = rect.height()
            sheenGradient = LinearGradient(
                0f, 0f, rect.width(), rect.height() * 0.42f,
                intArrayOf(
                    Color.argb(0, 255, 255, 255),
                    Color.argb(46, 255, 255, 255),
                    Color.argb(8, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.36f, 0.62f, 1f),
                Shader.TileMode.CLAMP
            )
            sheenPaint.shader = sheenGradient
        }
    }

    private fun updateRim(rect: RectF, edgeHighlight: Float) {
        if (rimGradient == null || abs(rect.height() - lastRimH) > 0.5f || abs(edgeHighlight - lastRimAlpha) > 0.01f) {
            lastRimH = rect.height()
            lastRimAlpha = edgeHighlight
            val hi = (edgeHighlight * 165f).roundToInt().coerceIn(0, 255)
            val lo = (edgeHighlight * 44f).roundToInt().coerceIn(0, 255)
            rimGradient = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(
                    Color.argb(hi, 255, 255, 255),
                    Color.argb(lo, 224, 234, 255),
                    Color.argb((hi * 0.58f).roundToInt(), 255, 255, 255)
                ),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            rimPaint.shader = rimGradient
        }
    }

    // KURAL: Damla rengi temadan bağımsızdır ve HER ZAMAN SİMSİYAH (#000000) çizilir!
    fun drawBlackEdgeDroplet(
        canvas: Canvas,
        viewWidth: Float,
        viewHeight: Float,
        side: OverlaySide,
        centerY: Float,
        bulgeAmountPx: Float,
        spanHalfPx: Float,
        alpha: Float,
        contourEnabled: Boolean
    ) {
        if (bulgeAmountPx <= 0.6f || alpha <= 0.01f) return
        val edgeX = if (side == OverlaySide.RIGHT) viewWidth else 0f
        val dir = if (side == OverlaySide.RIGHT) -1f else 1f
        val topY = (centerY - spanHalfPx).coerceAtLeast(0f)
        val botY = (centerY + spanHalfPx).coerceAtMost(viewHeight)
        val midY = (topY + botY) * 0.5f
        val tipX = edgeX + dir * bulgeAmountPx

        wavePath.reset()
        wavePath.moveTo(edgeX, topY)
        wavePath.cubicTo(edgeX, topY + spanHalfPx * 0.44f, tipX, midY - spanHalfPx * 0.34f, tipX, midY)
        wavePath.cubicTo(tipX, midY + spanHalfPx * 0.34f, edgeX, botY - spanHalfPx * 0.44f, edgeX, botY)
        wavePath.close()

        dropPaint.color = Color.argb((alpha * 246f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawPath(wavePath, dropPaint)

        if (contourEnabled) {
            contourPaint.strokeWidth = 1.15f * density
            contourPaint.color = Color.argb((alpha * 115f).roundToInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawPath(wavePath, contourPaint)
        }
    }

    // LIQUID_MERGE girişinde kenardan kopup kapsülle birleşen serbest siyah damla çekirdeği
    fun drawBlackMergeBlob(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radiusX: Float,
        radiusY: Float,
        alpha: Float
    ) {
        if (radiusX <= 0.6f || radiusY <= 0.6f || alpha <= 0.02f) return
        waveArcRect.set(cx - radiusX, cy - radiusY, cx + radiusX, cy + radiusY)
        dropPaint.color = Color.argb((alpha * 244f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawOval(waveArcRect, dropPaint)
    }

    // Yatay modda ekranın üst orta kenarından aşağı kabaran siyah damla (#000000)
    fun drawTopBlackEdgeDroplet(
        canvas: Canvas,
        viewWidth: Float,
        centerX: Float,
        bulgeAmountPx: Float,
        spanHalfPx: Float,
        alpha: Float,
        contourEnabled: Boolean
    ) {
        if (bulgeAmountPx <= 0.6f || alpha <= 0.01f) return
        val leftX = (centerX - spanHalfPx).coerceAtLeast(0f)
        val rightX = (centerX + spanHalfPx).coerceAtMost(viewWidth)
        val midX = (leftX + rightX) * 0.5f

        wavePath.reset()
        wavePath.moveTo(leftX, 0f)
        wavePath.cubicTo(leftX + spanHalfPx * 0.44f, 0f, midX - spanHalfPx * 0.34f, bulgeAmountPx, midX, bulgeAmountPx)
        wavePath.cubicTo(midX + spanHalfPx * 0.34f, bulgeAmountPx, rightX - spanHalfPx * 0.44f, 0f, rightX, 0f)
        wavePath.close()

        dropPaint.color = Color.argb((alpha * 246f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawPath(wavePath, dropPaint)

        if (contourEnabled) {
            contourPaint.strokeWidth = 1.1f * density
            contourPaint.color = Color.argb((alpha * 110f).roundToInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawPath(wavePath, contourPaint)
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
        dimFactor: Float = 1f
    ) {
        if (rect.width() <= 1f || rect.height() <= 1f || overallAlpha <= 0.01f) return
        val a = overallAlpha.coerceIn(0f, 1f)
        val dim = dimFactor.coerceIn(0.35f, 1f)
        val ratio = volumeRatio.coerceIn(0f, 1f)
        val zeroMuteDim = if (cfg.thresholdFeedbackEnabled && ratio <= 0.002f) 0.84f else 1f
        val effBodyAlpha = (cfg.barBodyAlpha * a * zeroMuteDim).coerceIn(0f, 1f)

        clipPath.reset()
        clipPath.addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)

        // 1. Ana cam gövdesi
        if (highQuality) {
            val bodyBase = if (dim < 0.99f) ColorHelper.blend(Color.BLACK, cfg.barBodyColor, dim) else cfg.barBodyColor
            updateBodyGradient(rect, bodyBase, effBodyAlpha)
            bodyPaint.shader = bodyGradient
            canvas.drawRect(rect, bodyPaint)
            if (cfg.glassFrostedIntensity > 0.02f) {
                frostTintPaint.color = ColorHelper.withAlpha(
                    ColorHelper.blend(bodyBase, Color.rgb(218, 228, 245), 0.45f),
                    (cfg.glassFrostedIntensity * 0.22f * a * dim).coerceIn(0f, 0.28f)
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

        // 2. Sürekli Float ses dolgusu (dikey: alttan üste, yatay: soldan sağa)
        if (drawFill && ratio > 0.001f) {
            val rawFill = if (cfg.autoContrastGuard) {
                ColorHelper.ensureContrastFill(cfg.barBodyColor, cfg.barBodyAlpha, cfg.fillColor)
            } else cfg.fillColor
            val fillCol = if (dim < 0.99f) ColorHelper.blend(Color.BLACK, rawFill, dim) else rawFill
            fillPaint.color = ColorHelper.withAlpha(fillCol, (cfg.fillAlpha * a).coerceIn(0f, 1f))
            if (horizontal) {
                val fillRight = rect.left + rect.width() * ratio
                canvas.drawRect(rect.left, rect.top, fillRight, rect.bottom, fillPaint)
            } else {
                val fillTop = rect.bottom - rect.height() * ratio
                canvas.drawRect(rect.left, fillTop, rect.right, rect.bottom, fillPaint)
                if (highQuality && ratio < 0.99f && rect.width() > 20f * density) {
                    meniscusPaint.color = Color.argb((a * 72f * dim).roundToInt(), 255, 255, 255)
                    canvas.drawRect(rect.left, fillTop, rect.right, fillTop + 1.5f * density, meniscusPaint)
                }
            }
        }

        // 3. Maksimum %100 parlama tepkisi
        if (highQuality && drawFill && !horizontal && cfg.thresholdFeedbackEnabled && ratio >= 0.992f) {
            if (glowGradient == null || abs(rect.top - lastGlowTop) > 1f || abs(rect.width() - lastGlowW) > 1f) {
                lastGlowTop = rect.top
                lastGlowW = rect.width()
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

        // 4. Yumuşak cam yansıması (sheen)
        if (highQuality && cfg.glassSheenEnabled && !horizontal) {
            updateSheen(rect)
            shaderMatrix.reset()
            shaderMatrix.setTranslate(rect.left, rect.top + (sheenShift01 - 0.5f) * rect.height() * 0.45f)
            sheenGradient?.setLocalMatrix(shaderMatrix)
            sheenPaint.alpha = (a * 210f * dim).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect, sheenPaint)
        }

        canvas.restoreToCount(save)

        // 5. İnce kenar parlaması
        val rimStr = (if (highQuality) cfg.blurEdgeHighlight else cfg.blurEdgeHighlight * 0.5f) * dim
        if (rimStr > 0.02f) {
            updateRim(rect, rimStr)
            rimPaint.strokeWidth = 1.05f * density
            rimPaint.alpha = (a * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, rimPaint)
        }
    }

    fun drawSoftSpeakerIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        sizePx: Float,
        volumeRatio: Float,
        ringerMode: Int,
        iconColor: Int,
        alpha: Float
    ) {
        if (sizePx < 6f || alpha <= 0.02f) return
        val a = alpha.coerceIn(0f, 1f)
        val r = sizePx * 0.5f
        val isSilent = ringerMode == AudioManager.RINGER_MODE_SILENT || volumeRatio <= 0.002f
        val isVibrate = ringerMode == AudioManager.RINGER_MODE_VIBRATE && !isSilent
        val col = ColorHelper.withAlpha(iconColor, a)

        iconFillPaint.color = col
        iconStrokePaint.color = col
        iconStrokePaint.strokeWidth = max(1.45f * density, sizePx * 0.09f)

        val bodyLeft = cx - r * 0.72f
        val bodyRight = cx - r * 0.30f
        val coneRight = cx + r * 0.16f
        iconPath.reset()
        iconPath.moveTo(bodyLeft, cy - r * 0.28f)
        iconPath.lineTo(bodyRight, cy - r * 0.28f)
        iconPath.lineTo(coneRight, cy - r * 0.60f)
        iconPath.lineTo(coneRight, cy + r * 0.60f)
        iconPath.lineTo(bodyRight, cy + r * 0.28f)
        iconPath.lineTo(bodyLeft, cy + r * 0.28f)
        iconPath.close()
        canvas.drawPath(iconPath, iconFillPaint)

        if (isSilent) {
            val sx = cx + r * 0.36f
            val sy = cy - r * 0.26f
            val ex = cx + r * 0.78f
            val ey = cy + r * 0.26f
            canvas.drawLine(sx, sy, ex, ey, iconStrokePaint)
            canvas.drawLine(ex, sy, sx, ey, iconStrokePaint)
        } else {
            val waveCount = when {
                volumeRatio < 0.33f -> 1
                volumeRatio < 0.68f -> 2
                else -> 3
            }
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
        grainShader = null
        grainPaint.shader = null
        grainBitmap?.recycle()
        grainBitmap = null
        bodyGradient = null
        sheenGradient = null
        rimGradient = null
        glowGradient = null
    }
}

// ============================================================================
// 5. YÜKSEK KONTRASTLI MODERN UI BİLEŞENLERİ
// ============================================================================

class ModernSwitchView(
    context: Context,
    initialChecked: Boolean = false
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var animator: ValueAnimator? = null
    private var progress = if (initialChecked) 1f else 0f

    var isChecked: Boolean = initialChecked
        private set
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
        if (!animate) {
            progress = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 190L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((50f * density).roundToInt(), (29f * density).roundToInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val alphaFactor = if (isEnabled) 1f else 0.42f
        val pad = 1.5f * density
        rect.set(pad, pad, width - pad, height - pad)
        val rad = rect.height() * 0.5f

        val offTrack = Color.rgb(58, 67, 84)
        val onTrack = Color.rgb(10, 132, 255)
        trackPaint.color = ColorHelper.withAlpha(ColorHelper.blend(offTrack, onTrack, progress), alphaFactor)
        canvas.drawRoundRect(rect, rad, rad, trackPaint)

        borderPaint.strokeWidth = 1f * density
        borderPaint.color = Color.argb((alphaFactor * (65 - 25 * progress)).roundToInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(rect, rad, rad, borderPaint)

        val thumbRad = rad - 2.6f * density
        val minCx = rect.left + 2.6f * density + thumbRad
        val maxCx = rect.right - 2.6f * density - thumbRad
        val cx = minCx + (maxCx - minCx) * progress
        val cy = rect.centerY()

        thumbPaint.color = ColorHelper.withAlpha(Color.WHITE, alphaFactor)
        canvas.drawCircle(cx, cy, thumbRad, thumbPaint)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}

class VerticalVolumePillView(
    context: Context,
    private val accentColor: Int,
    private val labelText: String,
    initialRatio: Float,
    private val onRatioChanged: (Float) -> Unit
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(238, 240, 244, 255)
        textAlign = Paint.Align.CENTER
        textSize = 10.5f * density
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 206, 218, 242)
        textAlign = Paint.Align.CENTER
        textSize = 9.5f * density
    }
    private val trackRect = RectF()
    private val clipPath = Path()
    private var ratio = initialRatio.coerceIn(0f, 1f)

    fun setRatio(newRatio: Float) {
        ratio = newRatio.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = View.resolveSize((58f * density).roundToInt(), widthMeasureSpec)
        val h = View.resolveSize((150f * density).roundToInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val labelZone = 32f * density
        val trackW = min(width * 0.72f, 44f * density)
        val left = (width - trackW) * 0.5f
        val top = 4f * density
        val bottom = height - labelZone
        trackRect.set(left, top, left + trackW, bottom)
        val rad = trackW * 0.36f

        bgPaint.color = Color.argb(72, 255, 255, 255)
        canvas.drawRoundRect(trackRect, rad, rad, bgPaint)

        clipPath.reset()
        clipPath.addRoundRect(trackRect, rad, rad, Path.Direction.CW)
        val save = canvas.save()
        canvas.clipPath(clipPath)
        val fillTop = trackRect.bottom - trackRect.height() * ratio
        fillPaint.color = ColorHelper.withAlpha(accentColor, 0.96f)
        canvas.drawRect(trackRect.left, fillTop, trackRect.right, trackRect.bottom, fillPaint)
        canvas.restoreToCount(save)

        canvas.drawText("${(ratio * 100f).roundToInt()}%", width * 0.5f, bottom + 13f * density, pctPaint)
        canvas.drawText(labelText, width * 0.5f, bottom + 26f * density, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val labelZone = 32f * density
        val top = 4f * density
        val bottom = height - labelZone
        val trackH = max(bottom - top, 24f)
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                ratio = (1f - ((event.y - top) / trackH)).coerceIn(0f, 1f)
                invalidate()
                onRatioChanged(ratio)
                true
            }
            else -> super.onTouchEvent(event)
        }
    }
}

class ColorWheelPickerView(
    context: Context,
    initialColor: Int,
    private val onColorChanged: (Int) -> Unit
) : View(context) {
    private val hsv = FloatArray(3)
    private var wheelRadius = 90f
    private var cx = 100f
    private var cy = 100f
    private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val satPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * context.resources.displayMetrics.density
        color = Color.WHITE
    }
    private val thumbFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        Color.colorToHSV(ColorHelper.opaque(initialColor), hsv)
    }

    fun setValueBrightness(value01: Float) {
        hsv[2] = value01.coerceIn(0f, 1f)
        invalidate()
        onColorChanged(Color.HSVToColor(hsv))
    }

    fun setColorDirect(color: Int) {
        Color.colorToHSV(ColorHelper.opaque(color), hsv)
        invalidate()
    }

    fun getCurrentBrightness(): Float = hsv[2]

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w * 0.5f
        cy = h * 0.5f
        wheelRadius = (min(w, h) * 0.44f).coerceAtLeast(30f)
        huePaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(Color.RED, Color.MAGENTA, Color.BLUE, Color.CYAN, Color.GREEN, Color.YELLOW, Color.RED),
            null
        )
        satPaint.shader = RadialGradient(cx, cy, wheelRadius, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawCircle(cx, cy, wheelRadius, huePaint)
        canvas.drawCircle(cx, cy, wheelRadius, satPaint)
        val darkAlpha = ((1f - hsv[2]) * 210f).roundToInt().coerceIn(0, 210)
        if (darkAlpha > 0) {
            thumbFill.color = Color.argb(darkAlpha, 0, 0, 0)
            canvas.drawCircle(cx, cy, wheelRadius, thumbFill)
        }
        val angleRad = Math.toRadians(hsv[0].toDouble())
        val dist = hsv[1] * wheelRadius
        val tx = (cx + cos(angleRad) * dist).toFloat()
        val ty = (cy + sin(angleRad) * dist).toFloat()
        val rad = 11f * resources.displayMetrics.density
        thumbFill.color = Color.HSVToColor(hsv)
        canvas.drawCircle(tx, ty, rad, thumbFill)
        canvas.drawCircle(tx, ty, rad, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            parent?.requestDisallowInterceptTouchEvent(true)
            val dx = event.x - cx
            val dy = event.y - cy
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            hsv[0] = ((angleDeg % 360f) + 360f) % 360f
            hsv[1] = (dist / max(wheelRadius, 1f)).coerceIn(0f, 1f)
            invalidate()
            onColorChanged(Color.HSVToColor(hsv))
            return true
        }
        return super.onTouchEvent(event)
    }
}

// === PARÇA 1/2 SONU — PARÇA 2/2 BU SATIRIN HEMEN ALTINDAN DEVAM EDER ===
// ============================================================================
// 6. KALICI, SIKI HİTBOKSLU, SİMSİYAH DAMLALI, YATAY ŞERİTLİ & MORPH OVERLAY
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
    private val pinchTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var cfg: PrefsConfig = PrefsStore.load(context)
    var phase: OverlayPhase = OverlayPhase.HIDDEN
        private set

    private var forceLandscapePreview = false

    // 120 Hz alt adımlı yay kanalları
    private val showSpring = SpringChannel(0f, 370f, 27f)
    private val slimSpring = SpringChannel(0f, 390f, 28f)
    private val morphSpring = SpringChannel(0f, 340f, 26f)
    private val volVisualSpring = SpringChannel(0.5f, 460f, 34f)
    private val bulgeSpring = SpringChannel(0f, 430f, 24f)
    private val pushSpring = SpringChannel(0f, 400f, 25f)
    private val stretchTopSpring = SpringChannel(0f, 320f, 18f)
    private val stretchBotSpring = SpringChannel(0f, 320f, 18f)
    private val stretchSideSpring = SpringChannel(0f, 320f, 20f) // Yatay şerit uzama/çekme
    private val tiltSpring = SpringChannel(0f, 310f, 22f)
    private val exitSpring = SpringChannel(0f, 410f, 34f)
    private val sheenSpring = SpringChannel(0.5f, 180f, 18f)

    private var targetVolumeRatio = 0.5f
    private var isDraggingTouch = false
    private var isVolumeKeyHeld = false
    private var dropAnchorYRatio = 0.42f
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

    // Watchdog: ACTION_UP kaybolsa bile 560 ms sessizlikte kapsülü/şeridi zorla kapatma akışına sokar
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
        val stiff = cfg.springStiffness
        val damp = cfg.springDamping
        showSpring.stiffness = stiff
        showSpring.damping = damp
        slimSpring.stiffness = stiff * 1.06f
        slimSpring.damping = damp * 1.04f
        morphSpring.stiffness = stiff * 0.92f
        morphSpring.damping = (damp * 0.96f).coerceAtLeast(18f)
        bulgeSpring.stiffness = stiff * 1.15f
        bulgeSpring.damping = (damp * 0.88f).coerceAtLeast(10f)
        pushSpring.stiffness = stiff * 1.08f
        pushSpring.damping = (damp * 0.92f).coerceAtLeast(10f)
        stretchTopSpring.stiffness = stiff * 0.88f
        stretchTopSpring.damping = (damp * 0.72f).coerceAtLeast(10f)
        stretchBotSpring.stiffness = stiff * 0.88f
        stretchBotSpring.damping = (damp * 0.72f).coerceAtLeast(10f)
        stretchSideSpring.stiffness = stiff * 0.90f
        stretchSideSpring.damping = (damp * 0.76f).coerceAtLeast(12f)
        tiltSpring.stiffness = stiff * 0.85f
        tiltSpring.damping = (damp * 0.88f).coerceAtLeast(12f)
        dropAnchorYRatio = cfg.dropYOffsetRatio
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
        return if (w > 10f && h > 10f) {
            w > h
        } else {
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }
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

        val margin = 10f * density
        val capW = cfg.capsuleWidthDp * density
        val capH = cfg.capsuleHeightDp * density
        val slimW = cfg.slimWidthDp * density
        val slimH = cfg.slimHeightDp * density

        val usableH = max(viewH - safeTop - safeBottom, capH + 40f * density)
        val centerY = (safeTop + usableH * cfg.verticalPositionRatio.coerceIn(0.18f, 0.76f))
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
        val cardH = min(468f * density, max(280f * density, viewH - safeTop - safeBottom - 26f * density))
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
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        if (snapVisual) volVisualSpring.snapTo(targetVolumeRatio)
        startLoopIfNeeded()
    }

    fun triggerMagneticSnapPulse(atMax: Boolean) {
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        if (safeMode || !cfg.stretchEnabled) return
        if (isLandscapeActive()) {
            stretchSideSpring.impulse(if (atMax) 8.5f else -8.5f)
        } else {
            if (atMax) stretchTopSpring.impulse(12f) else stretchBotSpring.impulse(12f)
        }
        startLoopIfNeeded()
    }

    fun setTouchDragging(active: Boolean, anchorYRatio: Float? = null) {
        isDraggingTouch = active
        if (anchorYRatio != null) {
            dropAnchorYRatio = anchorYRatio.coerceIn(0.18f, 0.82f)
        }
        if (active) {
            mainHandler.removeCallbacks(idleDismissRunnable)
        } else if (phase == OverlayPhase.CAPSULE_IDLE || phase == OverlayPhase.SLIM_ACTIVE) {
            scheduleIdleDismiss(if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs)
        }
        startLoopIfNeeded()
    }

    fun applyDragRatio(rawRatio: Float, deltaPrimary: Float) {
        val clamped = rawRatio.coerceIn(0f, 1f)
        targetVolumeRatio = clamped
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        if (!safeMode && cfg.stretchEnabled && abs(deltaPrimary) > 0.35f) {
            val edgeBoost = if (clamped <= 0.005f || clamped >= 0.995f) 1.75f else 1.0f
            if (isLandscapeActive()) {
                val mag = (deltaPrimary / max(baseBarRect.width(), 100f * density)) * 22f * edgeBoost * cfg.stretchIntensity
                stretchSideSpring.impulse(mag.coerceIn(-12f, 12f))
            } else {
                val mag = (abs(deltaPrimary) / max(baseBarRect.height(), 80f * density)) * 26f * edgeBoost * cfg.directionalStretchSensitivity * cfg.stretchIntensity
                if (deltaPrimary > 0f) {
                    stretchTopSpring.impulse(mag.coerceIn(0f, 14f))
                } else {
                    stretchBotSpring.impulse(mag.coerceIn(0f, 14f))
                }
            }
        }
        if (!safeMode && !isLandscapeActive() && cfg.perspectiveEnabled && abs(deltaPrimary) > 0.5f) {
            tiltSpring.impulse(((deltaPrimary / 160f) * 4.5f).coerceIn(-2.0f, 2.0f))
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
            volVisualSpring.snapTo(targetVolumeRatio)
            if (cfg.dropsEnabled && (cfg.entryStyle == EntryStyle.EDGE_BULGE || cfg.entryStyle == EntryStyle.LIQUID_MERGE)) {
                bulgeSpring.impulse(6.8f)
            }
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
        val (_, viewH) = resolveDisplaySize()
        computeStableReferenceRects(forSlim = false)
        dropAnchorYRatio = if (fromVolumeKey) {
            val yBias = if (keyIsUp) -0.14f else 0.14f
            ((capsuleRefRect.centerY() / max(viewH, 1f)) + yBias).coerceIn(0.18f, 0.82f)
        } else {
            (capsuleRefRect.centerY() / max(viewH, 1f)).coerceIn(0.18f, 0.82f)
        }

        val wasHidden = phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING
        if (wasHidden) {
            phase = OverlayPhase.ENTERING
            exitSpring.snapTo(0f)
            slimSpring.snapTo(0f)
            morphSpring.snapTo(0f)
            volVisualSpring.snapTo(targetVolumeRatio)
            if (cfg.entryStyle == EntryStyle.SPRING_POP) showSpring.impulse(6.8f)
            if ((cfg.entryStyle == EntryStyle.EDGE_BULGE || cfg.entryStyle == EntryStyle.LIQUID_MERGE) && cfg.dropsEnabled) {
                bulgeSpring.impulse(7.4f)
                pushSpring.impulse(5.5f)
            }
            if (cfg.perspectiveEnabled) {
                tiltSpring.impulse(if (cfg.overlaySide == OverlaySide.RIGHT) -4.2f else 4.2f)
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
        val (_, viewH) = resolveDisplaySize()
        computeStableReferenceRects(forSlim = true)
        if (fromVolumeKey) {
            val yBias = if (keyIsUp) -0.14f else 0.14f
            dropAnchorYRatio = ((baseBarRect.centerY() / max(viewH, 1f)) + yBias).coerceIn(0.18f, 0.82f)
        }
        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) {
            showSpring.snapTo(0.9f)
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
        bulgeSpring.snapTo(0f)
        pushSpring.snapTo(0f)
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
            if (up) {
                stretchTopSpring.impulse((10.5f * mult).coerceIn(0f, 20f))
            } else {
                stretchBotSpring.impulse((10.5f * mult).coerceIn(0f, 20f))
            }
            if (cfg.perspectiveEnabled) {
                tiltSpring.impulse((if (up) 2.2f else -2.2f) * cfg.perspectiveIntensity)
            }
        }
        sheenSpring.impulse(if (up) 2.6f else -2.6f)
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
            phase == OverlayPhase.SLIM_ACTIVE -> 1f
            phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.SLIM_MELT -> 1f
            else -> 0f
        }
        val targetMorph = if (phase == OverlayPhase.EXPANDED_MENU) 1f else 0f
        val targetExit = if (phase == OverlayPhase.EXITING) 1f else 0f

        val holdActive = cfg.dropsEnabled && !safeMode &&
            phase != OverlayPhase.EXPANDED_MENU &&
            (isDraggingTouch || isVolumeKeyHeld)
        val targetBulge = if (holdActive) 1f else 0f
        val targetPush = if (holdActive) 1f else 0f
        val targetTilt = if (!land && cfg.perspectiveEnabled && !safeMode && isDraggingTouch && phase != OverlayPhase.EXPANDED_MENU) {
            (if (cfg.overlaySide == OverlaySide.RIGHT) -0.45f else 0.45f) * cfg.perspectiveIntensity
        } else 0f
        val targetSheen = (0.25f + targetVolumeRatio * 0.50f).coerceIn(0f, 1f)

        val s1 = showSpring.step(dt, targetShow, speed)
        val s2 = slimSpring.step(dt, targetSlim, speed)
        val s3 = morphSpring.step(dt, targetMorph, speed)
        val s4 = volVisualSpring.step(dt, targetVolumeRatio, speed * 1.18f)
        val s5 = bulgeSpring.step(dt, targetBulge, speed)
        val s6 = pushSpring.step(dt, targetPush, speed)
        val s7 = stretchTopSpring.step(dt, 0f, speed)
        val s8 = stretchBotSpring.step(dt, 0f, speed)
        val s9 = stretchSideSpring.step(dt, 0f, speed)
        val s10 = tiltSpring.step(dt, targetTilt, speed)
        val s11 = exitSpring.step(dt, targetExit, if (cfg.exitStyle == ExitStyle.FAST_FADE || cfg.exitStyle == ExitStyle.BLADE_RETRACT) speed * 1.45f else speed)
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

        val allSettled = s1 && s2 && s3 && s4 && s5 && s6 && s7 && s8 && s9 && s10 && s11 && s12
        if (phase == OverlayPhase.EXITING && exitSpring.value >= 0.96f && showSpring.value <= 0.04f) {
            hideImmediately()
            callbacks.onOverlayFullyHidden()
            return
        }

        if (!allSettled || holdActive || phase == OverlayPhase.ENTERING || phase == OverlayPhase.EXITING) {
            choreographerRunning = true
            choreographer.postFrameCallback(frameCallback)
        } else {
            lastFrameNanos = 0L
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (phase == OverlayPhase.HIDDEN) return
        val (viewW, viewH) = resolveDisplaySize()
        if (viewW <= 2f || viewH <= 2f) return

        val land = isLandscapeActive()
        val highQuality = !DiagnosticEngine.isSafeFallbackActive() && cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        val dimFactor = NightModeHelper.resolveDimFactor(cfg)

        val showT = showSpring.value.coerceIn(0f, 1.25f)
        val slimT = slimSpring.value.coerceIn(0f, 1.15f)
        val morphT = morphSpring.value.coerceIn(0f, 1.08f)
        val exitT = exitSpring.value.coerceIn(0f, 1f)
        val overallAlpha = if (phase == OverlayPhase.EXITING) (1f - exitT).coerceIn(0f, 1f) else showT.coerceIn(0f, 1f)
        if (overallAlpha <= 0.01f) return

        computeStableReferenceRects(forSlim = false)

        if (land) {
            drawLandscapeFrame(canvas, viewW, highQuality, safeMode, dimFactor, showT, morphT, exitT, overallAlpha)
            return
        }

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
        barW *= (1f - totalPullRatio * 0.26f).coerceIn(0.82f, 1.08f)

        // Giriş geometrisi
        if (phase == OverlayPhase.ENTERING) {
            when (cfg.entryStyle) {
                EntryStyle.CENTER_EXPAND -> barH *= (0.34f + 0.66f * showT.coerceIn(0f, 1.08f))
                EntryStyle.SPRING_POP -> {
                    val pop = (0.76f + 0.24f * showT).coerceIn(0.62f, 1.12f)
                    barW *= pop
                    barH *= pop
                }
                EntryStyle.LIQUID_MERGE -> {
                    val mergeGrow = (0.42f + 0.58f * showT).coerceIn(0.35f, 1.10f)
                    barW *= mergeGrow
                    barH *= (0.58f + 0.42f * showT).coerceIn(0.45f, 1.08f)
                }
                else -> Unit
            }
        }

        // Çıkış geometrisi
        var bladeYOffset = 0f
        if (phase == OverlayPhase.EXITING) {
            when (cfg.exitStyle) {
                ExitStyle.PINCH_SLIDE_DARKEN -> {
                    barW *= (1f - exitT * 0.44f).coerceAtLeast(0.30f)
                    barH *= (1f - exitT * 0.28f).coerceAtLeast(0.56f)
                }
                ExitStyle.BLADE_RETRACT -> {
                    val bladeTargetW = max(3f * density, barW * (1f - exitT * 0.92f))
                    barW = bladeTargetW
                    barH *= (1f + exitT * 0.14f)
                    bladeYOffset = -exitT * 18f * density
                }
                ExitStyle.CENTER_RETRACT -> {
                    barW *= (1f - exitT * 0.64f).coerceAtLeast(0.20f)
                    barH *= (1f - exitT * 0.56f).coerceAtLeast(0.26f)
                }
                ExitStyle.FAST_FADE -> {
                    barW *= (1f - exitT * 0.16f)
                    barH *= (1f - exitT * 0.10f)
                }
                ExitStyle.SLIM_MELT -> barW *= (1f - exitT * 0.30f)
            }
        }

        val baseMargin = 10f * density
        val pushPx = if (cfg.dropsEnabled && !safeMode && morphT < 0.1f) {
            cfg.dropPushForceDp * density * pushSpring.value.coerceIn(0f, 1.25f)
        } else 0f
        val entrySlide = (1f - showT.coerceIn(0f, 1f)) * (barW * 0.9f + baseMargin)
        val exitSlide = if (phase == OverlayPhase.EXITING &&
            (cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN || cfg.exitStyle == ExitStyle.CENTER_RETRACT || cfg.exitStyle == ExitStyle.BLADE_RETRACT)
        ) {
            exitT * (barW + baseMargin * 1.4f)
        } else 0f

        val cy = capsuleRefRect.centerY() + bladeYOffset
        val barTop = cy - barH * 0.5f - topPullPx
        val barBot = cy + barH * 0.5f + botPullPx
        val barLeft: Float
        val barRight: Float
        if (cfg.overlaySide == OverlaySide.RIGHT) {
            barRight = viewW - baseMargin - pushPx + entrySlide + exitSlide
            barLeft = barRight - barW
        } else {
            barLeft = baseMargin + pushPx - entrySlide - exitSlide
            barRight = barLeft + barW
        }

        // MORPH: Bar kendi gövdesinden tok kontrol kartına esneyip büyür
        val m = morphT.coerceIn(0f, 1.08f)
        drawRect.set(
            barLeft + (menuCardRect.left - barLeft) * m,
            barTop + (menuCardRect.top - barTop) * m,
            barRight + (menuCardRect.right - barRight) * m,
            barBot + (menuCardRect.bottom - barBot) * m
        )
        val baseCorner = min(barW, barH) * cfg.cornerRadiusRatio
        val menuCorner = 26f * density
        val cornerRadius = (baseCorner + (menuCorner - baseCorner) * m.coerceIn(0f, 1f)).let { r ->
            if (phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN) {
                r * (1f + exitT * 0.55f)
            } else r
        }

        // Simsiyah (#000000) kenar damlası / Sıvı Damla Birleşmesi
        if (cfg.dropsEnabled && !safeMode && morphT < 0.15f) {
            val waveEntry = if (phase == OverlayPhase.ENTERING && (cfg.entryStyle == EntryStyle.EDGE_BULGE || cfg.entryStyle == EntryStyle.LIQUID_MERGE)) {
                (1f - showT.coerceIn(0f, 1f)) * 1.15f
            } else 0f
            val bulgeStrength = max(bulgeSpring.value, waveEntry).coerceIn(0f, 1.35f)
            val bulgePx = bulgeStrength * cfg.dropExtensionDp * density
            if (bulgePx > 0.6f) {
                renderer.drawBlackEdgeDroplet(
                    canvas = canvas,
                    viewWidth = viewW,
                    viewHeight = viewH,
                    side = cfg.overlaySide,
                    centerY = viewH * dropAnchorYRatio.coerceIn(0.18f, 0.82f),
                    bulgeAmountPx = bulgePx,
                    spanHalfPx = (barH * 0.34f).coerceAtLeast(30f * density),
                    alpha = overallAlpha * (1f - morphT * 6f).coerceIn(0f, 1f),
                    contourEnabled = cfg.dropContourEnabled
                )
            }
            // LIQUID_MERGE serbest siyah çekirdek birleşme efekti
            if (phase == OverlayPhase.ENTERING && cfg.entryStyle == EntryStyle.LIQUID_MERGE && showT < 0.92f) {
                val p = showT.coerceIn(0f, 1f)
                val edgeX = if (cfg.overlaySide == OverlaySide.RIGHT) viewW else 0f
                val blobCx = edgeX + (drawRect.centerX() - edgeX) * (p * 1.15f).coerceIn(0f, 1f)
                val blobRx = (18f * density * (1f - p * 0.55f)).coerceAtLeast(4f * density)
                val blobRy = (30f * density * (1f - p * 0.45f)).coerceAtLeast(6f * density)
                renderer.drawBlackMergeBlob(canvas, blobCx, cy, blobRx, blobRy, (1f - p * 0.85f) * overallAlpha)
            }
        }

        // İsteğe bağlı 3B perspektif eğimi
        val savePersp = canvas.save()
        if (cfg.perspectiveEnabled && highQuality && morphT < 0.1f) {
            val yaw = (tiltSpring.value * cfg.perspectiveAngleDeg * cfg.perspectiveIntensity).coerceIn(-36f, 36f)
            if (abs(yaw) > 0.25f) {
                val pivotX = if (cfg.overlaySide == OverlaySide.RIGHT) drawRect.right else drawRect.left
                val pivotY = drawRect.centerY()
                camera3D.save()
                camera3D.setLocation(0f, 0f, -8f * density)
                camera3D.rotateY(yaw)
                camera3D.getMatrix(matrix3D)
                camera3D.restore()
                matrix3D.preTranslate(-pivotX, -pivotY)
                matrix3D.postTranslate(pivotX, pivotY)
                canvas.concat(matrix3D)
            }
        }

        // TOK MORPH KART: Açıldığında gövde opaklığını otomatik 0.93–0.96 bandına çeker
        val drawVol = if (cfg.smoothVisualTracking) volVisualSpring.value else targetVolumeRatio
        val barContentFade = (1f - morphT * 2.8f).coerceIn(0f, 1f)
        val drawCfg = if (m > 0.04f) {
            val targetColor = ColorHelper.blend(cfg.barBodyColor, Color.rgb(16, 19, 26), (m * 0.85f).coerceIn(0f, 0.85f))
            cfg.copy(
                barBodyColor = targetColor,
                barBodyAlpha = max(cfg.barBodyAlpha, 0.92f + 0.04f * m.coerceIn(0f, 1f))
            )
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
            dimFactor = dimFactor
        )

        if (phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN && exitT > 0.05f) {
            pinchTintPaint.color = Color.argb((exitT * 145f).roundToInt().coerceIn(0, 170), 0, 0, 0)
            canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, pinchTintPaint)
        }

        // Yumuşak medya ikonu (tema-kilitli bağımsız Mavi / Sarı / Kırmızı)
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
        canvas: Canvas,
        viewW: Float,
        highQuality: Boolean,
        safeMode: Boolean,
        dimFactor: Float,
        showT: Float,
        morphT: Float,
        exitT: Float,
        overallAlpha: Float
    ) {
        val m = morphT.coerceIn(0f, 1.08f)
        val stripWBase = capsuleRefRect.width()
        val stripHBase = capsuleRefRect.height()

        val sidePull = if (cfg.stretchEnabled && !safeMode && m < 0.08f) {
            (stretchSideSpring.value * 11f * density).coerceIn(-16f * density, 16f * density)
        } else 0f

        var curW = stripWBase + abs(sidePull) * 0.8f
        var curH = stripHBase
        var slideY = (1f - showT.coerceIn(0f, 1f)) * -(stripHBase + 24f * density)

        if (phase == OverlayPhase.EXITING) {
            if (cfg.exitStyle == ExitStyle.BLADE_RETRACT) {
                curH = max(2.5f * density, stripHBase * (1f - exitT * 0.82f))
                curW = stripWBase * (1f + exitT * 0.12f)
                slideY = -exitT * (stripHBase + 24f * density)
            } else {
                slideY = -exitT * (stripHBase + 20f * density)
            }
        }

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

        // Yatay modda üst orta kenardan aşağı kabaran simsiyah damla
        if (cfg.dropsEnabled && !safeMode && m < 0.12f) {
            val waveEntry = if (phase == OverlayPhase.ENTERING && (cfg.entryStyle == EntryStyle.EDGE_BULGE || cfg.entryStyle == EntryStyle.LIQUID_MERGE)) {
                (1f - showT.coerceIn(0f, 1f)) * 1.1f
            } else 0f
            val bulgeStrength = max(bulgeSpring.value, waveEntry).coerceIn(0f, 1.3f)
            val bulgePx = bulgeStrength * (cfg.dropExtensionDp * 0.85f) * density
            if (bulgePx > 0.6f) {
                renderer.drawTopBlackEdgeDroplet(
                    canvas = canvas,
                    viewWidth = viewW,
                    centerX = viewW * 0.5f,
                    bulgeAmountPx = bulgePx,
                    spanHalfPx = (stripWBase * 0.34f).coerceAtLeast(36f * density),
                    alpha = overallAlpha * (1f - m * 6f).coerceIn(0f, 1f),
                    contourEnabled = cfg.dropContourEnabled
                )
            }
        }

        val drawVol = if (cfg.smoothVisualTracking) volVisualSpring.value else targetVolumeRatio
        val barContentFade = (1f - m * 2.8f).coerceIn(0f, 1f)
        val drawCfg = if (m > 0.04f) {
            val targetColor = ColorHelper.blend(cfg.barBodyColor, Color.rgb(16, 19, 26), (m * 0.85f).coerceIn(0f, 0.85f))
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
            horizontal = (m < 0.25f),
            dimFactor = dimFactor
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
// 7. TOK KOYU MORPH KONTROL KARTI + CANLI MEDYA ŞERİDİ
// ============================================================================

class CompactMorphCardContent(
    context: Context,
    private val cfgProvider: () -> PrefsConfig,
    private val onConfigChanged: (PrefsConfig) -> Unit,
    private val btController: BluetoothOutputController,
    private val eqController: RealEqualizerController,
    private val onCloseRequested: () -> Unit
) : LinearLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val uiHandler = Handler(Looper.getMainLooper())
    private var mediaPill: VerticalVolumePillView? = null
    private var btStatusTv: TextView? = null
    private var playPauseBtn: TextView? = null
    private var showMoreStreams = false
    private var showEqBands = false

    init {
        orientation = VERTICAL
        setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        rebuild()
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    private fun pillBg(bgColor: Int, strokeColor: Int, radiusDp: Float = 13f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(bgColor)
            setStroke(dp(1f), strokeColor)
        }

    fun syncMediaFromExternal() {
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        val cur = VolumeMath.getCurrentMediaStep(audioManager)
        mediaPill?.setRatio(VolumeMath.stepToRatio(cur, maxV))
        refreshPlayPauseLabel()
    }

    private fun refreshPlayPauseLabel() {
        val active = DiagnosticEngine.safeRun("MediaKey", false, countRecovery = false) { audioManager.isMusicActive }
        playPauseBtn?.text = if (active) "Duraklat" else "Oynat"
    }

    private fun setRingerModeSafely(targetMode: Int) {
        if (targetMode == AudioManager.RINGER_MODE_SILENT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !notificationManager.isNotificationPolicyAccessGranted
        ) {
            Toast.makeText(context, "Sessiz mod için Rahatsız Etmeyin izni gerekli", Toast.LENGTH_SHORT).show()
            SystemShortcuts.openDndAccessSettings(context)
            return
        }
        DiagnosticEngine.safeRunUnit("AudioBridge", countRecovery = false) {
            audioManager.ringerMode = targetMode
        }
    }

    fun rebuild() {
        removeAllViews()
        val cfg = cfgProvider()
        val dim = NightModeHelper.resolveDimFactor(cfg)

        // Arka plandaki simgeler yazıları bozmasın diye tok koyu yarı-opak cam zemin!
        background = pillBg(
            ColorHelper.withAlpha(Color.rgb(16, 20, 28), 0.90f),
            Color.argb((66 * dim).roundToInt().coerceIn(24, 90), 255, 255, 255),
            26f
        )

        // Üst başlık + Kapat
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(context).apply {
            text = "Ses Kontrolü"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "Kapat"
            setTextColor(Color.rgb(222, 232, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = pillBg(Color.argb(56, 255, 255, 255), Color.argb(82, 255, 255, 255), 11f)
            setOnClickListener { onCloseRequested() }
        })
        addView(header)

        // 1. Canlı Medya Oynatıcı Mini Şeridi (tek satır: Önceki / Oynat-Duraklat / Sonraki)
        val mediaStrip = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            background = pillBg(Color.argb(38, 255, 255, 255), Color.argb(56, 255, 255, 255), 14f)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
        }
        val prevBtn = TextView(context).apply {
            text = "Önceki"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 234, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                VolumeMath.dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                HapticHelper.tick(context, this)
                uiHandler.postDelayed({ refreshPlayPauseLabel() }, 180L)
            }
        }
        val ppBtn = TextView(context).apply {
            text = if (DiagnosticEngine.safeRun("MediaKey", false, countRecovery = false) { audioManager.isMusicActive }) "Duraklat" else "Oynat"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            background = pillBg(Color.argb(72, 10, 132, 255), Color.argb(165, 110, 184, 255), 10f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.15f).apply {
                leftMargin = dp(5f)
                rightMargin = dp(5f)
            }
            setOnClickListener {
                VolumeMath.dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                HapticHelper.tick(context, this, strong = true)
                uiHandler.postDelayed({ refreshPlayPauseLabel() }, 200L)
            }
        }
        playPauseBtn = ppBtn
        val nextBtn = TextView(context).apply {
            text = "Sonraki"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 234, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                VolumeMath.dispatchMediaKey(audioManager, KeyEvent.KEYCODE_MEDIA_NEXT)
                HapticHelper.tick(context, this)
                uiHandler.postDelayed({ refreshPlayPauseLabel() }, 180L)
            }
        }
        mediaStrip.addView(prevBtn)
        mediaStrip.addView(ppBtn)
        mediaStrip.addView(nextBtn)
        addView(mediaStrip)

        // Kompakt kaydırılabilir gövde
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(10f)
            }
        }
        val body = LinearLayout(context).apply { orientation = VERTICAL }

        // 2. Mod Seçici (Sesli Mavi / Titreşim Sarı / Sessiz Kırmızı)
        val modeRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val ringer = DiagnosticEngine.safeRun("AudioBridge", AudioManager.RINGER_MODE_NORMAL, countRecovery = false) {
            audioManager.ringerMode
        }
        listOf(
            Triple("Sesli", AudioManager.RINGER_MODE_NORMAL, cfg.iconNormalColor),
            Triple("Titreşim", AudioManager.RINGER_MODE_VIBRATE, cfg.iconVibrateColor),
            Triple("Sessiz", AudioManager.RINGER_MODE_SILENT, cfg.iconSilentColor)
        ).forEachIndexed { idx, (label, mode, col) ->
            val active = ringer == mode
            modeRow.addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (active) Color.WHITE else Color.rgb(212, 222, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
                background = pillBg(
                    if (active) ColorHelper.withAlpha(col, 0.42f) else Color.argb(38, 255, 255, 255),
                    if (active) ColorHelper.withAlpha(col, 0.94f) else Color.argb(56, 255, 255, 255),
                    12f
                )
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(6f)
                }
                setOnClickListener {
                    setRingerModeSafely(mode)
                    HapticHelper.tick(context, this, strong = true)
                    rebuild()
                }
            })
        }
        body.addView(modeRow)

        // 3. Yan yana 4 dikey ses sütunu
        val pillars = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10f), 0, dp(4f))
        }
        val streams = listOf(
            Triple("Medya", AudioManager.STREAM_MUSIC, cfg.iconNormalColor),
            Triple("Zil", AudioManager.STREAM_RING, cfg.iconVibrateColor),
            Triple("Bildirim", AudioManager.STREAM_NOTIFICATION, Color.rgb(112, 198, 255)),
            Triple("Alarm", AudioManager.STREAM_ALARM, Color.rgb(255, 168, 80))
        )
        mediaPill = null
        streams.forEach { (label, stream, accent) ->
            val maxV = VolumeMath.getStreamMaxSafe(audioManager, stream)
            val curV = VolumeMath.getStreamStepSafe(audioManager, stream)
            var lastStep = curV
            val pill = VerticalVolumePillView(
                context = context,
                accentColor = accent,
                labelText = label,
                initialRatio = VolumeMath.stepToRatio(curV, maxV)
            ) { ratio ->
                val dynMax = VolumeMath.getStreamMaxSafe(audioManager, stream)
                val targetStep = VolumeMath.ratioToStep(ratio, dynMax)
                if (targetStep != lastStep) {
                    lastStep = targetStep
                    VolumeMath.setStreamStepSafe(audioManager, stream, targetStep)
                }
            }.apply {
                layoutParams = LayoutParams(0, dp(138f), 1f)
            }
            if (stream == AudioManager.STREAM_MUSIC) mediaPill = pill
            pillars.addView(pill)
        }
        body.addView(pillars)

        body.addView(TextView(context).apply {
            text = if (showMoreStreams) "Arama & Asistan'ı Gizle ▲" else "Arama & Asistan Kanalları ▼"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(168, 206, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(2f), 0, dp(6f))
            setOnClickListener {
                showMoreStreams = !showMoreStreams
                rebuild()
            }
        })
        if (showMoreStreams) {
            addCompactSlider(body, "Arama", AudioManager.STREAM_VOICE_CALL)
            addCompactSlider(body, "Asistan", VolumeMath.resolveAssistantStream())
        }

        // 4. Sound Assistant kısayolu
        body.addView(TextView(context).apply {
            text = "Sound Assistant'ı Aç"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            background = pillBg(Color.argb(86, 10, 132, 255), Color.argb(180, 102, 178, 255), 12f)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            }
            setOnClickListener {
                onCloseRequested()
                SystemShortcuts.openSoundAssistant(context)
            }
        })

        // 5. Hoparlör ↔ Bluetooth çıkış geçişi
        val btConnected = btController.isBtConnected()
        val btLabel = btController.getPrimaryBtLabel() ?: "Bluetooth"
        val status = TextView(context).apply {
            text = if (btConnected) "Bağlı: $btLabel" else "Çıkış: Cihaz hoparlörü"
            setTextColor(Color.rgb(206, 218, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(2f), dp(10f), 0, dp(4f))
        }
        btStatusTv = status
        body.addView(status)

        val btRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        btRow.addView(TextView(context).apply {
            text = "Hoparlör"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
            background = pillBg(Color.argb(46, 255, 255, 255), Color.argb(72, 255, 255, 255), 11f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val res = btController.switchOutput(toBluetooth = false)
                btStatusTv?.text = res.message
                HapticHelper.tick(context, this)
                if (!res.success) SystemShortcuts.openBluetoothPanel(context)
            }
        })
        btRow.addView(TextView(context).apply {
            text = "Bluetooth"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(6f), dp(8f), dp(6f), dp(8f))
            background = pillBg(
                if (btConnected) Color.argb(80, 48, 209, 88) else Color.argb(34, 255, 255, 255),
                if (btConnected) Color.argb(185, 48, 209, 88) else Color.argb(56, 255, 255, 255),
                11f
            )
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6f) }
            setOnClickListener {
                val res = btController.switchOutput(toBluetooth = true)
                btStatusTv?.text = res.message
                HapticHelper.tick(context, this)
                if (!res.success) SystemShortcuts.openBluetoothPanel(context)
            }
        })
        body.addView(btRow)

        // 6. Samsung EQ / Dolby + isteğe bağlı 5-Bant EQ
        val eqRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
        }
        eqRow.addView(TextView(context).apply {
            text = "Samsung EQ / Dolby"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            background = pillBg(Color.argb(72, 175, 82, 222), Color.argb(175, 208, 144, 255), 11f)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                onCloseRequested()
                SystemShortcuts.openSamsungEqualizer(context)
            }
        })
        eqRow.addView(TextView(context).apply {
            text = if (showEqBands) "Gizle" else "5-Bant"
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(226, 234, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = pillBg(Color.argb(46, 255, 255, 255), Color.argb(72, 255, 255, 255), 11f)
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f) }
            setOnClickListener {
                showEqBands = !showEqBands
                rebuild()
            }
        })
        body.addView(eqRow)

        if (showEqBands) {
            val eqBox = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(0, dp(8f), 0, 0)
            }
            val eqTop = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val eqMsg = TextView(context).apply {
                text = eqController.getStatusText()
                setTextColor(Color.rgb(206, 218, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = ModernSwitchView(context, cfg.eqEnabled).apply {
                onCheckedChange = { checked ->
                    val updated = cfgProvider().copy(eqEnabled = checked)
                    onConfigChanged(updated)
                    eqController.setEnabled(checked, updated)
                    eqMsg.text = eqController.getStatusText()
                }
            }
            eqTop.addView(eqMsg)
            eqTop.addView(sw)
            eqBox.addView(eqTop)

            if (eqController.isSupported()) {
                val labels = eqController.getBandLabels()
                for (i in 0 until eqController.getBandCount().coerceIn(1, 5)) {
                    val norm = cfg.eqBandLevels.getOrElse(i) { 0f }
                    val row = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    row.addView(TextView(context).apply {
                        text = labels.getOrElse(i) { "B${i + 1}" }
                        setTextColor(Color.rgb(220, 230, 246))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        layoutParams = LayoutParams(dp(48f), LayoutParams.WRAP_CONTENT)
                    })
                    row.addView(SeekBar(context).apply {
                        max = 200
                        progress = ((norm + 1f) * 100f).roundToInt().coerceIn(0, 200)
                        progressTintList = ColorStateList.valueOf(Color.rgb(10, 132, 255))
                        thumbTintList = ColorStateList.valueOf(Color.WHITE)
                        layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                                if (!fromUser) return
                                val v = ((p - 100) / 100f).coerceIn(-1f, 1f)
                                eqController.setBandNormalized(i, v)
                                val old = cfgProvider()
                                val list = old.eqBandLevels.toMutableList()
                                while (list.size <= i) list.add(0f)
                                list[i] = v
                                onConfigChanged(old.copy(eqBandLevels = list))
                            }
                            override fun onStartTrackingTouch(sb: SeekBar?) {}
                            override fun onStopTrackingTouch(sb: SeekBar?) {}
                        })
                    })
                    eqBox.addView(row)
                }
            } else {
                eqBox.addView(TextView(context).apply {
                    text = "Android genel ses efektine izin vermediği için yukarıdaki Samsung EQ butonunu kullanmanı öneririz."
                    setTextColor(Color.rgb(255, 214, 120))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
                    setPadding(0, dp(4f), 0, 0)
                })
            }
            body.addView(eqBox)
        }

        scroll.addView(body)
        addView(scroll)
    }

    private fun addCompactSlider(parent: LinearLayout, label: String, streamType: Int) {
        val maxV = VolumeMath.getStreamMaxSafe(audioManager, streamType)
        val curV = VolumeMath.getStreamStepSafe(audioManager, streamType)
        var lastStep = curV
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), 0, dp(2f))
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(Color.rgb(224, 232, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            layoutParams = LayoutParams(dp(56f), LayoutParams.WRAP_CONTENT)
        })
        row.addView(SeekBar(context).apply {
            max = 1000
            progress = (VolumeMath.stepToRatio(curV, maxV) * 1000f).roundToInt()
            progressTintList = ColorStateList.valueOf(Color.rgb(10, 132, 255))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val dynMax = VolumeMath.getStreamMaxSafe(audioManager, streamType)
                    val target = VolumeMath.ratioToStep(p / 1000f, dynMax)
                    if (target != lastStep) {
                        lastStep = target
                        VolumeMath.setStreamStepSafe(audioManager, streamType, target)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        parent.addView(row)
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }
}

// ============================================================================
// 8. ERİŞİLEBİLİRLİK SERVİSİ (KADEMELİ TEKRAR, ACTION_OUTSIDE, WATCHDOG,
//    INSTAGRAM PASS-THROUGH, YATAY ŞERİT VE KULAKLIK SES HAFIZASI)
// ============================================================================

class VolumeAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_PREVIEW_CAPSULE = "com.iosvolume.control.ACTION_PREVIEW_CAPSULE"
        const val ACTION_PREVIEW_SLIM = "com.iosvolume.control.ACTION_PREVIEW_SLIM"
        const val ACTION_PREVIEW_LANDSCAPE = "com.iosvolume.control.ACTION_PREVIEW_LANDSCAPE"
        const val ACTION_PREVIEW_MENU = "com.iosvolume.control.ACTION_PREVIEW_MENU"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var btController: BluetoothOutputController
    private lateinit var eqController: RealEqualizerController

    private var cfg: PrefsConfig = PrefsConfig()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }
    private val longPressTimeoutMs by lazy { ViewConfiguration.getLongPressTimeout().toLong().coerceIn(400L, 620L) }

    private var visualView: VolumeOverlayView? = null
    private var visualAttached = false

    private var touchProxyView: View? = null
    private var touchProxyAttached = false
    private var touchProxyParams: WindowManager.LayoutParams? = null

    private var menuBackdrop: FrameLayout? = null
    private var menuCardContent: CompactMorphCardContent? = null
    private var menuAttached = false

    private var lastKnownMediaStep = -1
    private var receiversRegistered = false
    private var currentForegroundPackage = ""
    private var passThroughKeyDownActive = false

    // Dokunma takip durumu
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastMovePrimary = 0f
    private var movedBeyondSlop = false
    private var longPressFired = false
    private var draggingBar = false
    private var lastTickHapticStep = -1
    private var lastMagneticZone = 0 // -1=%0, 0=orta, +1=%100

    // Kulaklık / Bluetooth ses hafızası takipçisi
    private var headsetCallbackRegistered = false
    private var headsetCallbackInitialized = false
    private var wasHeadsetConnected = false
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handleAudioRouteChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handleAudioRouteChanged()
        }
    }

    // Kademeli ses tuşu tekrar zamanlayıcısı (otomatik silah hissini tamamen bitirir!)
    private var heldKeyDir = 0
    private var holdStartedMs = 0L
    private val heldWatchdogRunnable: Runnable = Runnable {
        if (heldKeyDir != 0) {
            heldKeyDir = 0
            mainHandler.removeCallbacks(keyRepeatRunnable)
            visualView?.onVolumeKeyReleased()
        }
    }
    private val keyRepeatRunnable: Runnable = object : Runnable {
        override fun run() {
            if (heldKeyDir == 0 || !::audioManager.isInitialized) return
            val elapsed = SystemClock.uptimeMillis() - holdStartedMs
            if (elapsed > 4500L) {
                heldKeyDir = 0
                visualView?.onVolumeKeyReleased()
                return
            }
            performVolumeKeyStep(isUp = heldKeyDir > 0, isFirstPress = false)
            mainHandler.removeCallbacks(heldWatchdogRunnable)
            mainHandler.postDelayed(heldWatchdogRunnable, 500L)

            val maxV = VolumeMath.getMaxMediaStep(audioManager)
            val nextDelay = when {
                maxV <= 15 -> when {
                    elapsed < 900L -> 155L
                    elapsed < 1700L -> 120L
                    else -> 95L
                }
                else -> when {
                    elapsed < 900L -> 140L
                    elapsed < 1700L -> 112L
                    else -> 90L
                }
            }
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    private val longPressRunnable = Runnable {
        DiagnosticEngine.safeRunUnit("OverlayTouch", countRecovery = false) {
            val ph = visualView?.phase ?: OverlayPhase.HIDDEN
            val canMorph = (ph == OverlayPhase.CAPSULE_IDLE) ||
                (visualView?.isLandscapeActive() == true && ph == OverlayPhase.SLIM_ACTIVE)
            if (draggingBar && !movedBeyondSlop && canMorph) {
                longPressFired = true
                draggingBar = false
                visualView?.setTouchDragging(false)
                HapticHelper.tick(this, touchProxyView, strong = true)
                visualView?.morphToExpandedMenu()
            }
        }
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            DiagnosticEngine.safeRunUnit("ServiceReceiver", countRecovery = false) {
                when (action) {
                    PrefsStore.ACTION_PREFS_UPDATED -> {
                        cfg = PrefsStore.load(this@VolumeAccessibilityService)
                        visualView?.applyConfig(cfg)
                        val v = visualView
                        if (v != null && v.phase != OverlayPhase.HIDDEN) {
                            updateTouchProxyForPhase(v.phase, v.getCurrentBaseBarRect(), v.isLandscapeActive())
                        }
                        if (cfg.eqEnabled) eqController.attachAndApply(cfg) else eqController.release()
                    }
                    ACTION_PREVIEW_CAPSULE -> {
                        ensureWindowsAttached()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        visualView?.clearLandscapePreviewFlag()
                        visualView?.showCapsuleFromIdle(VolumeMath.stepToRatio(cur, maxV), fromVolumeKey = false)
                    }
                    ACTION_PREVIEW_SLIM -> {
                        ensureWindowsAttached()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        visualView?.clearLandscapePreviewFlag()
                        visualView?.showSlimDirectly(VolumeMath.stepToRatio(cur, maxV), fromVolumeKey = false)
                    }
                    ACTION_PREVIEW_LANDSCAPE -> {
                        ensureWindowsAttached()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        visualView?.showLandscapeStrip(VolumeMath.stepToRatio(cur, maxV), fromVolumeKey = false, previewOverride = true)
                    }
                    ACTION_PREVIEW_MENU -> {
                        ensureWindowsAttached()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        visualView?.setVolumeExternal(VolumeMath.stepToRatio(cur, maxV), snapVisual = true)
                        visualView?.morphToExpandedMenu()
                    }
                    VOLUME_CHANGED_ACTION -> {
                        val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                        if (stream == AudioManager.STREAM_MUSIC) {
                            val maxV = VolumeMath.getMaxMediaStep(audioManager)
                            val cur = VolumeMath.getCurrentMediaStep(audioManager)
                            lastKnownMediaStep = cur
                            val ratio = VolumeMath.stepToRatio(cur, maxV)
                            if (wasHeadsetConnected) {
                                PrefsStore.saveLastHeadsetRatio(this@VolumeAccessibilityService, ratio)
                            } else {
                                PrefsStore.saveLastSpeakerRatio(this@VolumeAccessibilityService, ratio)
                            }
                            visualView?.setVolumeExternal(ratio)
                            menuCardContent?.syncMediaFromExternal()
                        }
                    }
                    AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                        visualView?.notifyRingerModeChanged()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DiagnosticEngine.install(this)
        DiagnosticEngine.log(DiagLevel.INFO, "Service", "Servis bağlandı")
        DiagnosticEngine.safeRunUnit("ServiceInit") {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            btController = BluetoothOutputController(this)
            eqController = RealEqualizerController()
            cfg = PrefsStore.load(this)
            if (cfg.eqEnabled) eqController.attachAndApply(cfg)

            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.eventTypes = info.eventTypes or AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            serviceInfo = info

            registerReceiversSafe()
            registerAudioRouteCallbackSafe()
            ensureWindowsAttached()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        DiagnosticEngine.safeRunUnit("ConfigChange", countRecovery = false) {
            heldKeyDir = 0
            mainHandler.removeCallbacks(keyRepeatRunnable)
            mainHandler.removeCallbacks(heldWatchdogRunnable)
            closeMenuOverlayImmediate()
            visualView?.clearLandscapePreviewFlag()
            visualView?.hideImmediately()
            parkTouchProxy()
        }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun getSafeTopInsetPx(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ins = runCatching {
                windowManager.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.systemBars()).top
            }.getOrDefault(0)
            if (ins > 0) return ins.toFloat()
        }
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id).toFloat() else dp(34f).toFloat()
    }

    private fun getSafeBottomInsetPx(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ins = runCatching {
                windowManager.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.systemBars()).bottom
            }.getOrDefault(0)
            if (ins > 0) return ins.toFloat()
        }
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id).toFloat() else dp(28f).toFloat()
    }

    private fun registerAudioRouteCallbackSafe() {
        if (headsetCallbackRegistered) return
        DiagnosticEngine.safeRunUnit("AudioRoute", countRecovery = false) {
            wasHeadsetConnected = btController.isAnyHeadsetConnected()
            headsetCallbackInitialized = true
            audioManager.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
            headsetCallbackRegistered = true
        }
    }

    private fun handleAudioRouteChanged() {
        if (!headsetCallbackInitialized || !::audioManager.isInitialized) return
        val nowConnected = btController.isAnyHeadsetConnected()
        if (nowConnected == wasHeadsetConnected) return

        val prevConnected = wasHeadsetConnected
        wasHeadsetConnected = nowConnected
        if (!cfg.btVolumeMemoryEnabled) return

        DiagnosticEngine.safeRunUnit("AudioRoute", countRecovery = false) {
            if (!prevConnected && nowConnected) {
                // Hoparlör → Kulaklık geçişi: güvenli kulaklık seviyesine çek
                val curMax = VolumeMath.getMaxMediaStep(audioManager)
                val curStep = VolumeMath.getCurrentMediaStep(audioManager)
                PrefsStore.saveLastSpeakerRatio(this, VolumeMath.stepToRatio(curStep, curMax))
                mainHandler.postDelayed({
                    val targetRatio = cfg.headsetSafeVolumeRatio.coerceIn(0.10f, 1f)
                    val res = VolumeMath.applyMediaRatio(audioManager, targetRatio, -1)
                    lastKnownMediaStep = res.step
                    visualView?.setVolumeExternal(res.appliedRatio)
                    menuCardContent?.syncMediaFromExternal()
                }, 260L)
            } else if (prevConnected && !nowConnected) {
                // Kulaklık → Hoparlör geçişi: önceki hoparlör seviyesine geri dön
                mainHandler.postDelayed({
                    val restoreRatio = PrefsStore.loadLastSpeakerRatio(this, 0.35f)
                    val res = VolumeMath.applyMediaRatio(audioManager, restoreRatio, -1)
                    lastKnownMediaStep = res.step
                    visualView?.setVolumeExternal(res.appliedRatio)
                    menuCardContent?.syncMediaFromExternal()
                }, 220L)
            }
        }
    }

    private fun registerReceiversSafe() {
        if (receiversRegistered) return
        val localFilter = IntentFilter().apply {
            addAction(PrefsStore.ACTION_PREFS_UPDATED)
            addAction(ACTION_PREVIEW_CAPSULE)
            addAction(ACTION_PREVIEW_SLIM)
            addAction(ACTION_PREVIEW_LANDSCAPE)
            addAction(ACTION_PREVIEW_MENU)
        }
        val sysFilter = IntentFilter().apply {
            addAction(VOLUME_CHANGED_ACTION)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        DiagnosticEngine.safeRunUnit("ServiceReceiver") {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(systemReceiver, localFilter, Context.RECEIVER_NOT_EXPORTED)
                registerReceiver(systemReceiver, sysFilter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(systemReceiver, localFilter)
                registerReceiver(systemReceiver, sysFilter)
            }
            receiversRegistered = true
        }
    }

    private fun ensureWindowsAttached() {
        if (!visualAttached) {
            DiagnosticEngine.safeRunUnit("VisualWindow") {
                val view = visualView ?: VolumeOverlayView(this, object : VolumeOverlayView.Callbacks {
                    override fun onPhaseChanged(phase: OverlayPhase, baseRect: RectF, cardRect: RectF, isLandscape: Boolean) {
                        updateTouchProxyForPhase(phase, baseRect, isLandscape)
                    }

                    override fun onOverlayFullyHidden() {
                        closeMenuOverlayImmediate()
                        parkTouchProxy()
                    }

                    override fun onMorphCardOpened(cardRect: RectF) {
                        showMorphCardOverlay(cardRect)
                    }

                    override fun onMorphCardClosing() {
                        closeMenuOverlayImmediate()
                    }

                    override fun getRingerMode(): Int =
                        DiagnosticEngine.safeRun("AudioBridge", AudioManager.RINGER_MODE_NORMAL, countRecovery = false) {
                            audioManager.ringerMode
                        }

                    override fun getSafeTopPx(): Float = getSafeTopInsetPx()
                    override fun getSafeBottomPx(): Float = getSafeBottomInsetPx()
                }).also {
                    it.applyConfig(cfg)
                    it.visibility = View.GONE
                    visualView = it
                }

                val visualLp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT
                )
                windowManager.addView(view, visualLp)
                visualAttached = true
            }
        }

        if (!touchProxyAttached) {
            DiagnosticEngine.safeRunUnit("TouchProxy") {
                val proxy = touchProxyView ?: View(this).apply {
                    isClickable = true
                    setOnTouchListener { v, event -> handleProxyTouch(v, event) }
                }.also { touchProxyView = it }

                val lp = WindowManager.LayoutParams(
                    1,
                    1,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = 0
                    y = 0
                }
                touchProxyParams = lp
                windowManager.addView(proxy, lp)
                touchProxyAttached = true
            }
        }
    }

    private fun parkTouchProxy() {
        val proxy = touchProxyView ?: return
        val lp = touchProxyParams ?: return
        if (!touchProxyAttached) return
        DiagnosticEngine.safeRunUnit("TouchProxy", countRecovery = false) {
            lp.width = 1
            lp.height = 1
            lp.x = 0
            lp.y = 0
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            windowManager.updateViewLayout(proxy, lp)
        }
    }

    private fun updateTouchProxyForPhase(phase: OverlayPhase, baseRect: RectF, isLandscape: Boolean) {
        val proxy = touchProxyView ?: return
        val lp = touchProxyParams ?: return
        if (!touchProxyAttached) return
        if (phase != OverlayPhase.CAPSULE_IDLE && phase != OverlayPhase.SLIM_ACTIVE && phase != OverlayPhase.ENTERING) {
            parkTouchProxy()
            return
        }

        val padX = if (isLandscape) dp(6f) else if (phase == OverlayPhase.SLIM_ACTIVE) dp(5f) else dp(6f)
        val padY = if (isLandscape) dp(10f) else if (phase == OverlayPhase.SLIM_ACTIVE) dp(4f) else dp(6f)
        val w = (baseRect.width() + padX * 2).roundToInt().coerceAtLeast(dp(20f))
        val h = (baseRect.height() + padY * 2).roundToInt().coerceAtLeast(dp(28f))

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (cfg.outsideTouchDismissEnabled) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }

        DiagnosticEngine.safeRunUnit("TouchProxy", countRecovery = false) {
            lp.width = w
            lp.height = h
            lp.x = (baseRect.left - padX).roundToInt().coerceAtLeast(0)
            lp.y = (baseRect.top - padY).roundToInt().coerceAtLeast(0)
            lp.flags = flags
            windowManager.updateViewLayout(proxy, lp)
        }
    }

    private fun cycleRingerModeFromIconTap(view: View) {
        val curMode = DiagnosticEngine.safeRun("AudioBridge", AudioManager.RINGER_MODE_NORMAL, countRecovery = false) {
            audioManager.ringerMode
        }
        val nextMode = when (curMode) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
            AudioManager.RINGER_MODE_VIBRATE -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !notificationManager.isNotificationPolicyAccessGranted) {
                    Toast.makeText(this, "Sessiz mod için Rahatsız Etmeyin izni gerekli", Toast.LENGTH_SHORT).show()
                    SystemShortcuts.openDndAccessSettings(this)
                    AudioManager.RINGER_MODE_NORMAL
                } else {
                    AudioManager.RINGER_MODE_SILENT
                }
            }
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        DiagnosticEngine.safeRunUnit("AudioBridge", countRecovery = false) {
            audioManager.ringerMode = nextMode
        }
        HapticHelper.tick(this, view, strong = true)
        visualView?.notifyRingerModeChanged()
        visualView?.resetIdleTimerNow()
    }

    private fun handleProxyTouch(view: View, event: MotionEvent): Boolean {
        val overlay = visualView ?: return false
        val ph = overlay.phase
        if (ph != OverlayPhase.CAPSULE_IDLE && ph != OverlayPhase.SLIM_ACTIVE && ph != OverlayPhase.ENTERING) {
            return false
        }

        // Ekranın başka bir yerine dokunulduğunda (arkadaki uygulamayı engellemeden!) yumuşak kapanış
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (cfg.outsideTouchDismissEnabled && !draggingBar) {
                mainHandler.removeCallbacks(longPressRunnable)
                overlay.beginExit()
            }
            return false
        }

        val land = overlay.isLandscapeActive()
        return DiagnosticEngine.safeRun("OverlayTouch", false, countRecovery = false) {
            val dmH = max(resources.displayMetrics.heightPixels.toFloat(), 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastMovePrimary = if (land) event.rawX else event.rawY
                    movedBeyondSlop = false
                    longPressFired = false
                    draggingBar = true
                    lastMagneticZone = 0
                    overlay.setTouchDragging(true, (event.rawY / dmH).coerceIn(0.18f, 0.82f))

                    // Dikeyde kapsül / yatayda ince şerit basılı tutulunca doğrudan gelişmiş menüye büyür
                    if (ph == OverlayPhase.CAPSULE_IDLE || ph == OverlayPhase.ENTERING || (land && ph == OverlayPhase.SLIM_ACTIVE)) {
                        mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!draggingBar || longPressFired) return@safeRun true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!movedBeyondSlop && (dx * dx + dy * dy) > touchSlop * touchSlop) {
                        movedBeyondSlop = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (movedBeyondSlop) {
                        val barRef = overlay.getCurrentBaseBarRect()
                        val deltaPrimary: Float
                        var rawRatio: Float
                        if (land) {
                            deltaPrimary = event.rawX - lastMovePrimary
                            lastMovePrimary = event.rawX
                            rawRatio = ((event.rawX - barRef.left) / max(barRef.width(), 80f)).coerceIn(0f, 1f)
                        } else {
                            deltaPrimary = lastMovePrimary - event.rawY
                            lastMovePrimary = event.rawY
                            rawRatio = (1f - ((event.rawY - barRef.top) / max(barRef.height(), 60f))).coerceIn(0f, 1f)
                        }

                        // Manyetik %0 / %100 uç tutunma
                        if (cfg.magneticSnapEnabled) {
                            val newZone = when {
                                rawRatio <= 0.045f -> -1
                                rawRatio >= 0.955f -> 1
                                else -> 0
                            }
                            if (newZone == -1) rawRatio = 0f
                            if (newZone == 1) rawRatio = 1f
                            if (newZone != 0 && newZone != lastMagneticZone) {
                                HapticHelper.tick(this, view, strong = true)
                                overlay.triggerMagneticSnapPulse(atMax = newZone == 1)
                            }
                            lastMagneticZone = newZone
                        }

                        val res = VolumeMath.applyMediaRatio(audioManager, rawRatio, lastKnownMediaStep)
                        lastKnownMediaStep = res.step
                        overlay.setTouchDragging(true, (event.rawY / dmH).coerceIn(0.18f, 0.82f))
                        overlay.applyDragRatio(rawRatio, deltaPrimary)
                        menuCardContent?.syncMediaFromExternal()

                        if (cfg.hapticTickEnabled && res.step != lastTickHapticStep) {
                            lastTickHapticStep = res.step
                            HapticHelper.tick(this, view, strong = (res.step == 0 || res.step == res.maxStep))
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    val wasTap = !movedBeyondSlop && !longPressFired && event.actionMasked == MotionEvent.ACTION_UP
                    draggingBar = false
                    lastMagneticZone = 0
                    overlay.setTouchDragging(false)

                    if (wasTap) {
                        if (land) {
                            // KURAL: Yatay şeride kısa tıklandığında ASLA kapsüle dönüşmez!
                            overlay.resetIdleTimerNow()
                        } else if (overlay.phase == OverlayPhase.SLIM_ACTIVE) {
                            val maxV = VolumeMath.getMaxMediaStep(audioManager)
                            val cur = VolumeMath.getCurrentMediaStep(audioManager)
                            overlay.showCapsuleFromIdle(VolumeMath.stepToRatio(cur, maxV), fromVolumeKey = false)
                        } else if (cfg.singleTapIconCycleMode && overlay.phase == OverlayPhase.CAPSULE_IDLE) {
                            // Alttaki hoparlör ikonuna kısa tık -> Sesli / Titreşim / Sessiz
                            val barRef = overlay.getCurrentBaseBarRect()
                            if (event.rawY >= barRef.bottom - barRef.width() * 1.15f) {
                                cycleRingerModeFromIconTap(view)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun showMorphCardOverlay(cardRect: RectF) {
        if (menuAttached) return
        DiagnosticEngine.safeRunUnit("MorphMenu") {
            val backdrop = object : FrameLayout(this@VolumeAccessibilityService) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        visualView?.collapseExpandedMenuToCapsule(andExit = false)
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    visualView?.collapseExpandedMenuToCapsule(andExit = false)
                }
            }

            val content = CompactMorphCardContent(
                context = this,
                cfgProvider = { cfg },
                onConfigChanged = { updated ->
                    cfg = updated
                    PrefsStore.save(this, updated)
                },
                btController = btController,
                eqController = eqController,
                onCloseRequested = {
                    visualView?.collapseExpandedMenuToCapsule(andExit = false)
                }
            ).apply {
                isClickable = true
                alpha = 0f
                scaleX = 0.94f
                scaleY = 0.94f
            }

            val lp = FrameLayout.LayoutParams(
                cardRect.width().roundToInt().coerceAtLeast(dp(240f)),
                cardRect.height().roundToInt().coerceAtLeast(dp(210f))
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = cardRect.left.roundToInt().coerceAtLeast(0)
                topMargin = cardRect.top.roundToInt().coerceAtLeast(0)
            }
            backdrop.addView(content, lp)

            val winLp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            )

            menuBackdrop = backdrop
            menuCardContent = content
            windowManager.addView(backdrop, winLp)
            menuAttached = true
            backdrop.requestFocus()
            content.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(190L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun closeMenuOverlayImmediate() {
        if (!menuAttached || menuBackdrop == null) return
        DiagnosticEngine.safeRunUnit("MorphMenu", countRecovery = false) {
            menuCardContent?.animate()?.cancel()
            windowManager.removeViewImmediate(menuBackdrop)
        }
        menuBackdrop = null
        menuCardContent = null
        menuAttached = false
        if (!cfg.eqEnabled) eqController.release()
    }

    private fun isPassThroughApp(pkg: String): Boolean {
        if (!cfg.appPassThroughEnabled || pkg.isBlank()) return false
        return cfg.passThroughPackages.any { it.trim().equals(pkg, ignoreCase = true) }
    }

    private fun showVisualSyncedForVolumeKey(isUp: Boolean, estimatedRatio: Float, isFirstPress: Boolean) {
        ensureWindowsAttached()
        val v = visualView ?: return
        if (v.phase == OverlayPhase.EXPANDED_MENU) {
            menuCardContent?.syncMediaFromExternal()
            return
        }
        if (v.isLandscapeActive()) {
            v.showLandscapeStrip(estimatedRatio, fromVolumeKey = true, keyIsUp = isUp, previewOverride = false)
            return
        }
        if (isFirstPress) {
            when (v.phase) {
                OverlayPhase.HIDDEN, OverlayPhase.EXITING -> v.showCapsuleFromIdle(estimatedRatio, fromVolumeKey = true, keyIsUp = isUp)
                OverlayPhase.CAPSULE_IDLE, OverlayPhase.ENTERING, OverlayPhase.SLIM_ACTIVE ->
                    v.showSlimDirectly(estimatedRatio, fromVolumeKey = true, keyIsUp = isUp)
                OverlayPhase.EXPANDED_MENU -> Unit
            }
        } else {
            v.pulseVolumeKeyStep(estimatedRatio, isUp)
        }
    }

    private fun performVolumeKeyStep(isUp: Boolean, isFirstPress: Boolean) {
        val dir = if (isUp) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        val maxV = VolumeMath.getMaxMediaStep(audioManager)
        val cur = VolumeMath.getCurrentMediaStep(audioManager)
        val nextStep = (cur + if (isUp) 1 else -1).coerceIn(0, maxV)
        DiagnosticEngine.safeRunUnit("AudioBridge", countRecovery = false) {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        }
        lastKnownMediaStep = nextStep
        val ratio = VolumeMath.stepToRatio(nextStep, maxV)
        showVisualSyncedForVolumeKey(isUp, ratio, isFirstPress)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }
        if (!::audioManager.isInitialized) return super.onKeyEvent(event)

        return DiagnosticEngine.safeRun("KeyEvent", false, countRecovery = false) {
            val isUp = code == KeyEvent.KEYCODE_VOLUME_UP
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    // Instagram / TikTok / X Reels sessizden çıkma uyumluluğu:
                    // Ses Açma olayı sisteme ve uygulamaya geçirilir, çift adım artırılmaz!
                    if (isUp && isPassThroughApp(currentForegroundPackage)) {
                        if (event.repeatCount == 0) {
                            passThroughKeyDownActive = true
                            val maxV = VolumeMath.getMaxMediaStep(audioManager)
                            val cur = VolumeMath.getCurrentMediaStep(audioManager)
                            val estRatio = VolumeMath.stepToRatio((cur + 1).coerceIn(0, maxV), maxV)
                            showVisualSyncedForVolumeKey(isUp = true, estimatedRatio = estRatio, isFirstPress = true)
                            mainHandler.postDelayed({
                                val realMax = VolumeMath.getMaxMediaStep(audioManager)
                                val realCur = VolumeMath.getCurrentMediaStep(audioManager)
                                lastKnownMediaStep = realCur
                                visualView?.setVolumeExternal(VolumeMath.stepToRatio(realCur, realMax))
                            }, 45L)
                        }
                        return@safeRun false
                    }

                    if (event.repeatCount == 0) {
                        mainHandler.removeCallbacks(keyRepeatRunnable)
                        mainHandler.removeCallbacks(heldWatchdogRunnable)
                        heldKeyDir = if (isUp) 1 else -1
                        holdStartedMs = SystemClock.uptimeMillis()
                        performVolumeKeyStep(isUp = isUp, isFirstPress = true)
                        // Yumuşak kademeli tekrar: ilk 420 ms sonra başlar, asla taramalı tüfek gibi fırlamaz
                        mainHandler.postDelayed(keyRepeatRunnable, 420L)
                        mainHandler.postDelayed(heldWatchdogRunnable, 560L)
                    }
                    true
                }
                KeyEvent.ACTION_UP -> {
                    if (isUp && passThroughKeyDownActive) {
                        passThroughKeyDownActive = false
                        visualView?.onVolumeKeyReleased()
                        return@safeRun false
                    }
                    heldKeyDir = 0
                    mainHandler.removeCallbacks(keyRepeatRunnable)
                    mainHandler.removeCallbacks(heldWatchdogRunnable)
                    visualView?.onVolumeKeyReleased()
                    true
                }
                else -> true
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        val low = pkg.lowercase(Locale.US)
        if (low.contains("inputmethod") || low.contains("honeyboard") || low.contains("gboard")) return
        currentForegroundPackage = pkg
    }

    override fun onInterrupt() {
        heldKeyDir = 0
        passThroughKeyDownActive = false
        mainHandler.removeCallbacks(keyRepeatRunnable)
        mainHandler.removeCallbacks(heldWatchdogRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        closeMenuOverlayImmediate()
        visualView?.hideImmediately()
        parkTouchProxy()
    }

    override fun onDestroy() {
        heldKeyDir = 0
        passThroughKeyDownActive = false
        mainHandler.removeCallbacks(keyRepeatRunnable)
        mainHandler.removeCallbacks(heldWatchdogRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        DiagnosticEngine.safeRunUnit("ServiceDestroy", countRecovery = false) {
            if (headsetCallbackRegistered) {
                audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
                headsetCallbackRegistered = false
            }
            if (receiversRegistered) {
                unregisterReceiver(systemReceiver)
                receiversRegistered = false
            }
            closeMenuOverlayImmediate()
            if (touchProxyAttached && touchProxyView != null) {
                windowManager.removeViewImmediate(touchProxyView)
                touchProxyAttached = false
            }
            if (visualAttached && visualView != null) {
                windowManager.removeViewImmediate(visualView)
                visualAttached = false
            }
            visualView?.release()
            visualView = null
            touchProxyView = null
            eqController.release()
            btController.release()
        }
        super.onDestroy()
    }
}

// ============================================================================
// 9. CANLI ÖNİZLEME (ÜÇ MOD + GECE MODU + SİMSİYAH DAMLA)
// ============================================================================

class BarPreviewView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val renderer = IconAndGlassRenderer(context)
    private val rect = RectF()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cfg: PrefsConfig = PrefsConfig()

    fun update(newCfg: PrefsConfig) {
        cfg = newCfg
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        bgPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(Color.rgb(24, 34, 58), Color.rgb(42, 34, 64), Color.rgb(20, 48, 62)),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(0f, 0f, w, h, 18f * density, 18f * density, bgPaint)

        val highQ = cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS && !DiagnosticEngine.isSafeFallbackActive()
        val dimFactor = NightModeHelper.resolveDimFactor(cfg)
        val bw = 44f * density
        val bh = (h * 0.76f).coerceAtMost(124f * density)
        val gap = 20f * density
        val startX = w * 0.5f - (bw * 1.5f + gap)
        val top = (h - bh) * 0.5f

        if (cfg.dropsEnabled && highQ) {
            renderer.drawBlackEdgeDroplet(
                canvas, w, h, cfg.overlaySide, h * 0.45f,
                cfg.dropExtensionDp * density * 0.85f, bh * 0.34f, 1f, cfg.dropContourEnabled
            )
        }

        listOf(
            Triple(0.76f, AudioManager.RINGER_MODE_NORMAL, cfg.iconNormalColor),
            Triple(0.48f, AudioManager.RINGER_MODE_VIBRATE, cfg.iconVibrateColor),
            Triple(0.0f, AudioManager.RINGER_MODE_SILENT, cfg.iconSilentColor)
        ).forEachIndexed { idx, (ratio, mode, iconCol) ->
            val left = startX + idx * (bw + gap)
            rect.set(left, top, left + bw, top + bh)
            renderer.drawLiquidGlassBar(
                canvas, rect, min(bw, bh) * cfg.cornerRadiusRatio, ratio, cfg, 1f, 0.45f, highQ,
                drawFill = true, horizontal = false, dimFactor = dimFactor
            )
            val finalIconCol = if (dimFactor < 0.99f) ColorHelper.blend(Color.BLACK, iconCol, dimFactor) else iconCol
            renderer.drawSoftSpeakerIcon(
                canvas, rect.centerX(), rect.bottom - bw * 0.46f,
                bw * 0.42f, ratio, mode, finalIconCol, 1f
            )
        }
    }

    override fun onDetachedFromWindow() {
        renderer.release()
        super.onDetachedFromWindow()
    }
}

// ============================================================================
// 10. SADE, KULLANICI DOSTU, MATERIAL 3 KOYU 4-SEKMELİ ANA UYGULAMA
// ============================================================================

class MainActivity : Activity() {

    private val density by lazy { resources.displayMetrics.density }
    private lateinit var cfg: PrefsConfig
    private var activeTab = 0

    private lateinit var rootContainer: LinearLayout
    private lateinit var contentHost: LinearLayout
    private lateinit var bottomNavHost: LinearLayout
    private var previewView: BarPreviewView? = null
    private var tempEqController: RealEqualizerController? = null

    private var showAdvancedSizes = false
    private var showAdvancedPhysics = false
    private var showEqDetails = false

    private val bgColor = Color.rgb(14, 17, 23)
    private val cardColor = Color.rgb(24, 29, 38)
    private val cardStroke = Color.rgb(42, 51, 66)
    private val accentBlue = Color.rgb(10, 132, 255)
    private val textPrimary = Color.rgb(244, 247, 255)
    private val textSecondary = Color.rgb(162, 176, 200)

    private fun dp(v: Float): Int = (v * density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticEngine.install(this)
        DiagnosticEngine.markBootStart(this)
        try {
            cfg = PrefsStore.load(this)
            applyWindowStyle()
            buildRootUi()
            DiagnosticEngine.markBootSuccess(this)
        } catch (t: Throwable) {
            DiagnosticEngine.log(DiagLevel.CRASH, "MainActivity", "Açılış hatası: ${t.message}", t)
            renderEmergencyUi(t)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::rootContainer.isInitialized && activeTab == 0) {
            renderActiveTab()
        }
    }

    private fun applyWindowStyle() {
        DiagnosticEngine.safeRunUnit("UiWindow", countRecovery = false) {
            window.statusBarColor = bgColor
            window.navigationBarColor = Color.rgb(18, 22, 30)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cfg.uiBackdropBlurEnabled) {
                window.setBackgroundBlurRadius(dp(24f))
            }
        }
    }

    private fun cardBg(color: Int = cardColor, stroke: Int = cardStroke, radiusDp: Float = 20f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
            setStroke(dp(1f), stroke)
        }

    private fun renderEmergencyUi(t: Throwable) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(20f), dp(52f), dp(20f), dp(24f))
        }
        box.addView(TextView(this).apply {
            text = "Uygulama Güvenli Kurtarma Modunda"
            setTextColor(Color.rgb(255, 130, 120))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = "Bir açılış sorunu yakalandı (${t.javaClass.simpleName}). Ayarları sıfırlayabilir veya destek raporunu kopyalayabilirsin."
            setTextColor(textSecondary)
            setPadding(0, dp(10f), 0, dp(18f))
        })
        addPrimaryButton(box, "Ayarları Sıfırla ve Yeniden Aç", accentBlue) {
            PrefsStore.resetAll(this)
            DiagnosticEngine.clearSafeFallback(this)
            recreate()
        }
        addSecondaryButton(box, "Destek Raporunu Kopyala") {
            copyTextToClipboard("Destek Raporu", DiagnosticEngine.buildReport(this))
        }
        setContentView(box)
    }

    private fun buildRootUi() {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
        }

        val fallbackTop = resources.getIdentifier("status_bar_height", "dimen", "android").let {
            if (it > 0) resources.getDimensionPixelSize(it) else dp(32f)
        }
        val fallbackBottom = resources.getIdentifier("navigation_bar_height", "dimen", "android").let {
            if (it > 0) resources.getDimensionPixelSize(it) else dp(16f)
        }
        rootContainer.setPadding(0, fallbackTop, 0, fallbackBottom)
        rootContainer.setOnApplyWindowInsetsListener { v, insets ->
            val (top, bot) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                sys.top to sys.bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            v.setPadding(0, max(top, fallbackTop / 2), 0, max(bot, 0))
            insets
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18f), dp(14f), dp(18f), dp(10f))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "iOS Volume"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Sade, akıcı ve tamamen özelleştirilebilir"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        topBar.addView(titleCol)
        topBar.addView(TextView(this).apply {
            text = "Test Et"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(15f), dp(9f), dp(15f), dp(9f))
            background = cardBg(accentBlue, Color.rgb(74, 168, 255), 14f)
            setOnClickListener { sendServiceAction(VolumeAccessibilityService.ACTION_PREVIEW_CAPSULE) }
        })
        rootContainer.addView(topBar)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(4f), dp(16f), dp(20f))
        }
        scroll.addView(contentHost)
        rootContainer.addView(scroll)

        rootContainer.addView(View(this).apply {
            setBackgroundColor(cardStroke)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1f))
        })

        bottomNavHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(18, 22, 30))
            setPadding(dp(8f), dp(8f), dp(8f), dp(10f))
        }
        rootContainer.addView(bottomNavHost)

        renderBottomNav()
        renderActiveTab()
        setContentView(rootContainer)
    }

    private fun renderBottomNav() {
        bottomNavHost.removeAllViews()
        val tabs = listOf("Başlangıç", "Tasarım", "Hareket", "Ayarlar")
        tabs.forEachIndexed { idx, label ->
            val active = idx == activeTab
            bottomNavHost.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (active) Color.WHITE else textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
                background = if (active) {
                    cardBg(Color.rgb(22, 50, 86), Color.rgb(66, 152, 248), 14f)
                } else null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(4f)
                }
                setOnClickListener {
                    activeTab = idx
                    renderBottomNav()
                    renderActiveTab()
                }
            })
        }
    }

    private fun updateCfg(newCfg: PrefsConfig, immediate: Boolean = false) {
        cfg = newCfg
        PrefsStore.save(this, newCfg, immediate)
        previewView?.update(newCfg)
    }

    private fun renderActiveTab() {
        contentHost.removeAllViews()
        previewView = null
        when (activeTab) {
            0 -> buildHomeTab()
            1 -> buildDesignTab()
            2 -> buildMotionTab()
            3 -> buildSettingsTab()
        }
    }

    private fun addCard(title: String, desc: String? = null): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(15f), dp(16f), dp(15f))
            background = cardBg()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12f)
            }
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        if (!desc.isNullOrBlank()) {
            card.addView(TextView(this).apply {
                text = desc
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(3f), 0, dp(10f))
            })
        } else {
            card.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(1, dp(8f))
            })
        }
        contentHost.addView(card)
        return card
    }

    private fun addPrimaryButton(parent: LinearLayout, label: String, color: Int, onClick: () -> Unit) {
        parent.addView(TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = cardBg(color, ColorHelper.blend(color, Color.WHITE, 0.25f), 14f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
            setOnClickListener { onClick() }
        })
    }

    private fun addSecondaryButton(parent: LinearLayout, label: String, onClick: () -> Unit) {
        parent.addView(TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
            background = cardBg(Color.rgb(34, 41, 54), Color.rgb(58, 70, 90), 13f)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
            setOnClickListener { onClick() }
        })
    }

    private fun addSwitchRow(card: LinearLayout, title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7f), 0, dp(7f))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(12f)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f)
        })
        col.addView(TextView(this).apply {
            text = desc
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.4f)
        })
        row.addView(col)
        row.addView(ModernSwitchView(this, checked).apply { onCheckedChange = onChange })
        card.addView(row)
    }

    private fun addSliderRow(
        card: LinearLayout,
        title: String,
        desc: String,
        value: Float,
        minV: Float,
        maxV: Float,
        fmt: (Float) -> String,
        onChange: (Float) -> Unit
    ) {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5f), 0, dp(6f))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(TextView(this).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valTv = TextView(this).apply {
            text = fmt(value)
            setTextColor(Color.rgb(112, 184, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.DEFAULT_BOLD
        }
        top.addView(valTv)
        wrap.addView(top)
        wrap.addView(TextView(this).apply {
            text = desc
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(1f), 0, dp(4f))
        })
        val steps = 1000
        wrap.addView(SeekBar(this).apply {
            max = steps
            progress = (((value - minV) / (maxV - minV)) * steps).roundToInt().coerceIn(0, steps)
            progressTintList = ColorStateList.valueOf(accentBlue)
            progressBackgroundTintList = ColorStateList.valueOf(Color.rgb(50, 60, 78))
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minV + (p / steps.toFloat()) * (maxV - minV)
                    valTv.text = fmt(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        card.addView(wrap)
    }

    // Nullable güvenli `selected: T?` -> null geçirildiğinde derleme hatası vermez!
    private fun <T> addOptionGrid(
        card: LinearLayout,
        options: List<T>,
        selected: T?,
        labelOf: (T) -> String,
        descOf: (T) -> String,
        onSelect: (T) -> Unit
    ) {
        var i = 0
        while (i < options.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(8f)
                }
            }
            for (c in 0..1) {
                val idx = i + c
                if (idx < options.size) {
                    val item = options[idx]
                    val active = selected != null && item == selected
                    val box = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(11f), dp(10f), dp(11f), dp(10f))
                        background = if (active) {
                            cardBg(Color.rgb(22, 50, 86), Color.rgb(74, 162, 255), 14f)
                        } else {
                            cardBg(Color.rgb(31, 38, 50), Color.rgb(48, 58, 76), 14f)
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                            if (c == 1) leftMargin = dp(8f)
                        }
                        setOnClickListener {
                            onSelect(item)
                            renderActiveTab()
                        }
                    }
                    box.addView(TextView(this).apply {
                        text = labelOf(item)
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.6f)
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    box.addView(TextView(this).apply {
                        text = descOf(item)
                        setTextColor(if (active) Color.rgb(198, 224, 255) else textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setPadding(0, dp(2f), 0, 0)
                    })
                    row.addView(box)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(8f) }
                    })
                }
            }
            card.addView(row)
            i += 2
        }
    }

    private fun addColorRow(
        card: LinearLayout,
        title: String,
        desc: String,
        color: Int,
        alpha: Float?,
        defaultColor: Int,
        defaultAlpha: Float?,
        onPicked: (Int, Float) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7f), 0, dp(7f))
        }
        row.addView(View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorHelper.withAlpha(color, alpha ?: 1f))
                setStroke(dp(1.5f), Color.argb(190, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(12f) }
        })
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        })
        val extra = if (alpha != null) " • %${(alpha * 100f).roundToInt()}" else ""
        col.addView(TextView(this).apply {
            text = "$desc (${ColorHelper.toHexRgb(color)}$extra)"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        row.addView(col)
        row.addView(TextView(this).apply {
            text = "Değiştir"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            background = cardBg(Color.rgb(38, 46, 62), Color.rgb(68, 82, 106), 11f)
            setOnClickListener {
                openColorDialog(title, color, alpha, defaultColor, defaultAlpha) { newC, newA ->
                    onPicked(newC, newA)
                    renderActiveTab()
                }
            }
        })
        card.addView(row)
    }

    private fun openColorDialog(
        title: String,
        initialColor: Int,
        initialAlpha: Float?,
        defaultColor: Int,
        defaultAlpha: Float?,
        onSave: (Int, Float) -> Unit
    ) {
        var curColor = ColorHelper.opaque(initialColor)
        var curAlpha = initialAlpha ?: 1f

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(14f))
            background = cardBg(Color.rgb(22, 27, 36), Color.rgb(58, 70, 92), 22f)
        }
        box.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val infoTv = TextView(this).apply {
            text = "${ColorHelper.toHexRgb(curColor)} • %${(curAlpha * 100f).roundToInt()} opaklık"
            setTextColor(Color.rgb(154, 200, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2f), 0, dp(8f))
        }
        val swatch = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30f)).apply {
                bottomMargin = dp(8f)
            }
            background = cardBg(ColorHelper.withAlpha(curColor, curAlpha), Color.argb(90, 255, 255, 255), 10f)
        }
        fun refresh() {
            swatch.background = cardBg(ColorHelper.withAlpha(curColor, curAlpha), Color.argb(90, 255, 255, 255), 10f)
            infoTv.text = "${ColorHelper.toHexRgb(curColor)} • %${(curAlpha * 100f).roundToInt()} opaklık"
        }

        val wheel = ColorWheelPickerView(this, curColor) { picked ->
            curColor = picked
            refresh()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(210f))
        }
        val brightSeek = SeekBar(this).apply {
            max = 1000
            progress = (wheel.getCurrentBrightness() * 1000f).roundToInt()
            progressTintList = ColorStateList.valueOf(accentBlue)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) wheel.setValueBrightness(p / 1000f)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        box.addView(infoTv)
        box.addView(swatch)
        box.addView(wheel)
        box.addView(TextView(this).apply {
            text = "Koyuluk / Parlaklık"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8f), 0, dp(2f))
        })
        box.addView(brightSeek)

        var alphaSeek: SeekBar? = null
        if (initialAlpha != null) {
            box.addView(TextView(this).apply {
                text = "Opaklık / Şeffaflık"
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(8f), 0, dp(2f))
            })
            alphaSeek = SeekBar(this).apply {
                max = 840
                progress = ((curAlpha - 0.16f) * 1000f).roundToInt().coerceIn(0, 840)
                progressTintList = ColorStateList.valueOf(accentBlue)
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        curAlpha = (0.16f + p / 1000f).coerceIn(0.16f, 1f)
                        refresh()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            box.addView(alphaSeek)
        }

        val dialog = AlertDialog.Builder(this).setView(box).create()
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })

        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12f), 0, 0)
        }
        btns.addView(TextView(this).apply {
            text = "Sıfırla"
            setTextColor(Color.rgb(255, 202, 100))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
            setOnClickListener {
                curColor = defaultColor
                curAlpha = defaultAlpha ?: 1f
                wheel.setColorDirect(curColor)
                brightSeek.progress = (wheel.getCurrentBrightness() * 1000f).roundToInt()
                alphaSeek?.progress = ((curAlpha - 0.16f) * 1000f).roundToInt().coerceIn(0, 840)
                refresh()
            }
        })
        btns.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        btns.addView(TextView(this).apply {
            text = "İptal"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            setOnClickListener { dialog.dismiss() }
        })
        btns.addView(TextView(this).apply {
            text = "Uygula"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            background = cardBg(accentBlue, Color.rgb(92, 178, 255), 12f)
            setOnClickListener {
                onSave(curColor, curAlpha)
                dialog.dismiss()
            }
        })
        box.addView(btns)
        dialog.show()
    }

    // ---- 4 SADE SEKME ----

    private fun buildHomeTab() {
        val enabled = isAccessibilityServiceEnabled()
        val statusCard = addCard(
            if (enabled) "Servis Aktif ✓" else "Servis Henüz Kapalı",
            if (enabled) "Ana ekranda, oyunlarda ve yatay modda anında açılır." else "Fiziksel ses tuşlarını yakalayabilmek için erişilebilirlik iznini açman gerekiyor."
        )
        if (!enabled) {
            addPrimaryButton(statusCard, "Erişilebilirlik Ayarlarını Aç", Color.rgb(255, 149, 0)) {
                SystemShortcuts.openAccessibilitySettings(this)
            }
        }
        val testActions = listOf(
            "Kapsül" to VolumeAccessibilityService.ACTION_PREVIEW_CAPSULE,
            "İnce Şerit" to VolumeAccessibilityService.ACTION_PREVIEW_SLIM,
            "Kompakt Menü" to VolumeAccessibilityService.ACTION_PREVIEW_MENU,
            "Yatay Şerit" to VolumeAccessibilityService.ACTION_PREVIEW_LANDSCAPE
        )
        var r = 0
        while (r < testActions.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            }
            for (c in 0..1) {
                val (label, act) = testActions[r + c]
                row.addView(TextView(this).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
                    background = cardBg(Color.rgb(34, 41, 54), Color.rgb(58, 70, 90), 12f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (c == 1) leftMargin = dp(7f)
                    }
                    setOnClickListener { sendServiceAction(act) }
                })
            }
            statusCard.addView(row)
            r += 2
        }

        val previewCard = addCard(
            "Canlı Önizleme",
            "Siyah damla, mod renkleri ve gece kısma anında yansır."
        )
        val pv = BarPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(152f))
            update(cfg)
        }
        previewView = pv
        previewCard.addView(pv)

        val presetsCard = addCard(
            "Hazır Görünüm Paketleri",
            "Birbiriyle çakışmayan dengeli ayarlar. Mod ikon renklerin değişmez."
        )
        addOptionGrid(
            presetsCard,
            VisualThemePreset.values().toList(),
            null,
            { it.label },
            { it.desc }
        ) { chosen ->
            updateCfg(cfg.applyVisualPreset(chosen), immediate = true)
            Toast.makeText(this, "${chosen.label} uygulandı", Toast.LENGTH_SHORT).show()
        }

        val posCard = addCard("Konum")
        val sideRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        OverlaySide.values().forEachIndexed { idx, side ->
            val active = cfg.overlaySide == side
            sideRow.addView(TextView(this).apply {
                text = side.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(8f), dp(11f), dp(8f), dp(11f))
                background = if (active) {
                    cardBg(Color.rgb(22, 50, 86), Color.rgb(74, 162, 255), 13f)
                } else {
                    cardBg(Color.rgb(31, 38, 50), Color.rgb(48, 58, 76), 13f)
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(8f)
                }
                setOnClickListener {
                    updateCfg(cfg.copy(overlaySide = side), immediate = true)
                    renderActiveTab()
                }
            })
        }
        posCard.addView(sideRow)
        addSliderRow(posCard, "Dikey Yükseklik", "Saat/bildirim çubuğuna çarpmayacak güvenli aralık.", cfg.verticalPositionRatio, 0.18f, 0.76f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(verticalPositionRatio = it))
        }
    }

    private fun buildDesignTab() {
        val pvCard = addCard("Önizleme")
        val pv = BarPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(132f))
            update(cfg)
        }
        previewView = pv
        pvCard.addView(pv)

        val d = PrefsConfig()
        val colorsCard = addCard("Bar Renkleri", "Tam renk çemberi, koyuluk ve şeffaflık.")
        addColorRow(colorsCard, "Gövde Rengi", "Camın zemini", cfg.barBodyColor, cfg.barBodyAlpha, d.barBodyColor, d.barBodyAlpha) { c, a ->
            updateCfg(cfg.copy(barBodyColor = c, barBodyAlpha = a))
        }
        addColorRow(colorsCard, "Dolgu Rengi", "Ses seviyesi sütunu", cfg.fillColor, cfg.fillAlpha, d.fillColor, d.fillAlpha) { c, a ->
            updateCfg(cfg.copy(fillColor = c, fillAlpha = a))
        }
        addSwitchRow(colorsCard, "Otomatik Okunurluk Koruması", "Zemin ve dolgu aynı ton olursa kontrasta çeker.", cfg.autoContrastGuard) {
            updateCfg(cfg.copy(autoContrastGuard = it))
        }

        val iconCard = addCard("Mod İkon Renkleri", "Hiçbir tema veya paket bu üç rengi değiştiremez.")
        addColorRow(iconCard, "Sesli Mod", "Varsayılan Mavi", cfg.iconNormalColor, null, PrefsConfig.DEFAULT_ICON_NORMAL, null) { c, _ ->
            updateCfg(cfg.copy(iconNormalColor = c))
        }
        addColorRow(iconCard, "Titreşim Modu", "Varsayılan Sarı", cfg.iconVibrateColor, null, PrefsConfig.DEFAULT_ICON_VIBRATE, null) { c, _ ->
            updateCfg(cfg.copy(iconVibrateColor = c))
        }
        addColorRow(iconCard, "Sessiz Mod", "Varsayılan Kırmızı", cfg.iconSilentColor, null, PrefsConfig.DEFAULT_ICON_SILENT, null) { c, _ ->
            updateCfg(cfg.copy(iconSilentColor = c))
        }
        addSecondaryButton(iconCard, "Mod Renklerini Varsayılana Döndür") {
            updateCfg(cfg.resetModeIconColors(), immediate = true)
            renderActiveTab()
        }

        val nightActiveText = if (NightModeHelper.isNightActive(cfg)) "Şu an aktif" else "Saat aralığı dışında"
        val nightCard = addCard(
            "Gece Modu (İsteğe Bağlı)",
            "Seçili saatlerde dolgu ve kenar ışığı göz almamak için yumuşar ($nightActiveText)."
        )
        addSwitchRow(nightCard, "Otomatik Gece Kısma", "Varsayılan kapalıdır; karanlıkta açabilirsin.", cfg.nightModeEnabled) {
            updateCfg(cfg.copy(nightModeEnabled = it), immediate = true)
            renderActiveTab()
        }
        if (cfg.nightModeEnabled) {
            addSliderRow(nightCard, "Başlangıç Saati", "Gece kısmanın başlayacağı saat.", cfg.nightStartHour.toFloat(), 0f, 23f, { String.format(Locale.US, "%02d:00", it.roundToInt()) }) {
                updateCfg(cfg.copy(nightStartHour = it.roundToInt()))
            }
            addSliderRow(nightCard, "Bitiş Saati", "Normal parlaklığa döneceği saat.", cfg.nightEndHour.toFloat(), 0f, 23f, { String.format(Locale.US, "%02d:00", it.roundToInt()) }) {
                updateCfg(cfg.copy(nightEndHour = it.roundToInt()))
            }
            addSliderRow(nightCard, "Parlaklık Seviyesi", "Düşük değer daha mat ve sakin görünür.", cfg.nightDimFactor, 0.35f, 0.90f, { "%${(it * 100).roundToInt()}" }) {
                updateCfg(cfg.copy(nightDimFactor = it))
            }
        }

        val glassCard = addCard("Cam Görünümü", "Düşük yükle çalışan yumuşak cam katmanları.")
        addSliderRow(glassCard, "Buzlu Doku Yoğunluğu", "Yumuşak mat yüzey dokusu.", cfg.glassFrostedIntensity, 0f, 0.90f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(glassFrostedIntensity = it))
        }
        addSliderRow(glassCard, "Kenar Işığı", "Cam çerçevesindeki ince parlaklık.", cfg.blurEdgeHighlight, 0f, 1f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(blurEdgeHighlight = it))
        }
        addSliderRow(glassCard, "İnce Kum Dokusu", "Hafif yüzey gren efekti.", cfg.glassGrainIntensity, 0f, 0.35f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(glassGrainIntensity = it))
        }
        addSwitchRow(glassCard, "Kayan Işık Yansıması", "Ses değişirken cam üzerinde hafif parlama gezer.", cfg.glassSheenEnabled) {
            updateCfg(cfg.copy(glassSheenEnabled = it))
        }
        addSwitchRow(glassCard, "Uç Uyarısı (%0 ve %100)", "Sessizde hafif sönme, maksimumda üst parlama.", cfg.thresholdFeedbackEnabled) {
            updateCfg(cfg.copy(thresholdFeedbackEnabled = it))
        }
        addSliderRow(glassCard, "Köşe Yuvarlaklığı", "0.50 değeri tam kapsül formudur.", cfg.cornerRadiusRatio, 0.18f, 0.50f, { String.format(Locale.US, "%.2f", it) }) {
            updateCfg(cfg.copy(cornerRadiusRatio = it))
        }

        val sizeCard = addCard("Detaylı Ölçüler")
        addSecondaryButton(sizeCard, if (showAdvancedSizes) "Ölçü Ayarlarını Gizle ▲" else "Kapsül, İnce Şerit & Yatay Boyutları Göster ▼") {
            showAdvancedSizes = !showAdvancedSizes
            renderActiveTab()
        }
        if (showAdvancedSizes) {
            addSliderRow(sizeCard, "Kapsül Genişliği", "İlk açılan kalın bar genişliği.", cfg.capsuleWidthDp, 42f, 78f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(capsuleWidthDp = it))
            }
            addSliderRow(sizeCard, "Kapsül Yüksekliği", "Kalın bar boyu.", cfg.capsuleHeightDp, 128f, 232f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(capsuleHeightDp = it))
            }
            addSliderRow(sizeCard, "İnce Şerit Genişliği", "Sadece bu dar alan tıklanabilir olur.", cfg.slimWidthDp, 8f, 22f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(slimWidthDp = it))
            }
            addSliderRow(sizeCard, "İnce Şerit Yüksekliği", "Dikey ince bar boyu.", cfg.slimHeightDp, 144f, 260f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(slimHeightDp = it))
            }
            addSliderRow(sizeCard, "Yatay Şerit Uzunluğu", "Oyun ve videoda üst ortada çıkan yatay çizgi.", cfg.landscapeWidthDp, 128f, 280f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(landscapeWidthDp = it))
            }
            addSliderRow(sizeCard, "Yatay Şerit Kalınlığı", "Üst yatay çizgi kalınlığı.", cfg.landscapeHeightDp, 8f, 18f, { "${it.roundToInt()} dp" }) {
                updateCfg(cfg.copy(landscapeHeightDp = it))
            }
        }
    }

    private fun buildMotionTab() {
        val feelCard = addCard("His Profili", "Tek dokunuşla uyumlu yay ve esneme dengesi.")
        addOptionGrid(
            feelCard,
            SpringPreset.values().toList(),
            cfg.springPreset,
            { it.label },
            { it.desc }
        ) { preset ->
            updateCfg(cfg.applySpringPreset(preset), immediate = true)
        }

        val styleCard = addCard("Giriş ve Kapanış", "Kapsül bekleme kuralını temalar bozamaz.")
        styleCard.addView(TextView(this).apply {
            text = "Açılış Stili"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(6f))
        })
        addOptionGrid(styleCard, EntryStyle.values().toList(), cfg.entryStyle, { it.label }, { it.desc }) {
            updateCfg(cfg.copy(entryStyle = it), immediate = true)
        }
        styleCard.addView(TextView(this).apply {
            text = "Kapanış Stili"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(12f), 0, dp(6f))
        })
        addOptionGrid(styleCard, ExitStyle.values().toList(), cfg.exitStyle, { it.label }, { it.desc }) {
            updateCfg(cfg.copy(exitStyle = it), immediate = true)
        }

        val interactCard = addCard("Dokunuş ve Kapanış Davranışı")
        addSwitchRow(interactCard, "Manyetik Uç Tutunma (%0 / %100)", "Sürüklerken alt ve üst uçlarda hafif tık diye oturur.", cfg.magneticSnapEnabled) {
            updateCfg(cfg.copy(magneticSnapEnabled = it))
        }
        addSwitchRow(interactCard, "Dışarı Dokununca Kapat", "Ses barı açıkken ekranın başka yerine dokununca kapanır.", cfg.outsideTouchDismissEnabled) {
            updateCfg(cfg.copy(outsideTouchDismissEnabled = it))
        }
        addSwitchRow(interactCard, "İkona Tek Dokunuşla Mod Değiştir", "Kapsüldeki hoparlöre dokununca Sesli/Titreşim/Sessiz döner.", cfg.singleTapIconCycleMode) {
            updateCfg(cfg.copy(singleTapIconCycleMode = it))
        }

        val dropCard = addCard("Siyah Damla Efekti", "Rengi her zaman simsiyah (#000000) kalır, temayla değişmez.")
        addSwitchRow(dropCard, "Kenar Damlası ve Ters İtme", "Basılı tuttuğunda damla barı kenardan uzaklaştırıp sabit bekler.", cfg.dropsEnabled) {
            updateCfg(cfg.copy(dropsEnabled = it))
        }
        addSwitchRow(dropCard, "Damla Kenar Çizgisi (Kontür)", "İnce beyaz dış kontür; temiz görünüm için kapalı önerilir.", cfg.dropContourEnabled) {
            updateCfg(cfg.copy(dropContourEnabled = it))
        }
        addSliderRow(dropCard, "Damla Boyu", "Kenardan çıkma mesafesi.", cfg.dropExtensionDp, 4f, 28f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(dropExtensionDp = it))
        }
        addSliderRow(dropCard, "İtme Mesafesi", "Barı karşı yöne ne kadar iteceği.", cfg.dropPushForceDp, 0f, 22f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(dropPushForceDp = it))
        }

        val timeCard = addCard("Bekleme Süreleri")
        addSliderRow(timeCard, "Kapsül Kapanma Süresi", "Tuşa basılmazsa ince şeride geçmeden kapanır.", cfg.capsuleIdleTimeoutMs.toFloat(), 700f, 6000f, { "${it.roundToInt()} ms" }) {
            updateCfg(cfg.copy(capsuleIdleTimeoutMs = it.roundToLong()))
        }
        addSliderRow(timeCard, "İnce Şerit Kapanma Süresi", "İnce şerit ve yatay çizgi boşta kaldığında kapanır.", cfg.slimIdleTimeoutMs.toFloat(), 900f, 7000f, { "${it.roundToInt()} ms" }) {
            updateCfg(cfg.copy(slimIdleTimeoutMs = it.roundToLong()))
        }

        val advCard = addCard("İnce Fizik Ayarları", "Sadece ince ayar yapmak istersen aç.")
        addSecondaryButton(advCard, if (showAdvancedPhysics) "İnce Ayarları Gizle ▲" else "Esneme, Yay ve 3B Eğimi Göster ▼") {
            showAdvancedPhysics = !showAdvancedPhysics
            renderActiveTab()
        }
        if (showAdvancedPhysics) {
            addSwitchRow(advCard, "Yukarı / Aşağı Lastik Esneme", "Ses artırıp kısarken uçlardan belirgin esner.", cfg.stretchEnabled) {
                updateCfg(cfg.copy(stretchEnabled = it))
            }
            addSliderRow(advCard, "Esneme Gücü", "Yukarı/aşağı uzama miktarı.", cfg.stretchIntensity, 0f, 1.5f, { String.format(Locale.US, "%.2f", it) }) {
                updateCfg(cfg.copy(stretchIntensity = it))
            }
            addSliderRow(advCard, "Hız Hassasiyeti", "Hızlı kaydırmaya ne kadar esneyeceği.", cfg.directionalStretchSensitivity, 0.3f, 2.0f, { String.format(Locale.US, "%.2fx", it) }) {
                updateCfg(cfg.copy(directionalStretchSensitivity = it))
            }
            addSliderRow(advCard, "Yay Sertliği", "Yüksek = daha seri tepki.", cfg.springStiffness, 140f, 760f, { "${it.roundToInt()}" }) {
                updateCfg(cfg.copy(springStiffness = it))
            }
            addSliderRow(advCard, "Yay Sönümlemesi", "Düşük = daha çok yaylanma.", cfg.springDamping, 10f, 52f, { "${it.roundToInt()}" }) {
                updateCfg(cfg.copy(springDamping = it))
            }
            addSliderRow(advCard, "Genel Hız", "Tüm animasyonların hızı.", cfg.animationSpeedMultiplier, 0.5f, 1.9f, { String.format(Locale.US, "%.2fx", it) }) {
                updateCfg(cfg.copy(animationSpeedMultiplier = it))
            }
            addSwitchRow(advCard, "3B Hafif Eğim", "Lastik esnemeyi sade tutmak için varsayılan kapalıdır.", cfg.perspectiveEnabled) {
                updateCfg(cfg.copy(perspectiveEnabled = it))
            }
            addSliderRow(advCard, "3B Eğim Açısı", "En fazla eğim derecesi.", cfg.perspectiveAngleDeg, 0f, 24f, { "${it.roundToInt()}°" }) {
                updateCfg(cfg.copy(perspectiveAngleDeg = it))
            }
        }
    }

    private fun buildSettingsTab() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val steps = VolumeMath.getMaxMediaStep(am)
        val soundCard = addCard(
            "Hassas Ses ve Kısayollar",
            "Cihazın şu an $steps medya adımı kullanıyor. Basılı tutma hızı kademeli ivmeyle dengelidir."
        )
        addSwitchRow(soundCard, "Akıcı Dolgu Takibi", "Adımlar arasında takılmadan yumuşak kayar.", cfg.smoothVisualTracking) {
            updateCfg(cfg.copy(smoothVisualTracking = it))
        }
        addSwitchRow(soundCard, "Dokunsal Titreşim", "Her gerçek ses adımında hafif tık hissi.", cfg.hapticTickEnabled) {
            updateCfg(cfg.copy(hapticTickEnabled = it))
        }
        addSecondaryButton(soundCard, "Samsung Sound Assistant'ı Aç") { SystemShortcuts.openSoundAssistant(this) }
        addSecondaryButton(soundCard, "Bluetooth / Ses Çıkış Ayarları") { SystemShortcuts.openBluetoothPanel(this) }
        addSecondaryButton(soundCard, "Samsung Ekolayzır / Dolby Ayarları") { SystemShortcuts.openSamsungEqualizer(this) }

        // Bluetooth / Kablolu kulaklık ses hafızası
        val btMemCard = addCard(
            "Kulaklık Ses Hafızası",
            "Kulaklık (Bluetooth veya kablolu) takınca güvenli seviyeye çeker, çıkarınca hoparlör sesini geri yükler."
        )
        addSwitchRow(btMemCard, "Otomatik Kulaklık Seviyesi", "Varsayılan kapalıdır; açtığında ses geçişini korur.", cfg.btVolumeMemoryEnabled) {
            updateCfg(cfg.copy(btVolumeMemoryEnabled = it), immediate = true)
            renderActiveTab()
        }
        if (cfg.btVolumeMemoryEnabled) {
            addSliderRow(btMemCard, "Kulaklık Başlangıç Seviyesi", "Kulaklık bağlandığında ayarlanacak seviye.", cfg.headsetSafeVolumeRatio, 0.10f, 1.0f, { "%${(it * 100).roundToInt()}" }) {
                updateCfg(cfg.copy(headsetSafeVolumeRatio = it))
            }
        }

        // Uygulama bazlı ses tuşu geçişi (Instagram Reels sessizden çıkma!)
        val passCard = addCard(
            "Uygulama Uyumluluğu (Instagram / TikTok)",
            "Listelenen uygulamalarda Ses Aç tuşu uygulamaya da iletilir; böylece sessiz başlayan Reels/videolar sesli moda geçer."
        )
        addSwitchRow(passCard, "Ses Aç Tuşunu İlet", "Yalnızca listedeki uygulamalar açıkken aktif olur.", cfg.appPassThroughEnabled) {
            updateCfg(cfg.copy(appPassThroughEnabled = it), immediate = true)
            renderActiveTab()
        }
        passCard.addView(TextView(this).apply {
            text = "Aktif paketler: ${cfg.passThroughPackages.joinToString(", ").ifEmpty { "Liste boş" }}"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setPadding(0, dp(4f), 0, dp(4f))
        })
        addSecondaryButton(passCard, "Uygulama Listesini Düzenle") {
            openPassThroughPackagesDialog()
        }

        val eqCard = addCard(
            "Uygulama İçi Ekolayzır (İsteğe Bağlı)",
            "Bazı Android sürümleri genel EQ'yu kısıtlar; sorunsuz çözüm için üstteki Samsung EQ kısayolunu öneririz."
        )
        addSecondaryButton(eqCard, if (showEqDetails) "EQ Bölümünü Gizle ▲" else "İsteğe Bağlı 5-Bant EQ'yu Aç ▼") {
            showEqDetails = !showEqDetails
            renderActiveTab()
        }
        if (showEqDetails) {
            val eq = tempEqController ?: RealEqualizerController().also { tempEqController = it }
            eq.attachAndApply(cfg)
            addSwitchRow(eqCard, "Ekolayzırı Aç", eq.getStatusText(), cfg.eqEnabled) { checked ->
                val updated = cfg.copy(eqEnabled = checked)
                updateCfg(updated, immediate = true)
                eq.setEnabled(checked, updated)
                renderActiveTab()
            }
            if (eq.isSupported()) {
                val labels = eq.getBandLabels()
                for (i in 0 until eq.getBandCount().coerceIn(1, 5)) {
                    val v = cfg.eqBandLevels.getOrElse(i) { 0f }
                    addSliderRow(eqCard, labels.getOrElse(i) { "Bant ${i + 1}" }, "Ses bandı dengesi", v, -1f, 1f, { String.format(Locale.US, "%+.0f%%", it * 100f) }) { nv ->
                        eq.setBandNormalized(i, nv)
                        val list = cfg.eqBandLevels.toMutableList()
                        while (list.size <= i) list.add(0f)
                        list[i] = nv
                        updateCfg(cfg.copy(eqBandLevels = list))
                    }
                }
            }
        }

        val perfCard = addCard("Performans")
        addOptionGrid(perfCard, RenderMode.values().toList(), cfg.renderMode, { it.label }, { it.desc }) { mode ->
            updateCfg(cfg.copy(renderMode = mode), immediate = true)
        }
        addSwitchRow(perfCard, "Ayar Ekranı Arka Plan Bulanıklığı", "Destekleyen cihazlarda ayar penceresini yumuşatır.", cfg.uiBackdropBlurEnabled) {
            updateCfg(cfg.copy(uiBackdropBlurEnabled = it), immediate = true)
            applyWindowStyle()
        }

        val backupCard = addCard(
            "Yedekleme ve Destek",
            "Güncellemelerde ayarların otomatik korunur. İstersen yedek alıp geri yükleyebilirsin."
        )
        addSecondaryButton(backupCard, "Ayarları Kopyala (JSON Yedeği)") {
            copyTextToClipboard("iOS Volume Yedek", PrefsStore.exportJson(cfg))
        }
        addSecondaryButton(backupCard, "Yedekten Geri Yükle") {
            openJsonImportDialog()
        }
        addSecondaryButton(backupCard, "Tüm Ayarları Sıfırla") {
            AlertDialog.Builder(this)
                .setTitle("Ayarlar sıfırlansın mı?")
                .setMessage("Tüm renk, hareket ve süre tercihleri varsayılan haline dönecek.")
                .setPositiveButton("Sıfırla") { _, _ ->
                    cfg = PrefsStore.resetAll(this)
                    renderActiveTab()
                }
                .setNegativeButton("İptal", null)
                .show()
        }
        if (DiagnosticEngine.isSafeFallbackActive()) {
            addPrimaryButton(backupCard, "Koruma Modunu Kapat (Cam Efektlerini Aç)", accentBlue) {
                DiagnosticEngine.clearSafeFallback(this)
                renderActiveTab()
            }
        }
        addSecondaryButton(backupCard, "Sorun Olursa Destek Raporu Kopyala") {
            copyTextToClipboard("Destek Raporu", DiagnosticEngine.buildReport(this))
        }
    }

    private fun openPassThroughPackagesDialog() {
        val input = EditText(this).apply {
            setText(cfg.passThroughPackages.joinToString("\n"))
            hint = "Her satıra bir paket adı yaz\nÖrn: com.instagram.android"
            setTextColor(Color.WHITE)
            setHintTextColor(textSecondary)
            minLines = 6
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = cardBg(Color.rgb(20, 24, 32), Color.rgb(66, 78, 98), 12f)
        }
        AlertDialog.Builder(this)
            .setTitle("Uyumlu Uygulama Paketleri")
            .setView(input)
            .setNeutralButton("Varsayılan") { _, _ ->
                updateCfg(cfg.copy(passThroughPackages = PrefsConfig.DEFAULT_PASSTHROUGH_PACKAGES), immediate = true)
                renderActiveTab()
            }
            .setPositiveButton("Kaydet") { _, _ ->
                val list = input.text?.toString().orEmpty()
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .toList()
                updateCfg(cfg.copy(passThroughPackages = list), immediate = true)
                renderActiveTab()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun openJsonImportDialog() {
        val input = EditText(this).apply {
            hint = "Kopyalanmış JSON yedeğini buraya yapıştır..."
            setTextColor(Color.WHITE)
            setHintTextColor(textSecondary)
            minLines = 5
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = cardBg(Color.rgb(20, 24, 32), Color.rgb(66, 78, 98), 12f)
        }
        AlertDialog.Builder(this)
            .setTitle("Yedekten Geri Yükle")
            .setView(input)
            .setPositiveButton("Yükle") { _, _ ->
                PrefsStore.importJson(this, input.text?.toString().orEmpty())
                    .onSuccess {
                        cfg = it
                        Toast.makeText(this, "Ayarlar yüklendi", Toast.LENGTH_SHORT).show()
                        renderActiveTab()
                    }
                    .onFailure {
                        Toast.makeText(this, "Geçersiz yedek metni", Toast.LENGTH_SHORT).show()
                    }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun isAccessibilityServiceEnabled(): Boolean =
        DiagnosticEngine.safeRun("ServiceCheck", false, countRecovery = false) {
            val expected = "${packageName}/${VolumeAccessibilityService::class.java.name}"
            val raw = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            if (raw.isNullOrBlank()) return@safeRun false
            val sp = TextUtils.SimpleStringSplitter(':')
            sp.setString(raw)
            while (sp.hasNext()) {
                if (sp.next().equals(expected, ignoreCase = true)) return@safeRun true
            }
            false
        }

    private fun sendServiceAction(action: String) {
        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(this, "Önce Erişilebilirlik iznini açmalısın", Toast.LENGTH_SHORT).show()
            return
        }
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    private fun copyTextToClipboard(label: String, text: String) {
        DiagnosticEngine.safeRunUnit("Clipboard", countRecovery = false) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this, "Panoya kopyalandı", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        tempEqController?.release()
        tempEqController = null
        super.onDestroy()
    }
}
