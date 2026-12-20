package com.extrapfg.app.engine

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.view.Display

/**
 * Shared display refresh-rate selector and Android 12+ touch-passthrough opacity resolver.
 */
object DisplayModeHelper {

    fun getCurrentDisplay(context: Context): Display? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        return dm.getDisplay(Display.DEFAULT_DISPLAY)
    }

    fun getSupportedRefreshRates(context: Context): List<Float> {
        val display = getCurrentDisplay(context) ?: return listOf(60f)
        val active = display.mode
        val matching = display.supportedModes
            .filter { it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight }
            .map { it.refreshRate }
            .distinct()
            .sorted()
        return if (matching.isNotEmpty()) matching else listOf(display.refreshRate)
    }

    fun getMaxRefreshRate(context: Context): Float {
        return getSupportedRefreshRates(context).maxOrNull() ?: 60f
    }

    /**
     * Requests the highest (or user-selected) matching display refresh mode for an Activity window.
     */
    fun applyPreferredRefreshRate(activity: Activity, targetHz: Int): Float {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        } ?: return 60f

        val activeMode = display.mode
        val matchingModes = display.supportedModes.filter {
            it.physicalWidth == activeMode.physicalWidth &&
                it.physicalHeight == activeMode.physicalHeight
        }
        if (matchingModes.isEmpty()) return display.refreshRate

        val desiredHz = ExtrapolationScheduler.selectBestRefreshRate(
            matchingModes.map { it.refreshRate },
            targetHz
        )
        val chosenMode = matchingModes.minByOrNull { kotlin.math.abs(it.refreshRate - desiredHz) }
        if (chosenMode != null) {
            val lp = activity.window.attributes
            lp.preferredDisplayModeId = chosenMode.modeId
            lp.preferredRefreshRate = chosenMode.refreshRate
            activity.window.attributes = lp
            return chosenMode.refreshRate
        }
        return display.refreshRate
    }

    /**
     * Returns the OS-enforced maximum obscuring opacity allowed for FLAG_NOT_TOUCHABLE
     * overlay windows on Android 12+ (API 31+), or null on older Android versions.
     */
    fun getMaxObscuringOpacity(context: Context): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
            im?.maximumObscuringOpacityForTouch ?: 0.8f
        } catch (_: Throwable) {
            0.8f
        }
    }
}
