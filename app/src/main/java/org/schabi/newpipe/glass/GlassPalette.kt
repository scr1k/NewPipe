/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.content.Context
import android.content.res.Configuration
import org.schabi.newpipe.R

/**
 * All colour inputs of the glass layer, resolved once per theme.
 *
 * Surface, text, accent, ripple, caption and hero-adjacent tokens come from the existing
 * `R.color.glass_*` resources, so day/night and the black theme keep working through the normal
 * `values-night` resource override and no new colour resource is required. The aurora hues and
 * hero/ink gradients are curated constants mirroring the legacy `bg_glass_window` and
 * `bg_glass_hero` artwork (the canvas radial-gradient implementation is gone, but the palette it
 * used is preserved here).
 *
 * Colours are straight (non-premultiplied) sRGB ARGB; [GlassShaderBinder] converts them to
 * `float4` uniforms and the shaders premultiply at the end.
 */
data class GlassPalette(
    val isDark: Boolean,
    // aurora background
    val auroraTop: Int,
    val auroraMid: Int,
    val auroraBottom: Int,
    val auroraCyan: Int,
    val auroraPink: Int,
    val auroraViolet: Int,
    val auroraTeal: Int,
    val auroraBlobAlpha: Float,
    val auroraVeil: Int,
    val auroraVeilAlpha: Float,
    // surfaces
    val surfaceStart: Int,
    val surfaceEnd: Int,
    val surfaceBorder: Int,
    val surfaceStrong: Int,
    val accent: Int,
    val accentSoft: Int,
    val ink: Int,
    val deepInk: Int,
    // vivid roles
    val heroStart: Int,
    val heroMid: Int,
    val heroEnd: Int,
    // always-dark readable caption glass
    val captionStart: Int,
    val captionEnd: Int,
    val captionBorder: Int,
    // field-like glass
    val inputSolid: Int,
    val inputBorder: Int,
    val ripple: Int
)

/** Theme-aware palette provider. */
object GlassPalettes {

    /** Resolves the palette for the current [Configuration] (day/night or black theme). */
    @JvmStatic
    fun from(context: Context): GlassPalette {
        val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (night) dark(context) else light(context)
    }

    /** Light palette: pastel aurora over a white-ish base, matching the old day window art. */
    @JvmStatic
    fun light(context: Context): GlassPalette = GlassPalette(
        isDark = false,
        auroraTop = 0xFFF0F5FF.toInt(),
        auroraMid = 0xFFE3ECFF.toInt(),
        auroraBottom = 0xFFF3E9FF.toInt(),
        auroraCyan = 0xFF8FD3FF.toInt(),
        auroraPink = 0xFFFFC6E5.toInt(),
        auroraViolet = 0xFFB9B5FF.toInt(),
        auroraTeal = 0xFF80F2DD.toInt(),
        auroraBlobAlpha = 0.62f,
        auroraVeil = 0xFFDCE8FF.toInt(),
        auroraVeilAlpha = 0.42f,
        surfaceStart = context.getColor(R.color.glass_surface_start),
        surfaceEnd = context.getColor(R.color.glass_surface_end),
        surfaceBorder = context.getColor(R.color.glass_surface_border),
        surfaceStrong = context.getColor(R.color.glass_surface_strong),
        accent = context.getColor(R.color.glass_accent),
        accentSoft = context.getColor(R.color.glass_accent_soft),
        ink = context.getColor(R.color.glass_text_primary),
        deepInk = context.getColor(R.color.glass_deep_ink),
        heroStart = 0xFF0891B2.toInt(),
        heroMid = 0xFF2563EB.toInt(),
        heroEnd = 0xFF5B21B6.toInt(),
        captionStart = 0xFFB30B1224.toInt(),
        captionEnd = 0xFFE60B1224.toInt(),
        captionBorder = 0x4DFFFFFF,
        inputSolid = 0xFFB3FFFFFF.toInt(),
        inputBorder = 0x4D3B5B8C,
        ripple = context.getColor(R.color.glass_ripple)
    )

    /** Dark palette: luminous midnight aurora; matches the dark window/hero tokens. */
    @JvmStatic
    fun dark(context: Context): GlassPalette = GlassPalette(
        isDark = true,
        auroraTop = 0xFF050811.toInt(),
        auroraMid = 0xFF0A0F24.toInt(),
        auroraBottom = 0xFF0D0B1E.toInt(),
        auroraCyan = 0xFF22D3EE.toInt(),
        auroraPink = 0xFFEC4899.toInt(),
        auroraViolet = 0xFF4F46E5.toInt(),
        auroraTeal = 0xFF38BDF8.toInt(),
        auroraBlobAlpha = 0.42f,
        auroraVeil = 0xFF67E8F9.toInt(),
        auroraVeilAlpha = 0.18f,
        surfaceStart = context.getColor(R.color.glass_surface_start),
        surfaceEnd = context.getColor(R.color.glass_surface_end),
        surfaceBorder = context.getColor(R.color.glass_surface_border),
        surfaceStrong = context.getColor(R.color.glass_surface_strong),
        accent = context.getColor(R.color.glass_accent),
        accentSoft = context.getColor(R.color.glass_accent_soft),
        ink = context.getColor(R.color.glass_text_primary),
        deepInk = context.getColor(R.color.glass_deep_ink),
        heroStart = 0xFF0E7490.toInt(),
        heroMid = 0xFF1D4ED8.toInt(),
        heroEnd = 0xFF4C1D95.toInt(),
        captionStart = 0xFFC70B1224.toInt(),
        captionEnd = 0xFFF20B1224.toInt(),
        captionBorder = 0x4DFFFFFF,
        inputSolid = 0x1FFFFFFF,
        inputBorder = 0x4DFFFFFF,
        ripple = context.getColor(R.color.glass_ripple)
    )
}

