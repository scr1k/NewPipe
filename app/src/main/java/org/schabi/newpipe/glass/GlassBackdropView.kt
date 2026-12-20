/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View

/**
 * Full-bleed AGSL aurora / fluid background. Drop-in replacement for the legacy
 * `LiquidGlassBackdropView` (Canvas `RadialGradient` blobs):
 *
 * ```xml
 * <org.schabi.newpipe.glass.GlassBackdropView
 *     android:layout_width="match_parent"
 *     android:layout_height="match_parent" />
 * ```
 *
 * The view is non-interactive and draws nothing but a [android.graphics.RenderNode] display list
 * whose single rect is shaded by [GlassShaders.AURORA]. No gradient XML, no `RadialGradient`, no
 * `onDraw` blob math.
 *
 * Lifecycle and policy:
 * - On attach a [GlassPolicyMonitor] observes animator scale, thermal status, battery saver and
 *   high-contrast text, and the palette is re-read for the current day/night mode.
 * - FULL: a Choreographer loop advances `time` and calls `invalidate()`, skipping vsyncs to hit
 *   30 fps. BALANCED: the same loop at 15 fps. STATIC: the loop is removed, `time` is frozen and
 *   one frame is rendered with the very same AGSL shader (never a legacy gradient).
 * - The loop also pauses while the view (or its window) is not visible and is removed on detach,
 *   as is every policy listener.
 *
 * Main-thread only, like every View. There is no OS-version branching: minSdk is 35.
 */
class GlassBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var palette: GlassPalette = GlassPalettes.from(context)
    private val renderer = GlassAuroraRenderer(palette)
    private var policy: GlassPolicy = GlassPolicy.evaluate(context)
    private var monitor: GlassPolicyMonitor? = null

    private var framePosted = false
    private var lastFrameNanos = 0L
    private var timeSeconds = 0f

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (!shouldAnimate()) {
                lastFrameNanos = 0L
                return
            }
            val fps = policy.targetFps.coerceAtLeast(1)
            val intervalNanos = 1_000_000_000L / fps
            if (lastFrameNanos == 0L) {
                // First frame of a loop: advance exactly one interval instead of one huge step.
                lastFrameNanos = frameTimeNanos - intervalNanos
            }
            val elapsed = frameTimeNanos - lastFrameNanos
            if (elapsed >= intervalNanos) {
                // Clamp long pauses (screen off, GC) so the flow never jumps.
                val dtSeconds = elapsed.coerceAtMost(100_000_000L) / 1_000_000_000f
                lastFrameNanos = frameTimeNanos
                timeSeconds += dtSeconds
                renderer.setTime(timeSeconds)
                invalidate()
            }
            scheduleFrame()
        }
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshPalette()
        val newMonitor = GlassPolicyMonitor(context) { newPolicy ->
            policy = newPolicy
            applyPolicy()
        }
        monitor = newMonitor
        policy = newMonitor.start()
        renderer.setPalette(palette, policy.highContrast)
        renderer.setTime(timeSeconds)
        applyPolicy()
    }

    override fun onDetachedFromWindow() {
        cancelFrame()
        monitor?.stop()
        monitor = null
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow) applyPolicy()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) applyPolicy()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderer.resize(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderer.draw(canvas)
    }

    /**
     * Replaces the palette (e.g. a custom brand palette). The default palette already follows the
     * current day/night configuration via [GlassPalettes.from].
     */
    fun setPalette(palette: GlassPalette) {
        this.palette = palette
        renderer.setPalette(palette, policy.highContrast)
        invalidate()
    }

    /** Re-reads the day/night palette from resources (call if the host handles uiMode changes). */
    fun refreshPalette() {
        palette = GlassPalettes.from(context)
        renderer.setPalette(palette, policy.highContrast)
        invalidate()
    }

    /** Re-evaluates the policy immediately instead of waiting for the next device event. */
    fun refreshPolicy() {
        val next = monitor?.refreshNow() ?: GlassPolicy.evaluate(context)
        if (next != policy) {
            policy = next
            applyPolicy()
        }
    }

    private fun shouldAnimate(): Boolean = policy.targetFps > 0 && isAttachedToWindow && isShown && windowVisibility == VISIBLE

    private fun applyPolicy() {
        renderer.setCalm(policy.highContrast)
        // Static mode freezes time; motion stays at authored speed so resuming does not jump.
        renderer.setMotion(1f)
        if (shouldAnimate()) {
            scheduleFrame()
        } else {
            cancelFrame()
            renderer.setTime(timeSeconds)
            invalidate()
        }
    }

    private fun scheduleFrame() {
        if (framePosted || !shouldAnimate()) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun cancelFrame() {
        if (!framePosted) return
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        framePosted = false
        lastFrameNanos = 0L
    }
}
