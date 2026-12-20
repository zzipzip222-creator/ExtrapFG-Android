package com.extrapfg.app.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.extrapfg.app.R
import com.extrapfg.app.engine.DebugView
import com.extrapfg.app.engine.DisplayModeHelper
import com.extrapfg.app.engine.EngineRenderThread
import com.extrapfg.app.engine.EngineSettingsStore
import com.extrapfg.app.engine.EngineTelemetry
import com.extrapfg.app.engine.ExtrapolationConfig
import com.extrapfg.app.engine.ExtrapolationScheduler
import com.extrapfg.app.engine.InputSourceType
import com.extrapfg.app.ui.MainActivity
import kotlin.math.roundToInt

/**
 * Foreground service running real-time MediaProjection zero-buffer frame extrapolation.
 *
 * Supports two anti-feedback overlay modes:
 *  - Fullscreen Touch-Passthrough Overlay (best on Android 14+ single-app capture, where
 *    MediaProjection excludes our overlay from capture). On Android 12+, opacity is capped
 *    dynamically to stay within InputManager's maximumObscuringOpacityForTouch limit so
 *    game touches pass straight through without tapjacking blocks.
 *  - Floating Preview Window (safe on Android <= 13 or entire-screen captures to avoid
 *    infinite mirror recursion).
 */
