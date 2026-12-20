/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.View
import android.view.Window
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Factory for the GPU-only effects that complement the drawable shaders.
 *
 * ### What RenderEffect can and cannot do
 * A `RenderEffect` is attached to a node ([View.setRenderEffect] / [RenderNode.setRenderEffect])
 * and transforms **that node's own rendered content**; it cannot sample whatever happens to be
 * behind the node. Real backdrop blur is therefore achieved by blurring the content node that
 * sits behind an overlay while the overlay is visible (drawer, sheet, dialog), and drawing the
 * glass overlay with [GlassSurfaceDrawable] on top. See [GlassBackdropBlur].
 *
 * ### `createRuntimeShaderEffect(shader, "content")`
 * The second argument must be the name of a `uniform shader` declared in the AGSL source. Here it
 * is `"content"`, matching `uniform shader content;` in [GlassShaders.CONTENT_REFRACTION]. The
 * platform binds the node's rendered content to that uniform and we sample it with
 * `content.eval(coord)`. Inside the rounded shape the shader refracts the sampled content near
 * the rim, applies the glass tint and draws the Fresnel rim / sheen / grain; outside the shape it
 * returns the input untouched.
 *
 * ### Snapshot semantics — important
 * `RenderEffect` and a recorded display list capture a snapshot of the native `RuntimeShader`
 * when they are created/recorded. Updating uniforms afterwards does **not** update an existing
 * effect. Recreate the effect (and call `setRenderEffect` again) when bounds, style or palette
 * change, or animate by recreating it per frame on a small node. That is why
 * [GlassBackdropBlur.applyFrosted] is documented as "call after layout / on size change".
 */
object GlassEffectFactory {

    /** Name of the `uniform shader` in [GlassShaders.CONTENT_REFRACTION]. */
    const val CONTENT_UNIFORM: String = "content"

    /** Plain blur (clamped at the edges). Radius is in px. */
    @JvmStatic
    @JvmOverloads
    fun blur(radiusPx: Float, tileMode: Shader.TileMode = Shader.TileMode.CLAMP): RenderEffect {
        val r = radiusPx.coerceAtLeast(0f)
        return RenderEffect.createBlurEffect(r, r, tileMode)
    }

    /**
     * A runtime-shader effect that turns the node's own content into refracted glass (no blur).
     * `widthPx` / `heightPx` must be the node's size, because the shader's rounded-rect SDF is
     * expressed in the node's local coordinate space. The effect snapshots the uniforms: create
     * a new one after resizing or restyling.
     */
    @JvmStatic
    @JvmOverloads
    fun contentGlassEffect(
        style: GlassSurfaceStyle,
        palette: GlassPalette,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        opacityBoost: Float = 0f,
        alpha: Float = 1f
    ): RenderEffect {
        val shader = RuntimeShader(GlassShaders.CONTENT_REFRACTION)
        GlassShaderBinder.bindContent(
            shader = shader,
            style = style,
            palette = palette,
            widthPx = widthPx.toFloat(),
            heightPx = heightPx.toFloat(),
            density = density,
            opacityBoost = opacityBoost,
            alpha = alpha
        )
        return RenderEffect.createRuntimeShaderEffect(shader, CONTENT_UNIFORM)
    }

    /**
     * Full "frosted glass over content" effect:
     * `RenderEffect.createChainEffect(outer = runtimeGlass, inner = blur)` which evaluates
     * `glass(blur(content))` (outer consumes the output of inner).
     *
     * When the policy disables blur (battery saver, thermal, low RAM, reduced motion) this
     * returns the static content shader only — the glass is still AGSL, never a gradient.
     */
    @JvmStatic
    @JvmOverloads
    fun frostedContentEffect(
        style: GlassSurfaceStyle,
        palette: GlassPalette,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        blurRadiusPx: Float,
        policy: GlassPolicy,
        alpha: Float = 1f
    ): RenderEffect {
        val glass = contentGlassEffect(
            style = style,
            palette = palette,
            widthPx = widthPx,
            heightPx = heightPx,
            density = density,
            opacityBoost = policy.surfaceOpacityBoost,
            alpha = alpha
        )
        if (!policy.blurEnabled) return glass
        val radius = (blurRadiusPx * policy.blurRadiusScale).coerceAtLeast(0f)
        if (radius < 0.5f) return glass
        return RenderEffect.createChainEffect(glass, blur(radius))
    }
}

