package com.extrapfg.app.engine

import android.content.Context

/**
 * Operating mode for the zero-buffer frame generation scheduler.
 */
enum class ExtrapMode(val id: Int, val maxAlphaFactor: Float, val hasBufferDelay: Boolean) {
    /** Continuous phase extrapolation: zero algorithmic frame-queue delay. */
    ADAPTIVE_FULL(0, 1.0f, false),

    /** Fixed 2x extrapolation stepping (up to 0.50 ahead of latest real frame). */
    FIXED_2X(1, 0.5f, false),

    /** Fixed 3x extrapolation stepping (up to 0.67 ahead of latest real frame). */
    FIXED_3X(2, 0.667f, false),

    /** Fixed 4x extrapolation stepping (up to 0.75 ahead of latest real frame). */
    FIXED_4X(3, 0.75f, false),

    /**
     * Comparison-only interpolation mode (+1 full frame buffer delay).
     * Exists solely in Demo/Video modes so users can directly compare zero-buffer
     * extrapolation responsiveness against traditional interpolation latency.
     */
    COMPARE_INTERP(4, 1.0f, true);

    companion object {
        fun fromId(id: Int): ExtrapMode = entries.firstOrNull { it.id == id } ?: ADAPTIVE_FULL
    }
}

enum class QualityProfile(val id: Int, val useFineLevel: Boolean, val useSharpening: Boolean) {
    ULTRA_LOW_LATENCY(0, false, false),
    BALANCED(1, true, false),
    SHARP_QUALITY(2, true, true);

