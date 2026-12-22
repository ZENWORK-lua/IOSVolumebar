package com.iosvolume.control

import kotlin.math.roundToLong
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ============================================================================
// 1. HATA İZOLASYONU, OTOMATİK ANOMALİ ALGILAMA VE TANILAMA MOTORU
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
    private const val MAX_RING_ENTRIES = 200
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
    private var lastExceptionSummary = "Yok"
    private var appContext: Context? = null
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (installed) return
        synchronized(lock) {
            if (installed) return
            val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            safeFallbackActive = meta.getBoolean(KEY_SAFE_FALLBACK, false)
            previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    recordCrashSync(ctx, "Thread:${thread.name}", throwable)
                }
                previousHandler?.uncaughtException(thread, throwable)
            }
            installed = true
            log(
                DiagLevel.INFO,
                "Boot",
                "Tanı motoru aktif (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT}, safeFallback=$safeFallbackActive)"
            )
        }
    }

    fun markBootStart(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastCrash = meta.getLong(KEY_LAST_CRASH_TIME, 0L)
        val prevStreak = if (now - lastCrash < CRASH_WINDOW_MS) meta.getInt(KEY_CRASH_STREAK, 0) else 0
        if (prevStreak >= 2 && !meta.getBoolean(KEY_SAFE_FALLBACK, false)) {
            safeFallbackActive = true
            meta.edit().putBoolean(KEY_SAFE_FALLBACK, true).apply()
            recordAutoRecovery("BootWatchdog", "Ardışık çökme algılandı ($prevStreak), Güvenli Mod açıldı")
        }
    }

    fun markBootSuccess(context: Context) {
        val ctx = context.applicationContext
        val meta = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (meta.getInt(KEY_CRASH_STREAK, 0) != 0) {
            meta.edit().putInt(KEY_CRASH_STREAK, 0).apply()
        }
    }

    fun isSafeFallbackActive(): Boolean = safeFallbackActive

    fun clearSafeFallback(context: Context) {
        safeFallbackActive = false
        val meta = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        meta.edit()
            .putBoolean(KEY_SAFE_FALLBACK, false)
            .putInt(KEY_CRASH_STREAK, 0)
            .apply()
        log(DiagLevel.INFO, "BootWatchdog", "Güvenli Mod kullanıcı tarafından kapatıldı")
    }

    fun getAutoRecoveryCount(): Int = autoRecoveryCount

    fun recordAutoRecovery(module: String, reason: String) {
        autoRecoveryCount += 1
        log(DiagLevel.WARN, module, "Otomatik kurtarma (#$autoRecoveryCount): $reason")
    }

    inline fun <T> safeRun(module: String, fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            recordAutoRecovery(module, t.message ?: t.javaClass.simpleName)
            log(DiagLevel.ERROR, module, "İzole edilen hata: ${t.javaClass.simpleName}: ${t.message}", t)
            fallback
        }
    }

    inline fun safeRunUnit(module: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            recordAutoRecovery(module, t.message ?: t.javaClass.simpleName)
            log(DiagLevel.ERROR, module, "İzole edilen hata: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    fun log(level: DiagLevel, module: String, message: String, tr: Throwable? = null) {
        val stack = if (tr != null) {
            val sw = StringWriter()
            tr.printStackTrace(PrintWriter(sw))
            sw.toString().lineSequence().take(12).joinToString("\n")
        } else {
            ""
        }
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        val entry = DiagEntry(ts, level, module, message, stack)
        synchronized(lock) {
            if (ringBuffer.size >= MAX_RING_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(entry)
            if (level == DiagLevel.ERROR || level == DiagLevel.CRASH) {
                lastExceptionSummary = "[$module] $message"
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
        val file = File(ctx.filesDir, CRASH_FILE_NAME)
        file.writeText(buildReport(ctx), Charsets.UTF_8)
    }

    fun getRecentEntries(): List<DiagEntry> = synchronized(lock) { ringBuffer.toList() }

    fun getLastExceptionSummary(): String = lastExceptionSummary

    fun getLastCrashFileText(context: Context): String {
        return runCatching {
            val f = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
            if (f.exists()) f.readText(Charsets.UTF_8).take(4000) else "Kayıtlı çökme dosyası yok"
        }.getOrDefault("Okunamadı")
    }

    fun buildReport(context: Context): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val totalMb = rt.totalMemory() / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        val pageSizeInfo = runCatching {
            val osArch = System.getProperty("os.arch") ?: "?"
            "os.arch=$osArch (saf Kotlin/View katmanı, harici .so yok)"
        }.getOrDefault("bilinmiyor")

        val sb = StringBuilder(2048)
        sb.append("=== iOS Volume Control Tanı Raporu ===\n")
        sb.append("Cihaz: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.HARDWARE})\n")
        sb.append("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("Mimari: $pageSizeInfo\n")
        sb.append("Bellek (JVM Heap): ${usedMb}MB / ${totalMb}MB (max ${maxMb}MB)\n")
        sb.append("Güvenli Mod (Fallback): $safeFallbackActive\n")
        sb.append("Otomatik Kurtarma Sayısı: $autoRecoveryCount\n")
        sb.append("Son Kritik Özet: $lastExceptionSummary\n\n")
        sb.append("--- Son Kayıtlar (${ringBuffer.size}) ---\n")
        getRecentEntries().takeLast(60).forEach { e ->
            sb.append("${e.timestamp} [${e.level.name}] [${e.module}] ${e.message}\n")
            if (e.stackPreview.isNotEmpty()) {
                sb.append(e.stackPreview).append('\n')
            }
        }
        return sb.toString()
    }
}

// ============================================================================
// 2. RENK YARDIMCILARI, ENUM'LAR, PREFS CONFIG (v2 ŞEMA + MİGRASYON)
// ============================================================================

object ColorHelper {
    fun withAlpha(color: Int, alphaFloat: Float): Int {
        val a = (alphaFloat.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    fun opaque(color: Int): Int {
        return Color.rgb(Color.red(color), Color.green(color), Color.blue(color))
    }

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
        val effLum = if (bgAlpha < 0.25f) 0.2f else luminance(bgColor)
        val fillLum = luminance(preferredFill)
        return if (effLum > 0.62f && fillLum > 0.65f) {
            Color.rgb(22, 24, 30)
        } else if (effLum < 0.28f && fillLum < 0.25f) {
            Color.rgb(245, 247, 252)
        } else {
            preferredFill
        }
    }

    fun toHexRgb(color: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and color)

    fun toHexArgb(color: Int): String = String.format(Locale.US, "#%08X", color)
}

enum class OverlaySide(val label: String) {
    LEFT("Sol Kenar"),
    RIGHT("Sağ Kenar")
}

// Giriş temaları SADECE kapsülün ilk belirme stilini değiştirir; bekleme süresi ve ince şerit kuralı kilitlidir.
enum class EntryStyle(val label: String, val desc: String) {
    EDGE_BULGE("Kenardan Kabarma", "Tuş hizasından dışa doğru kavisli dalgayla belirir (8299 stili)"),
    SPRING_POP("Yaylı Fırlama", "Gergin yay ivmesiyle yerine oturur"),
    CENTER_EXPAND("Merkezden Açılma", "Orta eksenden yumuşakça iki yana büyüyerek yerleşir"),
    LAYERED_CASCADE("Kademeli Katman", "Önce cam gövde belirir, hemen ardından dolgu ve ikon akar"),
    SMOOTH_FADE_SLIDE("Sade Kayma", "Kenardan hafifçe kayıp opaklık artışı ile gelir")
}

enum class ExitStyle(val label: String, val desc: String) {
    PINCH_SLIDE_DARKEN("Uç Daralma + Kayma + Kararma", "Üst ve alt uçlar daralırken kenara kayar ve karararak söner"),
    SLIM_MELT("İnce Şeride Erime", "Önce ince şerit hattına toplanır, sonra saydamlaşarak silinir"),
    CENTER_RETRACT("Merkeze Büzülme", "Her iki eksende merkeze toparlanıp kenara çekilir"),
    PERSPECTIVE_TILT_OUT("Perspektif Devrilme", "3B açı eğimi artarak derinlik içinde kaybolur"),
    FAST_FADE_SHRINK("Hızlı Erime", "Salınımsız kısa küçülme ve opaklık düşüşüyle kapanır")
}

enum class SpringPreset(
    val label: String,
    val stiffness: Float,
    val damping: Float,
    val stretch: Float
) {
    TIGHT("Sıkı", 520f, 38f, 0.42f),
    SOFT("Yumuşak", 260f, 24f, 0.68f),
    FLUID("Akıcı", 360f, 26f, 0.72f),
    ELASTIC("Lastik", 410f, 19f, 1.05f)
}

enum class RenderMode(val label: String, val desc: String) {
    HIGH_QUALITY_GLASS("Yüksek Kalite Cam", "Çok katmanlı buzlanma, gren, parlama ve 3B perspektif aktif"),
    LIGHT_FAST("Hafif / Hızlı", "Düşük GPU/RAM yükü; yalnızca temel dolgu ve akıcı yaylar aktif")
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
    // Konum & boyut iskeleti
    val overlaySide: OverlaySide = OverlaySide.RIGHT,
    val verticalPositionRatio: Float = 0.36f,
    val capsuleWidthDp: Float = 56f,
    val capsuleHeightDp: Float = 172f,
    val slimWidthDp: Float = 13f,
    val slimHeightDp: Float = 212f,
    val cornerRadiusRatio: Float = 0.50f,
    // Kilitli yaşam döngüsü süreleri (Animasyon temaları ezemez!)
    val capsuleIdleTimeoutMs: Long = 1850L,
    val slimIdleTimeoutMs: Long = 2600L,
    // Giriş / Çıkış & Yay fiziği
    val entryStyle: EntryStyle = EntryStyle.EDGE_BULGE,
    val exitStyle: ExitStyle = ExitStyle.PINCH_SLIDE_DARKEN,
    val springPreset: SpringPreset = SpringPreset.FLUID,
    val stretchEnabled: Boolean = true,               // 8214 korunan alan
    val stretchIntensity: Float = 0.72f,
    val directionalStretchSensitivity: Float = 1.0f,
    val springStiffness: Float = 360f,
    val springDamping: Float = 26f,
    val animationSpeedMultiplier: Float = 1.0f,
    // Damla efekti & ters yönlü itme
    val dropsEnabled: Boolean = true,                 // 8214 korunan alan
    val dropExtensionDp: Float = 12f,                 // 8214 korunan alan
    val dropContourEnabled: Boolean = false,          // İstenildiği gibi kapatılabilir (varsayılan kapalı)
    val dropPushForceDp: Float = 10f,
    val dropYOffsetRatio: Float = 0.42f,
    // Perspektif animasyonları
    val perspectiveEnabled: Boolean = true,
    val perspectiveAngleDeg: Float = 11f,
    val perspectiveIntensity: Float = 0.65f,
    // Renk seçici (tam spektrum + koyuluk + şeffaflık)
    val barBodyColor: Int = Color.rgb(22, 26, 34),
    val barBodyAlpha: Float = 0.70f,
    val fillColor: Int = Color.rgb(245, 248, 255),
    val fillAlpha: Float = 0.94f,
    // Cam / Güvenilir Bulanıklık makyajı
    val blurRadiusDp: Float = 18f,                    // 8214 korunan alan
    val blurEdgeHighlight: Float = 0.60f,             // 8214 korunan alan
    val glassFrostedIntensity: Float = 0.74f,
    val glassGrainIntensity: Float = 0.16f,
    val glassSheenEnabled: Boolean = true,
    val autoContrastGuard: Boolean = true,
    val thresholdFeedbackEnabled: Boolean = true,
    val windowBlurEnabled: Boolean = true,
    // Tema-kilitli bağımsız medya ikonu renkleri (Temalar bunları değiştiremez!)
    val iconNormalColor: Int = DEFAULT_ICON_NORMAL,
    val iconVibrateColor: Int = DEFAULT_ICON_VIBRATE,
    val iconSilentColor: Int = DEFAULT_ICON_SILENT,
    // Ses hassasiyeti & haptik
    val hapticTickEnabled: Boolean = true,
    val smoothVisualTracking: Boolean = true,
    // Gerçek Ekolayzır (normalize: -1f..1f)
    val eqEnabled: Boolean = false,
    val eqBandLevels: List<Float> = listOf(0f, 0f, 0f, 0f, 0f),
    // Performans / Arayüz
    val renderMode: RenderMode = RenderMode.HIGH_QUALITY_GLASS,
    val uiBackdropBlurEnabled: Boolean = true
) {
    fun applyPreset(preset: SpringPreset): PrefsConfig = copy(
        springPreset = preset,
        springStiffness = preset.stiffness,
        springDamping = preset.damping,
        stretchIntensity = preset.stretch
    )

    // İkon mod renkleri bağımsızdır; sadece kullanıcı bu metotla sıfırlar.
    fun resetModeIconColors(): PrefsConfig = copy(
        iconNormalColor = DEFAULT_ICON_NORMAL,
        iconVibrateColor = DEFAULT_ICON_VIBRATE,
        iconSilentColor = DEFAULT_ICON_SILENT
    )

    fun resolveIconColor(ringerMode: Int, isMutedZero: Boolean): Int {
        return when {
            ringerMode == AudioManager.RINGER_MODE_SILENT || isMutedZero -> iconSilentColor
            ringerMode == AudioManager.RINGER_MODE_VIBRATE -> iconVibrateColor
            else -> iconNormalColor
        }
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
        j.put("iconNormalColor", iconNormalColor)
        j.put("iconVibrateColor", iconVibrateColor)
        j.put("iconSilentColor", iconSilentColor)
        j.put("hapticTickEnabled", hapticTickEnabled)
        j.put("smoothVisualTracking", smoothVisualTracking)
        j.put("eqEnabled", eqEnabled)
        val arr = JSONArray()
        eqBandLevels.forEach { arr.put(it.coerceIn(-1f, 1f).toDouble()) }
        j.put("eqBandLevels", arr)
        j.put("renderMode", renderMode.name)
        j.put("uiBackdropBlurEnabled", uiBackdropBlurEnabled)
        return j
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
        val DEFAULT_ICON_NORMAL: Int = Color.rgb(10, 132, 255)   // Standart Mavi
        val DEFAULT_ICON_VIBRATE: Int = Color.rgb(255, 214, 10)  // Titreşim Sarı
        val DEFAULT_ICON_SILENT: Int = Color.rgb(255, 69, 58)    // Sessiz Kırmızı

        private inline fun <reified T : Enum<T>> optEnum(j: JSONObject, key: String, fallback: T): T {
            val raw = j.optString(key, fallback.name)
            return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
        }

        private fun optFloatSafe(j: JSONObject, key: String, fallback: Float, minV: Float, maxV: Float): Float {
            val d = j.optDouble(key, fallback.toDouble())
            val f = if (d.isFinite()) d.toFloat() else fallback
            return f.coerceIn(minV, maxV)
        }

        // Eski şemadan (v1) gelen anahtarları veri kaybı olmadan v2 alanlarına taşır.
        fun migrateJson(src: JSONObject): JSONObject {
            val out = JSONObject(src.toString())
            val version = out.optInt("schemaVersion", 1)
            if (version < 2) {
                if (!out.has("barBodyColor") && out.has("panelColor")) {
                    out.put("barBodyColor", out.optInt("panelColor", Color.rgb(22, 26, 34)))
                }
                if (!out.has("capsuleIdleTimeoutMs") && out.has("dismissDelayMs")) {
                    out.put("capsuleIdleTimeoutMs", out.optLong("dismissDelayMs", 1850L))
                }
                if (!out.has("slimIdleTimeoutMs") && out.has("slimDismissMs")) {
                    out.put("slimIdleTimeoutMs", out.optLong("slimDismissMs", 2600L))
                }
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

            return PrefsConfig(
                schemaVersion = CURRENT_SCHEMA_VERSION,
                overlaySide = optEnum(j, "overlaySide", d.overlaySide),
                verticalPositionRatio = optFloatSafe(j, "verticalPositionRatio", d.verticalPositionRatio, 0.08f, 0.80f),
                capsuleWidthDp = optFloatSafe(j, "capsuleWidthDp", d.capsuleWidthDp, 40f, 84f),
                capsuleHeightDp = optFloatSafe(j, "capsuleHeightDp", d.capsuleHeightDp, 120f, 240f),
                slimWidthDp = optFloatSafe(j, "slimWidthDp", d.slimWidthDp, 8f, 24f),
                slimHeightDp = optFloatSafe(j, "slimHeightDp", d.slimHeightDp, 140f, 280f),
                cornerRadiusRatio = optFloatSafe(j, "cornerRadiusRatio", d.cornerRadiusRatio, 0.15f, 0.50f),
                capsuleIdleTimeoutMs = j.optLong("capsuleIdleTimeoutMs", d.capsuleIdleTimeoutMs).coerceIn(600L, 6000L),
                slimIdleTimeoutMs = j.optLong("slimIdleTimeoutMs", d.slimIdleTimeoutMs).coerceIn(800L, 7000L),
                entryStyle = optEnum(j, "entryStyle", d.entryStyle),
                exitStyle = optEnum(j, "exitStyle", d.exitStyle),
                springPreset = optEnum(j, "springPreset", d.springPreset),
                stretchEnabled = j.optBoolean("stretchEnabled", d.stretchEnabled),
                stretchIntensity = optFloatSafe(j, "stretchIntensity", d.stretchIntensity, 0f, 1.5f),
                directionalStretchSensitivity = optFloatSafe(j, "directionalStretchSensitivity", d.directionalStretchSensitivity, 0.2f, 2.0f),
                springStiffness = optFloatSafe(j, "springStiffness", d.springStiffness, 120f, 780f),
                springDamping = optFloatSafe(j, "springDamping", d.springDamping, 10f, 55f),
                animationSpeedMultiplier = optFloatSafe(j, "animationSpeedMultiplier", d.animationSpeedMultiplier, 0.45f, 2.0f),
                dropsEnabled = j.optBoolean("dropsEnabled", d.dropsEnabled),
                dropExtensionDp = optFloatSafe(j, "dropExtensionDp", d.dropExtensionDp, 4f, 28f),
                dropContourEnabled = j.optBoolean("dropContourEnabled", d.dropContourEnabled),
                dropPushForceDp = optFloatSafe(j, "dropPushForceDp", d.dropPushForceDp, 0f, 24f),
                dropYOffsetRatio = optFloatSafe(j, "dropYOffsetRatio", d.dropYOffsetRatio, 0.15f, 0.85f),
                perspectiveEnabled = j.optBoolean("perspectiveEnabled", d.perspectiveEnabled),
                perspectiveAngleDeg = optFloatSafe(j, "perspectiveAngleDeg", d.perspectiveAngleDeg, 0f, 26f),
                perspectiveIntensity = optFloatSafe(j, "perspectiveIntensity", d.perspectiveIntensity, 0f, 1.5f),
                barBodyColor = ColorHelper.opaque(j.optInt("barBodyColor", d.barBodyColor)),
                barBodyAlpha = optFloatSafe(j, "barBodyAlpha", d.barBodyAlpha, 0.12f, 1.0f),
                fillColor = ColorHelper.opaque(j.optInt("fillColor", d.fillColor)),
                fillAlpha = optFloatSafe(j, "fillAlpha", d.fillAlpha, 0.30f, 1.0f),
                blurRadiusDp = optFloatSafe(j, "blurRadiusDp", d.blurRadiusDp, 0f, 40f),
                blurEdgeHighlight = optFloatSafe(j, "blurEdgeHighlight", d.blurEdgeHighlight, 0f, 1.0f),
                glassFrostedIntensity = optFloatSafe(j, "glassFrostedIntensity", d.glassFrostedIntensity, 0f, 1.0f),
                glassGrainIntensity = optFloatSafe(j, "glassGrainIntensity", d.glassGrainIntensity, 0f, 0.45f),
                glassSheenEnabled = j.optBoolean("glassSheenEnabled", d.glassSheenEnabled),
                autoContrastGuard = j.optBoolean("autoContrastGuard", d.autoContrastGuard),
                thresholdFeedbackEnabled = j.optBoolean("thresholdFeedbackEnabled", d.thresholdFeedbackEnabled),
                windowBlurEnabled = j.optBoolean("windowBlurEnabled", d.windowBlurEnabled),
                iconNormalColor = ColorHelper.opaque(j.optInt("iconNormalColor", d.iconNormalColor)),
                iconVibrateColor = ColorHelper.opaque(j.optInt("iconVibrateColor", d.iconVibrateColor)),
                iconSilentColor = ColorHelper.opaque(j.optInt("iconSilentColor", d.iconSilentColor)),
                hapticTickEnabled = j.optBoolean("hapticTickEnabled", d.hapticTickEnabled),
                smoothVisualTracking = j.optBoolean("smoothVisualTracking", d.smoothVisualTracking),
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
            if (rawText.isNullOrBlank()) {
                PrefsConfig()
            } else {
                PrefsConfig.fromJson(JSONObject(rawText))
            }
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
                // Atomik dosya yazımı: yarım/bozuk JSON riskini önler
                val tmp = File(ctx.filesDir, TMP_FILE_NAME)
                val target = File(ctx.filesDir, FILE_NAME)
                tmp.writeText(serialized, Charsets.UTF_8)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    target.writeText(serialized, Charsets.UTF_8)
                    tmp.delete()
                }
                // İkinci güvenlik katmanı olarak SharedPreferences aynası
                ctx.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_JSON, serialized)
                    .apply()
                val intent = Intent(ACTION_PREFS_UPDATED).setPackage(ctx.packageName)
                ctx.sendBroadcast(intent)
            }
        }
        pendingRunnable?.let { writeHandler.removeCallbacks(it) }
        if (immediate) {
            pendingRunnable = null
            writeBlock()
        } else {
            // Renk seçici/kaydırıcı sürüklerken disk I/O yükünü düşürmek için 140 ms birleştirme
            val r = Runnable {
                pendingRunnable = null
                writeBlock()
            }
            pendingRunnable = r
            writeHandler.postDelayed(r, 140L)
        }
    }

    fun exportJson(config: PrefsConfig): String = config.toJson().toString(2)

    fun importJson(context: Context, raw: String): Result<PrefsConfig> {
        return runCatching {
            val parsed = PrefsConfig.fromJson(JSONObject(raw.trim()))
            save(context, parsed, immediate = true)
            DiagnosticEngine.log(DiagLevel.INFO, "Prefs", "Yedek JSON başarıyla içe aktarıldı")
            parsed
        }
    }

    fun resetAll(context: Context): PrefsConfig {
        val fresh = PrefsConfig()
        save(context, fresh, immediate = true)
        return fresh
    }
}

// ============================================================================
// 3. ÇOK KANALLI YAY MOTORU, HASSAS SES MATEMATİĞİ, EQ, BLUETOOTH, KISAYOLLAR
// ============================================================================

class SpringChannel(
    var value: Float = 0f,
    var stiffness: Float = 360f,
    var damping: Float = 26f
) {
    var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = if (v.isFinite()) v else 0f
        velocity = 0f
    }

    // Mevcut hıza darbe ekler; animasyonu sıfırlayıp kesmez (Velocity Merging)
    fun impulse(deltaVelocity: Float) {
        if (deltaVelocity.isFinite()) {
            velocity = (velocity + deltaVelocity).coerceIn(-65f, 65f)
        }
    }

    fun step(dtSec: Float, target: Float, speedScale: Float = 1f): Boolean {
        val safeTarget = if (target.isFinite()) target else value
        if (!value.isFinite() || !velocity.isFinite()) {
            DiagnosticEngine.recordAutoRecovery("SpringEngine", "NaN/Infinity tespit edildi, kanal sıfırlandı")
            snapTo(safeTarget)
            return true
        }
        val clampedDt = (dtSec.coerceIn(0f, 0.05f) * speedScale.coerceIn(0.35f, 2.2f))
        if (clampedDt <= 0f) return isSettled(safeTarget)

        // 120 Hz üstü stabilite için alt adımlı (sub-stepped) yarı-örtük Euler integrasyonu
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

    fun isSettled(target: Float, epsPos: Float = 0.0012f, epsVel: Float = 0.012f): Boolean {
        return abs(value - target) <= epsPos && abs(velocity) <= epsVel
    }
}

data class VolumeApplyResult(
    val step: Int,
    val maxStep: Int,
    val appliedRatio: Float,
    val changed: Boolean
)

object VolumeMath {
    fun getMaxMediaStep(audioManager: AudioManager): Int {
        return DiagnosticEngine.safeRun("AudioBridge", 15) {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        }
    }

    fun getCurrentMediaStep(audioManager: AudioManager): Int {
        return DiagnosticEngine.safeRun("AudioBridge", 0) {
            val maxV = getMaxMediaStep(audioManager)
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxV)
        }
    }

    fun effectiveMuteDeadzone(maxVol: Int): Float {
        // SoundAssistant 150 adımda daha da ince ölü bölge; standart 15 adımda %1.5 altı sessiz
        return if (maxVol >= 50) 0.005f else 0.015f
    }

    // KRİTİK DÜZELTME: Yüzdelik %7 tam sayı yuvarlama tuzağını ortadan kaldırır.
    // Ölü bölgenin üstünde en ufak harekette doğrudan 1. adımdan ses açılır; 4'e kadar beklemez.
    fun ratioToStep(ratio: Float, maxVol: Int): Int {
        val safeMax = maxVol.coerceAtLeast(1)
        val clamped = if (ratio.isFinite()) ratio.coerceIn(0f, 1f) else 0f
        val muteDz = effectiveMuteDeadzone(safeMax)
        if (clamped <= muteDz) return 0
        if (clamped >= 0.985f) return safeMax
        return (clamped * safeMax).roundToInt().coerceIn(1, safeMax)
    }

    fun stepToRatio(step: Int, maxVol: Int): Float {
        val safeMax = maxVol.coerceAtLeast(1)
        return (step.toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
    }

    fun applyMediaRatio(
        audioManager: AudioManager,
        ratio: Float,
        lastAppliedStep: Int
    ): VolumeApplyResult {
        val maxV = getMaxMediaStep(audioManager)
        val targetStep = ratioToStep(ratio, maxV)
        var changed = false
        if (targetStep != lastAppliedStep) {
            DiagnosticEngine.safeRunUnit("AudioBridge") {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                changed = true
            }
        }
        return VolumeApplyResult(
            step = targetStep,
            maxStep = maxV,
            appliedRatio = stepToRatio(targetStep, maxV),
            changed = changed
        )
    }

    fun setStreamStepSafe(audioManager: AudioManager, streamType: Int, step: Int) {
        DiagnosticEngine.safeRunUnit("AudioBridge") {
            val maxV = audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
            audioManager.setStreamVolume(streamType, step.coerceIn(0, maxV), 0)
        }
    }

    fun getStreamMaxSafe(audioManager: AudioManager, streamType: Int): Int {
        return DiagnosticEngine.safeRun("AudioBridge", 15) {
            audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
        }
    }

    fun getStreamStepSafe(audioManager: AudioManager, streamType: Int): Int {
        return DiagnosticEngine.safeRun("AudioBridge", 0) {
            val maxV = audioManager.getStreamMaxVolume(streamType).coerceAtLeast(1)
            audioManager.getStreamVolume(streamType).coerceIn(0, maxV)
        }
    }

    // Android'de varsa gerçek asistan ses akışı (STREAM_ASSISTANT = 11), yoksa sistem akışına düşer
    fun resolveAssistantStream(): Int = 11
}

object HapticHelper {
    fun tick(context: Context, view: View?, strong: Boolean = false) {
        DiagnosticEngine.safeRunUnit("Haptic") {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val effectId = if (strong) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_TICK
                    vibrator.vibrate(VibrationEffect.createPredefined(effectId))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(if (strong) 18L else 8L)
                }
            } else {
                view?.performHapticFeedback(
                    if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK
                )
            }
        }
    }
}

class RealEqualizerController(private val context: Context) {
    private var equalizer: Equalizer? = null
    private var statusText: String = "Henüz başlatılmadı"
    private var minDb: Short = -1500
    private var maxDb: Short = 1500
    private var bandCount: Int = 5
    private var labels: List<String> = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")

    fun attachAndApply(cfg: PrefsConfig): Boolean {
        return DiagnosticEngine.safeRun("Equalizer", false) {
            if (equalizer == null) {
                equalizer = Equalizer(0, 0)
            }
            val eq = equalizer ?: return@safeRun false
            val range = eq.bandLevelRange
            if (range != null && range.size >= 2) {
                minDb = range[0]
                maxDb = range[1]
            }
            bandCount = eq.numberOfBands.toInt().coerceIn(1, 10)
            val foundLabels = mutableListOf<String>()
            for (i in 0 until bandCount) {
                val hz = eq.getCenterFreq(i.toShort()) / 1000
                foundLabels.add(
                    if (hz >= 1000) String.format(Locale.US, "%.1f kHz", hz / 1000f) else "$hz Hz"
                )
            }
            labels = foundLabels
            eq.enabled = cfg.eqEnabled
            for (i in 0 until bandCount) {
                val norm = cfg.eqBandLevels.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
                eq.setBandLevel(i.toShort(), normToLevel(norm))
            }
            statusText = if (cfg.eqEnabled) "Aktif ($bandCount bant gerçek EQ)" else "Hazır (kapalı)"
            true
        }.also { ok ->
            if (!ok) {
                statusText = "Android genel ses oturumu kısıtlı — Samsung EQ kısayolunu kullan"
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

    fun setEnabled(enabled: Boolean): Boolean {
        return DiagnosticEngine.safeRun("Equalizer", false) {
            val eq = equalizer ?: run {
                equalizer = Equalizer(0, 0)
                equalizer
            } ?: return@safeRun false
            eq.enabled = enabled
            statusText = if (enabled) "Aktif ($bandCount bant gerçek EQ)" else "Kapalı"
            true
        }
    }

    fun setBandNormalized(index: Int, norm: Float): Boolean {
        return DiagnosticEngine.safeRun("Equalizer", false) {
            val eq = equalizer ?: return@safeRun false
            if (index !in 0 until bandCount) return@safeRun false
            eq.setBandLevel(index.toShort(), normToLevel(norm))
            true
        }
    }

    fun getBandLabels(): List<String> = labels
    fun getBandCount(): Int = bandCount
    fun isAvailable(): Boolean = equalizer != null
    fun getStatusText(): String = statusText

    fun release() {
        DiagnosticEngine.safeRunUnit("Equalizer") {
            equalizer?.release()
        }
        equalizer = null
    }
}

data class BtRouteResult(val success: Boolean, val message: String)

class BluetoothOutputController(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun isBluetoothType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST)
    }

    fun getConnectedBtDevices(): List<AudioDeviceInfo> {
        return DiagnosticEngine.safeRun("Bluetooth", emptyList()) {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { isBluetoothType(it.type) }
        }
    }

    fun getPrimaryBtLabel(): String? {
        val devs = getConnectedBtDevices()
        if (devs.isEmpty()) return null
        return devs.firstOrNull()?.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Cihazı"
    }

    fun isBtConnected(): Boolean = getConnectedBtDevices().isNotEmpty()

    fun isSpeakerSelected(): Boolean {
        return DiagnosticEngine.safeRun("Bluetooth", true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn
            }
        }
    }

    fun switchOutput(toBluetooth: Boolean): BtRouteResult {
        return DiagnosticEngine.safeRun(
            "Bluetooth",
            BtRouteResult(false, "Sistem çıkış yönlendirmesine izin vermedi")
        ) {
            val btDevices = getConnectedBtDevices()
            if (toBluetooth && btDevices.isEmpty()) {
                return@safeRun BtRouteResult(false, "Bağlı Bluetooth ses aygıtı yok")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = if (toBluetooth) {
                    audioManager.availableCommunicationDevices.firstOrNull { isBluetoothType(it.type) }
                } else {
                    audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                }
                if (target != null) {
                    val ok = audioManager.setCommunicationDevice(target)
                    if (ok) {
                        val name = if (toBluetooth) (getPrimaryBtLabel() ?: "Bluetooth") else "Telefon Hoparlörü"
                        return@safeRun BtRouteResult(true, "Çıkış: $name")
                    }
                }
                // Rootsuz Android'de medya A2DP zorlaması kısıtlıysa dürüst geri dönüş mesajı verilir
                BtRouteResult(false, "Medya rotası için Samsung Medya Çıkışı / Bluetooth paneli açılıyor")
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = !toBluetooth
                BtRouteResult(true, if (toBluetooth) "Bluetooth seçildi" else "Hoparlör seçildi")
            }
        }
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            DiagnosticEngine.safeRunUnit("Bluetooth") {
                audioManager.clearCommunicationDevice()
            }
        }
    }
}

