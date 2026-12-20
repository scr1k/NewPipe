/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.Choreographer
import org.schabi.newpipe.App
import org.xmlpull.v1.XmlPullParser

/**
 * Full-window AGSL aurora, the drop-in replacement for
 * `android:windowBackground="@drawable/bg_glass_window"`.
 *
 * ```xml
 * <!-- bg_glass_window.xml (delete drawable-night/bg_glass_window.xml as well) -->
 * <drawable xmlns:android="http://schemas.android.com/apk/res/android"
 *     class="org.schabi.newpipe.glass.GlassWindowBackgroundDrawable" />
 * ```
 *
 * ### Static by default
 * A window is usually covered by an animated [GlassBackdropView] in its layout, so this drawable
 * is **static by default**: it records the aurora [android.graphics.RenderNode] once (RuntimeShader
 * + `Canvas.drawRenderNode`) and re-records only when the bounds, day/night configuration or
 * palette change. It registers no Choreographer callback, no `GlassPolicyMonitor`, no broadcast
 * receiver and no content observer — zero per-frame cost and no handler that could compete with
 * [GlassBackdropView].
 *
 * Opt in to motion with the plain `animate="true"` attribute or [setAnimated] when a window has
 * no backdrop view and should animate. In animated mode the same FULL 30 fps / BALANCED 15 fps /
 * STATIC policy as [GlassBackdropView] applies, and listeners are attached only while the drawable
 * is visible with a [Callback].
 *
 * A software canvas (preview only) gets the flat palette base colour, never an XML gradient.
 * For a window that handles `uiMode` itself, the palette is refreshed lazily on the next draw
 * when [android.content.res.Configuration.uiMode] changed; [refreshPalette] / [refreshPolicy]
 * are also available.
 */
class GlassWindowBackgroundDrawable : Drawable {

    private lateinit var hostContext: Context
    private lateinit var palette: GlassPalette
    private lateinit var renderer: GlassAuroraRenderer
    private lateinit var policy: GlassPolicy
    private var monitor: GlassPolicyMonitor? = null

    /** Default `false`: see the class docs. `true` opts into the Choreographer policy loop. */
    private var animated: Boolean = false

    private var visible = false
    private var framePosted = false
    private var lastFrameNanos = 0L
    private var timeSeconds = 0f
    private var drawableAlpha = 255
    private var colorFilter: ColorFilter? = null
    private var lastUiMode: Int = 0

    /**
     * Required by the framework `DrawableInflater` used for `<drawable class="...">` resources.
     * Attributes and resources are delivered through [inflate] afterwards.
     */
    constructor() : super()

    @JvmOverloads
    constructor(context: Context, attrs: AttributeSet? = null) : super() {
        initialize(context, attrs)
    }

    override fun inflate(
        r: Resources,
        parser: XmlPullParser,
        attrs: AttributeSet,
        theme: Resources.Theme?
    ) {
        // Use the inflating Resources' configuration so the window background follows the
        // activity's day/night mode even when the Application context has a stale uiMode.
        initialize(App.instance.createConfigurationContext(r.configuration), attrs)
    }

