/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import java.io.Closeable

/** Overall render tier. Every tier still renders through AGSL — only motion / blur / FPS change. */
enum class GlassQuality {
    /** Animating aurora at 30 fps, full glass surface, real blur allowed. */
    FULL,

    /** Battery saver: aurora at 15 fps, blur disabled; static surface shader unchanged. */
    BALANCED,

    /** No animation and no blur. The same shaders are rendered once at a frozen time value. */
    STATIC
}

/** Why the policy is below [GlassQuality.FULL]. Useful for logging and tests. */
enum class GlassDegradeReason {
    /** Animator duration scale is 0 or animations are disabled (remove animations / reduce motion). */
    REDUCE_MOTION,
    POWER_SAVE,
    LOW_RAM,
    THERMAL_PRESSURE,
    HIGH_CONTRAST
}

/**
 * Immutable snapshot of the device state that decides how expensive the glass layer may be.
 *
 * There is deliberately no OS-version check in this file: minSdk is 35, so every API used here
 * (`ValueAnimator.areAnimatorsEnabled`, `PowerManager.currentThermalStatus`, …) is always
 * available. Degrading switches to a **static AGSL shader**, never to a legacy gradient.
 *
 * Rules:
 * - animator scale 0 / animations disabled (accessibility "remove animations"): STATIC, 0 fps
 * - `ActivityManager.isLowRamDevice`: STATIC, no blur
 * - `PowerManager.currentThermalStatus >= THERMAL_STATUS_LIGHT`: STATIC, no blur
 * - `PowerManager.isPowerSaveMode`: BALANCED, 15 fps, no blur
 * - otherwise FULL: 30 fps, blur enabled
 * - high text contrast: all surfaces get +0.16 tint alpha and the aurora is calmed (same shader)
 */
data class GlassPolicy(
    val quality: GlassQuality,
    /** Target frame rate of the aurora background; `0` means render once and stop. */
    val targetFps: Int,
    /** Whether `RenderEffect` blur (`GlassBackdropBlur` / [GlassEffectFactory]) may be used. */
    val blurEnabled: Boolean,
    /** Multiplier applied to requested blur radii; `0` when blur is off. */
    val blurRadiusScale: Float,
    /** Extra alpha added to glass surface tints for high-contrast accessibility. */
    val surfaceOpacityBoost: Float,
    val highContrast: Boolean,
    val animatorsEnabled: Boolean,
    val durationScale: Float,
    val powerSaveMode: Boolean,
    val lowRamDevice: Boolean,
    val thermalStatus: Int,
    val reasons: Set<GlassDegradeReason>
) {
    /** True when the aurora must be drawn at a frozen time value with no animation frames. */
    val isStatic: Boolean get() = quality == GlassQuality.STATIC

    companion object {
        /** Aurora frame rate in [GlassQuality.FULL]. Slow motion never needs 60 fps. */
        const val FULL_TARGET_FPS = 30

        /** Aurora frame rate in [GlassQuality.BALANCED] (battery saver). */
        const val BALANCED_TARGET_FPS = 15

        /** Alpha added to every surface tint when high text contrast is enabled. */
        const val HIGH_CONTRAST_BOOST = 0.16f

        /**
         * Hidden but stable framework setting backing "High contrast text"; there is no public
         * constant in the SDK. Reading it is best-effort — failures fall back to `false`.
         */
        private const val HIGH_TEXT_CONTRAST_KEY = "high_text_contrast_enabled"

        /** Evaluates the current device state. Cheap enough to call on attach and on events. */
        @JvmStatic
        fun evaluate(context: Context): GlassPolicy {
            val app = context.applicationContext
            val powerManager = app.getSystemService(PowerManager::class.java)
            val activityManager = app.getSystemService(ActivityManager::class.java)

            val animatorsEnabled = ValueAnimator.areAnimatorsEnabled()
            val durationScale = ValueAnimator.getDurationScale()
            val reduceMotion = !animatorsEnabled || durationScale <= 0f
            val powerSave = powerManager?.isPowerSaveMode ?: false
            val lowRam = activityManager?.isLowRamDevice ?: false
            val thermal = powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            val thermalPressure = thermal >= PowerManager.THERMAL_STATUS_LIGHT
            val highContrast = runCatching {
                Settings.Secure.getInt(app.contentResolver, HIGH_TEXT_CONTRAST_KEY, 0) != 0
            }.getOrDefault(false)

            val reasons = LinkedHashSet<GlassDegradeReason>(4)
            if (reduceMotion) reasons.add(GlassDegradeReason.REDUCE_MOTION)
            if (powerSave) reasons.add(GlassDegradeReason.POWER_SAVE)
            if (lowRam) reasons.add(GlassDegradeReason.LOW_RAM)
            if (thermalPressure) reasons.add(GlassDegradeReason.THERMAL_PRESSURE)
            if (highContrast) reasons.add(GlassDegradeReason.HIGH_CONTRAST)

            val quality = when {
                reduceMotion || lowRam || thermalPressure -> GlassQuality.STATIC
                powerSave -> GlassQuality.BALANCED
                else -> GlassQuality.FULL
            }
            val fps = when (quality) {
                GlassQuality.FULL -> FULL_TARGET_FPS
                GlassQuality.BALANCED -> BALANCED_TARGET_FPS
                GlassQuality.STATIC -> 0
            }
            val blur = quality == GlassQuality.FULL

            return GlassPolicy(
                quality = quality,
                targetFps = fps,
                blurEnabled = blur,
                blurRadiusScale = if (blur) 1f else 0f,
                surfaceOpacityBoost = if (highContrast) HIGH_CONTRAST_BOOST else 0f,
                highContrast = highContrast,
                animatorsEnabled = animatorsEnabled,
                durationScale = durationScale,
                powerSaveMode = powerSave,
                lowRamDevice = lowRam,
                thermalStatus = thermal,
                reasons = reasons
            )
        }
    }
}

