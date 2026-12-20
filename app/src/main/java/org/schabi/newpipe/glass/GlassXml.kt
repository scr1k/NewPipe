/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet

/**
 * Parser for `<drawable class="org.schabi.newpipe.glass.GlassSurfaceDrawable" ... />`.
 *
 * ### Why plain (un-namespaced) attributes?
 * Declaring custom attributes would require extending `attrs.xml` with a `declare-styleable`, and
 * framework attributes such as `android:radius` are dropped by AAPT2 on a `<drawable>` tag (we
 * verified this with aapt2 37.0.0). Un-namespaced attributes survive resource compilation,
 * linking and AAPT2's XML optimisation unchanged, and need no resource changes at all:
 *
 * ```xml
 * <drawable xmlns:android="http://schemas.android.com/apk/res/android"
 *     class="org.schabi.newpipe.glass.GlassSurfaceDrawable"
 *     role="card" radius="22dp" />
 * ```
 *
 * Supported attributes (all optional):
 * - `role` — a [GlassRole.xmlName] (`card`, `panel`, `dialog`, `drawer`, `drawer_header`,
 *   `toolbar`, `control_bar_top`, `control_bar_bottom`, `queue`, `hero`, `input`,
 *   `button_primary`, `button_secondary`, `chip`, `chip_active`, `caption`, `pill`).
 * - `radius` — all-corner radius in dp; overrides the role shape.
 * - `topLeftRadius`, `topRightRadius`, `bottomRightRadius`, `bottomLeftRadius` — per-corner dp
 *   overrides (e.g. toolbar without `role`, drawer right-only corners).
 * - `tint`, `tintTop`, `tintBottom` — straight `#AARRGGBB` / `#RRGGBB` overrides.
 * - `edgeColor` — rim colour override.
 * - `edge`, `noise`, `refraction`, `sheen` — multipliers on the role strengths.
 * - `opacity` / `alpha` — extra 0..1 opacity multiplier (optional; `setAlpha` works as well).
 *
 * AAPT2 coerces `22dp` to `22.0dp`, floats to plain numbers and colours to `#AARRGGBB`; we read
 * the coerced string form, which is exactly what [AttributeSet.getAttributeValue] returns.
 */
internal object GlassXml {

    private val DIMENSION = Regex("""^\s*([+-]?(?:\d+\.?\d*|\.\d+))\s*(?:dp|dip|density)?\s*$""")

    fun parseStyle(context: Context, attrs: AttributeSet?): GlassSurfaceStyle {
        if (attrs == null) return GlassSurfaceStyle()

        val indices = HashMap<String, Int>()
        for (i in 0 until attrs.attributeCount) {
            // Only un-namespaced attributes are ours; framework attributes are intentionally
            // ignored (android:radius is stripped by AAPT2 on <drawable> anyway).
            if (attrs.getAttributeNamespace(i).isNullOrEmpty()) {
                indices[attrs.getAttributeName(i)] = i
            }
        }

        fun text(name: String): String? = indices[name]?.let { attrs.getAttributeValue(it) }
        fun number(name: String): Float? = text(name)?.trim()?.toFloatOrNull()
        fun color(name: String): Int? {
            val index = indices[name] ?: return null
            return parseColor(context, attrs, index, attrs.getAttributeValue(index))
        }
        fun dp(name: String): Float? = text(name)?.let { parseDp(it) }

        val role = GlassRole.fromXmlName(text("role")) ?: GlassRole.CARD

        val uniformRadius = dp("radius")?.coerceAtLeast(0f)
        var shape = if (uniformRadius != null) GlassShape.all(uniformRadius) else role.shape
        shape = shape.copy(
            topLeftDp = dp("topLeftRadius")?.coerceAtLeast(0f) ?: shape.topLeftDp,
            topRightDp = dp("topRightRadius")?.coerceAtLeast(0f) ?: shape.topRightDp,
            bottomRightDp = dp("bottomRightRadius")?.coerceAtLeast(0f) ?: shape.bottomRightDp,
            bottomLeftDp = dp("bottomLeftRadius")?.coerceAtLeast(0f) ?: shape.bottomLeftDp
        )

        return GlassSurfaceStyle(
            role = role,
            shape = shape,
            edgeStrength = (number("edge") ?: role.edgeStrength).coerceIn(0f, 3f),
            noiseStrength = (number("noise") ?: role.noiseStrength).coerceIn(0f, 3f),
            refractionStrength = (number("refraction") ?: role.refractionStrength).coerceIn(0f, 2f),
            sheenStrength = (number("sheen") ?: role.sheenStrength).coerceIn(0f, 3f),
            tintOverride = color("tint"),
            tintTopOverride = color("tintTop"),
            tintBottomOverride = color("tintBottom"),
            edgeColorOverride = color("edgeColor"),
            opacity = (number("opacity") ?: number("alpha") ?: 1f).coerceIn(0f, 1f)
        )
    }

    /** Reads an optional un-namespaced boolean attribute (e.g. `animate="true"`). */
    fun flag(attrs: AttributeSet?, name: String, default: Boolean): Boolean {
        if (attrs == null) return default
        for (i in 0 until attrs.attributeCount) {
            if (attrs.getAttributeNamespace(i).isNullOrEmpty() && attrs.getAttributeName(i) == name) {
                val value = attrs.getAttributeValue(i)?.trim()?.lowercase()
                return value == "true" || value == "1"
            }
        }
        return default
    }

    private fun parseDp(raw: String): Float? = DIMENSION.matchEntire(raw)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() }

    private fun parseColor(context: Context, attrs: AttributeSet, index: Int, raw: String?): Int? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("@") || trimmed.startsWith("?")) {
            val resId = attrs.getAttributeResourceValue(index, 0)
            if (resId != 0) return runCatching { context.getColor(resId) }.getOrNull()
            return null
        }
        return runCatching { Color.parseColor(trimmed) }.getOrNull()
    }
}