/**
 * Real backdrop blur helpers for overlays (drawer, bottom sheet, dialog, popup).
 *
 * `RenderEffect` blurs the node it is set on. For an in-window overlay, apply the blur to the
 * **content behind the overlay** while the overlay is visible and always clear it when the
 * overlay closes or the host is destroyed:
 *
 * ```kotlin
 * // Drawer opened: blur the main content root, then show the drawer glass on top.
 * GlassBackdropBlur.apply(contentRoot, radiusPx = 24f * density)   // pixels
 * // or: GlassBackdropBlur.applyDp(contentRoot, radiusDp = 24f)
 * // Drawer closed / detached:
 * GlassBackdropBlur.clear(contentRoot)
 * ```
 *
 * Keep one owner for the effect (the overlay controller). Do not leave the blur on while the
 * overlay is hidden, and do not stack blur effects from several owners on the same view.
 *
 * All methods are main-thread only and respect [GlassPolicy]: when blur is disabled (battery
 * saver, thermal >= LIGHT, low RAM, reduced motion) they clear / skip the effect and only the
 * shader glass remains. Text inside the blurred node is blurred too — that is the point for
 * drawer / dialog backdrops, but it is why toolbars and list cards should use
 * [GlassSurfaceDrawable] without a backdrop blur.
 *
 * **Units:** methods named `apply` / `applyFrosted` / `applyToWindow` take **pixels**;
 * `applyDp` / `applyWindowDp` are dp convenience wrappers. Defaults are 24dp-equivalent.
 */
object GlassBackdropBlur {

    /** Default blur radius used by the convenience defaults, in dp. */
    const val DEFAULT_RADIUS_DP: Float = 24f

    private fun defaultRadiusPx(view: View): Float = DEFAULT_RADIUS_DP * view.resources.displayMetrics.density

    /**
     * Blurs [target]'s own content with `RenderEffect.createBlurEffect`. Use on the content root
     * behind a drawer / sheet / dialog scrim.
     *
     * @param radiusPx blur radius in **pixels** (use [applyDp] for dp)
     * @param policy defaults to [GlassPolicy.evaluate]; when blur is disabled the effect is
     *   cleared and `false` is returned, so callers never need their own policy branch
     * @return `true` when a non-zero blur effect was installed
     */
    @JvmStatic
    @JvmOverloads
    fun apply(
        target: View,
        radiusPx: Float = defaultRadiusPx(target),
        policy: GlassPolicy = GlassPolicy.evaluate(target.context)
    ): Boolean {
        if (!policy.blurEnabled || radiusPx <= 0f || !target.isHardwareAccelerated) {
            target.setRenderEffect(null)
            return false
        }
        val radius = radiusPx * policy.blurRadiusScale
        if (radius < 0.5f) {
            target.setRenderEffect(null)
            return false
        }
        target.setRenderEffect(GlassEffectFactory.blur(radius))
        return true
    }

    /** dp convenience wrapper around [apply]. */
    @JvmStatic
    @JvmOverloads
    fun applyDp(
        target: View,
        radiusDp: Float = DEFAULT_RADIUS_DP,
        policy: GlassPolicy = GlassPolicy.evaluate(target.context)
    ): Boolean = apply(target, radiusDp * target.resources.displayMetrics.density, policy)

    /** Removes the blur effect installed by [apply] / [applyFrosted]. Safe to call repeatedly. */
    @JvmStatic
    fun clear(target: View) {
        target.setRenderEffect(null)
    }

