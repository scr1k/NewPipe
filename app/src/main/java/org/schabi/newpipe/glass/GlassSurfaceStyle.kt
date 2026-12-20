/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

/**
 * Corner geometry of a glass surface, in dp. Unused corners are `0f`.
 *
 * The values mirror the legacy `bg_glass_*` shapes exactly:
 * cards 22dp, panels/dialogs/hero 28dp, toolbar 24dp bottom corners, drawer 28dp right corners,
 * drawer header 28dp bottom-right only, queue square, inputs 16dp, buttons/chips 18dp,
 * caption/pill 24dp. [GlassShaderBinder] converts these to px and clamps them to the bounds.
 */
data class GlassShape(
    val topLeftDp: Float = 0f,
    val topRightDp: Float = 0f,
    val bottomRightDp: Float = 0f,
    val bottomLeftDp: Float = 0f
) {
    companion object {
        @JvmStatic
        fun all(radiusDp: Float): GlassShape = GlassShape(radiusDp, radiusDp, radiusDp, radiusDp)

        @JvmStatic
        fun only(
            topLeftDp: Float = 0f,
            topRightDp: Float = 0f,
            bottomRightDp: Float = 0f,
            bottomLeftDp: Float = 0f
        ): GlassShape = GlassShape(topLeftDp, topRightDp, bottomRightDp, bottomLeftDp)
    }
}

/**
 * Colour family of a glass role. The palette resolves each family into the concrete tint,
 * edge, accent and sheen colours handed to the surface shader.
 */
enum class GlassSurfaceFamily {
    /** Standard translucent surface built from `glass_surface_start/end/border`. */
    NEUTRAL,

    /** Heavier neutral surface for panels, dialogs and drawers (`glass_surface_strong`). */
    STRONG,

    /** Deep ink glass for controls, chips, queue and caption cards. */
    DARK,

    /** Mostly opaque field-like glass for inputs and secondary buttons. */
    INPUT,

    /** Always-dark readable glass for player captions. */
    CAPTION,

    /** Vivid coloured glass for hero cards, primary buttons and active chips. */
    ACCENT
}

/**
 * Semantic glass roles. These are the presets an XML replacement points at
 * (`<drawable class="org.schabi.newpipe.glass.GlassSurfaceDrawable" role="hero" />`), and the
 * bridge between the 20+ legacy `bg_glass_*` shapes and a single shader.
 *
 * Shape, colour family and the four effect strengths are the complete role definition; there is
 * no per-role shader code and no per-role XML gradient.
 *
 * @property xmlName value accepted by the `role` attribute (case-insensitive, `-` allowed)
 */
