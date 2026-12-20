package com.extrapfg.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtrapolationSchedulerTest {

    @Test
    fun adaptiveFullExtrapolation_hasZeroBufferDelayAndTracksPhase() {
        val scheduler = ExtrapolationScheduler()
        val cfg = ExtrapolationConfig(mode = ExtrapMode.ADAPTIVE_FULL, strength = 1.0f, maxAlphaClamp = 1.0f)

        // 30 FPS source frames (33.333 ms apart)
        val dt = 33_333_333L
        scheduler.onSourceFrame(1_000_000_000L)
        scheduler.onSourceFrame(1_000_000_000L + dt)

        // Fresh frame arrives: alpha = 0 (real frame presented immediately)
        val fresh = scheduler.computePhase(1_000_000_000L + dt, cfg)
        assertEquals(0f, fresh.alpha, 0.001f)
        assertFalse(fresh.isInterpolation)
        assertEquals(0, fresh.bufferDelayFrames)

        // Halfway to next frame (16.67 ms later on 60 Hz display): alpha ~ 0.50
        val mid = scheduler.computePhase(1_000_000_000L + dt + dt / 2, cfg)
        assertEquals(0.50f, mid.alpha, 0.02f)
        assertEquals(0, mid.bufferDelayFrames)

        // 75% into next frame (120 Hz sub-frame): alpha ~ 0.75
        val q3 = scheduler.computePhase(1_000_000_000L + dt + (dt * 3) / 4, cfg)
        assertEquals(0.75f, q3.alpha, 0.02f)
    }

    @Test
    fun comparisonInterpolation_reportsOneFrameBufferLag() {
        val scheduler = ExtrapolationScheduler()
        val cfg = ExtrapolationConfig(mode = ExtrapMode.COMPARE_INTERP)
        val dt = 33_333_333L
        scheduler.onSourceFrame(0L)
        scheduler.onSourceFrame(dt)
        val res = scheduler.computePhase(dt + dt / 2, cfg)
        assertTrue(res.isInterpolation)
        assertEquals(1, res.bufferDelayFrames)
        assertEquals(0.50f, res.alpha, 0.02f)
    }

    @Test
    fun stalledSourceDecaysAlphaToZero() {
        val scheduler = ExtrapolationScheduler()
        val cfg = ExtrapolationConfig(mode = ExtrapMode.ADAPTIVE_FULL)
        val dt = 33_333_333L
        scheduler.onSourceFrame(100_000_000L)
        scheduler.onSourceFrame(100_000_000L + dt)
        val stalled = scheduler.computePhase(100_000_000L + dt * 5, cfg)
        assertEquals(0f, stalled.alpha, 0.0001f)
    }

    @Test
    fun fixedMultiplierQuantization_keepsStepZeroAtRealFrame() {
        assertEquals(0.0f, ExtrapolationScheduler.quantizePhase(0.10f, 2), 0.001f)
        assertEquals(0.5f, ExtrapolationScheduler.quantizePhase(0.60f, 2), 0.001f)
        assertEquals(0.0f, ExtrapolationScheduler.quantizePhase(0.10f, 4), 0.001f)
        assertEquals(0.25f, ExtrapolationScheduler.quantizePhase(0.30f, 4), 0.001f)
        assertEquals(0.50f, ExtrapolationScheduler.quantizePhase(0.60f, 4), 0.001f)
        assertEquals(0.75f, ExtrapolationScheduler.quantizePhase(0.90f, 4), 0.001f)
    }

    @Test
    fun android12PassthroughOpacity_isSafelyClamped() {
        assertEquals(0.78f, ExtrapolationScheduler.resolvePassthroughOpacity(1.0f, 0.80f), 0.001f)
        assertEquals(0.65f, ExtrapolationScheduler.resolvePassthroughOpacity(0.65f, 0.80f), 0.001f)
        assertEquals(1.0f, ExtrapolationScheduler.resolvePassthroughOpacity(1.0f, null), 0.001f)
    }

    @Test
    fun displayRefreshSelector_picksHighestWhenAutoOrNearestTarget() {
        val rates = listOf(60f, 90f, 120f, 144f)
        assertEquals(144f, ExtrapolationScheduler.selectBestRefreshRate(rates, 0), 0.01f)
        assertEquals(120f, ExtrapolationScheduler.selectBestRefreshRate(rates, 118), 0.01f)
        assertEquals(60f, ExtrapolationScheduler.selectBestRefreshRate(rates, 50), 0.01f)
    }

    @Test
    fun telemetrySnapshot_computesZeroBufferAndFpsMultiplier() {
        val scheduler = ExtrapolationScheduler()
        val cfg = ExtrapolationConfig(mode = ExtrapMode.ADAPTIVE_FULL)
        val dtSrc = 33_333_333L // 30 FPS
        val dtOut = 8_333_333L  // 120 Hz
        for (i in 0..5) scheduler.onSourceFrame(1_000_000_000L + i * dtSrc)
        for (i in 0..10) scheduler.onOutputFrame(1_000_000_000L + i * dtOut)
        scheduler.recordGpuRenderDurationNs(2_000_000L) // 2.0 ms

        val snap = scheduler.snapshot(120f, 480, 270, cfg)
        assertEquals(30f, snap.sourceFps, 1.0f)
        assertEquals(120f, snap.outputFps, 3.0f)
        assertEquals(4.0f, snap.multiplier, 0.25f)
        assertEquals(0, snap.bufferDelayFrames)
        assertEquals(0f, snap.bufferDelayMs, 0.001f)
        assertEquals(2.0f, snap.gpuFrameTimeMs, 0.1f)
    }
}
