/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.graphics.RuntimeShader
import kotlin.math.max
import kotlin.math.min

/**
 * Single place that turns a [GlassSurfaceStyle] + [GlassPalette] into AGSL uniforms.
 *
 * Shared by [GlassSurfaceDrawable], [GlassEffectFactory] (content refraction `RenderEffect`) and
 * the fallback painter, so geometry and colour rules cannot diverge between the drawable and the
 * RenderEffect paths.
 *
 * Uniform contract (must match [GlassShaders.SURFACE] / [GlassShaders.CONTENT_REFRACTION]):
 * `size`, `radii`, `tintTop`, `tintBottom`, `edge`, `accentA`, `accentB`, `sheen`, `edgeWidth`,
 * `bevel`, `grain`, `refraction`, `opacity`.
 */
internal object GlassShaderBinder {

    /**
     * Binds all uniforms of a surface shader.
     *
     * @param widthPx target bounds width in px (the shader draws in local `0..width` space)
     * @param heightPx target bounds height in px
     * @param density display density (`resources.displayMetrics.density`), used for dp -> px
     * @param opacityBoost high-contrast tint boost from [GlassPolicy.surfaceOpacityBoost]
     * @param alpha extra opacity multiplier (drawable `setAlpha`, usually `1f`)
     */
    fun bindSurface(
        shader: RuntimeShader,
        style: GlassSurfaceStyle,
        palette: GlassPalette,
        widthPx: Float,
        heightPx: Float,
        density: Float,
        opacityBoost: Float = 0f,
        alpha: Float = 1f
    ) {
        bindCommon(shader, style, palette, widthPx, heightPx, density, opacityBoost, alpha)
    }

    /**
     * Binds the uniforms of [GlassShaders.CONTENT_REFRACTION]. The `content` shader uniform is
     * supplied by `RenderEffect.createRuntimeShaderEffect(shader, "content")`, so it is not set
     * here.
     */
    fun bindContent(
        shader: RuntimeShader,
        style: GlassSurfaceStyle,
        palette: GlassPalette,
        widthPx: Float,
        heightPx: Float,
        density: Float,
        opacityBoost: Float = 0f,
        alpha: Float = 1f
    ) {
        bindCommon(shader, style, palette, widthPx, heightPx, density, opacityBoost, alpha)
    }

    private fun bindCommon(
        shader: RuntimeShader,
        style: GlassSurfaceStyle,
        palette: GlassPalette,
        widthPx: Float,
        heightPx: Float,
        density: Float,
        opacityBoost: Float,
        alpha: Float
    ) {
        val w = max(widthPx, 1f)
        val h = max(heightPx, 1f)
        val boost = opacityBoost.coerceIn(0f, 1f)

        val colors = palette.surfaceColors(style.role)
        val tintTop = style.tintTopOverride ?: style.tintOverride ?: colors.tintTop
        val tintBottom = style.tintBottomOverride ?: style.tintOverride ?: colors.tintBottom
        val edge = style.edgeColorOverride ?: colors.edge

        val radii = clampRadii(style.shape, w, h, density)
        shader.setFloatUniform("size", w, h)
        shader.setFloatUniform("radii", radii[0], radii[1], radii[2], radii[3])

        // Tints get the accessibility opacity boost; the accent bloom is calmed for contrast.
        setColor(shader, "tintTop", tintTop, alphaMul = 1f, alphaAdd = boost)
        setColor(shader, "tintBottom", tintBottom, alphaMul = 1f, alphaAdd = boost)
        setColor(shader, "edge", edge, alphaMul = style.edgeStrength, alphaAdd = 0f)
        setColor(shader, "accentA", colors.accentA, alphaMul = 1f - boost * 0.70f, alphaAdd = 0f)
        setColor(shader, "accentB", colors.accentB, alphaMul = 1f - boost * 0.70f, alphaAdd = 0f)
        setColor(shader, "sheen", colors.sheen, alphaMul = style.sheenStrength, alphaAdd = 0f)

        val edgeWidth = max(1.15f * density, 1.25f)
        val bevel = max(min(22f * density, min(w, h) * 0.30f), 1f)
        shader.setFloatUniform("edgeWidth", edgeWidth)
        shader.setFloatUniform("bevel", bevel)
        shader.setFloatUniform("grain", (style.noiseStrength * 0.85f).coerceIn(0f, 2f))
        shader.setFloatUniform("refraction", (style.refractionStrength * 0.85f).coerceIn(0f, 1.5f))
        shader.setFloatUniform("opacity", (style.opacity * alpha).coerceIn(0f, 1f))
    }

    /**
     * Converts dp shape to px radii clamped so opposite corners can never overlap and the SDF
     * stays well-defined (`radius <= min(width, height) / 2`).
     */
    private fun clampRadii(shape: GlassShape, widthPx: Float, heightPx: Float, density: Float): FloatArray {
        val maxRadius = min(widthPx, heightPx) * 0.5f
        return floatArrayOf(
            (shape.topLeftDp * density).coerceIn(0f, maxRadius),
            (shape.topRightDp * density).coerceIn(0f, maxRadius),
            (shape.bottomRightDp * density).coerceIn(0f, maxRadius),
            (shape.bottomLeftDp * density).coerceIn(0f, maxRadius)
        )
    }

    private fun setColor(
        shader: RuntimeShader,
        name: String,
        color: Int,
        alphaMul: Float,
        alphaAdd: Float
    ) {
        val a = (alphaOf(color) * alphaMul + alphaAdd).coerceIn(0f, 1f)
        shader.setFloatUniform(
            name,
            ((color shr 16) and 0xFF) / 255f,
            ((color shr 8) and 0xFF) / 255f,
            (color and 0xFF) / 255f,
            a
        )
    }
}