    private fun initialize(context: Context, attrs: AttributeSet?) {
        hostContext = context
        palette = GlassPalettes.from(context)
        renderer = GlassAuroraRenderer(palette)
        policy = GlassPolicy.evaluate(context)
        animated = GlassXml.flag(attrs, "animate", default = false)
        lastUiMode = context.resources.configuration.uiMode
        // The default (static) path registers no policy monitor; apply the high-contrast calm
        // for the initial snapshot and refresh it lazily on uiMode changes / refreshPolicy().
        renderer.setCalm(policy.highContrast)
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            framePosted = false
            if (callback == null || !visible || !animated) {
                // Host view dropped the drawable callback or the drawable was hidden: stop the
                // loop and release the policy monitor.
                releaseAnimation()
                return
            }
            if (policy.targetFps <= 0) {
                lastFrameNanos = 0L
                return
            }
            val fps = policy.targetFps.coerceAtLeast(1)
            val intervalNanos = 1_000_000_000L / fps
            if (lastFrameNanos == 0L) {
                lastFrameNanos = frameTimeNanos - intervalNanos
            }
            val elapsed = frameTimeNanos - lastFrameNanos
            if (elapsed >= intervalNanos) {
                val dtSeconds = elapsed.coerceAtMost(100_000_000L) / 1_000_000_000f
                lastFrameNanos = frameTimeNanos
                timeSeconds += dtSeconds
                renderer.setTime(timeSeconds)
                invalidateSelf()
            }
            scheduleFrame()
        }
    }

    override fun draw(canvas: Canvas) {
        // Day/night can change in place if the host handles uiMode; reconcile lazily.
        val uiMode = hostContext.resources.configuration.uiMode
        if (uiMode != lastUiMode) {
            lastUiMode = uiMode
            palette = GlassPalettes.from(hostContext)
            policy = GlassPolicy.evaluate(hostContext)
            renderer.setPalette(palette, policy.highContrast)
            renderer.setCalm(policy.highContrast)
        }
        // Drawable.setCallback is final; if setVisible(true) arrived before the callback, recover
        // here (only when animation was explicitly requested).
        if (animated && visible && callback != null && monitor == null) attachAnimation()

        val b = bounds
        renderer.resize(b.width(), b.height())
        renderer.draw(canvas)
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        renderer.resize(bounds.width(), bounds.height())
        invalidateSelf()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        this.visible = visible
        if (visible) {
            if (animated) attachAnimation() else invalidateSelf()
        } else {
            releaseAnimation()
        }
        return changed
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (clamped != drawableAlpha) {
            drawableAlpha = clamped
            renderer.setAlpha(clamped / 255f)
            invalidateSelf()
        }
    }

    override fun getAlpha(): Int = drawableAlpha

    /** `RenderNode` has no colour-filter slot; the value is stored for contract completeness only. */
    override fun setColorFilter(colorFilter: ColorFilter?) {
        this.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun getColorFilter(): ColorFilter? = colorFilter

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    /**
     * Enables/disables the aurora animation for this window background. Default is `false`
     * (static); the XML equivalent is the plain `animate="true"` attribute.
     */
    fun setAnimated(enabled: Boolean) {
        if (animated == enabled) return
        animated = enabled
        if (animated && visible) {
            attachAnimation()
        } else {
            releaseAnimation()
            renderer.setMotion(1f)
            renderer.setTime(timeSeconds)
            invalidateSelf()
        }
    }

    /** True when this window background was opted into the animation loop. */
    val isAnimated: Boolean get() = animated

    /** Replaces the palette (defaults to the current day/night palette). */
    fun setPalette(palette: GlassPalette) {
        this.palette = palette
        renderer.setPalette(palette, policy.highContrast)
        invalidateSelf()
    }

    /** Re-reads the day/night palette from resources. */
    fun refreshPalette() {
        setPalette(GlassPalettes.from(hostContext))
    }

    /** Re-evaluates the policy (and the day/night palette) immediately. */
    fun refreshPolicy() {
        palette = GlassPalettes.from(hostContext)
        lastUiMode = hostContext.resources.configuration.uiMode
        val next = monitor?.refreshNow() ?: GlassPolicy.evaluate(hostContext)
        policy = next
        renderer.setPalette(palette, next.highContrast)
        renderer.setCalm(next.highContrast)
        if (animated && visible && callback != null) attachAnimation() else invalidateSelf()
    }

    private fun attachAnimation() {
        if (monitor != null || callback == null || !visible || !animated) {
            if (animated && visible && callback != null) applyAnimationPolicy()
            return
        }
        palette = GlassPalettes.from(hostContext)
        policy = GlassPolicy.evaluate(hostContext)
        renderer.setPalette(palette, policy.highContrast)
        val newMonitor = GlassPolicyMonitor(hostContext) { newPolicy ->
            policy = newPolicy
            applyAnimationPolicy()
        }
        monitor = newMonitor
        policy = newMonitor.start()
        applyAnimationPolicy()
    }

    private fun releaseAnimation() {
        cancelFrame()
        monitor?.stop()
        monitor = null
        renderer.setTime(timeSeconds)
        invalidateSelf()
    }

    private fun applyAnimationPolicy() {
        renderer.setCalm(policy.highContrast)
        renderer.setMotion(1f)
        if (animated && visible && callback != null && policy.targetFps > 0) {
            scheduleFrame()
        } else {
            cancelFrame()
            renderer.setTime(timeSeconds)
            invalidateSelf()
        }
    }

    private fun scheduleFrame() {
        if (framePosted || !animated || !visible || callback == null || policy.targetFps <= 0) return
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