/**
 * Keeps a [GlassPolicy] fresh while a view is attached.
 *
 * Listens to:
 * - `ValueAnimator` duration-scale changes (accessibility remove-animations / developer scale),
 * - thermal status changes,
 * - `ACTION_POWER_SAVE_MODE_CHANGED`,
 * - the high-contrast-text secure setting.
 *
 * Create and close it on the main thread (attach/detach). [onPolicyChanged] is delivered on the
 * main thread. Closing is idempotent; a stopped monitor can be started again.
 */
class GlassPolicyMonitor(
    context: Context,
    private val onPolicyChanged: (GlassPolicy) -> Unit
) : Closeable {
    private val appContext: Context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val powerManager: PowerManager? = appContext.getSystemService(PowerManager::class.java)
    private var started = false
    private var durationScaleRegistered = false
    private var powerReceiverRegistered = false
    private var contrastObserverRegistered = false

    /** Latest evaluated snapshot. */
    var policy: GlassPolicy = GlassPolicy.evaluate(appContext)
        private set

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { refreshNow() }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { _ -> refreshNow() }
    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshNow()
        }
    }
    private val contrastObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            refreshNow()
        }
    }

    /** Registers listeners and returns the current policy. No-op if already started. */
    fun start(): GlassPolicy {
        if (started) return policy
        started = true
        durationScaleRegistered = runCatching {
            ValueAnimator.registerDurationScaleChangeListener(scaleListener)
        }.getOrDefault(false)
        val pm = powerManager
        if (pm != null) {
            runCatching {
                pm.addThermalStatusListener(appContext.mainExecutor, thermalListener)
            }
        }
        runCatching {
            appContext.registerReceiver(
                powerSaveReceiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                Context.RECEIVER_EXPORTED
            )
            powerReceiverRegistered = true
        }
        runCatching {
            appContext.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(HIGH_TEXT_CONTRAST_KEY),
                false,
                contrastObserver
            )
            contrastObserverRegistered = true
        }
        return refreshNow()
    }

    /** Unregisters all listeners. No-op if not started. */
    fun stop() {
        if (!started) return
        started = false
        if (durationScaleRegistered) {
            runCatching { ValueAnimator.unregisterDurationScaleChangeListener(scaleListener) }
            durationScaleRegistered = false
        }
        val pm = powerManager
        if (pm != null) {
            runCatching { pm.removeThermalStatusListener(thermalListener) }
        }
        if (powerReceiverRegistered) {
            runCatching { appContext.unregisterReceiver(powerSaveReceiver) }
            powerReceiverRegistered = false
        }
        if (contrastObserverRegistered) {
            runCatching { appContext.contentResolver.unregisterContentObserver(contrastObserver) }
            contrastObserverRegistered = false
        }
    }

    /**
     * Re-evaluates immediately and schedules [onPolicyChanged] on the main thread when the
     * snapshot changed. Returns the newest snapshot.
     */
    fun refreshNow(): GlassPolicy {
        val next = GlassPolicy.evaluate(appContext)
        if (next != policy) {
            policy = next
            if (started) {
                handler.post { if (started) onPolicyChanged(next) }
            }
        }
        return policy
    }

    override fun close() = stop()

    private companion object {
        const val HIGH_TEXT_CONTRAST_KEY = "high_text_contrast_enabled"
    }
}
