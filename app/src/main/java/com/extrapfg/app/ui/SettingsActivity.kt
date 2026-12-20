package com.extrapfg.app.ui

import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.extrapfg.app.R
import com.extrapfg.app.databinding.ActivitySettingsBinding
import com.extrapfg.app.engine.DebugView
import com.extrapfg.app.engine.DisplayModeHelper
import com.extrapfg.app.engine.EngineSettingsStore
import com.extrapfg.app.engine.ExtrapMode
import com.extrapfg.app.engine.ExtrapolationConfig
import com.extrapfg.app.engine.KinematicModel
import com.extrapfg.app.engine.QualityProfile
import com.extrapfg.app.service.OverlayProjectionService
import kotlin.math.roundToInt

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var store: EngineSettingsStore
    private lateinit var config: ExtrapolationConfig
    private var hzOptions: List<Int> = listOf(0, 60, 90, 120, 144)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = EngineSettingsStore(this)
        config = store.load()

        setupSpinners()
        bindControlsFromConfig()
        attachListeners()

        binding.btnCloseSettings.setOnClickListener {
            saveAndNotify()
            finish()
        }
        binding.btnResetDefaults.setOnClickListener {
            config = ExtrapolationConfig()
            bindControlsFromConfig()
            saveAndNotify()
            Toast.makeText(this, R.string.toast_saved, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        saveAndNotify()
        super.onPause()
    }

    private fun setupSpinners() {
        val modes = listOf(
            getString(R.string.opt_adaptive_full),
            getString(R.string.opt_fixed_2x),
            getString(R.string.opt_fixed_3x),
            getString(R.string.opt_fixed_4x),
            getString(R.string.opt_compare_interp)
        )
        binding.spinnerMode.adapter = makeAdapter(modes)

        val quals = listOf(
            getString(R.string.opt_q_ultra),
            getString(R.string.opt_q_balanced),
            getString(R.string.opt_q_sharp)
        )
        binding.spinnerQuality.adapter = makeAdapter(quals)

        val kins = listOf(
            getString(R.string.opt_kin_linear),
            getString(R.string.opt_kin_quad)
        )
        binding.spinnerKinematic.adapter = makeAdapter(kins)

        val views = listOf(
            getString(R.string.view_final),
            getString(R.string.view_split),
            getString(R.string.view_flow),
            getString(R.string.view_conf)
        )
        binding.spinnerDebugView.adapter = makeAdapter(views)

        val detectedRates = DisplayModeHelper.getSupportedRefreshRates(this)
            .map { it.roundToInt() }
            .distinct()
            .sorted()
        hzOptions = listOf(0) + detectedRates
        val hzLabels = hzOptions.map { if (it == 0) getString(R.string.opt_hz_auto) else "$it Hz" }
        binding.spinnerRefreshHz.adapter = makeAdapter(hzLabels)
    }

    private fun makeAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
    }

    private fun bindControlsFromConfig() {
        binding.spinnerMode.setSelection(config.mode.id)
        binding.spinnerQuality.setSelection(config.quality.id)
        binding.spinnerKinematic.setSelection(config.kinematic.id)
        binding.spinnerDebugView.setSelection(config.debugView.id)
        val hzIdx = hzOptions.indexOf(config.targetRefreshHz).coerceAtLeast(0)
        binding.spinnerRefreshHz.setSelection(hzIdx)

        binding.seekStrength.progress = ((config.strength - 0.25f) * 100f).roundToInt().coerceIn(0, 125)
        binding.seekMaxAlpha.progress = ((config.maxAlphaClamp - 0.50f) * 100f).roundToInt().coerceIn(0, 100)
        binding.seekSearch.progress = (config.searchScale - 1).coerceIn(0, 2)
        binding.seekFlowScale.progress = when {
            config.flowResolutionScale <= 0.55f -> 0
            config.flowResolutionScale <= 0.85f -> 1
            else -> 2
        }
        binding.seekHudGuard.progress = (config.hudGuardStrength * 100f).roundToInt().coerceIn(0, 100)
        binding.seekAccelDamp.progress = (config.accelDamping * 100f).roundToInt().coerceIn(0, 100)
        binding.seekOverlayOpacity.progress = ((config.overlayOpacity - 0.20f) * 100f).roundToInt().coerceIn(0, 80)

        binding.switchSceneCut.isChecked = config.sceneCutGuard
        binding.switchShowHud.isChecked = config.showTelemetryHud
        refreshLabels()
    }

    private fun attachListeners() {
        val simpleChange = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                pullConfigFromUi()
                refreshLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                saveAndNotify()
            }
        }
        binding.seekStrength.setOnSeekBarChangeListener(simpleChange)
        binding.seekMaxAlpha.setOnSeekBarChangeListener(simpleChange)
        binding.seekSearch.setOnSeekBarChangeListener(simpleChange)
        binding.seekFlowScale.setOnSeekBarChangeListener(simpleChange)
        binding.seekHudGuard.setOnSeekBarChangeListener(simpleChange)
        binding.seekAccelDamp.setOnSeekBarChangeListener(simpleChange)
        binding.seekOverlayOpacity.setOnSeekBarChangeListener(simpleChange)

        binding.switchSceneCut.setOnCheckedChangeListener { _, _ ->
            pullConfigFromUi()
            saveAndNotify()
        }
        binding.switchShowHud.setOnCheckedChangeListener { _, _ ->
            pullConfigFromUi()
            saveAndNotify()
        }
    }

    private fun pullConfigFromUi() {
        val flowScale = when (binding.seekFlowScale.progress) {
            0 -> 0.50f
            1 -> 0.75f
            else -> 1.00f
        }
        val hzVal = hzOptions.getOrElse(binding.spinnerRefreshHz.selectedItemPosition) { 0 }
        config = config.copy(
            mode = ExtrapMode.fromId(binding.spinnerMode.selectedItemPosition),
            quality = QualityProfile.fromId(binding.spinnerQuality.selectedItemPosition),
            kinematic = KinematicModel.fromId(binding.spinnerKinematic.selectedItemPosition),
            debugView = DebugView.fromId(binding.spinnerDebugView.selectedItemPosition),
            targetRefreshHz = hzVal,
            strength = 0.25f + binding.seekStrength.progress / 100f,
            maxAlphaClamp = 0.50f + binding.seekMaxAlpha.progress / 100f,
            searchScale = binding.seekSearch.progress + 1,
            flowResolutionScale = flowScale,
            hudGuardStrength = binding.seekHudGuard.progress / 100f,
            accelDamping = binding.seekAccelDamp.progress / 100f,
            overlayOpacity = 0.20f + binding.seekOverlayOpacity.progress / 100f,
            sceneCutGuard = binding.switchSceneCut.isChecked,
            showTelemetryHud = binding.switchShowHud.isChecked
        )
    }

    private fun refreshLabels() {
        binding.tvStrengthLbl.text = getString(R.string.lbl_strength, config.strength)
        binding.tvMaxAlphaLbl.text = getString(R.string.lbl_max_alpha, config.maxAlphaClamp)
        binding.tvSearchLbl.text = getString(R.string.lbl_search_scale, config.searchScale)
        binding.tvFlowScaleLbl.text = getString(
            R.string.lbl_flow_scale,
            (config.flowResolutionScale * 100f).roundToInt()
        )
        binding.tvHudGuardLbl.text = getString(
            R.string.lbl_hud_guard,
            (config.hudGuardStrength * 100f).roundToInt()
        )
        binding.tvAccelDampLbl.text = getString(
            R.string.lbl_accel_damp,
            (config.accelDamping * 100f).roundToInt()
        )
        binding.tvOverlayOpacityLbl.text = getString(
            R.string.lbl_overlay_opacity,
            (config.overlayOpacity * 100f).roundToInt()
        )
    }

    private fun saveAndNotify() {
        pullConfigFromUi()
        store.save(config)
        if (OverlayProjectionService.isRunning) {
            val reload = Intent(this, OverlayProjectionService::class.java).apply {
                action = OverlayProjectionService.ACTION_RELOAD_CONFIG
            }
            startService(reload)
        }
    }
}
