package com.extrapfg.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.extrapfg.app.R
import com.extrapfg.app.databinding.ActivityMainBinding
import com.extrapfg.app.engine.DisplayModeHelper
import com.extrapfg.app.engine.EngineSettingsStore
import com.extrapfg.app.engine.ExtrapMode
import com.extrapfg.app.engine.QualityProfile
import com.extrapfg.app.service.OverlayProjectionService
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsStore: EngineSettingsStore
    private var pendingPreviewMode = false

    private val videoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {
            }
            val intent = Intent(this, EngineActivity::class.java).apply {
                putExtra(EngineActivity.EXTRA_SOURCE_TYPE, EngineActivity.SOURCE_VIDEO)
                putExtra(EngineActivity.EXTRA_VIDEO_URI, uri.toString())
            }
            startActivity(intent)
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, OverlayProjectionService::class.java).apply {
                action = OverlayProjectionService.ACTION_START
                putExtra(OverlayProjectionService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayProjectionService.EXTRA_RESULT_DATA, result.data)
                putExtra(OverlayProjectionService.EXTRA_PREVIEW_MODE, pendingPreviewMode)
                putExtra(
                    OverlayProjectionService.EXTRA_SINGLE_APP_HINT,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !pendingPreviewMode
                )
            }
            ContextCompat.startForegroundService(this, svcIntent)
            updateOverlayButtons()
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchScreenCapturePrompt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingPreviewMode = savedInstanceState?.getBoolean(KEY_PREVIEW_MODE, false) ?: false
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        settingsStore = EngineSettingsStore(this)

        binding.btnLaunchDemo.setOnClickListener {
            val intent = Intent(this, EngineActivity::class.java).apply {
                putExtra(EngineActivity.EXTRA_SOURCE_TYPE, EngineActivity.SOURCE_DEMO)
            }
            startActivity(intent)
        }

        binding.btnPickVideo.setOnClickListener {
            videoPickerLauncher.launch(arrayOf("video/*"))
        }

        binding.btnStartOverlay.setOnClickListener {
            pendingPreviewMode = false
            beginLiveOverlayFlow()
        }

        binding.btnStartPreview.setOnClickListener {
            pendingPreviewMode = true
            beginLiveOverlayFlow()
        }

        binding.btnStopOverlay.setOnClickListener {
            val stopIntent = Intent(this, OverlayProjectionService::class.java).apply {
                action = OverlayProjectionService.ACTION_STOP
            }
            startService(stopIntent)
            binding.btnStopOverlay.visibility = View.GONE
        }

        binding.btnOpenSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PREVIEW_MODE, pendingPreviewMode)
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    private fun refreshDashboard() {
        val cfg = settingsStore.load()
        val rates = DisplayModeHelper.getSupportedRefreshRates(this)
        val maxHz = rates.maxOrNull()?.roundToInt() ?: 60
        val rateText = rates.joinToString(" / ") { "${it.roundToInt()} Hz" }

        binding.tvRefreshStatus.text = getString(R.string.status_device_hz, rateText)
        binding.tvDemoDesc.text = getString(R.string.mode_demo_desc, maxHz)
        binding.tvVideoDesc.text = getString(R.string.mode_video_desc, maxHz)

        val modeLabel = when (cfg.mode) {
            ExtrapMode.ADAPTIVE_FULL -> getString(R.string.opt_adaptive_full)
            ExtrapMode.FIXED_2X -> getString(R.string.opt_fixed_2x)
            ExtrapMode.FIXED_3X -> getString(R.string.opt_fixed_3x)
            ExtrapMode.FIXED_4X -> getString(R.string.opt_fixed_4x)
            ExtrapMode.COMPARE_INTERP -> getString(R.string.opt_compare_interp)
        }
        val qualLabel = when (cfg.quality) {
            QualityProfile.ULTRA_LOW_LATENCY -> "Ultra-Low"
            QualityProfile.BALANCED -> "Balanced"
            QualityProfile.SHARP_QUALITY -> "Sharp"
        }
        binding.tvActiveProfile.text = "$modeLabel • $qualLabel • α=${"%.2f".format(cfg.strength)}× • Flow ${((cfg.flowResolutionScale) * 100).roundToInt()}%"

        val maxObscure = DisplayModeHelper.getMaxObscuringOpacity(this)
        binding.tvPlatformNote.text = if (maxObscure != null) {
            getString(R.string.status_android_cap, ((maxObscure - 0.02f).coerceIn(0.1f, 1f) * 100).roundToInt())
        } else {
            getString(R.string.status_android_legacy)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            binding.tvSingleAppHint.visibility = View.VISIBLE
            binding.tvSingleAppHint.text = getString(R.string.status_single_app_ok)
        } else {
            binding.tvSingleAppHint.visibility = View.GONE
        }

        updateOverlayButtons()
    }

    private fun updateOverlayButtons() {
        val running = OverlayProjectionService.isRunning
        binding.btnStopOverlay.visibility = if (running) View.VISIBLE else View.GONE
    }

    private fun beginLiveOverlayFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.toast_overlay_perm, Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        launchScreenCapturePrompt()
    }

    private fun launchScreenCapturePrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !pendingPreviewMode) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            mpm.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }

    companion object {
        private const val KEY_PREVIEW_MODE = "pending_preview_mode"
    }
}