object SystemShortcuts {
    private fun startSafe(context: Context, intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openSoundAssistant(context: Context) {
        val launched = runCatching {
            val i = context.packageManager.getLaunchIntentForPackage("com.samsung.android.soundassistant")
            if (i != null) startSafe(context, i) else false
        }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(context, "Sound Assistant bulunamadı, Ses Ayarları açılıyor", Toast.LENGTH_SHORT).show()
            startSafe(context, Intent(Settings.ACTION_SOUND_SETTINGS))
        }
    }

    fun openSamsungEqualizer(context: Context) {
        val effectPanel = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL).apply {
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.packageName)
            putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
        }
        if (startSafe(context, effectPanel)) return

        val soundAlive = Intent().apply {
            component = ComponentName(
                "com.sec.android.app.soundalive",
                "com.sec.android.app.soundalive.activity.SoundCraftActivity"
            )
        }
        if (startSafe(context, soundAlive)) return

        val soundAliveLaunch = context.packageManager.getLaunchIntentForPackage("com.sec.android.app.soundalive")
        if (soundAliveLaunch != null && startSafe(context, soundAliveLaunch)) return

        startSafe(context, Intent(Settings.ACTION_SOUND_SETTINGS))
    }

    fun openBluetoothPanel(context: Context) {
        val mediaPanel = Intent("android.settings.panel.action.VOLUME")
        if (!startSafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))) {
            startSafe(context, mediaPanel)
        }
    }

    fun openVibrationSettings(context: Context) {
        startSafe(context, Intent(Settings.ACTION_SOUND_SETTINGS))
    }

    fun openAccessibilitySettings(context: Context) {
        startSafe(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
}

// ============================================================================
// 4. SIFIR-TAHSİSATLI SIVI CAM, BULANIKLIK, DALGA VE YUMUŞAK İKON ÇİZİM MOTORU
// ============================================================================

class IconAndGlassRenderer(context: Context) {
    private val density = context.resources.displayMetrics.density

    // Tüm çizim nesneleri tek sefer üretilip her 120 Hz karede yeniden kullanılır (GC sıfırlama)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val frostTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thresholdGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        pathEffect = CornerPathEffect(3.5f * density)
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val clipPath = Path()
    private val fillPath = Path()
    private val wavePath = Path()
    private val iconPath = Path()
    private val waveArcRect = RectF()
    private val barRectScratch = RectF()
    private val shaderMatrix = Matrix()

    // Önbellekli mikro gren dokusu (yalnızca ~16 KB RAM)
    private var grainBitmap: Bitmap? = null
    private var grainShader: BitmapShader? = null

    // Gradyan kirli bayrakları (yalnızca boyut/renk değişince yenilenir)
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
        DiagnosticEngine.safeRunUnit("GlassRender") {
            val size = 64
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            val rnd = Random(1580L)
            for (i in pixels.indices) {
                val lum = if (rnd.nextBoolean()) 255 else 0
                val a = 12 + rnd.nextInt(38)
                pixels[i] = Color.argb(a, lum, lum, lum)
            }
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            grainBitmap = bmp
            grainShader = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            grainPaint.shader = grainShader
        }
    }

    private fun updateBodyGradientIfNeeded(rect: RectF, baseColor: Int, alpha: Float) {
        val w = rect.width()
        val h = rect.height()
        if (bodyGradient == null || abs(w - lastBodyW) > 0.5f || abs(h - lastBodyH) > 0.5f ||
            baseColor != lastBodyColor || abs(alpha - lastBodyAlpha) > 0.01f
        ) {
            lastBodyW = w
            lastBodyH = h
            lastBodyColor = baseColor
            lastBodyAlpha = alpha
            val topTint = ColorHelper.blend(baseColor, Color.WHITE, 0.14f)
            val botTint = ColorHelper.blend(baseColor, Color.BLACK, 0.22f)
            bodyGradient = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                intArrayOf(
                    ColorHelper.withAlpha(topTint, (alpha * 1.06f).coerceIn(0f, 1f)),
                    ColorHelper.withAlpha(baseColor, alpha),
                    ColorHelper.withAlpha(botTint, (alpha * 1.08f).coerceIn(0f, 1f))
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            bodyPaint.shader = bodyGradient
        }
    }

    private fun updateSheenIfNeeded(rect: RectF) {
        val w = rect.width()
        val h = rect.height()
        if (sheenGradient == null || abs(w - lastSheenW) > 0.5f || abs(h - lastSheenH) > 0.5f) {
            lastSheenW = w
            lastSheenH = h
            sheenGradient = LinearGradient(
                0f, 0f, w, h * 0.45f,
                intArrayOf(
                    Color.argb(0, 255, 255, 255),
                    Color.argb(66, 255, 255, 255),
                    Color.argb(12, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)
                ),
                floatArrayOf(0.0f, 0.35f, 0.58f, 1.0f),
                Shader.TileMode.CLAMP
            )
            sheenPaint.shader = sheenGradient
        }
    }

    private fun updateRimIfNeeded(rect: RectF, edgeHighlight: Float) {
        val h = rect.height()
        if (rimGradient == null || abs(h - lastRimH) > 0.5f || abs(edgeHighlight - lastRimAlpha) > 0.01f) {
            lastRimH = h
            lastRimAlpha = edgeHighlight
            val hi = (edgeHighlight * 190f).roundToInt().coerceIn(0, 255)
            val lo = (edgeHighlight * 55f).roundToInt().coerceIn(0, 255)
            rimGradient = LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(
                    Color.argb(hi, 255, 255, 255),
                    Color.argb(lo, 220, 232, 255),
                    Color.argb((hi * 0.6f).roundToInt(), 255, 255, 255)
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
            rimPaint.shader = rimGradient
        }
    }

    // Ekran kenarından tuş hizasına kavisli sıvı/lastik kabarma + damla efekti
    fun drawEdgeBulgeAndDroplet(
        canvas: Canvas,
        viewWidth: Float,
        viewHeight: Float,
        side: OverlaySide,
        centerY: Float,
        bulgeAmountPx: Float,
        spanHalfPx: Float,
        bodyColor: Int,
        alpha: Float,
        contourEnabled: Boolean,
        contourHighlight: Float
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
        wavePath.cubicTo(
            edgeX, topY + spanHalfPx * 0.45f,
            tipX, midY - spanHalfPx * 0.36f,
            tipX, midY
        )
        wavePath.cubicTo(
            tipX, midY + spanHalfPx * 0.36f,
            edgeX, botY - spanHalfPx * 0.45f,
            edgeX, botY
        )
        wavePath.close()

        wavePaint.color = ColorHelper.withAlpha(bodyColor, (alpha * 0.90f).coerceIn(0f, 1f))
        canvas.drawPath(wavePath, wavePaint)

        // Kullanıcı talebi: damla efektindeki kontür ayarla kapatılabilir
        if (contourEnabled && contourHighlight > 0.02f) {
            contourPaint.strokeWidth = 1.25f * density
            contourPaint.color = Color.argb(
                (alpha * contourHighlight * 185f).roundToInt().coerceIn(0, 255),
                255, 255, 255
            )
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
        fillProgressReveal: Float = 1f
    ) {
        if (rect.width() <= 1f || rect.height() <= 1f || overallAlpha <= 0.01f) return
        val clampedAlpha = overallAlpha.coerceIn(0f, 1f)
        val ratio = volumeRatio.coerceIn(0f, 1f)

        // %0 sessizde hafif sönükleşme (threshold feedback)
        val zeroMuteDim = if (cfg.thresholdFeedbackEnabled && ratio <= 0.002f) 0.78f else 1f
        val effectiveBodyAlpha = (cfg.barBodyAlpha * clampedAlpha * zeroMuteDim).coerceIn(0f, 1f)

        clipPath.reset()
        clipPath.addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)

        val save = canvas.save()
        canvas.clipPath(clipPath)

        // 1. Ana cam / gövde katmanı
        if (highQuality) {
            updateBodyGradientIfNeeded(rect, cfg.barBodyColor, effectiveBodyAlpha)
            bodyPaint.shader = bodyGradient
            canvas.drawRect(rect, bodyPaint)

            // 2. Pencere bulanıklığı desteklenmese bile çalışan güvenilir çok katmanlı buzlu tabaka
            if (cfg.glassFrostedIntensity > 0.02f) {
                val frostAlpha = (cfg.glassFrostedIntensity * 0.24f * clampedAlpha).coerceIn(0f, 0.35f)
                frostTintPaint.color = ColorHelper.withAlpha(
                    ColorHelper.blend(cfg.barBodyColor, Color.rgb(210, 224, 248), 0.55f),
                    frostAlpha
                )
                canvas.drawRect(rect, frostTintPaint)
            }

            // 3. Mikro gren (plastik hissini kıran gerçek cam dokusu)
            if (cfg.glassGrainIntensity > 0.01f && grainShader != null) {
                grainPaint.alpha = (cfg.glassGrainIntensity * 255f * clampedAlpha).roundToInt().coerceIn(0, 120)
                canvas.drawRect(rect, grainPaint)
            }
        } else {
            bodyPaint.shader = null
            bodyPaint.color = ColorHelper.withAlpha(cfg.barBodyColor, effectiveBodyAlpha)
            canvas.drawRect(rect, bodyPaint)
        }

        // 4. Ses dolgu sütunu (Float hassasiyeti — 7'şer zıplama yok!)
        val fillColorFinal = if (cfg.autoContrastGuard) {
            ColorHelper.ensureContrastFill(cfg.barBodyColor, cfg.barBodyAlpha, cfg.fillColor)
        } else {
            cfg.fillColor
        }
        val fillTop = rect.bottom - rect.height() * ratio
        if (ratio > 0.001f && fillProgressReveal > 0.01f) {
            barRectScratch.set(rect.left, fillTop, rect.right, rect.bottom)
            fillPaint.color = ColorHelper.withAlpha(
                fillColorFinal,
                (cfg.fillAlpha * clampedAlpha * fillProgressReveal).coerceIn(0f, 1f)
            )
            fillPath.reset()
            fillPath.addRect(barRectScratch, Path.Direction.CW)
            canvas.drawPath(fillPath, fillPaint)
        }

        // 5. %100 maksimum sınıra dayandığında ince üst parlama tepkisi
        if (highQuality && cfg.thresholdFeedbackEnabled && ratio >= 0.992f) {
            val topY = rect.top
            if (glowGradient == null || abs(topY - lastGlowTop) > 1f || abs(rect.width() - lastGlowW) > 1f) {
                lastGlowTop = topY
                lastGlowW = rect.width()
                glowGradient = RadialGradient(
                    rect.centerX(), topY + rect.width() * 0.25f, max(rect.width() * 1.15f, 16f),
                    intArrayOf(
                        Color.argb(120, 255, 255, 255),
                        Color.argb(0, 255, 255, 255)
                    ),
                    null,
                    Shader.TileMode.CLAMP
                )
                thresholdGlowPaint.shader = glowGradient
            }
            thresholdGlowPaint.alpha = (clampedAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + rect.width() * 1.4f, thresholdGlowPaint)
        }

        // 6. Hareketle kayan sıvı cam yansıması (Specular Sheen)
        if (highQuality && cfg.glassSheenEnabled) {
            updateSheenIfNeeded(rect)
            shaderMatrix.reset()
            val shiftY = rect.top + (sheenShift01 - 0.5f) * rect.height() * 0.55f
            shaderMatrix.setTranslate(rect.left, shiftY)
            sheenGradient?.setLocalMatrix(shaderMatrix)
            sheenPaint.alpha = (clampedAlpha * 235f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect, sheenPaint)
        }

        canvas.restoreToCount(save)

        // 7. İnce cam kenar parlaması (Specular Rim Highlight)
        val rimStrength = if (highQuality) cfg.blurEdgeHighlight else cfg.blurEdgeHighlight * 0.55f
        if (rimStrength > 0.02f) {
            updateRimIfNeeded(rect, rimStrength)
            rimPaint.strokeWidth = 1.1f * density
            rimPaint.alpha = (clampedAlpha * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, rimPaint)
        }
    }

    // Yumuşak hatlı, modern medya ikonu (Temalardan bağımsız mod rengi alır: Mavi / Sarı / Kırmızı)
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
        iconStrokePaint.strokeWidth = max(1.4f * density, sizePx * 0.088f)

        // Yumuşak hoparlör gövdesi (hafif sola hizalı ki sağdaki dalgalar dengeli otursun)
        val bodyLeft = cx - r * 0.72f
        val bodyRight = cx - r * 0.30f
        val coneRight = cx + r * 0.16f
        iconPath.reset()
        iconPath.moveTo(bodyLeft, cy - r * 0.28f)
        iconPath.lineTo(bodyRight, cy - r * 0.28f)
        iconPath.lineTo(coneRight, cy - r * 0.62f)
        iconPath.lineTo(coneRight, cy + r * 0.62f)
        iconPath.lineTo(bodyRight, cy + r * 0.28f)
        iconPath.lineTo(bodyLeft, cy + r * 0.28f)
        iconPath.close()
        canvas.drawPath(iconPath, iconFillPaint)

        if (isSilent) {
            // Yumuşak çarpı / sessiz çizgisi
            val sx = cx + r * 0.38f
            val sy = cy - r * 0.26f
            val ex = cx + r * 0.80f
            val ey = cy + r * 0.26f
            canvas.drawLine(sx, sy, ex, ey, iconStrokePaint)
            canvas.drawLine(ex, sy, sx, ey, iconStrokePaint)
        } else {
            // Ses seviyesine göre 1..3 arası yumuşak ses dalgası yayı
            val waveCount = when {
                volumeRatio < 0.33f -> 1
                volumeRatio < 0.68f -> 2
                else -> 3
            }
            for (i in 1..waveCount) {
                val rad = r * (0.24f + i * 0.21f)
                val ox = coneRight - r * 0.05f
                waveArcRect.set(ox - rad, cy - rad, ox + rad, cy + rad)
                canvas.drawArc(waveArcRect, -42f, 84f, false, iconStrokePaint)
            }
            if (isVibrate) {
                // Titreşim modunda koninin solunda yumuşak minik titreşim yayı
                val vRad = r * 0.34f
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

// === PARÇA 1/2 SONU — PARÇA 2/2 BU SATIRIN HEMEN ALTINDAN DEVAM EDER ===
// ============================================================================
// 5. FİZİK + PERSPEKTİF + TERS DAMLA İTMELİ ANA SES BARI (OVERLAY VIEW)
// ============================================================================

class VolumeOverlayView(
    context: Context,
    private val callbacks: Callbacks
) : View(context) {

    interface Callbacks {
        fun onVolumeDragRatio(ratio: Float): VolumeApplyResult
        fun onSlimTapped()
        fun onCapsuleLongPressed()
        fun onOverlayFullyHidden()
        fun getRingerMode(): Int
    }

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong().coerceIn(420L, 680L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val choreographer = Choreographer.getInstance()
    private val renderer = IconAndGlassRenderer(context)

    // 3B Perspektif nesneleri (tek sefer tahsis edilir)
    private val camera3D = Camera()
    private val matrix3D = Matrix()
    private val barRect = RectF()
    private val pinchTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var cfg: PrefsConfig = PrefsStore.load(context)
    var phase: OverlayPhase = OverlayPhase.HIDDEN
        private set

    // Yay kanalları (120 Hz alt adımlı)
    private val showProgressSpring = SpringChannel(0f, 360f, 26f)     // 0=gizli, 1=görünür
    private val slimMorphSpring = SpringChannel(0f, 380f, 28f)        // 0=kapsül, 1=ince şerit
    private val volumeVisualSpring = SpringChannel(0.5f, 440f, 34f)   // sürekli Float dolgu
    private val bulgeSpring = SpringChannel(0f, 420f, 24f)            // kenar damla kabarması
    private val pushSpring = SpringChannel(0f, 390f, 25f)             // ters yönlü itme (0..1)
    private val stretchYSpring = SpringChannel(0f, 340f, 20f)         // yönlü lastik esneme
    private val tiltSpring = SpringChannel(0f, 300f, 22f)             // 3B perspektif eğimi
    private val exitProgressSpring = SpringChannel(0f, 420f, 36f)     // 0..1 çıkış ilerlemesi
    private val sheenSpring = SpringChannel(0.5f, 180f, 18f)          // kayan cam parlama

    // Hedefler ve etkileşim durumları
    private var targetVolumeRatio = 0.5f
    private var lastAppliedVolumeStep = -1
    private var isDraggingTouch = false
    private var isVolumeKeyHeld = false
    private var dropAnchorYRatio = 0.42f
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var lastDragY = 0f
    private var movedBeyondSlop = false
    private var longPressTriggered = false
    private var lastTickHapticStep = -1

    // Çizim/kare takibi
    private var choreographerRunning = false
    private var lastFrameNanos = 0L
    private var stutterLogCooldownMs = 0L

    private val idleDismissRunnable = Runnable {
        DiagnosticEngine.safeRunUnit("OverlayTimer") {
            when (phase) {
                // KİLİTLİ KURAL: Kapsülde hiçbir tuşa basılmazsa ince şeride geçmeden doğrudan kapanır
                OverlayPhase.CAPSULE_IDLE, OverlayPhase.SLIM_ACTIVE -> beginExit()
                else -> Unit
            }
        }
    }

    private val longPressRunnable = Runnable {
        DiagnosticEngine.safeRunUnit("OverlayTouch") {
            if (isDraggingTouch && !movedBeyondSlop && phase == OverlayPhase.CAPSULE_IDLE) {
                longPressTriggered = true
                isDraggingTouch = false
                HapticHelper.tick(context, this, strong = true)
                callbacks.onCapsuleLongPressed()
            }
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            choreographerRunning = false
            DiagnosticEngine.safeRunUnit("SpringFrame") {
                val rawDt = if (lastFrameNanos == 0L) 0.0083f else (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                lastFrameNanos = frameTimeNanos
                if (rawDt > 0.14f && phase != OverlayPhase.ENTERING) {
                    val now = SystemClock.uptimeMillis()
                    if (now > stutterLogCooldownMs) {
                        stutterLogCooldownMs = now + 5000L
                        DiagnosticEngine.log(DiagLevel.WARN, "FrameWatchdog", "Uzun kare aralığı algılandı: ${(rawDt * 1000).roundToInt()} ms")
                    }
                }
                val dt = rawDt.coerceIn(0.001f, 0.05f)
                stepPhysicsAndDraw(dt)
            }
        }
    }

    init {
        isClickable = true
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
        applyConfig(cfg)
    }

    fun applyConfig(newCfg: PrefsConfig) {
        cfg = newCfg
        val stiff = cfg.springStiffness
        val damp = cfg.springDamping
        showProgressSpring.stiffness = stiff
        showProgressSpring.damping = damp
        slimMorphSpring.stiffness = stiff * 1.06f
        slimMorphSpring.damping = damp * 1.05f
        bulgeSpring.stiffness = stiff * 1.15f
        bulgeSpring.damping = (damp * 0.88f).coerceAtLeast(10f)
        pushSpring.stiffness = stiff * 1.08f
        pushSpring.damping = (damp * 0.92f).coerceAtLeast(10f)
        stretchYSpring.stiffness = stiff * 0.94f
        stretchYSpring.damping = (damp * 0.78f).coerceAtLeast(10f)
        tiltSpring.stiffness = stiff * 0.82f
        tiltSpring.damping = (damp * 0.86f).coerceAtLeast(10f)
        dropAnchorYRatio = cfg.dropYOffsetRatio
        invalidate()
    }

    fun setCurrentVolumeState(ratio: Float, step: Int, snapVisual: Boolean = false) {
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        lastAppliedVolumeStep = step
        if (snapVisual) {
            volumeVisualSpring.snapTo(targetVolumeRatio)
        }
        startLoopIfNeeded()
    }

    fun showCapsuleFromIdle(ratio: Float, step: Int, fromVolumeKey: Boolean, keyIsUp: Boolean = true) {
        mainHandler.removeCallbacks(idleDismissRunnable)
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        lastAppliedVolumeStep = step
        dropAnchorYRatio = if (fromVolumeKey) {
            if (keyIsUp) 0.30f else 0.56f
        } else {
            cfg.dropYOffsetRatio
        }

        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) {
            phase = OverlayPhase.ENTERING
            exitProgressSpring.snapTo(0f)
            slimMorphSpring.snapTo(0f)
            if (cfg.entryStyle == EntryStyle.SPRING_POP) {
                showProgressSpring.impulse(5.5f)
            } else if (cfg.entryStyle == EntryStyle.EDGE_BULGE) {
                bulgeSpring.impulse(6.8f)
                pushSpring.impulse(4.8f)
            }
            if (cfg.perspectiveEnabled) {
                tiltSpring.impulse(if (cfg.overlaySide == OverlaySide.RIGHT) -3.4f else 3.4f)
            }
            volumeVisualSpring.snapTo(targetVolumeRatio)
        } else {
            phase = OverlayPhase.CAPSULE_IDLE
        }

        if (fromVolumeKey) {
            isVolumeKeyHeld = true
            triggerDirectionalImpulse(up = keyIsUp)
        }
        scheduleIdleDismiss(cfg.capsuleIdleTimeoutMs)
        startLoopIfNeeded()
    }

    fun showSlimDirectly(ratio: Float, step: Int, fromVolumeKey: Boolean, keyIsUp: Boolean = true) {
        mainHandler.removeCallbacks(idleDismissRunnable)
        targetVolumeRatio = ratio.coerceIn(0f, 1f)
        lastAppliedVolumeStep = step
        exitProgressSpring.snapTo(0f)

        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) {
            showProgressSpring.snapTo(0.85f)
            volumeVisualSpring.snapTo(targetVolumeRatio)
        }
        phase = OverlayPhase.SLIM_ACTIVE
        dropAnchorYRatio = if (keyIsUp) 0.30f else 0.56f
        if (fromVolumeKey) {
            isVolumeKeyHeld = true
            triggerDirectionalImpulse(up = keyIsUp)
        }
        scheduleIdleDismiss(cfg.slimIdleTimeoutMs)
        startLoopIfNeeded()
    }

    fun onVolumeKeyReleased() {
        isVolumeKeyHeld = false
        val timeout = if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs
        scheduleIdleDismiss(timeout)
        startLoopIfNeeded()
    }

    fun beginExit() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) return
        isDraggingTouch = false
        isVolumeKeyHeld = false
        phase = OverlayPhase.EXITING
        if (cfg.exitStyle == ExitStyle.PERSPECTIVE_TILT_OUT && cfg.perspectiveEnabled) {
            tiltSpring.impulse(if (cfg.overlaySide == OverlaySide.RIGHT) -5.5f else 5.5f)
        }
        startLoopIfNeeded()
    }

    fun hideImmediately() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        stopLoop()
        isDraggingTouch = false
        isVolumeKeyHeld = false
        phase = OverlayPhase.HIDDEN
        showProgressSpring.snapTo(0f)
        exitProgressSpring.snapTo(0f)
        slimMorphSpring.snapTo(0f)
        bulgeSpring.snapTo(0f)
        pushSpring.snapTo(0f)
        stretchYSpring.snapTo(0f)
        tiltSpring.snapTo(0f)
        visibility = GONE
    }

    private fun triggerDirectionalImpulse(up: Boolean) {
        val dir = if (up) 1f else -1f
        if (cfg.stretchEnabled) {
            stretchYSpring.impulse(dir * 3.8f * cfg.directionalStretchSensitivity * cfg.stretchIntensity)
        }
        if (cfg.perspectiveEnabled) {
            tiltSpring.impulse(dir * 2.1f * cfg.perspectiveIntensity)
        }
        sheenSpring.impulse(dir * 2.2f)
    }

    private fun scheduleIdleDismiss(delayMs: Long) {
        mainHandler.removeCallbacks(idleDismissRunnable)
        if (!isDraggingTouch && !isVolumeKeyHeld) {
            mainHandler.postDelayed(idleDismissRunnable, delayMs.coerceIn(500L, 8000L))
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

        val targetShow = if (phase == OverlayPhase.EXITING || phase == OverlayPhase.HIDDEN) 0f else 1f
        val targetSlim = when {
            phase == OverlayPhase.SLIM_ACTIVE -> 1f
            phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.SLIM_MELT -> 1f
            else -> 0f
        }
        val targetExit = if (phase == OverlayPhase.EXITING) 1f else 0f

        // KRİTİK: Basılı tutulduğu sürece (dokunma veya ses tuşu) damla ve ters itilmiş bar SABİT kalır!
        val holdActive = cfg.dropsEnabled && !safeMode && (isDraggingTouch || isVolumeKeyHeld)
        val targetBulge = if (holdActive) 1f else 0f
        val targetPush = if (holdActive) 1f else 0f
        val targetTilt = if (cfg.perspectiveEnabled && !safeMode && isDraggingTouch) {
            (if (cfg.overlaySide == OverlaySide.RIGHT) -0.45f else 0.45f) * cfg.perspectiveIntensity
        } else 0f
        val targetSheen = (0.25f + targetVolumeRatio * 0.50f).coerceIn(0f, 1f)

        val s1 = showProgressSpring.step(dt, targetShow, speed)
        val s2 = slimMorphSpring.step(dt, targetSlim, speed)
        val s3 = volumeVisualSpring.step(dt, targetVolumeRatio, speed * 1.15f)
        val s4 = bulgeSpring.step(dt, targetBulge, speed)
        val s5 = pushSpring.step(dt, targetPush, speed)
        val s6 = stretchYSpring.step(dt, 0f, speed)
        val s7 = tiltSpring.step(dt, targetTilt, speed)
        val s8 = exitProgressSpring.step(dt, targetExit, if (cfg.exitStyle == ExitStyle.FAST_FADE_SHRINK) speed * 1.45f else speed)
        val s9 = sheenSpring.step(dt, targetSheen, speed)

        if (phase == OverlayPhase.ENTERING && showProgressSpring.value >= 0.86f) {
            phase = OverlayPhase.CAPSULE_IDLE
        }

        invalidate()

        val allSettled = s1 && s2 && s3 && s4 && s5 && s6 && s7 && s8 && s9
        if (phase == OverlayPhase.EXITING && exitProgressSpring.value >= 0.96f && showProgressSpring.value <= 0.04f) {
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

    private fun computeCurrentBarRect(viewW: Float, viewH: Float) {
        val safeMode = DiagnosticEngine.isSafeFallbackActive() || cfg.renderMode == RenderMode.LIGHT_FAST
        val slimT = slimMorphSpring.value.coerceIn(0f, 1.15f)
        val showT = showProgressSpring.value.coerceIn(0f, 1.25f)
        val exitT = exitProgressSpring.value.coerceIn(0f, 1f)

        val capW = cfg.capsuleWidthDp * density
        val capH = cfg.capsuleHeightDp * density
        val slimW = cfg.slimWidthDp * density
        val slimH = cfg.slimHeightDp * density

        var w = capW + (slimW - capW) * slimT.coerceIn(0f, 1f)
        var h = capH + (slimH - capH) * slimT.coerceIn(0f, 1f)

        // Yönlü lastik esneme (squash & stretch)
        val stretchFactor = if (cfg.stretchEnabled && !safeMode) stretchYSpring.value else 0f
        val scaleY = (1f + stretchFactor * 0.14f).coerceIn(0.84f, 1.22f)
        val scaleX = (1f / max(0.84f, scaleY * 0.96f)).coerceIn(0.86f, 1.12f)
        w *= scaleX
        h *= scaleY

        // Giriş animasyonlarına göre geometri
        if (phase == OverlayPhase.ENTERING) {
            when (cfg.entryStyle) {
                EntryStyle.CENTER_EXPAND -> {
                    h *= (0.28f + 0.72f * showT.coerceIn(0f, 1.1f))
                }
                EntryStyle.SPRING_POP -> {
                    val pop = (0.76f + 0.24f * showT).coerceIn(0.6f, 1.14f)
                    w *= pop
                    h *= pop
                }
                EntryStyle.LAYERED_CASCADE -> {
                    w *= (0.72f + 0.28f * showT.coerceIn(0f, 1.05f))
                }
                else -> Unit
            }
        }

        // Çıkış animasyonlarına göre geometri (PINCH_SLIDE_DARKEN dahil)
        if (phase == OverlayPhase.EXITING) {
            when (cfg.exitStyle) {
                ExitStyle.PINCH_SLIDE_DARKEN -> {
                    // Üst ve alt uçları belirgin daralt + kenara kaydır
                    w *= (1f - exitT * 0.44f).coerceAtLeast(0.32f)
                    h *= (1f - exitT * 0.30f).coerceAtLeast(0.55f)
                }
                ExitStyle.CENTER_RETRACT -> {
                    w *= (1f - exitT * 0.65f).coerceAtLeast(0.18f)
                    h *= (1f - exitT * 0.58f).coerceAtLeast(0.25f)
                }
                ExitStyle.FAST_FADE_SHRINK -> {
                    w *= (1f - exitT * 0.22f)
                    h *= (1f - exitT * 0.14f)
                }
                ExitStyle.SLIM_MELT -> {
                    w *= (1f - exitT * 0.35f)
                }
                ExitStyle.PERSPECTIVE_TILT_OUT -> {
                    w *= (1f - exitT * 0.18f)
                }
            }
        }

        val baseMargin = 10f * density
        // KRİTİK: Damla barın bulunduğu kenarın TERSİNE iter (Sağdaysa sola, soldaysa sağa)
        val pushPx = if (cfg.dropsEnabled && !safeMode) {
            cfg.dropPushForceDp * density * pushSpring.value.coerceIn(0f, 1.25f)
        } else 0f
        val entrySlide = (1f - showT.coerceIn(0f, 1f)) * (w * 0.92f + baseMargin)
        val exitSlide = when {
            phase == OverlayPhase.EXITING && (cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN || cfg.exitStyle == ExitStyle.CENTER_RETRACT) ->
                exitT * (w + baseMargin * 1.6f)
            else -> 0f
        }

        val cy = viewH * 0.5f + stretchFactor * 5.5f * density
        val top = cy - h * 0.5f
        val bot = cy + h * 0.5f

        if (cfg.overlaySide == OverlaySide.RIGHT) {
            val right = viewW - baseMargin - pushPx + entrySlide + exitSlide
            barRect.set(right - w, top, right, bot)
        } else {
            val left = baseMargin + pushPx - entrySlide - exitSlide
            barRect.set(left, top, left + w, bot)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (phase == OverlayPhase.HIDDEN) return

        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 2f || viewH <= 2f) return

        val highQuality = !DiagnosticEngine.isSafeFallbackActive() && cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS
        val exitT = exitProgressSpring.value.coerceIn(0f, 1f)
        val showT = showProgressSpring.value.coerceIn(0f, 1f)
        val overallAlpha = if (phase == OverlayPhase.EXITING) {
            (1f - exitT).coerceIn(0f, 1f)
        } else {
            showT
        }
        if (overallAlpha <= 0.01f) return

        computeCurrentBarRect(viewW, viewH)
        val cornerRadius = (min(barRect.width(), barRect.height()) * cfg.cornerRadiusRatio).let { baseR ->
            if (phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN) {
                baseR * (1f + exitT * 0.65f)
            } else baseR
        }

        // 1. Ekran kenarından kavisli damla / giriş dalgası (kontür kapalı veya ayarla açılabilir)
        if (cfg.dropsEnabled && highQuality) {
            val entryWave = if (phase == OverlayPhase.ENTERING && cfg.entryStyle == EntryStyle.EDGE_BULGE) {
                (1f - showT) * 1.15f
            } else 0f
            val bulgeStrength = max(bulgeSpring.value, entryWave).coerceIn(0f, 1.35f)
            val bulgePx = bulgeStrength * cfg.dropExtensionDp * density
            if (bulgePx > 0.6f) {
                renderer.drawEdgeBulgeAndDroplet(
                    canvas = canvas,
                    viewWidth = viewW,
                    viewHeight = viewH,
                    side = cfg.overlaySide,
                    centerY = viewH * dropAnchorYRatio.coerceIn(0.18f, 0.82f),
                    bulgeAmountPx = bulgePx,
                    spanHalfPx = (barRect.height() * 0.34f).coerceAtLeast(28f * density),
                    bodyColor = cfg.barBodyColor,
                    alpha = overallAlpha,
                    contourEnabled = cfg.dropContourEnabled,
                    contourHighlight = cfg.blurEdgeHighlight
                )
            }
        }

        // 2. 3B Perspektif dönüşümü (aktifse)
        val savePersp = canvas.save()
        if (cfg.perspectiveEnabled && highQuality) {
            val baseAngle = tiltSpring.value * cfg.perspectiveAngleDeg * cfg.perspectiveIntensity
            val exitExtra = if (phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.PERSPECTIVE_TILT_OUT) {
                val sideSign = if (cfg.overlaySide == OverlaySide.RIGHT) -1f else 1f
                sideSign * exitT * 38f
            } else 0f
            val totalYaw = (baseAngle + exitExtra).coerceIn(-44f, 44f)
            if (abs(totalYaw) > 0.25f) {
                val pivotX = if (cfg.overlaySide == OverlaySide.RIGHT) barRect.right else barRect.left
                val pivotY = barRect.centerY()
                camera3D.save()
                camera3D.setLocation(0f, 0f, -8f * density)
                camera3D.rotateY(totalYaw)
                camera3D.getMatrix(matrix3D)
                camera3D.restore()
                matrix3D.preTranslate(-pivotX, -pivotY)
                matrix3D.postTranslate(pivotX, pivotY)
                canvas.concat(matrix3D)
            }
        }

        // 3. Sıvı cam gövde + güvenilir buzlu zemin + sürekli Float ses dolgusu
        val fillReveal = if (phase == OverlayPhase.ENTERING && cfg.entryStyle == EntryStyle.LAYERED_CASCADE) {
            ((showT - 0.22f) / 0.78f).coerceIn(0f, 1f)
        } else 1f
        val drawVol = if (cfg.smoothVisualTracking) volumeVisualSpring.value else targetVolumeRatio

        renderer.drawLiquidGlassBar(
            canvas = canvas,
            rect = barRect,
            cornerRadius = cornerRadius,
            volumeRatio = drawVol,
            cfg = cfg,
            overallAlpha = overallAlpha,
            sheenShift01 = sheenSpring.value,
            highQuality = highQuality,
            fillProgressReveal = fillReveal
        )

        // PINCH_SLIDE_DARKEN çıkışında ek kararma katmanı
        if (phase == OverlayPhase.EXITING && cfg.exitStyle == ExitStyle.PINCH_SLIDE_DARKEN && exitT > 0.05f) {
            pinchTintPaint.color = Color.argb((exitT * 150f).roundToInt().coerceIn(0, 175), 0, 0, 0)
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, pinchTintPaint)
        }

        // 4. Yumuşak hatlı medya ikonu (tema-kilitli bağımsız Mavi / Sarı / Kırmızı mod rengi)
        val iconFade = (1f - slimMorphSpring.value * 1.45f).coerceIn(0f, 1f) * fillReveal
        if (iconFade > 0.04f && barRect.width() > 26f * density) {
            val ringer = callbacks.getRingerMode()
            val iconCol = cfg.resolveIconColor(ringer, targetVolumeRatio <= 0.002f)
            val iconSize = (barRect.width() * 0.44f).coerceIn(14f * density, 26f * density)
            renderer.drawSoftSpeakerIcon(
                canvas = canvas,
                cx = barRect.centerX(),
                cy = barRect.bottom - barRect.width() * 0.46f,
                sizePx = iconSize,
                volumeRatio = drawVol,
                ringerMode = ringer,
                iconColor = iconCol,
                alpha = overallAlpha * iconFade
            )
        }

        canvas.restoreToCount(savePersp)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (phase == OverlayPhase.HIDDEN || phase == OverlayPhase.EXITING) return false
        return DiagnosticEngine.safeRun("OverlayTouch", false) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(idleDismissRunnable)
                    mainHandler.removeCallbacks(longPressRunnable)
                    touchDownX = event.x
                    touchDownY = event.y
                    lastDragY = event.y
                    movedBeyondSlop = false
                    longPressTriggered = false
                    isDraggingTouch = true
                    dropAnchorYRatio = (event.y / max(height.toFloat(), 1f)).coerceIn(0.18f, 0.82f)
                    if (phase == OverlayPhase.CAPSULE_IDLE) {
                        // Kaydırmadan basılı tutma -> Gelişmiş ses menüsü
                        mainHandler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    }
                    startLoopIfNeeded()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered || !isDraggingTouch) return@safeRun true
                    val dx = event.x - touchDownX
                    val dy = event.y - touchDownY
                    if (!movedBeyondSlop && (dx * dx + dy * dy) > touchSlop * touchSlop) {
                        movedBeyondSlop = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (movedBeyondSlop) {
                        val deltaY = lastDragY - event.y // Yukarı = pozitif
                        lastDragY = event.y
                        dropAnchorYRatio = (event.y / max(height.toFloat(), 1f)).coerceIn(0.18f, 0.82f)

                        // Aşırı hassas eksen eşleme: %0'dan %100'e kesintisiz Float
                        val barH = max(barRect.height(), 80f * density)
                        val barTop = barRect.top
                        val rawRatio = (1f - ((event.y - barTop) / barH)).coerceIn(0f, 1f)
                        targetVolumeRatio = rawRatio

                        val res = callbacks.onVolumeDragRatio(rawRatio)
                        lastAppliedVolumeStep = res.step

                        if (cfg.hapticTickEnabled && res.step != lastTickHapticStep) {
                            lastTickHapticStep = res.step
                            val atEdge = res.step == 0 || res.step == res.maxStep
                            HapticHelper.tick(context, this, strong = atEdge)
                        }

                        // Yönlü esneme ve alt/üst lastik geri tepmesi
                        if (abs(deltaY) > 0.5f && cfg.stretchEnabled) {
                            val edgeBoost = if (rawRatio <= 0.005f || rawRatio >= 0.995f) 1.55f else 1.0f
                            val dirImpulse = (deltaY / barH) * 16f * edgeBoost * cfg.directionalStretchSensitivity * cfg.stretchIntensity
                            stretchYSpring.impulse(dirImpulse.coerceIn(-4.2f, 4.2f))
                        }
                        if (cfg.perspectiveEnabled) {
                            tiltSpring.impulse(((deltaY / barH) * 4.5f).coerceIn(-1.4f, 1.4f))
                        }
                        startLoopIfNeeded()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    val wasTap = !movedBeyondSlop && !longPressTriggered
                    isDraggingTouch = false
                    if (wasTap && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (phase == OverlayPhase.SLIM_ACTIVE) {
                            callbacks.onSlimTapped()
                        } else {
                            scheduleIdleDismiss(cfg.capsuleIdleTimeoutMs)
                        }
                    } else if (!longPressTriggered) {
                        val timeout = if (phase == OverlayPhase.SLIM_ACTIVE) cfg.slimIdleTimeoutMs else cfg.capsuleIdleTimeoutMs
                        scheduleIdleDismiss(timeout)
                    }
                    startLoopIfNeeded()
                    true
                }
                else -> false
            }
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(idleDismissRunnable)
        mainHandler.removeCallbacks(longPressRunnable)
        stopLoop()
        super.onDetachedFromWindow()
    }

    fun release() {
        hideImmediately()
        renderer.release()
    }
}

// ============================================================================
// 6. UZUN BASMADA AÇILAN GELİŞMİŞ SES MENÜSÜ (ALT DAİRE YOK — SOUND ASSISTANT,
//    BLUETOOTH ÇIKIŞ DEĞİŞTİRME, GERÇEK 5-BANT EQ + SAMSUNG EQ YÖNLENDİRME)
// ============================================================================

class AdvancedSoundMenuView(
    context: Context,
    private val cfgProvider: () -> PrefsConfig,
    private val onConfigChanged: (PrefsConfig) -> Unit,
    private val btController: BluetoothOutputController,
    private val eqController: RealEqualizerController,
    private val onDismissRequested: () -> Unit
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var mediaSeekBar: SeekBar? = null
    private var mediaPercentText: TextView? = null
    private var btStatusText: TextView? = null
    private var eqStatusText: TextView? = null

    init {
        buildContent()
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    private fun cardBg(color: Int, alpha: Float, radiusDp: Float = 20f, strokeAlpha: Int = 52): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(ColorHelper.withAlpha(color, alpha))
            setStroke(dp(1f), Color.argb(strokeAlpha, 255, 255, 255))
        }
    }

    private fun pillBg(bgColor: Int, strokeColor: Int = Color.argb(55, 255, 255, 255)): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setColor(bgColor)
            setStroke(dp(1f), strokeColor)
        }
    }

    private fun buildContent() {
        removeAllViews()
        val cfg = cfgProvider()

        // Yarı saydam arka perde (dışa dokununca menü kapanır)
        setBackgroundColor(Color.argb(145, 5, 8, 14))
        setOnClickListener { onDismissRequested() }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            setOnClickListener { onDismissRequested() }
        }
        val scrollLp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            leftMargin = dp(18f)
            rightMargin = dp(18f)
            topMargin = dp(32f)
            bottomMargin = dp(32f)
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(18f)
            setPadding(pad, pad, pad, pad)
            background = cardBg(cfg.barBodyColor, max(cfg.barBodyAlpha, 0.88f), 26f, 68)
            isClickable = true
            isFocusable = true
        }

        // Üst başlık + Kapat
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = "Gelişmiş Ses Kontrolleri"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "Kapat"
            setTextColor(Color.rgb(225, 232, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = pillBg(Color.argb(45, 255, 255, 255))
            setOnClickListener { onDismissRequested() }
        }
        header.addView(titleTv)
        header.addView(closeBtn)
        card.addView(header)

        // Zil Modu Seçici (Tema-kilitli Mavi / Sarı / Kırmızı renkler)
        val ringerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(14f)
            layoutParams = lp
        }
        val currentRinger = DiagnosticEngine.safeRun("AudioBridge", AudioManager.RINGER_MODE_NORMAL) {
            audioManager.ringerMode
        }
        val modes = listOf(
            Triple("Sesli", AudioManager.RINGER_MODE_NORMAL, cfg.iconNormalColor),
            Triple("Titreşim", AudioManager.RINGER_MODE_VIBRATE, cfg.iconVibrateColor),
            Triple("Sessiz", AudioManager.RINGER_MODE_SILENT, cfg.iconSilentColor)
        )
        modes.forEachIndexed { idx, (label, mode, modeColor) ->
            val selected = currentRinger == mode
            val btn = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (selected) Color.WHITE else Color.argb(205, 225, 232, 245))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
                background = pillBg(
                    if (selected) ColorHelper.withAlpha(modeColor, 0.36f) else Color.argb(26, 255, 255, 255),
                    if (selected) ColorHelper.withAlpha(modeColor, 0.90f) else Color.argb(45, 255, 255, 255)
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(8f)
                }
                setOnClickListener {
                    DiagnosticEngine.safeRunUnit("AudioBridge") {
                        audioManager.ringerMode = mode
                    }
                    HapticHelper.tick(context, this, strong = true)
                    buildContent()
                }
            }
            ringerRow.addView(btn)
        }
        card.addView(ringerRow)

        // Tüm Gerçek Ses Kanalları (Medya, Zil, Bildirim, Alarm, Arama, Asistan)
        addSectionHeader(card, "Ses Kanalları (Hassas Float Kontrolü)")
        addStreamSlider(card, "Medya", AudioManager.STREAM_MUSIC, isMedia = true, accentColor = cfg.iconNormalColor)
        addStreamSlider(card, "Zil Sesi", AudioManager.STREAM_RING, isMedia = false, accentColor = cfg.iconVibrateColor)
        addStreamSlider(card, "Bildirim", AudioManager.STREAM_NOTIFICATION, isMedia = false, accentColor = Color.rgb(120, 198, 255))
        addStreamSlider(card, "Alarm", AudioManager.STREAM_ALARM, isMedia = false, accentColor = Color.rgb(255, 168, 76))
        addStreamSlider(card, "Arama", AudioManager.STREAM_VOICE_CALL, isMedia = false, accentColor = Color.rgb(104, 224, 152))
        addStreamSlider(card, "Asistan", VolumeMath.resolveAssistantStream(), isMedia = false, accentColor = Color.rgb(196, 148, 255))

        // 1. Samsung Sound Assistant Kısayolu (Ses ayarlarının hemen altında)
        addSectionHeader(card, "Samsung Sound Assistant")
        val saBtn = TextView(context).apply {
            text = "Sound Assistant'ı Aç (150 Adım / Ayrı Uygulama Sesi)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = pillBg(Color.argb(66, 10, 132, 255), Color.argb(170, 94, 174, 255))
            setOnClickListener {
                onDismissRequested()
                SystemShortcuts.openSoundAssistant(context)
            }
        }
        card.addView(saBtn)

        // 2. Bluetooth Ses Çıkışı Değiştirme (Telefon Hoparlörü <-> Bluetooth)
        addSectionHeader(card, "Ses Çıkışı (Hoparlör ↔ Bluetooth)")
        val btConnected = btController.isBtConnected()
        val btName = btController.getPrimaryBtLabel() ?: "Bağlı cihaz yok"
        val statusTv = TextView(context).apply {
            text = if (btConnected) "Algılanan Bluetooth: $btName" else "Bluetooth bağlı değil — sadece hoparlör aktif"
            setTextColor(Color.argb(210, 210, 224, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(8f))
        }
        btStatusText = statusTv
        card.addView(statusTv)

        val btRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val spkBtn = TextView(context).apply {
            text = "Cihaz Hoparlörü"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8f), dp(11f), dp(8f), dp(11f))
            background = pillBg(Color.argb(42, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val res = btController.switchOutput(toBluetooth = false)
                btStatusText?.text = res.message
                HapticHelper.tick(context, this)
                if (!res.success) SystemShortcuts.openBluetoothPanel(context)
            }
        }
        val btBtn = TextView(context).apply {
            text = "Bluetooth Çıkışı"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8f), dp(11f), dp(8f), dp(11f))
            background = pillBg(
                if (btConnected) Color.argb(66, 48, 209, 88) else Color.argb(24, 255, 255, 255),
                if (btConnected) Color.argb(170, 48, 209, 88) else Color.argb(40, 255, 255, 255)
            )
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8f)
            }
            setOnClickListener {
                val res = btController.switchOutput(toBluetooth = true)
                btStatusText?.text = res.message
                HapticHelper.tick(context, this)
                if (!res.success) SystemShortcuts.openBluetoothPanel(context)
            }
        }
        btRow.addView(spkBtn)
        btRow.addView(btBtn)
        card.addView(btRow)

        val btPanelLink = TextView(context).apply {
            text = "Bluetooth / Çıkış Panelini Aç"
            setTextColor(Color.rgb(154, 202, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8f), 0, 0)
            setOnClickListener {
                onDismissRequested()
                SystemShortcuts.openBluetoothPanel(context)
            }
        }
        card.addView(btPanelLink)

        // 3. Gerçek Ekolayzır Kontrolleri + Samsung EQ Yönlendirmesi
        addSectionHeader(card, "Gerçek Ekolayzır + Samsung EQ")
        eqController.attachAndApply(cfg)

        val eqTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val eqState = TextView(context).apply {
            text = eqController.getStatusText()
            setTextColor(Color.argb(200, 210, 224, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        eqStatusText = eqState
        val eqSwitch = Switch(context).apply {
            isChecked = cfg.eqEnabled
            setOnCheckedChangeListener { _, checked ->
                val updated = cfgProvider().copy(eqEnabled = checked)
                onConfigChanged(updated)
                eqController.setEnabled(checked)
                eqStatusText?.text = eqController.getStatusText()
            }
        }
        eqTop.addView(eqState)
        eqTop.addView(eqSwitch)
        card.addView(eqTop)

        val labels = eqController.getBandLabels()
        val count = eqController.getBandCount().coerceIn(1, 8)
        for (i in 0 until count) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3f), 0, dp(3f))
            }
            val lbl = TextView(context).apply {
                text = labels.getOrElse(i) { "B${i + 1}" }
                setTextColor(Color.rgb(218, 226, 242))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(dp(58f), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val normVal = cfg.eqBandLevels.getOrElse(i) { 0f }.coerceIn(-1f, 1f)
            val valTv = TextView(context).apply {
                text = String.format(Locale.US, "%+.0f%%", normVal * 100f)
                setTextColor(Color.rgb(174, 198, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(44f), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val sb = SeekBar(context).apply {
                max = 200
                progress = ((normVal + 1f) * 100f).roundToInt().coerceIn(0, 200)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val n = ((progress - 100) / 100f).coerceIn(-1f, 1f)
                        valTv.text = String.format(Locale.US, "%+.0f%%", n * 100f)
                        if (fromUser) {
                            eqController.setBandNormalized(i, n)
                            val old = cfgProvider()
                            val list = old.eqBandLevels.toMutableList()
                            while (list.size <= i) list.add(0f)
                            list[i] = n
                            onConfigChanged(old.copy(eqBandLevels = list))
                        }
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            row.addView(lbl)
            row.addView(sb)
            row.addView(valTv)
            card.addView(row)
        }

        val samsungEqBtn = TextView(context).apply {
            text = "Samsung'un Ekolayzır / Dolby Ayarlarını Aç"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = pillBg(Color.argb(56, 175, 82, 222), Color.argb(170, 210, 145, 255))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
            setOnClickListener {
                onDismissRequested()
                SystemShortcuts.openSamsungEqualizer(context)
            }
        }
        card.addView(samsungEqBtn)

        scroll.addView(card)
        addView(scroll, scrollLp)
    }

    private fun addSectionHeader(parent: LinearLayout, title: String) {
        val tv = TextView(context).apply {
            text = title
            setTextColor(Color.argb(180, 185, 206, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(14f), 0, dp(6f))
        }
        parent.addView(tv)
    }

    private fun addStreamSlider(
        parent: LinearLayout,
        label: String,
        streamType: Int,
        isMedia: Boolean,
        accentColor: Int
    ) {
        val maxStep = VolumeMath.getStreamMaxSafe(audioManager, streamType)
        val curStep = VolumeMath.getStreamStepSafe(audioManager, streamType)
        val initRatio = VolumeMath.stepToRatio(curStep, maxStep)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2f), 0, dp(6f))
        }
        val topLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameTv = TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val pctTv = TextView(context).apply {
            text = "${(initRatio * 100f).roundToInt()}% ($curStep/$maxStep)"
            setTextColor(Color.argb(210, 210, 224, 245))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        topLine.addView(nameTv)
        topLine.addView(pctTv)
        row.addView(topLine)

        var lastStep = curStep
        val sb = SeekBar(context).apply {
            max = 1000
            progress = (initRatio * 1000f).roundToInt().coerceIn(0, 1000)
            progressTintList = android.content.res.ColorStateList.valueOf(accentColor)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val ratio = progress / 1000f
                    val dynamicMax = VolumeMath.getStreamMaxSafe(audioManager, streamType)
                    val targetStep = VolumeMath.ratioToStep(ratio, dynamicMax)
                    pctTv.text = "${(ratio * 100f).roundToInt()}% ($targetStep/$dynamicMax)"
                    if (fromUser && targetStep != lastStep) {
                        lastStep = targetStep
                        VolumeMath.setStreamStepSafe(audioManager, streamType, targetStep)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        if (isMedia) {
            mediaSeekBar = sb
            mediaPercentText = pctTv
        }
        row.addView(sb)
        parent.addView(row)
    }

    fun syncMediaFromExternal() {
        val maxStep = VolumeMath.getMaxMediaStep(audioManager)
        val curStep = VolumeMath.getCurrentMediaStep(audioManager)
        val ratio = VolumeMath.stepToRatio(curStep, maxStep)
        mediaSeekBar?.progress = (ratio * 1000f).roundToInt().coerceIn(0, 1000)
        mediaPercentText?.text = "${(ratio * 100f).roundToInt()}% ($curStep/$maxStep)"
    }
}

// ============================================================================
// 7. ERİŞİLEBİLİRLİK SERVİSİ (TYPE_ACCESSIBILITY_OVERLAY + TUŞ YAKALAMA)
// ============================================================================

class VolumeAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_PREVIEW_CAPSULE = "com.iosvolume.control.ACTION_PREVIEW_CAPSULE"
        const val ACTION_PREVIEW_SLIM = "com.iosvolume.control.ACTION_PREVIEW_SLIM"
        const val ACTION_PREVIEW_MENU = "com.iosvolume.control.ACTION_PREVIEW_MENU"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
    }

    private lateinit var windowManager: WindowManager
    private lateinit var audioManager: AudioManager
    private lateinit var btController: BluetoothOutputController
    private lateinit var eqController: RealEqualizerController

    private var cfg: PrefsConfig = PrefsConfig()
    private var barView: VolumeOverlayView? = null
    private var barParams: WindowManager.LayoutParams? = null
    private var isBarAttached = false

    private var menuView: AdvancedSoundMenuView? = null
    private var isMenuAttached = false

    private var lastKnownMediaStep = -1
    private var receiversRegistered = false

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            DiagnosticEngine.safeRunUnit("ServiceReceiver") {
                when (action) {
                    PrefsStore.ACTION_PREFS_UPDATED -> {
                        cfg = PrefsStore.load(this@VolumeAccessibilityService)
                        barView?.applyConfig(cfg)
                        updateBarWindowLayout()
                        if (cfg.eqEnabled) {
                            eqController.attachAndApply(cfg)
                        } else {
                            eqController.release()
                        }
                    }
                    ACTION_PREVIEW_CAPSULE -> {
                        attachBarIfNeeded()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        barView?.showCapsuleFromIdle(VolumeMath.stepToRatio(cur, maxV), cur, fromVolumeKey = false)
                    }
                    ACTION_PREVIEW_SLIM -> {
                        attachBarIfNeeded()
                        val maxV = VolumeMath.getMaxMediaStep(audioManager)
                        val cur = VolumeMath.getCurrentMediaStep(audioManager)
                        barView?.showSlimDirectly(VolumeMath.stepToRatio(cur, maxV), cur, fromVolumeKey = false)
                    }
                    ACTION_PREVIEW_MENU -> {
                        openExpandedMenu()
                    }
                    VOLUME_CHANGED_ACTION -> {
                        val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                        if (stream == AudioManager.STREAM_MUSIC) {
                            val maxV = VolumeMath.getMaxMediaStep(audioManager)
                            val cur = VolumeMath.getCurrentMediaStep(audioManager)
                            lastKnownMediaStep = cur
                            barView?.setCurrentVolumeState(VolumeMath.stepToRatio(cur, maxV), cur)
                            menuView?.syncMediaFromExternal()
                        }
                    }
                    AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                        barView?.invalidate()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        DiagnosticEngine.install(this)
        DiagnosticEngine.log(DiagLevel.INFO, "Service", "VolumeAccessibilityService bağlandı")
        DiagnosticEngine.safeRunUnit("ServiceInit") {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            btController = BluetoothOutputController(this)
            eqController = RealEqualizerController(this)
            cfg = PrefsStore.load(this)

            if (cfg.eqEnabled) eqController.attachAndApply(cfg)

            // Fiziksel ses tuşlarını filtrelemek için zorunlu servis bilgisi
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            serviceInfo = info

            registerReceiversSafe()
            attachBarIfNeeded()
        }
    }

    private fun registerReceiversSafe() {
        if (receiversRegistered) return
        val localFilter = IntentFilter().apply {
            addAction(PrefsStore.ACTION_PREFS_UPDATED)
            addAction(ACTION_PREVIEW_CAPSULE)
            addAction(ACTION_PREVIEW_SLIM)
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

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun buildBarWindowParams(): WindowManager.LayoutParams {
        val dm = resources.displayMetrics
        val winW = dp(max(cfg.capsuleWidthDp, 68f) + cfg.dropExtensionDp + cfg.dropPushForceDp + 28f)
        val winH = dp(max(cfg.capsuleHeightDp, cfg.slimHeightDp) + 64f)
        val gravitySide = if (cfg.overlaySide == OverlaySide.RIGHT) Gravity.END else Gravity.START
        val yOffset = (dm.heightPixels * cfg.verticalPositionRatio).roundToInt()

        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        val supportsWindowBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            cfg.windowBlurEnabled &&
            !DiagnosticEngine.isSafeFallbackActive() &&
            cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS &&
            DiagnosticEngine.safeRun("BlurCheck", false) { windowManager.isCrossWindowBlurEnabled }

        if (supportsWindowBlur) {
            flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        }

        return WindowManager.LayoutParams(
            winW,
            winH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or gravitySide
            x = 0
            y = yOffset.coerceIn(dp(24f), (dm.heightPixels - winH).coerceAtLeast(dp(24f)))
            if (supportsWindowBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = dp(cfg.blurRadiusDp.coerceIn(0f, 36f))
            }
        }
    }

    private fun attachBarIfNeeded() {
        if (isBarAttached && barView != null) return
        DiagnosticEngine.safeRunUnit("WindowManager") {
            val view = barView ?: VolumeOverlayView(this, object : VolumeOverlayView.Callbacks {
                override fun onVolumeDragRatio(ratio: Float): VolumeApplyResult {
                    val res = VolumeMath.applyMediaRatio(audioManager, ratio, lastKnownMediaStep)
                    lastKnownMediaStep = res.step
                    menuView?.syncMediaFromExternal()
                    return res
                }

                override fun onSlimTapped() {
                    val maxV = VolumeMath.getMaxMediaStep(audioManager)
                    val cur = VolumeMath.getCurrentMediaStep(audioManager)
                    barView?.showCapsuleFromIdle(VolumeMath.stepToRatio(cur, maxV), cur, fromVolumeKey = false)
                }

                override fun onCapsuleLongPressed() {
                    barView?.hideImmediately()
                    openExpandedMenu()
                }

                override fun onOverlayFullyHidden() {
                    // Bellek temizliği için gizliyken pencereyi boşa çıkar
                    detachBarSafe()
                }

                override fun getRingerMode(): Int {
                    return DiagnosticEngine.safeRun("AudioBridge", AudioManager.RINGER_MODE_NORMAL) {
                        audioManager.ringerMode
                    }
                }
            }).also {
                it.applyConfig(cfg)
                it.visibility = View.GONE
                barView = it
            }

            val lp = buildBarWindowParams()
            barParams = lp
            windowManager.addView(view, lp)
            isBarAttached = true
        }
    }

    private fun updateBarWindowLayout() {
        if (!isBarAttached || barView == null) return
        DiagnosticEngine.safeRunUnit("WindowManager") {
            val lp = buildBarWindowParams()
            barParams = lp
            windowManager.updateViewLayout(barView, lp)
        }
    }

    private fun detachBarSafe() {
        if (!isBarAttached || barView == null) return
        DiagnosticEngine.safeRunUnit("WindowManager") {
            windowManager.removeViewImmediate(barView)
        }
        isBarAttached = false
    }

    private fun openExpandedMenu() {
        if (isMenuAttached) return
        DiagnosticEngine.safeRunUnit("MenuOverlay") {
            val menu = AdvancedSoundMenuView(
                context = this,
                cfgProvider = { cfg },
                onConfigChanged = { updated ->
                    cfg = updated
                    PrefsStore.save(this, updated)
                },
                btController = btController,
                eqController = eqController,
                onDismissRequested = { closeExpandedMenu() }
            )
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            )
            menuView = menu
            windowManager.addView(menu, lp)
            isMenuAttached = true
        }
    }

    private fun closeExpandedMenu() {
        if (!isMenuAttached || menuView == null) return
        DiagnosticEngine.safeRunUnit("MenuOverlay") {
            windowManager.removeViewImmediate(menuView)
        }
        menuView = null
        isMenuAttached = false
        // EQ kapalıysa boşta ses oturumunu serbest bırak (RAM tasarrufu)
        if (!cfg.eqEnabled) {
            eqController.release()
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyEvent(event)
        }
        if (!::audioManager.isInitialized) return super.onKeyEvent(event)

        return DiagnosticEngine.safeRun("KeyEvent", false) {
            val isUp = code == KeyEvent.KEYCODE_VOLUME_UP
            val dir = if (isUp) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    val maxV = VolumeMath.getMaxMediaStep(audioManager)
                    val cur = VolumeMath.getCurrentMediaStep(audioManager)
                    val nextStep = (cur + if (isUp) 1 else -1).coerceIn(0, maxV)
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                    lastKnownMediaStep = nextStep
                    val ratio = VolumeMath.stepToRatio(nextStep, maxV)

                    if (isMenuAttached) {
                        menuView?.syncMediaFromExternal()
                        return@safeRun true
                    }

                    attachBarIfNeeded()
                    val v = barView ?: return@safeRun false
                    when (v.phase) {
                        OverlayPhase.HIDDEN, OverlayPhase.EXITING -> {
                            // İlk tuş basışı -> Kapsül açılır (bekleme süresinde basılmazsa şeride geçmeden kapanır)
                            v.showCapsuleFromIdle(ratio, nextStep, fromVolumeKey = true, keyIsUp = isUp)
                        }
                        OverlayPhase.CAPSULE_IDLE, OverlayPhase.ENTERING -> {
                            // Kapsül açıkken tekrar ses tuşuna basıldı -> İnce şeride yumuşak geçiş
                            v.showSlimDirectly(ratio, nextStep, fromVolumeKey = true, keyIsUp = isUp)
                        }
                        OverlayPhase.SLIM_ACTIVE -> {
                            v.showSlimDirectly(ratio, nextStep, fromVolumeKey = true, keyIsUp = isUp)
                        }
                        OverlayPhase.EXPANDED_MENU -> Unit
                    }
                    true
                }
                KeyEvent.ACTION_UP -> {
                    barView?.onVolumeKeyReleased()
                    true
                }
                else -> true
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Sistem erişilebilirlik ağaçlarını taramayarak CPU/RAM kullanımını sıfıra yakın tutarız.
    }

    override fun onInterrupt() {
        barView?.hideImmediately()
        closeExpandedMenu()
    }

    override fun onDestroy() {
        DiagnosticEngine.safeRunUnit("ServiceDestroy") {
            if (receiversRegistered) {
                unregisterReceiver(systemReceiver)
                receiversRegistered = false
            }
            closeExpandedMenu()
            detachBarSafe()
            barView?.release()
            barView = null
            eqController.release()
            btController.release()
        }
        super.onDestroy()
    }
}

// ============================================================================
// 8. TAM SPEKTRUM RENK ÇEMBERİ + KOYULUK + ŞEFFAFLIK SEÇİCİ & CANLI ÖNİZLEME
// ============================================================================

class ColorWheelPickerView(
    context: Context,
    initialColor: Int,
    private val onColorChanged: (Int) -> Unit
) : View(context) {
    private val hsv = FloatArray(3)
    private var wheelRadius = 100f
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

    fun getCurrentColor(): Int = Color.HSVToColor(hsv)
    fun getCurrentBrightness(): Float = hsv[2]

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w * 0.5f
        cy = h * 0.5f
        wheelRadius = (min(w, h) * 0.44f).coerceAtLeast(30f)
        huePaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(
                Color.RED, Color.MAGENTA, Color.BLUE, Color.CYAN,
                Color.GREEN, Color.YELLOW, Color.RED
            ),
            null
        )
        satPaint.shader = RadialGradient(
            cx, cy, wheelRadius,
            Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawCircle(cx, cy, wheelRadius, huePaint)
        canvas.drawCircle(cx, cy, wheelRadius, satPaint)

        // Seçili koyuluk (value) filtresi
        val darkAlpha = ((1f - hsv[2]) * 210f).roundToInt().coerceIn(0, 210)
        if (darkAlpha > 0) {
            thumbFill.color = Color.argb(darkAlpha, 0, 0, 0)
            canvas.drawCircle(cx, cy, wheelRadius, thumbFill)
        }

        val angleRad = Math.toRadians(hsv[0].toDouble())
        val dist = hsv[1] * wheelRadius
        val tx = (cx + kotlin.math.cos(angleRad) * dist).toFloat()
        val ty = (cy + kotlin.math.sin(angleRad) * dist).toFloat()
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
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val angleDeg = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            hsv[0] = ((angleDeg % 360f) + 360f) % 360f
            hsv[1] = (dist / max(wheelRadius, 1f)).coerceIn(0f, 1f)
            invalidate()
            onColorChanged(Color.HSVToColor(hsv))
            return true
        }
        return super.onTouchEvent(event)
    }
}

class BarPreviewView(context: Context) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val renderer = IconAndGlassRenderer(context)
    private val rect = RectF()
    private val checkerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cfg: PrefsConfig = PrefsConfig()

    fun update(newCfg: PrefsConfig) {
        cfg = newCfg
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        // Arka planda şeffaflığı net gösteren yumuşak renk gradyanı
        checkerPaint.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(Color.rgb(22, 34, 62), Color.rgb(66, 36, 78), Color.rgb(18, 62, 72)),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(0f, 0f, w, h, 18f * density, 18f * density, checkerPaint)

        val highQ = cfg.renderMode == RenderMode.HIGH_QUALITY_GLASS && !DiagnosticEngine.isSafeFallbackActive()
        val bw = 46f * density
        val bh = (h * 0.78f).coerceAtMost(132f * density)
        val spacing = 22f * density
        val startX = w * 0.5f - (bw * 1.5f + spacing)
        val top = (h - bh) * 0.5f

        val samples = listOf(
            Triple(0.76f, AudioManager.RINGER_MODE_NORMAL, cfg.iconNormalColor),
            Triple(0.50f, AudioManager.RINGER_MODE_VIBRATE, cfg.iconVibrateColor),
            Triple(0.0f, AudioManager.RINGER_MODE_SILENT, cfg.iconSilentColor)
        )
        samples.forEachIndexed { idx, (ratio, mode, iconCol) ->
            val left = startX + idx * (bw + spacing)
            rect.set(left, top, left + bw, top + bh)
            val rad = min(bw, bh) * cfg.cornerRadiusRatio
            renderer.drawLiquidGlassBar(canvas, rect, rad, ratio, cfg, 1f, 0.45f, highQ)
            renderer.drawSoftSpeakerIcon(
                canvas, rect.centerX(), rect.bottom - bw * 0.44f,
                bw * 0.42f, ratio, mode, iconCol, 1f
            )
        }
    }

    override fun onDetachedFromWindow() {
        renderer.release()
        super.onDetachedFromWindow()
    }
}

// ============================================================================
// 9. SEKMELİ, SAYDAM-BULANIKLI MODERN AYAR EKRANI (MATERIAL YOU DIŞI ÖZEL UI)
// ============================================================================

class MainActivity : Activity() {

    private val density by lazy { resources.displayMetrics.density }
    private lateinit var cfg: PrefsConfig
    private var activeTab = 0
    private lateinit var contentHost: LinearLayout
    private lateinit var tabBarHost: LinearLayout
    private var previewView: BarPreviewView? = null
    private var tempEqController: RealEqualizerController? = null

    private fun dp(v: Float): Int = (v * density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticEngine.install(this)
        DiagnosticEngine.markBootStart(this)

        try {
            cfg = PrefsStore.load(this)
            applyWindowBackdrop()
            buildRootUi()
            DiagnosticEngine.markBootSuccess(this)
        } catch (t: Throwable) {
            DiagnosticEngine.log(DiagLevel.CRASH, "MainActivity", "Açılış hatası yakalandı: ${t.message}", t)
            renderEmergencyRecoveryUi(t)
        }
    }

    private fun applyWindowBackdrop() {
        DiagnosticEngine.safeRunUnit("UiWindow") {
            window.statusBarColor = Color.rgb(10, 13, 20)
            window.navigationBarColor = Color.rgb(10, 13, 20)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cfg.uiBackdropBlurEnabled) {
                window.setBackgroundBlurRadius(dp(26f))
            }
        }
    }

    private fun renderEmergencyRecoveryUi(t: Throwable) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 18, 24))
            setPadding(dp(20f), dp(42f), dp(20f), dp(20f))
        }
        box.addView(TextView(this).apply {
            text = "Kurtarma Modu (Açılış Hatası İzole Edildi)"
            setTextColor(Color.rgb(255, 110, 100))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = "${t.javaClass.simpleName}: ${t.message}\n\nAyarları sıfırlayabilir veya raporu kopyalayıp inceleyebilirsin."
            setTextColor(Color.rgb(225, 232, 245))
            setPadding(0, dp(12f), 0, dp(18f))
        })
        box.addView(Button(this).apply {
            text = "Hata Raporunu Kopyala"
            setOnClickListener { copyTextToClipboard("Tanı Raporu", DiagnosticEngine.buildReport(this@MainActivity)) }
        })
        box.addView(Button(this).apply {
            text = "Ayarları Sıfırla ve Yeniden Başlat"
            setOnClickListener {
                PrefsStore.resetAll(this@MainActivity)
                DiagnosticEngine.clearSafeFallback(this@MainActivity)
                recreate()
            }
        })
        setContentView(box)
    }

    private fun cardBg(alpha: Int = 212, radiusDp: Float = 20f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.argb(alpha, 20, 26, 38))
            setStroke(dp(1f), Color.argb(46, 255, 255, 255))
        }

    private fun pillBg(bgColor: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f).toFloat()
            setColor(bgColor)
            setStroke(dp(1f), strokeColor)
        }

    private fun buildRootUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(10, 14, 24), Color.rgb(14, 20, 34), Color.rgb(9, 12, 19))
            )
            setPadding(dp(14f), dp(14f), dp(14f), dp(10f))
        }

        // Üst başlık barı
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(4f), dp(4f), dp(10f))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "iOS Volume Control"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Özel sıvı cam UI • Hassas Float ses motoru"
            setTextColor(Color.argb(190, 175, 196, 232))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val previewBtn = TextView(this).apply {
            text = "Test Et"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = pillBg(Color.argb(72, 10, 132, 255), Color.argb(180, 114, 184, 255))
            setOnClickListener { sendServiceAction(VolumeAccessibilityService.ACTION_PREVIEW_CAPSULE) }
        }
        header.addView(titleCol)
        header.addView(previewBtn)
        root.addView(header)

        // Güvenli mod uyarı rozeti (yalnızca aktifse görünür)
        if (DiagnosticEngine.isSafeFallbackActive()) {
            val warn = TextView(this).apply {
                text = "⚠ Güvenli Mod aktif (ardışık çökme algılandı). Ağır cam efektleri geçici kapalı — Sistem sekmesinden açabilirsin."
                setTextColor(Color.rgb(255, 224, 130))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                background = pillBg(Color.argb(46, 255, 196, 40), Color.argb(145, 255, 196, 40))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8f)
                }
            }
            root.addView(warn)
        }

        // 4 Sekmeli yatay bar
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10f))
        }
        tabScroll.addView(tabBarHost)
        root.addView(tabScroll)

        // İçerik alanı
        val contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24f))
        }
        contentScroll.addView(contentHost)
        root.addView(contentScroll)

        renderTabs()
        renderActiveTab()
        setContentView(root)
    }

    private fun renderTabs() {
        tabBarHost.removeAllViews()
        val titles = listOf("Görünüm", "Animasyon & Fizik", "Ses & Özellikler", "Sistem & Tanı")
        titles.forEachIndexed { idx, title ->
            val selected = idx == activeTab
            val chip = TextView(this).apply {
                text = title
                setTextColor(if (selected) Color.WHITE else Color.argb(190, 200, 214, 238))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
                background = pillBg(
                    if (selected) Color.argb(82, 10, 132, 255) else Color.argb(30, 255, 255, 255),
                    if (selected) Color.argb(185, 110, 185, 255) else Color.argb(40, 255, 255, 255)
                )
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(8f)
                }
                setOnClickListener {
                    activeTab = idx
                    renderTabs()
                    renderActiveTab()
                }
            }
            tabBarHost.addView(chip)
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
            0 -> buildAppearanceTab()
            1 -> buildAnimationTab()
            2 -> buildSoundFeaturesTab()
            3 -> buildSystemDiagTab()
        }
    }

    private fun addCard(title: String, desc: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
            background = cardBg()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12f)
            }
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.argb(190, 184, 202, 232))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            setPadding(0, dp(3f), 0, dp(10f))
        })
        contentHost.addView(card)
        return card
    }

    private fun addToggleRow(
        card: LinearLayout,
        title: String,
        desc: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, dp(6f))
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextColor(Color.rgb(242, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        })
        textCol.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.argb(175, 180, 198, 228))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
        })
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        row.addView(textCol)
        row.addView(sw)
        card.addView(row)
    }

    private fun addFloatSlider(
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
            setPadding(0, dp(4f), 0, dp(6f))
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(TextView(this).apply {
            text = title
            setTextColor(Color.rgb(242, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val valTv = TextView(this).apply {
            text = fmt(value)
            setTextColor(Color.rgb(138, 196, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        top.addView(valTv)
        wrap.addView(top)
        wrap.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.argb(170, 180, 198, 228))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(1f), 0, dp(3f))
        })
        val steps = 1000
        val initProgress = (((value - minV) / (maxV - minV)) * steps).roundToInt().coerceIn(0, steps)
        wrap.addView(SeekBar(this).apply {
            max = steps
            progress = initProgress
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = minV + (progress / steps.toFloat()) * (maxV - minV)
                    valTv.text = fmt(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        })
        card.addView(wrap)
    }

    private fun <T> addChipSelector(
        card: LinearLayout,
        title: String,
        desc: String,
        options: List<T>,
        selected: T,
        labelOf: (T) -> String,
        onSelect: (T) -> Unit
    ) {
        card.addView(TextView(this).apply {
            text = title
            setTextColor(Color.rgb(242, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(6f), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.argb(170, 180, 198, 228))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(1f), 0, dp(6f))
        })
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        options.forEachIndexed { idx, opt ->
            val active = opt == selected
            val btn = TextView(this).apply {
                text = labelOf(opt)
                setTextColor(if (active) Color.WHITE else Color.argb(200, 205, 218, 242))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                background = pillBg(
                    if (active) Color.argb(80, 10, 132, 255) else Color.argb(26, 255, 255, 255),
                    if (active) Color.argb(185, 114, 184, 255) else Color.argb(44, 255, 255, 255)
                )
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) leftMargin = dp(7f)
                }
                setOnClickListener {
                    onSelect(opt)
                    renderActiveTab()
                }
            }
            row.addView(btn)
        }
        scroll.addView(row)
        card.addView(scroll)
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
        val swatch = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ColorHelper.withAlpha(color, alpha ?: 1f))
                setStroke(dp(1.5f), Color.argb(190, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(10f) }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = title
            setTextColor(Color.rgb(242, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
        })
        val alphaLabel = if (alpha != null) " • %${(alpha * 100f).roundToInt()} opaklık" else ""
        textCol.addView(TextView(this).apply {
            text = "$desc (${ColorHelper.toHexRgb(color)}$alphaLabel)"
            setTextColor(Color.argb(175, 180, 198, 228))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.9f)
        })
        val pickBtn = TextView(this).apply {
            text = "Seç"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = pillBg(Color.argb(46, 255, 255, 255), Color.argb(80, 255, 255, 255))
            setOnClickListener {
                openColorPickerDialog(title, color, alpha, defaultColor, defaultAlpha) { newC, newA ->
                    onPicked(newC, newA)
                    renderActiveTab()
                }
            }
        }
        row.addView(swatch)
        row.addView(textCol)
        row.addView(pickBtn)
        card.addView(row)
    }

    private fun openColorPickerDialog(
        title: String,
        initialColor: Int,
        initialAlpha: Float?,
        defaultColor: Int,
        defaultAlpha: Float?,
        onSave: (Int, Float) -> Unit
    ) {
        var curColor = ColorHelper.opaque(initialColor)
        var curAlpha = initialAlpha ?: 1f

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(16f), dp(18f), dp(12f))
            background = cardBg(246, 22f)
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val hexTv = TextView(this).apply {
            text = ColorHelper.toHexArgb(ColorHelper.withAlpha(curColor, curAlpha))
            setTextColor(Color.rgb(160, 200, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2f), 0, dp(8f))
        }
        val previewSwatch = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(32f)).apply {
                bottomMargin = dp(8f)
            }
            background = pillBg(ColorHelper.withAlpha(curColor, curAlpha), Color.argb(120, 255, 255, 255))
        }
        fun refreshPreview() {
            val combined = ColorHelper.withAlpha(curColor, curAlpha)
            previewSwatch.background = pillBg(combined, Color.argb(120, 255, 255, 255))
            hexTv.text = "${ColorHelper.toHexRgb(curColor)} • %${(curAlpha * 100f).roundToInt()} opaklık"
        }

        val wheel = ColorWheelPickerView(this, curColor) { picked ->
            curColor = picked
            refreshPreview()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(215f))
        }

        val valLbl = TextView(this).apply {
            text = "Koyuluk / Parlaklık"
            setTextColor(Color.rgb(225, 232, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8f), 0, dp(2f))
        }
        val brightSeek = SeekBar(this).apply {
            max = 1000
            progress = (wheel.getCurrentBrightness() * 1000f).roundToInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) wheel.setValueBrightness(progress / 1000f)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        container.addView(titleTv)
        container.addView(hexTv)
        container.addView(previewSwatch)
        container.addView(wheel)
        container.addView(valLbl)
        container.addView(brightSeek)

        var alphaSeekRef: SeekBar? = null
        if (initialAlpha != null) {
            container.addView(TextView(this).apply {
                text = "Şeffaflık / Opaklık"
                setTextColor(Color.rgb(225, 232, 248))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(8f), 0, dp(2f))
            })
            alphaSeekRef = SeekBar(this).apply {
                max = 900
                progress = ((curAlpha - 0.10f) * 1000f).roundToInt().coerceIn(0, 900)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        curAlpha = (0.10f + progress / 1000f).coerceIn(0.10f, 1.0f)
                        refreshPreview()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            container.addView(alphaSeekRef)
        }

        val dialog = AlertDialog.Builder(this).setView(container).create()
        dialog.window?.setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12f), 0, 0)
        }
        btnRow.addView(TextView(this).apply {
            text = "Sıfırla"
            setTextColor(Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setOnClickListener {
                curColor = defaultColor
                curAlpha = defaultAlpha ?: 1f
                wheel.setColorDirect(curColor)
                brightSeek.progress = (wheel.getCurrentBrightness() * 1000f).roundToInt()
                alphaSeekRef?.progress = ((curAlpha - 0.10f) * 1000f).roundToInt().coerceIn(0, 900)
                refreshPreview()
            }
        })
        btnRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        btnRow.addView(TextView(this).apply {
            text = "Vazgeç"
            setTextColor(Color.argb(200, 210, 222, 244))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            setOnClickListener { dialog.dismiss() }
        })
        btnRow.addView(TextView(this).apply {
            text = "Uygula"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            background = pillBg(Color.argb(120, 10, 132, 255), Color.argb(200, 114, 184, 255))
            setOnClickListener {
                onSave(curColor, curAlpha)
                dialog.dismiss()
            }
        })
        container.addView(btnRow)
        dialog.show()
    }

    private fun buildAppearanceTab() {
        val prevCard = addCard(
            "Canlı Cam ve Mod İkon Önizleme",
            "Renk çemberi, buzlanma ve mod rengi değişiklikleri üç durum (Sesli / Titreşim / Sessiz) için anında yansır."
        )
        val pv = BarPreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(160f))
            update(cfg)
        }
        previewView = pv
        prevCard.addView(pv)

        val colorCard = addCard(
            "Tam Renk Seçici (Spektrum + Koyuluk + Şeffaflık)",
            "İstediğin renk, koyuluk ve saydamlık ayarını seç; tek dokunuşla sıfırla."
        )
        val defaults = PrefsConfig()
        addColorRow(colorCard, "Bar Gövde Rengi", "Camın ana zemini", cfg.barBodyColor, cfg.barBodyAlpha, defaults.barBodyColor, defaults.barBodyAlpha) { c, a ->
            updateCfg(cfg.copy(barBodyColor = c, barBodyAlpha = a))
        }
        addColorRow(colorCard, "Ses Dolgu Rengi", "Yükselen doluluk sütunu", cfg.fillColor, cfg.fillAlpha, defaults.fillColor, defaults.fillAlpha) { c, a ->
            updateCfg(cfg.copy(fillColor = c, fillAlpha = a))
        }
        addToggleRow(colorCard, "Otomatik Kontrast Koruması", "Zemin ile dolgu birbirine karışırsa okunaklı tona çeker.", cfg.autoContrastGuard) {
            updateCfg(cfg.copy(autoContrastGuard = it))
        }

        val iconCard = addCard(
            "Tema-Bağımsız Medya İkon Renkleri",
            "Hiçbir animasyon teması bu renkleri değiştiremez. Standart Mavi, Titreşim Sarı, Sessiz Kırmızı ayrı ayrı ayarlanır."
        )
        addColorRow(iconCard, "Standart (Sesli) İkon", "Varsayılan Mavi", cfg.iconNormalColor, null, PrefsConfig.DEFAULT_ICON_NORMAL, null) { c, _ ->
            updateCfg(cfg.copy(iconNormalColor = c))
        }
        addColorRow(iconCard, "Titreşim İkonu", "Varsayılan Sarı", cfg.iconVibrateColor, null, PrefsConfig.DEFAULT_ICON_VIBRATE, null) { c, _ ->
            updateCfg(cfg.copy(iconVibrateColor = c))
        }
        addColorRow(iconCard, "Sessiz İkonu", "Varsayılan Kırmızı", cfg.iconSilentColor, null, PrefsConfig.DEFAULT_ICON_SILENT, null) { c, _ ->
            updateCfg(cfg.copy(iconSilentColor = c))
        }
        iconCard.addView(TextView(this).apply {
            text = "İkon Mod Renklerini Varsayılana Döndür (Mavi / Sarı / Kırmızı)"
            setTextColor(Color.rgb(160, 204, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setPadding(0, dp(6f), 0, 0)
            setOnClickListener {
                updateCfg(cfg.resetModeIconColors(), immediate = true)
                renderActiveTab()
            }
        })

        val glassCard = addCard(
            "Güvenilir Bulanıklık & Sıvı Cam Makyajı",
            "Sistem pencere bulanıklığı tutmasa bile katmanlı buzlanma, mikro gren ve kenar parlaması aktif çalışır."
        )
        addToggleRow(glassCard, "Sistem Pencere Bulanıklığı", "Destekleyen cihazlarda gerçek arka plan bulanıklığı dener.", cfg.windowBlurEnabled) {
            updateCfg(cfg.copy(windowBlurEnabled = it))
        }
        addFloatSlider(glassCard, "Cam Buzlanma (Blur) Yarıçapı", "Sistem desteklediğinde gerçek blur şiddeti (dp).", cfg.blurRadiusDp, 0f, 36f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(blurRadiusDp = it))
        }
        addFloatSlider(glassCard, "İç Buzlu Katman Yoğunluğu", "Pencere bulanıklığı olmasa bile buzlu görünüm verir.", cfg.glassFrostedIntensity, 0f, 1f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(glassFrostedIntensity = it))
        }
        addFloatSlider(glassCard, "Kenar Yansıması (Specular Rim)", "Cam kenarındaki ince ışık çizgisi.", cfg.blurEdgeHighlight, 0f, 1f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(blurEdgeHighlight = it))
        }
        addFloatSlider(glassCard, "Mikro Cam Greni", "Düz plastik hissini kıran ince kumlu doku.", cfg.glassGrainIntensity, 0f, 0.45f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(glassGrainIntensity = it))
        }
        addToggleRow(glassCard, "Kayan Cam Parlaması (Sheen)", "Ses değiştikçe cam içinden yumuşak ışık yansıması akar.", cfg.glassSheenEnabled) {
            updateCfg(cfg.copy(glassSheenEnabled = it))
        }
        addToggleRow(glassCard, "Eşik Tepkisi (%0 / %100)", "Sessizde hafif sönme, maksimumda ince üst parlama verir.", cfg.thresholdFeedbackEnabled) {
            updateCfg(cfg.copy(thresholdFeedbackEnabled = it))
        }
        addToggleRow(glassCard, "Ayar Ekranı Arka Plan Bulanıklığı", "Bu ayar ekranında pencere bulanıklığını açıp kapatır.", cfg.uiBackdropBlurEnabled) {
            updateCfg(cfg.copy(uiBackdropBlurEnabled = it), immediate = true)
            applyWindowBackdrop()
        }

        val geomCard = addCard(
            "Konum ve Ölçüler",
            "Ses çubuğunun ekran kenarı, dikey yeri ve kapsül/şerit boyutları."
        )
        addChipSelector(geomCard, "Ekran Kenarı", "Damla her zaman seçili kenarın ters yönüne iter.", OverlaySide.values().toList(), cfg.overlaySide, { it.label }) {
            updateCfg(cfg.copy(overlaySide = it), immediate = true)
        }
        addFloatSlider(geomCard, "Dikey Konum", "Barın ekran yüksekliğindeki yeri.", cfg.verticalPositionRatio, 0.08f, 0.78f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(verticalPositionRatio = it))
        }
        addFloatSlider(geomCard, "Kapsül Genişliği", "İlk açılan kalın kapsülün genişliği.", cfg.capsuleWidthDp, 40f, 82f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(capsuleWidthDp = it))
        }
        addFloatSlider(geomCard, "Kapsül Yüksekliği", "Kalın kapsülün yüksekliği.", cfg.capsuleHeightDp, 120f, 236f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(capsuleHeightDp = it))
        }
        addFloatSlider(geomCard, "İnce Şerit Genişliği", "Ses tuşlarıyla geçiş yapılan ince çubuk genişliği.", cfg.slimWidthDp, 8f, 24f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(slimWidthDp = it))
        }
        addFloatSlider(geomCard, "Köşe Yuvarlaklığı", "0.50 değeri tam iOS hap/kapsül formudur.", cfg.cornerRadiusRatio, 0.15f, 0.50f, { String.format(Locale.US, "%.2f", it) }) {
            updateCfg(cfg.copy(cornerRadiusRatio = it))
        }
    }

    private fun buildAnimationTab() {
        val styleCard = addCard(
            "Giriş ve Kapanış Animasyonları",
            "Giriş temaları SADECE ilk belirme stilini değiştirir; kapsül bekleme ve ince şerit kuralını asla bozamaz."
        )
        addChipSelector(styleCard, "Giriş Teması", cfg.entryStyle.desc, EntryStyle.values().toList(), cfg.entryStyle, { it.label }) {
            updateCfg(cfg.copy(entryStyle = it), immediate = true)
        }
        addChipSelector(styleCard, "Kapanış Animasyonu", cfg.exitStyle.desc, ExitStyle.values().toList(), cfg.exitStyle, { it.label }) {
            updateCfg(cfg.copy(exitStyle = it), immediate = true)
        }
        addFloatSlider(styleCard, "Kapsül Bekleme Süresi (Kilitli Kural)", "Hiçbir tuşa basılmazsa kapsül bu süre sonunda ince şeride geçmeden doğrudan kapanır.", cfg.capsuleIdleTimeoutMs.toFloat(), 600f, 5500f, { "${it.roundToInt()} ms" }) {
            updateCfg(cfg.copy(capsuleIdleTimeoutMs = it.roundToLong()))
        }
        addFloatSlider(styleCard, "İnce Şerit Bekleme Süresi", "İnce şeritte işlem bitince kapanma süresi.", cfg.slimIdleTimeoutMs.toFloat(), 800f, 6500f, { "${it.roundToInt()} ms" }) {
            updateCfg(cfg.copy(slimIdleTimeoutMs = it.roundToLong()))
        }

        val physicsCard = addCard(
            "Yay Fiziği ve Lastik Esneme (8214 Korunan Çekirdek)",
            "Yüksek hızda 120 Hz alt adımlı yay motoru. Hazır profil seçip aşağıdan ince ayar yapabilirsin."
        )
        addChipSelector(physicsCard, "Hazır Yay Presetleri", "Seçildiğinde sertlik, sönümleme ve esnemeyi dengeler.", SpringPreset.values().toList(), cfg.springPreset, { it.label }) {
            updateCfg(cfg.applyPreset(it), immediate = true)
        }
        addToggleRow(physicsCard, "Lastik Esneme (Stretch)", "Ses değişimlerinde yönlü esneme ve uçlarda geri tepme verir.", cfg.stretchEnabled) {
            updateCfg(cfg.copy(stretchEnabled = it))
        }
        addFloatSlider(physicsCard, "Esneme Yoğunluğu", "Genel lastik esneme miktarı.", cfg.stretchIntensity, 0f, 1.5f, { String.format(Locale.US, "%.2f", it) }) {
            updateCfg(cfg.copy(stretchIntensity = it))
        }
        addFloatSlider(physicsCard, "Yönlü Esneme Hassasiyeti", "Yukarı/aşağı hareket hızına duyarlılık.", cfg.directionalStretchSensitivity, 0.2f, 2.0f, { String.format(Locale.US, "%.2fx", it) }) {
            updateCfg(cfg.copy(directionalStretchSensitivity = it))
        }
        addFloatSlider(physicsCard, "Yay Sertliği (Stiffness)", "Yüksek değer daha çevik ve sıkı hareket üretir.", cfg.springStiffness, 120f, 780f, { "${it.roundToInt()}" }) {
            updateCfg(cfg.copy(springStiffness = it))
        }
        addFloatSlider(physicsCard, "Yay Sönümleme (Damping)", "Düşük değer daha çok sekme/yaylanma verir.", cfg.springDamping, 10f, 55f, { "${it.roundToInt()}" }) {
            updateCfg(cfg.copy(springDamping = it))
        }
        addFloatSlider(physicsCard, "Animasyon Hız Çarpanı", "Tüm yay ve geçiş sürelerini tek yerden hızlandırır/yavaşlatır.", cfg.animationSpeedMultiplier, 0.45f, 2.0f, { String.format(Locale.US, "%.2fx", it) }) {
            updateCfg(cfg.copy(animationSpeedMultiplier = it))
        }

        val dropCard = addCard(
            "Çerçeve Damla Efekti ve Ters Yönlü İtme",
            "Basılı tuttuğun sürece damla ve itilmiş bar sabit kalır; bıraktığında sönümlemeyle yerine döner."
        )
        addToggleRow(dropCard, "Çerçeve Damla Efekti", "Kenardan kavisli kabarma ve barı ters yöne itme aktif.", cfg.dropsEnabled) {
            updateCfg(cfg.copy(dropsEnabled = it))
        }
        addToggleRow(dropCard, "Damla Kontürü (İsteğe Bağlı)", "Damla kenarındaki ince beyaz çizgiyi açıp kapatır (varsayılan kapalı).", cfg.dropContourEnabled) {
            updateCfg(cfg.copy(dropContourEnabled = it))
        }
        addFloatSlider(dropCard, "Damla Uzaması", "Kenardan dışarı çıkan kabarmanın boyu.", cfg.dropExtensionDp, 4f, 28f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(dropExtensionDp = it))
        }
        addFloatSlider(dropCard, "Ters Yönlü İtme Gücü", "Sağdaysa sola, soldaysa sağa itme mesafesi.", cfg.dropPushForceDp, 0f, 24f, { "${it.roundToInt()} dp" }) {
            updateCfg(cfg.copy(dropPushForceDp = it))
        }
        addFloatSlider(dropCard, "Varsayılan Damla Konumu", "Dokunma dışı tetiklerde kabarmanın dikey yeri.", cfg.dropYOffsetRatio, 0.18f, 0.82f, { "%${(it * 100).roundToInt()}" }) {
            updateCfg(cfg.copy(dropYOffsetRatio = it))
        }

        val perspCard = addCard(
            "3B Perspektif Animasyonları",
            "Dokunma, ses tuşu ve çıkışta derinlik eğimi uygular."
        )
        addToggleRow(perspCard, "Perspektif Aktif", "Kenar ekseninde 3B eğim efektini açıp kapatır.", cfg.perspectiveEnabled) {
            updateCfg(cfg.copy(perspectiveEnabled = it))
        }
        addFloatSlider(perspCard, "Perspektif Açısı", "Maksimum 3B dönme açısı (derece).", cfg.perspectiveAngleDeg, 0f, 26f, { "${it.roundToInt()}°" }) {
            updateCfg(cfg.copy(perspectiveAngleDeg = it))
        }
        addFloatSlider(perspCard, "Perspektif Yoğunluğu", "Hareketle açının ne kadar güçlü uygulanacağı.", cfg.perspectiveIntensity, 0f, 1.5f, { String.format(Locale.US, "%.2fx", it) }) {
            updateCfg(cfg.copy(perspectiveIntensity = it))
        }
    }

    private fun buildSoundFeaturesTab() {
        val precCard = addCard(
            "Hassas Ses Kontrolü ve Haptik",
            "7'şer atlama ve 1'de sesin kapanması sorunu giderildi: görsel dolgu Float çalışır, 0 sadece en dipteki ölü bölgede (%1.5 / 150 adımda %0.5) gider."
        )
        addToggleRow(precCard, "Yumuşak Görsel Takip", "Adım arası sürüklemelerde dolgu takılmadan akar.", cfg.smoothVisualTracking) {
            updateCfg(cfg.copy(smoothVisualTracking = it))
        }
        addToggleRow(precCard, "Adım Geçiş Titreşimi (Haptic Tick)", "Her gerçek ses adımında ve uçlarda hafif dokunsal geri bildirim.", cfg.hapticTickEnabled) {
            updateCfg(cfg.copy(hapticTickEnabled = it))
        }

        val liveAudio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val detectedMax = VolumeMath.getMaxMediaStep(liveAudio)
        precCard.addView(TextView(this).apply {
            text = "Cihazın algılanan medya adım sayısı: $detectedMax adım\nİpucu: Sound Assistant → Ses adımını değiştir → 1 yaparsan cihaz 150 adıma geçer ve en kısık seste bile fısıltı hassasiyeti alırsın."
            setTextColor(Color.rgb(162, 212, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f)
            setPadding(0, dp(8f), 0, dp(8f))
        })

        val testRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "Kapsül Test" to VolumeAccessibilityService.ACTION_PREVIEW_CAPSULE,
            "İnce Şerit Test" to VolumeAccessibilityService.ACTION_PREVIEW_SLIM,
            "Gelişmiş Menü" to VolumeAccessibilityService.ACTION_PREVIEW_MENU
        ).forEachIndexed { idx, (label, act) ->
            testRow.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6f), dp(10f), dp(6f), dp(10f))
                background = pillBg(Color.argb(46, 255, 255, 255), Color.argb(82, 255, 255, 255))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(6f)
                }
                setOnClickListener { sendServiceAction(act) }
            })
        }
        precCard.addView(testRow)

        val quickCard = addCard(
            "Hızlı Sistem Köprüleri (Alt Daire Kaldırıldı)",
            "Ses barındaki alt daire kaldırıldı; kapsüle kaydırmadan uzun basarak bu kısayolları içeren gelişmiş menüyü açabilirsin."
        )
        addActionButton(quickCard, "Samsung Sound Assistant'ı Aç") { SystemShortcuts.openSoundAssistant(this) }
        addActionButton(quickCard, "Bluetooth / Medya Çıkış Panelini Aç") { SystemShortcuts.openBluetoothPanel(this) }
        addActionButton(quickCard, "Samsung Ekolayzır / Dolby Ayarlarını Aç") { SystemShortcuts.openSamsungEqualizer(this) }

        val eqCard = addCard(
            "Gerçek Ekolayzır Ön Ayarı",
            "Gelişmiş menüyle senkronize çalışan 5-bant gerçek Android EQ yapılandırması."
        )
        val eq = tempEqController ?: RealEqualizerController(this).also { tempEqController = it }
        eq.attachAndApply(cfg)
        addToggleRow(eqCard, "Ekolayzır Aktif", eq.getStatusText(), cfg.eqEnabled) {
            updateCfg(cfg.copy(eqEnabled = it), immediate = true)
            eq.setEnabled(it)
        }
        val labels = eq.getBandLabels()
        for (i in 0 until eq.getBandCount().coerceIn(1, 8)) {
            val curVal = cfg.eqBandLevels.getOrElse(i) { 0f }
            addFloatSlider(
                eqCard,
                labels.getOrElse(i) { "Bant ${i + 1}" },
                "Düşük = kesme, yüksek = güçlendirme.",
                curVal, -1f, 1f,
                { String.format(Locale.US, "%+.0f%%", it * 100f) }
            ) { v ->
                eq.setBandNormalized(i, v)
                val list = cfg.eqBandLevels.toMutableList()
                while (list.size <= i) list.add(0f)
                list[i] = v
                updateCfg(cfg.copy(eqBandLevels = list))
            }
        }
    }

    private fun buildSystemDiagTab() {
        val srvCard = addCard(
            "Erişilebilirlik Servisi ve Performans Modu",
            "Donanım hızlandırmalı çizim aktif; pil veya GPU yükünü azaltmak için Hafif Mod'a geçebilirsin."
        )
        val enabled = isAccessibilityServiceEnabled()
        srvCard.addView(TextView(this).apply {
            text = if (enabled) "Durum: Erişilebilirlik Servisi AKTİF ✓" else "Durum: KAPALI — Fiziksel ses tuşlarını yakalamak için aşağıdan aç."
            setTextColor(if (enabled) Color.rgb(104, 224, 152) else Color.rgb(255, 198, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8f))
        })
        addActionButton(srvCard, "Erişilebilirlik Ayarlarını Aç") { SystemShortcuts.openAccessibilitySettings(this) }

        addChipSelector(srvCard, "Render / Donanım Modu", cfg.renderMode.desc, RenderMode.values().toList(), cfg.renderMode, { it.label }) {
            updateCfg(cfg.copy(renderMode = it), immediate = true)
        }

        val diagCard = addCard(
            "Otomatik Hata Algılama, Kurtarma ve 16 KB Notu",
            "Bu kod saf Kotlin/View katmanı kullanır; dışarıdan native .so içermediği için 16 KB sayfa boyutu dostudur."
        )
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        diagCard.addView(TextView(this).apply {
            text = "JVM Heap: $usedMb MB\n" +
                "Otomatik Kurtarma Sayısı: ${DiagnosticEngine.getAutoRecoveryCount()}\n" +
                "Güvenli Mod (Fallback): ${if (DiagnosticEngine.isSafeFallbackActive()) "AÇIK" else "Kapalı"}\n" +
                "Son Kritik Özet: ${DiagnosticEngine.getLastExceptionSummary()}"
            setTextColor(Color.rgb(212, 226, 248))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(10f))
        })
        if (DiagnosticEngine.isSafeFallbackActive()) {
            addActionButton(diagCard, "Güvenli Modu Kapat ve Normal Cam Efektlerini Aç") {
                DiagnosticEngine.clearSafeFallback(this)
                renderActiveTab()
            }
        }
        addActionButton(diagCard, "Hata / Tanı Raporunu Panoya Kopyala") {
            copyTextToClipboard("iOS Volume Diag", DiagnosticEngine.buildReport(this))
        }

        val backupCard = addCard(
            "Ayar Yedekleme ve Güncelleme Güvenliği",
            "Uygulama şema migrasyonu aktiftir (v2). Aynı imza + artan versionCode ile silmeden güncellediğinde ayarlar korunur; imza değişirse JSON yedeğini kullanabilirsin."
        )
        addActionButton(backupCard, "Ayarları JSON Olarak Panoya Kopyala") {
            copyTextToClipboard("iOS Volume Config", PrefsStore.exportJson(cfg))
        }
        addActionButton(backupCard, "JSON Yedeğinden Geri Yükle") {
            openJsonImportDialog()
        }
        addActionButton(backupCard, "Tüm Ayarları Varsayılana Sıfırla") {
            AlertDialog.Builder(this)
                .setTitle("Tüm ayarlar sıfırlansın mı?")
                .setMessage("Renk, animasyon, süre ve EQ tercihleri ilk haline dönecek.")
                .setPositiveButton("Sıfırla") { _, _ ->
                    cfg = PrefsStore.resetAll(this)
                    renderActiveTab()
                }
                .setNegativeButton("İptal", null)
                .show()
        }
    }

    private fun openJsonImportDialog() {
        val input = android.widget.EditText(this).apply {
            hint = "Kopyalanmış JSON yedeğini buraya yapıştır..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(140, 200, 212, 232))
            minLines = 6
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = pillBg(Color.argb(60, 10, 14, 24), Color.argb(80, 255, 255, 255))
        }
        AlertDialog.Builder(this)
            .setTitle("JSON Yedeği İçe Aktar")
            .setView(input)
            .setPositiveButton("Yükle") { _, _ ->
                val res = PrefsStore.importJson(this, input.text?.toString().orEmpty())
                res.onSuccess {
                    cfg = it
                    Toast.makeText(this, "Ayarlar geri yüklendi", Toast.LENGTH_SHORT).show()
                    renderActiveTab()
                }.onFailure { err ->
                    Toast.makeText(this, "Bozuk JSON: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun addActionButton(parent: LinearLayout, label: String, onClick: () -> Unit) {
        parent.addView(TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12f), dp(11f), dp(12f), dp(11f))
            background = pillBg(Color.argb(48, 255, 255, 255), Color.argb(88, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
            setOnClickListener { onClick() }
        })
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return DiagnosticEngine.safeRun("ServiceCheck", false) {
            val expected = "${packageName}/${VolumeAccessibilityService::class.java.name}"
            val enabledServices = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            if (enabledServices.isNullOrBlank()) return@safeRun false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return@safeRun true
            }
            false
        }
    }

    private fun sendServiceAction(action: String) {
        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(this, "Önce Erişilebilirlik Servisini açmalısın", Toast.LENGTH_SHORT).show()
            return
        }
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    private fun copyTextToClipboard(label: String, text: String) {
        DiagnosticEngine.safeRunUnit("Clipboard") {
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