/**
 * Concrete colours handed to the surface / content shaders. Alphas are straight; the shader
 * premultiplies once at output.
 */
internal data class GlassSurfaceColors(
    val tintTop: Int,
    val tintBottom: Int,
    val edge: Int,
    val accentA: Int,
    val accentB: Int,
    val sheen: Int
)

/**
 * Resolves a role's colour family against [palette]. This is the single place where "what does a
 * dialog / chip / caption look like" is decided; adding a role only means adding an entry in
 * [GlassRole] and, if it introduces a new family, a branch here.
 */
internal fun GlassPalette.surfaceColors(role: GlassRole): GlassSurfaceColors {
    val white = 0xFFFFFFFF.toInt()
    return when (role.family) {
        GlassSurfaceFamily.NEUTRAL -> GlassSurfaceColors(
            tintTop = surfaceStart,
            tintBottom = surfaceEnd,
            edge = surfaceBorder,
            accentA = withAlpha(accent, 0.12f),
            accentB = withAlpha(accent, 0.03f),
            sheen = withAlpha(white, if (isDark) 0.50f else 0.55f)
        )

        GlassSurfaceFamily.STRONG -> GlassSurfaceColors(
            tintTop = surfaceStrong,
            tintBottom = if (isDark) {
                withAlpha(surfaceStrong, 0.84f)
            } else {
                blendArgb(surfaceStrong, surfaceEnd, 0.55f)
            },
            edge = surfaceBorder,
            accentA = withAlpha(accent, 0.16f),
            accentB = withAlpha(accent, 0.04f),
            sheen = withAlpha(white, if (isDark) 0.60f else 0.70f)
        )

        GlassSurfaceFamily.DARK -> GlassSurfaceColors(
            tintTop = withAlpha(deepInk, if (isDark) 0.86f else 0.72f),
            tintBottom = withAlpha(deepInk, if (isDark) 0.70f else 0.46f),
            edge = withAlpha(white, 0.34f),
            accentA = withAlpha(auroraCyan, 0.16f),
            accentB = withAlpha(accent, 0.12f),
            sheen = withAlpha(white, 0.46f)
        )

        GlassSurfaceFamily.INPUT -> GlassSurfaceColors(
            tintTop = inputSolid,
            tintBottom = withAlpha(inputSolid, alphaOf(inputSolid) * 0.86f),
            edge = inputBorder,
            accentA = withAlpha(accent, 0.06f),
            accentB = withAlpha(accent, 0.0f),
            sheen = withAlpha(white, 0.42f)
        )

        GlassSurfaceFamily.CAPTION -> GlassSurfaceColors(
            tintTop = captionStart,
            tintBottom = captionEnd,
            edge = captionBorder,
            accentA = withAlpha(auroraCyan, 0.10f),
            accentB = withAlpha(accent, 0.06f),
            sheen = withAlpha(white, 0.36f)
        )

        GlassSurfaceFamily.ACCENT -> if (role == GlassRole.CHIP_ACTIVE) {
            GlassSurfaceColors(
                tintTop = withAlpha(auroraCyan, 0.86f),
                tintBottom = withAlpha(accent, 0.80f),
                edge = withAlpha(white, 0.85f),
                accentA = withAlpha(white, 0.14f),
                accentB = withAlpha(accent, 0.25f),
                sheen = withAlpha(white, 0.55f)
            )
        } else {
            val accentA = when (role) {
                GlassRole.HERO -> withAlpha(heroMid, 0.82f)
                GlassRole.BUTTON_PRIMARY -> withAlpha(heroMid, 0.88f)
                else -> withAlpha(heroMid, 0.78f)
            }
            val accentB = when (role) {
                GlassRole.HERO -> withAlpha(heroEnd, 0.62f)
                GlassRole.BUTTON_PRIMARY -> withAlpha(heroEnd, 0.48f)
                else -> withAlpha(heroEnd, 0.55f)
            }
            GlassSurfaceColors(
                tintTop = heroStart,
                tintBottom = heroEnd,
                edge = withAlpha(white, if (isDark) 0.45f else 0.55f),
                accentA = accentA,
                accentB = accentB,
                sheen = withAlpha(white, 0.62f)
            )
        }
    }
}

/** `0..1` alpha of a straight ARGB colour. */
internal fun alphaOf(color: Int): Float = ((color ushr 24) and 0xFF) / 255f

/** Replaces the alpha channel, keeping RGB. */
internal fun withAlpha(color: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 24
    return a or (color and 0x00FFFFFF)
}

/** Linear blend of two straight ARGB colours (alpha included). */
internal fun blendArgb(from: Int, to: Int, fraction: Float): Int {
    val t = fraction.coerceIn(0f, 1f)
    fun channel(shift: Int): Int {
        val a = (from ushr shift) and 0xFF
        val b = (to ushr shift) and 0xFF
        return (a + (b - a) * t + 0.5f).toInt().coerceIn(0, 255)
    }
    return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}