    companion object {
        fun fromId(id: Int): QualityProfile = entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

enum class KinematicModel(val id: Int) {
    LINEAR(0),
    QUADRATIC_ACCEL(1);

    companion object {
        fun fromId(id: Int): KinematicModel = entries.firstOrNull { it.id == id } ?: LINEAR
    }
}

enum class DebugView(val id: Int) {
    FINAL(0),
    SPLIT_AB(1),
    MOTION_VECTORS(2),
    CONFIDENCE_MAP(3);

    companion object {
        fun fromId(id: Int): DebugView = entries.firstOrNull { it.id == id } ?: FINAL
    }
}

enum class InputSourceType {
    DEMO_BENCHMARK,
    VIDEO_PLAYER,
    LIVE_OVERLAY
}

/**
 * Immutable configuration snapshot consumed by the GL render thread without locking.
 */
data class ExtrapolationConfig(
    val enabled: Boolean = true,
    val mode: ExtrapMode = ExtrapMode.ADAPTIVE_FULL,
    val quality: QualityProfile = QualityProfile.BALANCED,
    val kinematic: KinematicModel = KinematicModel.QUADRATIC_ACCEL,
    val debugView: DebugView = DebugView.FINAL,
    /** Extrapolation multiplier strength (0.25 .. 1.50). 1.00 = full extrapolation. */
    val strength: Float = 1.0f,
    /** Hard cap on predicted future fraction alpha (0.50 .. 1.50). */
    val maxAlphaClamp: Float = 1.0f,
    /** Motion vector search radius scale (1 .. 3). */
    val searchScale: Int = 2,
    /** Internal flow pyramid resolution scale (0.50, 0.75, 1.00). */
    val flowResolutionScale: Float = 0.75f,
    /** Static HUD/text protection strength (0.0 .. 1.0). */
    val hudGuardStrength: Float = 0.75f,
    /** Automatic scene-cut reset to avoid melting transitions. */
    val sceneCutGuard: Boolean = true,
    /** Acceleration damping for quadratic kinematic prediction (0.0 .. 1.0). */
    val accelDamping: Float = 0.45f,
    /** Desired screen refresh rate target (0 = max supported by display). */
    val targetRefreshHz: Int = 0,
    /** Synthetic demo source FPS (used in DEMO_BENCHMARK mode). */
    val demoSourceFps: Int = 30,
    /** Interactive split-screen divider position (0.05 .. 0.95). */
    val splitPosition: Float = 0.5f,
    /** Overlay opacity requested for Android 12+ passthrough mode (clamped dynamically). */
    val overlayOpacity: Float = 0.78f,
    /** Show live telemetry pill inside preview/overlay. */
    val showTelemetryHud: Boolean = true
)

/**
 * Real-time telemetry metrics emitted to the UI thread.
 */
data class EngineTelemetry(
    val sourceFps: Float = 0f,
    val outputFps: Float = 0f,
    val displayRefreshHz: Float = 60f,
    val currentAlpha: Float = 0f,
    val gpuFrameTimeMs: Float = 0f,
    val bufferDelayFrames: Int = 0,
    val bufferDelayMs: Float = 0f,
    val multiplier: Float = 1f,
    val flowWidth: Int = 0,
    val flowHeight: Int = 0,
    val passthroughOpacityApplied: Float = 1f,
    val isSingleAppCapture: Boolean = false
)

/**
 * SharedPreferences-backed configuration store.
 */
class EngineSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ExtrapolationConfig = ExtrapolationConfig(
        enabled = prefs.getBoolean(KEY_ENABLED, true),
        mode = ExtrapMode.fromId(prefs.getInt(KEY_MODE, ExtrapMode.ADAPTIVE_FULL.id)),
        quality = QualityProfile.fromId(prefs.getInt(KEY_QUALITY, QualityProfile.BALANCED.id)),
        kinematic = KinematicModel.fromId(
            prefs.getInt(KEY_KINEMATIC, KinematicModel.QUADRATIC_ACCEL.id)
        ),
        debugView = DebugView.fromId(prefs.getInt(KEY_DEBUG, DebugView.FINAL.id)),
        strength = prefs.getFloat(KEY_STRENGTH, 1.0f).coerceIn(0.25f, 1.50f),
        maxAlphaClamp = prefs.getFloat(KEY_MAX_ALPHA, 1.0f).coerceIn(0.50f, 1.50f),
        searchScale = prefs.getInt(KEY_SEARCH_SCALE, 2).coerceIn(1, 3),
        flowResolutionScale = prefs.getFloat(KEY_FLOW_SCALE, 0.75f).coerceIn(0.5f, 1.0f),
        hudGuardStrength = prefs.getFloat(KEY_HUD_GUARD, 0.75f).coerceIn(0f, 1f),
        sceneCutGuard = prefs.getBoolean(KEY_SCENE_CUT, true),
        accelDamping = prefs.getFloat(KEY_ACCEL_DAMP, 0.45f).coerceIn(0f, 1f),
        targetRefreshHz = prefs.getInt(KEY_TARGET_HZ, 0),
        demoSourceFps = prefs.getInt(KEY_DEMO_FPS, 30).coerceIn(10, 60),
        splitPosition = prefs.getFloat(KEY_SPLIT_POS, 0.5f).coerceIn(0.05f, 0.95f),
        overlayOpacity = prefs.getFloat(KEY_OVERLAY_OPACITY, 0.78f).coerceIn(0.2f, 1.0f),
        showTelemetryHud = prefs.getBoolean(KEY_SHOW_HUD, true)
    )

    fun save(config: ExtrapolationConfig) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putInt(KEY_MODE, config.mode.id)
            .putInt(KEY_QUALITY, config.quality.id)
            .putInt(KEY_KINEMATIC, config.kinematic.id)
            .putInt(KEY_DEBUG, config.debugView.id)
            .putFloat(KEY_STRENGTH, config.strength)
            .putFloat(KEY_MAX_ALPHA, config.maxAlphaClamp)
            .putInt(KEY_SEARCH_SCALE, config.searchScale)
            .putFloat(KEY_FLOW_SCALE, config.flowResolutionScale)
            .putFloat(KEY_HUD_GUARD, config.hudGuardStrength)
            .putBoolean(KEY_SCENE_CUT, config.sceneCutGuard)
            .putFloat(KEY_ACCEL_DAMP, config.accelDamping)
            .putInt(KEY_TARGET_HZ, config.targetRefreshHz)
            .putInt(KEY_DEMO_FPS, config.demoSourceFps)
            .putFloat(KEY_SPLIT_POS, config.splitPosition)
            .putFloat(KEY_OVERLAY_OPACITY, config.overlayOpacity)
            .putBoolean(KEY_SHOW_HUD, config.showTelemetryHud)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "extrapfg_settings"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MODE = "mode"
        private const val KEY_QUALITY = "quality"
        private const val KEY_KINEMATIC = "kinematic"
        private const val KEY_DEBUG = "debug"
        private const val KEY_STRENGTH = "strength"
        private const val KEY_MAX_ALPHA = "max_alpha"
        private const val KEY_SEARCH_SCALE = "search_scale"
        private const val KEY_FLOW_SCALE = "flow_scale"
        private const val KEY_HUD_GUARD = "hud_guard"
        private const val KEY_SCENE_CUT = "scene_cut"
        private const val KEY_ACCEL_DAMP = "accel_damp"
        private const val KEY_TARGET_HZ = "target_hz"
        private const val KEY_DEMO_FPS = "demo_fps"
        private const val KEY_SPLIT_POS = "split_pos"
        private const val KEY_OVERLAY_OPACITY = "overlay_opacity"
        private const val KEY_SHOW_HUD = "show_hud"
    }
}