class OverlayProjectionService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var windowManager: WindowManager
    private lateinit var settingsStore: EngineSettingsStore
    private lateinit var config: ExtrapolationConfig

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var renderThread: EngineRenderThread? = null

    private var overlayView: TextureView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var hudPillView: View? = null
    private var hudStatsText: TextView? = null
    private var hudToggleText: TextView? = null

    private var previewMode = false
    private var isSingleAppHint = false
    private var appliedOpacity = 1f
    private var captureWidth = 720
    private var captureHeight = 1600
    private var captureDensity = 320

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsStore = EngineSettingsStore(this)
        config = settingsStore.load()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_CONFIG -> {
                config = settingsStore.load()
                renderThread?.updateConfig(config)
                refreshHudToggle()
                return START_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                previewMode = intent.getBooleanExtra(EXTRA_PREVIEW_MODE, false)
                isSingleAppHint = intent.getBooleanExtra(EXTRA_SINGLE_APP_HINT, false)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundCompat()
                config = settingsStore.load()
                initScreenMetrics()
                isRunning = true

                try {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val projection = mpm.getMediaProjection(resultCode, resultData)
                    if (projection == null) {
                        Toast.makeText(this, R.string.err_projection_failed, Toast.LENGTH_LONG).show()
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    // Required on Android 14+ BEFORE createVirtualDisplay()
                    projection.registerCallback(projectionCallback, mainHandler)
                    mediaProjection = projection
                    attachOverlayWindows()
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to start MediaProjection", t)
                    Toast.makeText(this, "${getString(R.string.err_projection_failed)}: ${t.message}", Toast.LENGTH_LONG).show()
                    stopSelf()
                }
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post { stopSelf() }
        }
    }

    private fun initScreenMetrics() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        captureWidth = dm.widthPixels.coerceAtLeast(320)
        captureHeight = dm.heightPixels.coerceAtLeast(320)
        captureDensity = dm.densityDpi
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        initScreenMetrics()
        val longEdge = maxOf(captureWidth, captureHeight).toFloat()
        val scale = if (longEdge > 1600f) 1280f / longEdge else 1f
        val vw = ((captureWidth * scale).roundToInt() and 0xFFFE).coerceAtLeast(320)
        val vh = ((captureHeight * scale).roundToInt() and 0xFFFE).coerceAtLeast(320)
        try {
            virtualDisplay?.resize(vw, vh, captureDensity)
            renderThread?.setInputBufferSize(vw, vh)
        } catch (t: Throwable) {
            Log.w(TAG, "VirtualDisplay resize skipped: ${t.message}")
        }
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = getString(R.string.notif_channel_desc)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, OverlayProjectionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_fg_bolt)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, getString(R.string.action_stop), stopPi)
            .build()
    }

    private fun attachOverlayWindows() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val maxObscure = DisplayModeHelper.getMaxObscuringOpacity(this)
        appliedOpacity = if (previewMode) {
            1.0f
        } else {
            ExtrapolationScheduler.resolvePassthroughOpacity(config.overlayOpacity, maxObscure)
        }

        val tv = TextureView(this)
        val lp = if (previewMode) {
            val w = (captureWidth * 0.42f).roundToInt().coerceIn(280, 560)
            val h = (captureHeight * 0.42f).roundToInt().coerceIn(400, 920)
            WindowManager.LayoutParams(
                w, h, overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(90)
                alpha = 1.0f
            }
        } else {
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = appliedOpacity
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        if (previewMode) {
            enableDrag(tv, lp)
        }

        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                startEngineAndVirtualDisplay(st, width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                renderThread?.updateSurfaceSize(width, height)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stopVirtualDisplayAndEngine()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }

        windowManager.addView(tv, lp)
        overlayView = tv
        overlayParams = lp

        attachHudPill(overlayType)
    }

    private fun startEngineAndVirtualDisplay(st: SurfaceTexture, width: Int, height: Int) {
        val outSurface = Surface(st)
        val refreshHz = DisplayModeHelper.getMaxRefreshRate(this)
        val thread = EngineRenderThread(
            outputSurface = outSurface,
            initialWidth = width,
            initialHeight = height,
            sourceType = InputSourceType.LIVE_OVERLAY,
            initialConfig = config,
            displayRefreshHz = refreshHz,
            passthroughOpacity = appliedOpacity,
            isSingleAppCapture = isSingleAppHint,
            onInputSurfaceReady = { inputSurf ->
                mainHandler.post { createVirtualDisplaySafe(inputSurf) }
            },
            onTelemetry = { telemetry ->
                mainHandler.post { updateHudTelemetry(telemetry) }
            },
            onError = { msg ->
                mainHandler.post {
                    Toast.makeText(this, "ExtrapFG: $msg", Toast.LENGTH_LONG).show()
                    stopSelf()
                }
            }
        )
        renderThread = thread
        thread.start()
    }

    private fun createVirtualDisplaySafe(inputSurface: Surface) {
        val projection = mediaProjection ?: return
        try {
            // Scale down virtual display slightly only on ultra-high-res screens for zero thermal lag
            val longEdge = maxOf(captureWidth, captureHeight).toFloat()
            val scale = if (longEdge > 1600f) 1280f / longEdge else 1f
            val vw = ((captureWidth * scale).roundToInt() and 0xFFFE).coerceAtLeast(320)
            val vh = ((captureHeight * scale).roundToInt() and 0xFFFE).coerceAtLeast(320)
            renderThread?.setInputBufferSize(vw, vh)

            virtualDisplay?.release()
            virtualDisplay = projection.createVirtualDisplay(
                "ExtrapFG_Capture",
                vw,
                vh,
                captureDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                mainHandler
            )
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed", t)
            Toast.makeText(this, "${getString(R.string.err_projection_failed)}: ${t.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun attachHudPill(overlayType: Int) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#CC0B0E14"))
                setStroke(dp(1), Color.parseColor("#9900E5FF"))
            }
        }

        val stats = TextView(this).apply {
            setTextColor(Color.parseColor("#E6F4F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = "ExtrapFG • 0F BUF"
            setPadding(0, 0, dp(8), 0)
        }
        hudStatsText = stats

        val toggleBtn = makePillButton(if (config.enabled) "ON" else "OFF", "#00E676") {
            config = config.copy(enabled = !config.enabled)
            settingsStore.save(config)
            renderThread?.updateConfig(config)
            refreshHudToggle()
        }
        hudToggleText = toggleBtn

        val splitBtn = makePillButton("A/B", "#00E5FF") {
            val next = if (config.debugView == DebugView.SPLIT_AB) DebugView.FINAL else DebugView.SPLIT_AB
            config = config.copy(debugView = next)
            settingsStore.save(config)
            renderThread?.updateConfig(config)
        }

        val stopBtn = makePillButton("✕", "#FF5252") {
            stopSelf()
        }

        container.addView(stats)
        container.addView(toggleBtn)
        container.addView(splitBtn)
        container.addView(stopBtn)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(48)
        }

        enableDrag(container, lp)
        windowManager.addView(container, lp)
        hudPillView = container
    }

    private fun makePillButton(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(colorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            setOnClickListener { onClick() }
        }
    }

    private fun refreshHudToggle() {
        val btn = hudToggleText ?: return
        btn.text = if (config.enabled) "ON" else "OFF"
        btn.setTextColor(Color.parseColor(if (config.enabled) "#00E676" else "#9EABB8"))
    }

    private fun updateHudTelemetry(t: EngineTelemetry) {
        val tv = hudStatsText ?: return
        val buf = if (t.bufferDelayFrames == 0) "0F" else "+1F"
        tv.text = "${t.sourceFps.roundToInt()}→${t.outputFps.roundToInt()} FPS • ${buf} • ${"%.1f".format(t.gpuFrameTimeMs)}ms"
    }

    private fun enableDrag(view: View, lp: WindowManager.LayoutParams) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).roundToInt()
                    val dy = (event.rawY - touchY).roundToInt()
                    if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) {
                        dragging = true
                        lp.x = initX + dx
                        lp.y = initY + dy
                        try {
                            windowManager.updateViewLayout(view, lp)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) view.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun stopVirtualDisplayAndEngine() {
        virtualDisplay?.release()
        virtualDisplay = null
        renderThread?.stop()
        renderThread = null
    }

    override fun onDestroy() {
        isRunning = false
        stopVirtualDisplayAndEngine()
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
        hudPillView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        hudPillView = null
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Throwable) {
            }
        }
        overlayView = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()

    companion object {
        private const val TAG = "OverlayProjectionSvc"
        private const val CHANNEL_ID = "extrapfg_projection_channel"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_START = "com.extrapfg.app.action.START_OVERLAY"
        const val ACTION_STOP = "com.extrapfg.app.action.STOP_OVERLAY"
        const val ACTION_RELOAD_CONFIG = "com.extrapfg.app.action.RELOAD_CONFIG"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PREVIEW_MODE = "preview_mode"
        const val EXTRA_SINGLE_APP_HINT = "single_app_hint"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
