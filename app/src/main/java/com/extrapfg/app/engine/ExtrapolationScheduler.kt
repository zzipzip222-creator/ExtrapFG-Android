package com.extrapfg.app.engine

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin frame-extrapolation phase scheduler and telemetry estimator.
 *
 * In extrapolation modes, the scheduler never holds back the latest real frame.
 * As soon as frame N arrives at t_latest, alpha starts at 0.0 (exact real frame)
 * and advances continuously toward the predicted future frame at t_vsync:
 *
 *     alpha = clamp((t_vsync - t_latest) / dt_ema, 0.0, maxAlpha)
 *
 * This yields 0 frames of algorithmic buffering delay (unlike optical-flow
 * interpolation, which must buffer frame N+1 and therefore adds +1 full frame
 * of latency before outputting frame N+0.5).
 */
class ExtrapolationScheduler {

    private var lastSourceNs: Long = 0L
    private var prevSourceNs: Long = 0L
    private var lastOutputNs: Long = 0L
    private var sourceIntervalEmaNs: Double = 33_333_333.3 // Default 30 FPS until measured
    private var outputIntervalEmaNs: Double = 16_666_666.7 // Default 60 Hz until measured
    private var gpuTimeEmaMs: Float = 0f
    private var sourceFrameCount: Int = 0
    private var outputFrameCount: Int = 0
    private var currentAlpha: Float = 0f

    fun reset() {
        lastSourceNs = 0L
        prevSourceNs = 0L
        lastOutputNs = 0L
        sourceIntervalEmaNs = 33_333_333.3
        outputIntervalEmaNs = 16_666_666.7
        gpuTimeEmaMs = 0f
        sourceFrameCount = 0
        outputFrameCount = 0
        currentAlpha = 0f
    }

    /**
     * Records arrival of a newly captured/rendered real source frame.
     */
    fun onSourceFrame(timestampNs: Long) {
        if (lastSourceNs > 0L && timestampNs > lastSourceNs) {
            val delta = (timestampNs - lastSourceNs).toDouble()
            // Ignore extreme pauses (e.g., backgrounded app, paused video) when updating cadence EMA.
            if (delta in MIN_VALID_INTERVAL_NS..MAX_VALID_INTERVAL_NS) {
                sourceIntervalEmaNs = if (sourceFrameCount <= 2) {
                    delta
                } else {
                    val alphaEma = if (abs(delta - sourceIntervalEmaNs) > sourceIntervalEmaNs * 0.4) {
                        0.35 // React faster to FPS transitions (e.g. 30 -> 60 FPS)
                    } else {
                        0.15
                    }
                    sourceIntervalEmaNs + (delta - sourceIntervalEmaNs) * alphaEma
                }
            }
        }
        prevSourceNs = lastSourceNs
        lastSourceNs = timestampNs
        sourceFrameCount++
    }

    /**
     * Records presentation of an output frame on the display vsync.
     */
    fun onOutputFrame(vsyncNs: Long) {
        if (lastOutputNs > 0L && vsyncNs > lastOutputNs) {
            val delta = (vsyncNs - lastOutputNs).toDouble()
            if (delta in MIN_VALID_OUTPUT_NS..MAX_VALID_INTERVAL_NS) {
                outputIntervalEmaNs = if (outputFrameCount <= 2) {
                    delta
                } else {
                    outputIntervalEmaNs + (delta - outputIntervalEmaNs) * 0.12
                }
            }
        }
        lastOutputNs = vsyncNs
        outputFrameCount++
    }

    fun recordGpuRenderDurationNs(durationNs: Long) {
        if (durationNs <= 0L) return
        val ms = durationNs / 1_000_000f
        gpuTimeEmaMs = if (gpuTimeEmaMs <= 0f) {
            ms
        } else {
            gpuTimeEmaMs + (ms - gpuTimeEmaMs) * 0.18f
        }
    }