enum class GlassRole(
    val xmlName: String,
    val shape: GlassShape,
    val family: GlassSurfaceFamily,
    val edgeStrength: Float,
    val noiseStrength: Float,
    val refractionStrength: Float,
    val sheenStrength: Float
) {
    /** `bg_glass_list_item`, `bg_glass_list_item_new`: 22dp all corners. */
    CARD("card", GlassShape.all(22f), GlassSurfaceFamily.NEUTRAL, 1.0f, 1.0f, 1.0f, 1.0f),

    /** `bg_glass_panel`: 28dp all corners, stronger tint. */
    PANEL("panel", GlassShape.all(28f), GlassSurfaceFamily.STRONG, 1.0f, 0.9f, 1.0f, 1.0f),

    /** `bg_glass_dialog`: 28dp all corners; wrap in the existing 18dp inset or set dialog insets. */
    DIALOG("dialog", GlassShape.all(28f), GlassSurfaceFamily.STRONG, 1.1f, 0.85f, 1.0f, 1.05f),

    /** `bg_glass_drawer`: 28dp right corners only. */
    DRAWER(
        "drawer",
        GlassShape.only(topRightDp = 28f, bottomRightDp = 28f),
        GlassSurfaceFamily.STRONG,
        1.15f,
        1.0f,
        1.0f,
        1.0f
    ),

    /** `bg_glass_drawer_header`: 28dp bottom-right corner only, vivid gradient. */
    DRAWER_HEADER(
        "drawer_header",
        GlassShape.only(bottomRightDp = 28f),
        GlassSurfaceFamily.ACCENT,
        1.0f,
        1.0f,
        1.0f,
        1.1f
    ),

    /** `bg_glass_toolbar`: 24dp bottom corners. */
    TOOLBAR(
        "toolbar",
        GlassShape.only(bottomRightDp = 24f, bottomLeftDp = 24f),
        GlassSurfaceFamily.NEUTRAL,
        1.0f,
        0.9f,
        0.9f,
        0.9f
    ),

    /** `bg_glass_control_bar_top`: 24dp bottom corners, dark glass. */
    CONTROL_BAR_TOP(
        "control_bar_top",
        GlassShape.only(bottomRightDp = 24f, bottomLeftDp = 24f),
        GlassSurfaceFamily.DARK,
        1.0f,
        0.9f,
        0.85f,
        0.8f
    ),

    /** `bg_glass_control_bar_bottom`: 24dp top corners, dark glass. */
    CONTROL_BAR_BOTTOM(
        "control_bar_bottom",
        GlassShape.only(topLeftDp = 24f, topRightDp = 24f),
        GlassSurfaceFamily.DARK,
        1.0f,
        0.9f,
        0.85f,
        0.8f
    ),

    /** `bg_glass_queue`: square dark glass. */
    QUEUE("queue", GlassShape.all(0f), GlassSurfaceFamily.DARK, 0.9f, 1.0f, 0.8f, 0.7f),

    /** `bg_glass_hero`: 28dp all corners, vivid coloured glass. */
    HERO("hero", GlassShape.all(28f), GlassSurfaceFamily.ACCENT, 1.2f, 1.0f, 1.15f, 1.3f),

    /** `bg_glass_input`: 16dp all corners. */
    INPUT("input", GlassShape.all(16f), GlassSurfaceFamily.INPUT, 0.9f, 0.75f, 0.65f, 0.7f),

    /** `bg_glass_button_primary`: 18dp all corners, coloured accent glass. */
    BUTTON_PRIMARY("button_primary", GlassShape.all(18f), GlassSurfaceFamily.ACCENT, 1.1f, 0.8f, 0.8f, 1.15f),

    /** `bg_glass_button_secondary`: 18dp all corners. */
    BUTTON_SECONDARY("button_secondary", GlassShape.all(18f), GlassSurfaceFamily.INPUT, 0.9f, 0.75f, 0.7f, 0.75f),

    /** `bg_glass_chip`: 18dp all corners, deep ink glass. */
    CHIP("chip", GlassShape.all(18f), GlassSurfaceFamily.DARK, 1.0f, 0.8f, 0.75f, 0.8f),

    /** `bg_glass_chip_active`: 18dp all corners, cyan accent glass. */
    CHIP_ACTIVE("chip_active", GlassShape.all(18f), GlassSurfaceFamily.ACCENT, 1.2f, 0.8f, 0.8f, 1.0f),

    /** `bg_glass_caption`: 24dp all corners, always-dark glass for subtitle readability. */
    CAPTION("caption", GlassShape.all(24f), GlassSurfaceFamily.CAPTION, 1.1f, 0.7f, 0.85f, 0.8f),

    /** `bg_glass_pill`: 24dp all corners (or a capsule on short views). */
    PILL("pill", GlassShape.all(24f), GlassSurfaceFamily.NEUTRAL, 1.0f, 0.9f, 0.9f, 1.0f);

    companion object {
        private val aliases = mapOf(
            "list_item" to CARD,
            "list_item_new" to CARD,
            "controltop" to CONTROL_BAR_TOP,
            "controlbottom" to CONTROL_BAR_BOTTOM,
            "drawerheader" to DRAWER_HEADER,
            "chipactive" to CHIP_ACTIVE,
            "primary_button" to BUTTON_PRIMARY,
            "secondary_button" to BUTTON_SECONDARY
        )

        /** Parses a `role` attribute leniently; returns `null` for unknown/absent values. */
        @JvmStatic
        fun fromXmlName(raw: String?): GlassRole? {
            if (raw.isNullOrBlank()) return null
            val key = raw.trim().lowercase().replace('-', '_').replace(' ', '_')
            return entries.firstOrNull { it.xmlName == key } ?: aliases[key]
        }
    }
}

/**
 * A fully resolved surface request: geometry, effects and optional colour overrides.
 *
 * Create one programmatically, or let [GlassSurfaceDrawable] parse the matching plain attributes
 * from a `<drawable class="...">` resource. All defaults come from [role], so
 * `GlassSurfaceStyle(role = GlassRole.HERO)` is a complete style.
 */
data class GlassSurfaceStyle(
    val role: GlassRole = GlassRole.CARD,
    val shape: GlassShape = role.shape,
    val edgeStrength: Float = role.edgeStrength,
    val noiseStrength: Float = role.noiseStrength,
    val refractionStrength: Float = role.refractionStrength,
    val sheenStrength: Float = role.sheenStrength,
    /** Overrides both tint stops (straight ARGB, alpha is respected). */
    val tintOverride: Int? = null,
    /** Overrides the top tint stop only. */
    val tintTopOverride: Int? = null,
    /** Overrides the bottom tint stop only. */
    val tintBottomOverride: Int? = null,
    /** Overrides the rim colour (straight ARGB; its alpha is multiplied by the edge strength). */
    val edgeColorOverride: Int? = null,
    /** Extra opacity multiplier in `0..1`; also honoured by [android.graphics.drawable.Drawable.setAlpha]. */
    val opacity: Float = 1f
) {
    companion object {
        /** Style for a role with no overrides. */
        @JvmStatic
        fun of(role: GlassRole): GlassSurfaceStyle = GlassSurfaceStyle(role = role)
    }
}
