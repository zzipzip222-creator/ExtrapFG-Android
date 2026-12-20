package com.extrapfg.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.extrapfg.app.R
import com.extrapfg.app.databinding.ActivityEngineBinding
import com.extrapfg.app.engine.DebugView
import com.extrapfg.app.engine.DisplayModeHelper
import com.extrapfg.app.engine.EngineRenderThread
import com.extrapfg.app.engine.EngineSettingsStore
import com.extrapfg.app.engine.EngineTelemetry
import com.extrapfg.app.engine.ExtrapMode
import com.extrapfg.app.engine.ExtrapolationConfig
import com.extrapfg.app.engine.InputSourceType
import kotlin.math.roundToInt

/**
 * Full-screen hardware-accelerated SurfaceView host for both:
 *  1. Built-in Demo & Benchmark Lab (synthetic scene at locked low FPS extrapolated to max Hz)
 *  2. Local Video File Extrapolation Player (zero-copy MediaPlayer -> SurfaceTexture -> GLSL)
 */
class EngineActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityEngineBinding
    private lateinit var settingsStore: EngineSettingsStore
    private lateinit var config: ExtrapolationConfig
    private lateinit var sourceType: InputSourceType

    private var videoUri: Uri? = null
    private var mediaPlayer: MediaPlayer? = null
    private var renderThread: EngineRenderThread? = null
    private var activeRefreshHz: Float = 60f
    private var isVideoSeeking = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val videoProgressTask = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null && !isVideoSeeking) {
                try {
                    val dur = mp.duration.coerceAtLeast(1)
                    val pos = mp.currentPosition.coerceIn(0, dur)
                    binding.videoSeekBar.max = dur
                    binding.videoSeekBar.progress = pos
                } catch (_: Throwable) {
                }
            }
            if (sourceType == InputSourceType.VIDEO_PLAYER) {
                uiHandler.postDelayed(this, 250)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityEngineBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsStore = EngineSettingsStore(this)
        config = settingsStore.load()
        sourceType = when (intent.getStringExtra(EXTRA_SOURCE_TYPE)) {
            SOURCE_VIDEO -> InputSourceType.VIDEO_PLAYER
            else -> InputSourceType.DEMO_BENCHMARK
        }
        val uriStr = intent.getStringExtra(EXTRA_VIDEO_URI)
        if (!uriStr.isNullOrBlank()) {
            videoUri = Uri.parse(uriStr)
        }

        activeRefreshHz = DisplayModeHelper.applyPreferredRefreshRate(this, config.targetRefreshHz)
        binding.renderSurfaceView.holder.addCallback(this)

        setupControls()
        setupTouchInteraction()
        refreshControlLabels()
    }

    override fun onResume() {
        super.onResume()
        config = settingsStore.load()
        activeRefreshHz = DisplayModeHelper.applyPreferredRefreshRate(this, config.targetRefreshHz)
        renderThread?.updateConfig(config)
        refreshControlLabels()
        if (sourceType == InputSourceType.VIDEO_PLAYER) {
            uiHandler.post(videoProgressTask)
        }
    }

    override fun onPause() {
        uiHandler.removeCallbacks(videoProgressTask)
        mediaPlayer?.let {
            try {
                if (it.isPlaying) it.pause()
            } catch (_: Throwable) {
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(videoProgressTask)
        releaseMediaPlayer()
        renderThread?.stop()
        renderThread = null
        super.onDestroy()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val frame = holder.surfaceFrame
        val w = frame.width().coerceAtLeast(320)
        val h = frame.height().coerceAtLeast(320)
        val thread = EngineRenderThread(
            outputSurface = holder.surface,
            initialWidth = w,
            initialHeight = h,
            sourceType = sourceType,
            initialConfig = config,
            displayRefreshHz = activeRefreshHz,
            onInputSurfaceReady = { inputSurf ->
                if (sourceType == InputSourceType.VIDEO_PLAYER) {
                    runOnUiThread { initMediaPlayer(inputSurf) }
                }
            },
            onTelemetry = { telemetry ->
                runOnUiThread { renderTelemetry(telemetry) }
            },
            onError = { err ->
                runOnUiThread {
                    Toast.makeText(this, "GPU Error: $err", Toast.LENGTH_LONG).show()
                }
            }
        )
        renderThread = thread
        thread.start()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        renderThread?.updateSurfaceSize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseMediaPlayer()
        renderThread?.stop()
        renderThread = null
    }

    private fun initMediaPlayer(inputSurface: Surface) {
        val uri = videoUri ?: run {
            Toast.makeText(this, R.string.err_no_video, Toast.LENGTH_SHORT).show()
            return
        }
        releaseMediaPlayer()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(this, uri)
            mp.setSurface(inputSurface)
            mp.isLooping = true
            mp.setOnVideoSizeChangedListener { _, vw, vh ->
                if (vw > 0 && vh > 0) {
                    renderThread?.setInputBufferSize(vw, vh)
                }
            }
            mp.setOnPreparedListener { player ->
                player.start()
                binding.btnPlayPause.text = getString(R.string.action_pause)
            }
            mp.setOnErrorListener { _, what, extra ->
                Toast.makeText(this, "Video error ($what/$extra)", Toast.LENGTH_LONG).show()
                true
            }
            mp.prepareAsync()
            mediaPlayer = mp
        } catch (t: Throwable) {
            Toast.makeText(this, "${getString(R.string.err_no_video)}: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun releaseMediaPlayer() {
        mediaPlayer?.let {
            try {
                it.stop()
            } catch (_: Throwable) {
            }
            it.release()
        }
        mediaPlayer = null
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnToggleFg.setOnClickListener {
            config = config.copy(enabled = !config.enabled)
            persistAndPush()
        }

        binding.btnCycleMode.setOnClickListener {
            val next = when (config.mode) {
                ExtrapMode.ADAPTIVE_FULL -> ExtrapMode.FIXED_2X
                ExtrapMode.FIXED_2X -> ExtrapMode.FIXED_3X
                ExtrapMode.FIXED_3X -> ExtrapMode.FIXED_4X
                ExtrapMode.FIXED_4X -> ExtrapMode.COMPARE_INTERP
                ExtrapMode.COMPARE_INTERP -> ExtrapMode.ADAPTIVE_FULL
            }
            config = config.copy(mode = next)
            persistAndPush()
        }

        binding.btnCycleView.setOnClickListener {
            val next = when (config.debugView) {
                DebugView.FINAL -> DebugView.SPLIT_AB
                DebugView.SPLIT_AB -> DebugView.MOTION_VECTORS
                DebugView.MOTION_VECTORS -> DebugView.CONFIDENCE_MAP
                DebugView.CONFIDENCE_MAP -> DebugView.FINAL
            }
            config = config.copy(debugView = next)
            persistAndPush()
        }

        // Demo-specific source FPS selector
        if (sourceType == InputSourceType.DEMO_BENCHMARK) {
            binding.demoControlsRow.visibility = View.VISIBLE
            binding.videoControlsRow.visibility = View.GONE
            binding.btnDemoFps.setOnClickListener {
                val options = listOf(15, 20, 30, 45, 60)
                val idx = options.indexOf(config.demoSourceFps)
                val nextFps = options[(idx + 1) % options.size]
                config = config.copy(demoSourceFps = nextFps)
                persistAndPush()
            }
        } else {
            binding.demoControlsRow.visibility = View.GONE
            binding.videoControlsRow.visibility = View.VISIBLE
            binding.btnPlayPause.setOnClickListener {
                val mp = mediaPlayer ?: return@setOnClickListener
                if (mp.isPlaying) {
                    mp.pause()
                    binding.btnPlayPause.text = getString(R.string.action_play)
                } else {
                    mp.start()
                    binding.btnPlayPause.text = getString(R.string.action_pause)
                }
            }
            binding.btnSlowMo.setOnClickListener {
                val mp = mediaPlayer ?: return@setOnClickListener
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val cur = mp.playbackParams.speed
                    val nextSpeed = if (cur < 0.9f) 1.0f else 0.5f
                    mp.playbackParams = mp.playbackParams.setSpeed(nextSpeed)
                    binding.btnSlowMo.text = "${nextSpeed}×"
                }
            }
            binding.videoSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isVideoSeeking = true
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isVideoSeeking = false
                    sb?.let { mediaPlayer?.seekTo(it.progress) }
                }
            })
        }

        binding.telemetryCard.visibility = if (config.showTelemetryHud) View.VISIBLE else View.GONE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInteraction() {
        binding.renderSurfaceView.setOnTouchListener { v, event ->
            val w = v.width.coerceAtLeast(1).toFloat()
            val h = v.height.coerceAtLeast(1).toFloat()
            val nx = (event.x / w).coerceIn(0f, 1f)
            val ny = (event.y / h).coerceIn(0f, 1f)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    if (config.debugView == DebugView.SPLIT_AB) {
                        config = config.copy(splitPosition = nx.coerceIn(0.05f, 0.95f))
                        renderThread?.updateConfig(config)
                    } else if (sourceType == InputSourceType.DEMO_BENCHMARK) {
                        renderThread?.updateTouch(nx, ny, true)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (config.debugView == DebugView.SPLIT_AB) {
                        settingsStore.save(config)
                    }
                    renderThread?.updateTouch(nx, ny, false)
                    true
                }
                else -> false
            }
        }
    }

    private fun persistAndPush() {
        settingsStore.save(config)
        renderThread?.updateConfig(config)
        refreshControlLabels()
    }

    private fun refreshControlLabels() {
        binding.btnToggleFg.text = if (config.enabled) {
            getString(R.string.state_fg_on)
        } else {
            getString(R.string.state_fg_off)
        }
        binding.btnCycleMode.text = when (config.mode) {
            ExtrapMode.ADAPTIVE_FULL -> getString(R.string.mode_full_short)
            ExtrapMode.FIXED_2X -> "2×"
            ExtrapMode.FIXED_3X -> "3×"
            ExtrapMode.FIXED_4X -> "4×"
            ExtrapMode.COMPARE_INTERP -> getString(R.string.mode_interp_short)
        }
        binding.btnCycleView.text = when (config.debugView) {
            DebugView.FINAL -> getString(R.string.view_final)
            DebugView.SPLIT_AB -> getString(R.string.view_split)
            DebugView.MOTION_VECTORS -> getString(R.string.view_flow)
            DebugView.CONFIDENCE_MAP -> getString(R.string.view_conf)
        }
        binding.btnDemoFps.text = "${config.demoSourceFps} FPS"
        binding.telemetryCard.visibility = if (config.showTelemetryHud) View.VISIBLE else View.GONE
        binding.splitHint.visibility = if (config.debugView == DebugView.SPLIT_AB) View.VISIBLE else View.GONE
        binding.splitHint.text = if (sourceType == InputSourceType.DEMO_BENCHMARK) {
            getString(R.string.hint_split_drag)
        } else {
            getString(R.string.hint_split_video)
        }
    }

    private fun renderTelemetry(t: EngineTelemetry) {
        binding.tvFpsLine.text = "${t.sourceFps.roundToInt()} → ${t.outputFps.roundToInt()} FPS (${"%.1f".format(t.multiplier)}×)"
        val bufLabel = if (t.bufferDelayFrames == 0) {
            getString(R.string.telemetry_zero_buf)
        } else {
            getString(R.string.telemetry_interp_buf, t.bufferDelayMs)
        }
        binding.tvBufferLine.text = bufLabel
        binding.tvBufferLine.setTextColor(
            getColor(if (t.bufferDelayFrames == 0) R.color.accent_emerald else R.color.accent_amber)
        )
        binding.tvMetaLine.text = "α=${"%.2f".format(t.currentAlpha)} • ${"%.1f".format(t.gpuFrameTimeMs)}ms • ${t.displayRefreshHz.roundToInt()}Hz • ${t.flowWidth}×${t.flowHeight}"
    }

    companion object {
        const val EXTRA_SOURCE_TYPE = "source_type"
        const val EXTRA_VIDEO_URI = "video_uri"
        const val SOURCE_DEMO = "demo"
        const val SOURCE_VIDEO = "video"
    }
}