    /**
     * Installs the full frosted-content chain on [target] itself: its own rendered content is
     * blurred + refracted + tinted by AGSL. Call after layout (and again from `onSizeChanged`),
     * because the effect snapshots bounds and uniforms.
     *
     * Typical use: a decorative hero image / player frame that should read as glass; not for
     * text-bearing containers (the shader tints and refracts the text as well).
     *
     * @param radiusPx blur radius in **pixels**
     * @return `true` when an effect was installed; `false` if the view has no size yet
     */
    @JvmStatic
    @JvmOverloads
    fun applyFrosted(
        target: View,
        style: GlassSurfaceStyle,
        palette: GlassPalette = GlassPalettes.from(target.context),
        radiusPx: Float = defaultRadiusPx(target),
        policy: GlassPolicy = GlassPolicy.evaluate(target.context)
    ): Boolean {
        val w = target.width
        val h = target.height
        if (w <= 0 || h <= 0 || !target.isHardwareAccelerated) return false
        val effect = GlassEffectFactory.frostedContentEffect(
            style = style,
            palette = palette,
            widthPx = w,
            heightPx = h,
            density = target.resources.displayMetrics.density,
            blurRadiusPx = radiusPx,
            policy = policy
        )
        target.setRenderEffect(effect)
        return true
    }

    /**
     * Blurs everything behind a dialog / floating window using
     * `Window.setBackgroundBlurRadius` (cross-window blur). It only works when the window
     * background is translucent (our [GlassSurfaceDrawable] / [GlassWindowBackgroundDrawable]
     * are) and the device supports cross-window blur
     * (`WindowManager.isCrossWindowBlurEnabled`). Draw the dialog content with
     * [GlassSurfaceDrawable] on top for tint, rim and grain.
     *
     * ```kotlin
     * dialog.window?.let { win ->
     *     win.setBackgroundDrawable(
     *         GlassSurfaceDrawable(win.context, style = GlassSurfaceStyle.of(GlassRole.DIALOG))
     *     )
     *     GlassBackdropBlur.applyToWindow(win, radiusPx = 24f * win.context.resources.displayMetrics.density)
     * }
     * ```
     *
     * @param radiusPx blur radius in **pixels**
     * @return `true` when a non-zero blur radius was applied
     */
    @JvmStatic
    @JvmOverloads
    fun applyToWindow(
        window: Window,
        radiusPx: Float = DEFAULT_RADIUS_DP * window.context.resources.displayMetrics.density,
        policy: GlassPolicy = GlassPolicy.evaluate(window.context)
    ): Boolean {
        val windowManager = window.context.getSystemService(WindowManager::class.java)
        if (windowManager == null || !policy.blurEnabled || radiusPx <= 0f ||
            !windowManager.isCrossWindowBlurEnabled
        ) {
            window.setBackgroundBlurRadius(0)
            return false
        }
        val radius = (radiusPx * policy.blurRadiusScale).roundToInt().coerceAtLeast(0)
        window.setBackgroundBlurRadius(radius)
        return radius > 0
    }

    /** dp convenience wrapper around [applyToWindow]. */
    @JvmStatic
    @JvmOverloads
    fun applyWindowDp(
        window: Window,
        radiusDp: Float = DEFAULT_RADIUS_DP,
        policy: GlassPolicy = GlassPolicy.evaluate(window.context)
    ): Boolean = applyToWindow(
        window,
        radiusDp * window.context.resources.displayMetrics.density,
        policy
    )

    /** Removes the cross-window blur set by [applyToWindow]. */
    @JvmStatic
    fun clearWindow(window: Window) {
        window.setBackgroundBlurRadius(0)
    }

    /**
     * Escape hatch for custom hosts that own a [RenderNode] instead of a [View]: the same
     * effects (and the same snapshot rule) apply via [RenderNode.setRenderEffect].
     */
    @JvmStatic
    fun applyToRenderNode(node: RenderNode, effect: RenderEffect?) {
        node.setRenderEffect(effect)
    }
}
