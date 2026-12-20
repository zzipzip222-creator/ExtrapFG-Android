package com.extrapfg.app.engine

import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * High-priority vsync-locked render thread driving the GPU extrapolation pipeline.
 *
 * Uses Choreographer to lock output to the display's native refresh rate (60/90/120/144 Hz),
 * ingests new frames immediately upon arrival with zero frame queuing, and re-projects only
 * the ultra-fast Pass 4 warp shader on intermediate vsync ticks.
 */
class EngineRenderThread(
    private val outputSurface: Surface,
    initialWidth: Int,
    initialHeight: Int,
    private val sourceType: InputSourceType,
    initialConfig: ExtrapolationConfig,
    private val displayRefreshHz: Float,
    private val passthroughOpacity: Float = 1f,
    private val isSingleAppCapture: Boolean = false,
    private val onInputSurfaceReady: ((Surface) -> Unit)? = null,
    private val onTelemetry: ((EngineTelemetry) -> Unit)? = null,
    private val onError: ((String) -> Unit)? = null
) : Choreographer.FrameCallback {

    private val configRef = AtomicReference(initialConfig)
    private val running = AtomicBoolean(false)
    private val frameAvailable = AtomicBoolean(false)

    @Volatile
    private var targetWidth = initialWidth
    @Volatile
    private var targetHeight = initialHeight
    @Volatile
    private var touchX = 0.5f
    @Volatile
    private var touchY = 0.5f
    @Volatile
    private var touchActive = false

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var choreographer: Choreographer? = null
    private var eglCore: EglCore? = null
    private var eglSurface: android.opengl.EGLSurface = android.opengl.EGL14.EGL_NO_SURFACE
    private var pipeline: ExtrapolationGLPipeline? = null
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val texMatrix = FloatArray(16)

    private val scheduler = ExtrapolationScheduler()
    private var startTimeNs = 0L
    private var lastDemoSourceNs = 0L
    private var lastTelemetryPushNs = 0L

    fun start() {
        if (running.getAndSet(true)) return
        val ht = HandlerThread("ExtrapFGRender", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post { initGlAndStartLoop() }
    }

    fun updateConfig(newConfig: ExtrapolationConfig) {
        configRef.set(newConfig)
    }

    fun updateSurfaceSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            targetWidth = width
            targetHeight = height
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val hz = if (configRef.get().targetRefreshHz > 0) {
                        configRef.get().targetRefreshHz.toFloat()
                    } else {
                        displayRefreshHz
                    }
                    outputSurface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                } catch (_: Throwable) {
                }
            }
            handler?.post {
                inputSurfaceTexture?.setDefaultBufferSize(width, height)
            }
        }
    }

    fun updateTouch(normX: Float, normY: Float, active: Boolean) {
        touchX = normX.coerceIn(0f, 1f)
        touchY = normY.coerceIn(0f, 1f)
        touchActive = active
    }

    fun setInputBufferSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        handler?.post {
            inputSurfaceTexture?.setDefaultBufferSize(width, height)
        }
    }

    private fun initGlAndStartLoop() {
        try {
            val egl = EglCore()
            if (!egl.init()) {
                onError?.invoke("OpenGL ES 3.0 / EGL initialization failed")
                return
            }
            eglCore = egl
            val surf = egl.createWindowSurface(outputSurface)
            eglSurface = surf
            if (!egl.makeCurrent(surf)) {
                onError?.invoke("eglMakeCurrent failed")
                return
            }
            // Swap interval 0 avoids double-blocking on devices where Choreographer already paces vsync
            egl.setSwapInterval(0)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val targetHz = if (configRef.get().targetRefreshHz > 0) {
                        configRef.get().targetRefreshHz.toFloat()
                    } else {
                        displayRefreshHz
                    }
                    outputSurface.setFrameRate(
                        targetHz,
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                    )
                } catch (_: Throwable) {
                }
            }

            val pipe = ExtrapolationGLPipeline()
            pipe.init()
            pipe.ensureTargets(targetWidth, targetHeight, configRef.get().flowResolutionScale)
            pipeline = pipe

            if (sourceType != InputSourceType.DEMO_BENCHMARK) {
                val st = SurfaceTexture(pipe.getExternalTextureId())
                st.setDefaultBufferSize(targetWidth, targetHeight)
                st.setOnFrameAvailableListener({ frameAvailable.set(true) }, handler)
                val inSurf = Surface(st)
                inputSurfaceTexture = st
                inputSurface = inSurf
                onInputSurfaceReady?.invoke(inSurf)
            }

            scheduler.reset()
            startTimeNs = System.nanoTime()
            lastDemoSourceNs = 0L
            lastTelemetryPushNs = 0L

            choreographer = Choreographer.getInstance()
            choreographer?.postFrameCallback(this)
        } catch (t: Throwable) {
            Log.e(TAG, "Render thread init failure", t)
            onError?.invoke(t.message ?: "Unknown GPU init error")
            shutdownInternal()
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running.get()) return
        val egl = eglCore ?: return
        val pipe = pipeline ?: return
        val cfg = configRef.get()

        val passStartNs = System.nanoTime()
        try {
            pipe.ensureTargets(targetWidth, targetHeight, cfg.flowResolutionScale)

            if (sourceType == InputSourceType.DEMO_BENCHMARK) {
                val srcIntervalNs = 1_000_000_000L / cfg.demoSourceFps.coerceIn(10, 60)
                if (lastDemoSourceNs == 0L || (frameTimeNanos - lastDemoSourceNs) >= srcIntervalNs) {
                    val timeSec = ((frameTimeNanos - startTimeNs) / 1_000_000_000.0).toFloat()
                    pipe.onNewDemoSourceFrame(timeSec, touchX, touchY, touchActive, cfg)
                    scheduler.onSourceFrame(frameTimeNanos)
                    lastDemoSourceNs = frameTimeNanos
                }
            } else {
                // Zero-queue drain: consume latest arriving frame immediately without buffering old frames
                val st = inputSurfaceTexture
                if (st != null && frameAvailable.getAndSet(false)) {
                    try {
                        st.updateTexImage()
                        st.getTransformMatrix(texMatrix)
                        pipe.onNewOesSourceFrame(texMatrix, cfg)
                        val srcTs = st.timestamp
                        val effectiveTs = if (srcTs > 0L && kotlin.math.abs(frameTimeNanos - srcTs) < 500_000_000L) {
                            srcTs
                        } else {
                            frameTimeNanos
                        }
                        scheduler.onSourceFrame(effectiveTs)
                    } catch (t: Throwable) {
                        Log.w(TAG, "updateTexImage skipped: ${t.message}")
                    }
                }
            }

            val phase = scheduler.computePhase(frameTimeNanos, cfg)
            pipe.renderToScreen(
                alpha = phase.alpha,
                isInterpolation = phase.isInterpolation,
                config = cfg
            )

            val renderDurationNs = System.nanoTime() - passStartNs
            scheduler.recordGpuRenderDurationNs(renderDurationNs)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                egl.setPresentationTime(eglSurface, frameTimeNanos)
            }
            egl.swapBuffers(eglSurface)
            scheduler.onOutputFrame(frameTimeNanos)

            if (frameTimeNanos - lastTelemetryPushNs >= TELEMETRY_INTERVAL_NS) {
                lastTelemetryPushNs = frameTimeNanos
                onTelemetry?.invoke(
                    scheduler.snapshot(
                        displayRefreshHz = displayRefreshHz,
                        flowWidth = pipe.flowWidth,
                        flowHeight = pipe.flowHeight,
                        config = cfg,
                        passthroughOpacity = passthroughOpacity,
                        isSingleAppCapture = isSingleAppCapture
                    )
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "doFrame error", t)
            onError?.invoke(t.message ?: "Render error")
            stop()
            return
        }

        if (running.get()) {
            choreographer?.postFrameCallback(this)
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val h = handler
        val ht = thread
        if (h != null) {
            h.post {
                shutdownInternal()
                ht?.quitSafely()
            }
            try {
                ht?.join(1500)
            } catch (_: InterruptedException) {
            }
        }
        handler = null
        thread = null
    }

    private fun shutdownInternal() {
        choreographer?.removeFrameCallback(this)
        choreographer = null
        inputSurface?.release()
        inputSurface = null
        inputSurfaceTexture?.release()
        inputSurfaceTexture = null
        pipeline?.release()
        pipeline = null
        eglCore?.destroySurface(eglSurface)
        eglSurface = android.opengl.EGL14.EGL_NO_SURFACE
        eglCore?.release()
        eglCore = null
    }

    companion object {
        private const val TAG = "EngineRenderThread"
        private const val TELEMETRY_INTERVAL_NS = 160_000_000L // ~6 Hz UI refresh
    }
}