    /**
     * Computes the extrapolation factor alpha (or interpolation fraction t when in
     * COMPARE_INTERP mode) for the current display vsync timestamp.
     *
     * Returns 0f whenever extrapolation is disabled, fewer than 2 source frames exist,
     * or the latest frame just arrived.
     */
    fun computePhase(vsyncNs: Long, config: ExtrapolationConfig): PhaseResult {
        if (!config.enabled || sourceFrameCount < 2 || lastSourceNs <= 0L) {
            currentAlpha = 0f
            return PhaseResult(alpha = 0f, isInterpolation = false, bufferDelayFrames = 0)
        }

        val interval = sourceIntervalEmaNs.coerceIn(MIN_VALID_INTERVAL_NS, MAX_VALID_INTERVAL_NS)
        val elapsedNs = (vsyncNs - lastSourceNs).coerceAtLeast(0L).toDouble()

        // If the source stalled for > 3x its frame interval (paused video or static screen),
        // decay alpha smoothly back to 0 so stationary content stops drifting forward.
        if (elapsedNs > interval * 2.75) {
            currentAlpha = 0f
            return PhaseResult(
                alpha = 0f,
                isInterpolation = config.mode.hasBufferDelay,
                bufferDelayFrames = if (config.mode.hasBufferDelay) 1 else 0
            )
        }

        val normalizedPhase = (elapsedNs / interval).toFloat()

        if (config.mode == ExtrapMode.COMPARE_INTERP) {
            // Educational comparison: buffers 1 full frame (+1F lag), interpolating [0..1]
            // between F_{t-1} and F_t instead of predicting ahead of F_t.
            val t = normalizedPhase.coerceIn(0f, 1f)
            currentAlpha = t
            return PhaseResult(
                alpha = t,
                isInterpolation = true,
                bufferDelayFrames = 1
            )
        }

        // Zero-buffer extrapolation: real frame is presented immediately when phase ~ 0.
        val rawAlpha = if (normalizedPhase < FRESH_FRAME_EPSILON) {
            0f
        } else {
            val scaled = when (config.mode) {
                ExtrapMode.ADAPTIVE_FULL -> normalizedPhase
                ExtrapMode.FIXED_2X -> quantizePhase(normalizedPhase, 2)
                ExtrapMode.FIXED_3X -> quantizePhase(normalizedPhase, 3)
                ExtrapMode.FIXED_4X -> quantizePhase(normalizedPhase, 4)
                ExtrapMode.COMPARE_INTERP -> normalizedPhase
            }
            val limit = min(config.maxAlphaClamp, max(config.mode.maxAlphaFactor, config.maxAlphaClamp * 0.5f))
                .coerceIn(0.25f, 1.50f)
            val modeLimit = if (config.mode == ExtrapMode.ADAPTIVE_FULL) {
                config.maxAlphaClamp.coerceIn(0.25f, 1.50f)
            } else {
                limit
            }
            (scaled * config.strength).coerceIn(0f, modeLimit)
        }

        // Gentle overshoot roll-off when elapsed slightly exceeds one source period
        val dampened = if (normalizedPhase > 1.15f) {
            val decay = (1f - ((normalizedPhase - 1.15f) / 1.6f)).coerceIn(0f, 1f)
            rawAlpha * decay
        } else {
            rawAlpha
        }

        currentAlpha = dampened
        return PhaseResult(
            alpha = dampened,
            isInterpolation = false,
            bufferDelayFrames = 0
        )
    }

    fun snapshot(
        displayRefreshHz: Float,
        flowWidth: Int,
        flowHeight: Int,
        config: ExtrapolationConfig,
        passthroughOpacity: Float = 1f,
        isSingleAppCapture: Boolean = false
    ): EngineTelemetry {
        val srcFps = if (sourceFrameCount >= 2 && sourceIntervalEmaNs > 0.0) {
            (1_000_000_000.0 / sourceIntervalEmaNs).toFloat().coerceIn(0f, 240f)
        } else {
            0f
        }
        val outFps = if (outputFrameCount >= 2 && outputIntervalEmaNs > 0.0) {
            (1_000_000_000.0 / outputIntervalEmaNs).toFloat().coerceIn(0f, 240f)
        } else {
            0f
        }
        val bufferFrames = if (config.enabled && config.mode.hasBufferDelay) 1 else 0
        val bufferMs = if (bufferFrames > 0 && srcFps > 0f) 1000f / srcFps else 0f
        val mult = if (srcFps > 1f) (outFps / srcFps).coerceAtLeast(1f) else 1f
        return EngineTelemetry(
            sourceFps = srcFps,
            outputFps = outFps,
            displayRefreshHz = displayRefreshHz,
            currentAlpha = currentAlpha,
            gpuFrameTimeMs = gpuTimeEmaMs,
            bufferDelayFrames = bufferFrames,
            bufferDelayMs = bufferMs,
            multiplier = mult,
            flowWidth = flowWidth,
            flowHeight = flowHeight,
            passthroughOpacityApplied = passthroughOpacity,
            isSingleAppCapture = isSingleAppCapture
        )
    }

    data class PhaseResult(
        val alpha: Float,
        val isInterpolation: Boolean,
        val bufferDelayFrames: Int
    )

    companion object {
        private const val MIN_VALID_INTERVAL_NS = 4_000_000.0 // 250 FPS cap
        private const val MAX_VALID_INTERVAL_NS = 250_000_000.0 // 4 FPS floor
        private const val MIN_VALID_OUTPUT_NS = 3_500_000.0 // ~285 Hz cap
        private const val FRESH_FRAME_EPSILON = 0.03f

        /**
         * Snaps continuous phase into clean multiplier sub-frames without holding back
         * the real frame at step 0.
         */
        fun quantizePhase(phase: Float, multiplier: Int): Float {
            if (multiplier <= 1) return 0f
            val clamped = phase.coerceIn(0f, 0.999f)
            val stepIndex = floor(clamped * multiplier).toInt().coerceIn(0, multiplier - 1)
            return stepIndex.toFloat() / multiplier.toFloat()
        }

        /**
         * Chooses the highest safe overlay opacity that permits touch passthrough
         * on Android 12+ (API 31+) where InputManager enforces a tapjacking opacity limit
         * (default 0.80f). Leaves full opacity untouched on older APIs or non-passthrough views.
         */
        fun resolvePassthroughOpacity(
            requestedOpacity: Float,
            maxObscuringOpacity: Float?
        ): Float {
            val cleanRequested = requestedOpacity.coerceIn(0.2f, 1.0f)
            if (maxObscuringOpacity == null) return cleanRequested
            val safeCap = (maxObscuringOpacity - 0.02f).coerceIn(0.1f, 1.0f)
            return min(cleanRequested, safeCap)
        }

        /**
         * Picks the best display refresh rate matching the current physical resolution.
         */
        fun selectBestRefreshRate(
            availableRates: List<Float>,
            targetHz: Int
        ): Float {
            if (availableRates.isEmpty()) return 60f
            if (targetHz <= 0) {
                return availableRates.maxOrNull() ?: 60f
            }
            return availableRates.minByOrNull { abs(it - targetHz.toFloat()) } ?: 60f
        }
    }
}
