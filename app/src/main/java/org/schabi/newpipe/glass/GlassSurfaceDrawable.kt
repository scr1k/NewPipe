/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.content.Context
import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import kotlin.math.min
import org.schabi.newpipe.App
import org.xmlpull.v1.XmlPullParser

/**
 * Programmable glass surface: one AGSL shader draws the rounded shape, tint, accent bloom,
 * Fresnel rim, refraction band, sheen and frost grain.
 *
 * It is a normal [Drawable], so it can be used anywhere a background is accepted:
 *
 * ```kotlin
 * view.background = GlassSurfaceDrawable(context, style = GlassSurfaceStyle.of(GlassRole.PANEL))
 * ```
 *
 * It is also directly inflatable from XML and replaced in place of the legacy `bg_glass_*` shape
 * drawables. No new resource, styleable or attribute is required — see [GlassXml] for the plain
 * attribute contract:
 *
 * ```xml
 * <!-- bg_glass_panel.xml -->
 * <drawable xmlns:android="http://schemas.android.com/apk/res/android"
 *     class="org.schabi.newpipe.glass.GlassSurfaceDrawable"
 *     role="panel" />
 * ```
 *
 * Shape is resolved from [GlassRole], or from `radius` / per-corner attributes when present.
 * Rendering is static (no time uniform): it only runs when the host invalidates. On a hardware
 * canvas the shader runs through `Paint.shader = RuntimeShader`; on a software canvas (preview /
 * unusual screenshot path) the same tint is filled as a flat rounded rect. That is a canvas
 * capability fallback, not an OS-version branch.
 *
 * @param attrs XML attributes (see [GlassXml]); `null` for code construction
 * @param style explicit style; when `null` it is parsed from [attrs] (default [GlassRole.CARD])
 * @param palette theme palette; defaults to the current day/night palette
 */
class GlassSurfaceDrawable : Drawable {

    private lateinit var hostContext: Context
    private var density: Float = 1f
    private lateinit var palette: GlassPalette
    private lateinit var style: GlassSurfaceStyle
    private lateinit var policy: GlassPolicy

    private val shader = RuntimeShader(GlassShaders.SURFACE)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPath = Path()
    private val fallbackRect = RectF()

    private var drawableAlpha = 255
    private var colorFilter: ColorFilter? = null
    private var uniformDirty = true

    init {
        paint.shader = shader
    }

    /**
     * Required by the framework `DrawableInflater` used for `<drawable class="...">` resources.
     * Attributes and resources are delivered through [inflate] afterwards.
     */
    constructor() : super()

    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
        style: GlassSurfaceStyle? = null,
        palette: GlassPalette = GlassPalettes.from(context)
    ) : super() {
        initialize(context, attrs, style, palette)
    }

    override fun inflate(
        r: Resources,
        parser: XmlPullParser,
        attrs: AttributeSet,
        theme: Resources.Theme?
    ) {
        // The drawable may be inflated before/independently of AppCompat's night-mode update on
        // the Application context. Use the inflating Resources' configuration (the activity that
        // owns the view), so night-qualified glass_* colours resolve correctly in dark theme.
        initialize(App.instance.createConfigurationContext(r.configuration), attrs, null, null)
        invalidateSelf()
    }

    private fun initialize(
        context: Context,
        attrs: AttributeSet?,
        explicitStyle: GlassSurfaceStyle?,
        explicitPalette: GlassPalette?
    ) {
        hostContext = context
        density = context.resources.displayMetrics.density
        palette = explicitPalette ?: GlassPalettes.from(context)
        style = explicitStyle ?: GlassXml.parseStyle(context, attrs)
        policy = GlassPolicy.evaluate(context)
        paint.shader = shader
        uniformDirty = true
    }

    /** Current style; change it with [setStyle] so uniforms are rebound. */
    val currentStyle: GlassSurfaceStyle get() = style

    /** Current policy snapshot; refresh it with [refreshPolicy]. */
    val currentPolicy: GlassPolicy get() = policy

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return

        if (!canvas.isHardwareAccelerated) {
            drawSoftwareFallback(canvas, w, h)
            return
        }
        if (uniformDirty) {
            rebind(w, h)
            uniformDirty = false
        }
        canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        // The shader's coordinate space is the local canvas space, so after the translate
        // fragCoord spans exactly 0..w / 0..h, matching the `size` uniform.
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        canvas.restore()
    }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        super.onBoundsChange(bounds)
        uniformDirty = true
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (clamped != drawableAlpha) {
            drawableAlpha = clamped
            uniformDirty = true
            invalidateSelf()
        }
    }

    override fun getAlpha(): Int = drawableAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        this.colorFilter = colorFilter
        paint.colorFilter = colorFilter
        fallbackPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun getColorFilter(): ColorFilter? = colorFilter

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun mutate(): Drawable = this

    /** Replaces the style and rebinds the shader uniforms on the next draw. */
    fun setStyle(style: GlassSurfaceStyle) {
        this.style = style
        uniformDirty = true
        invalidateSelf()
    }

    /** Replaces the palette (day/night is chosen by [GlassPalettes.from] by default). */
    fun setPalette(palette: GlassPalette) {
        this.palette = palette
        uniformDirty = true
        invalidateSelf()
    }

    /** Re-reads the day/night palette from resources. */
    fun refreshPalette() {
        setPalette(GlassPalettes.from(hostContext))
    }

    /**
     * Re-evaluates [GlassPolicy] (high-contrast opacity boost). Surfaces are static so only the
     * opacity boost matters here; call this from the host's config/accessibility refresh point.
     */
    fun refreshPolicy() {
        val next = GlassPolicy.evaluate(hostContext)
        if (next != policy) {
            policy = next
            uniformDirty = true
            invalidateSelf()
        }
    }

    private fun rebind(widthPx: Int, heightPx: Int) {
        GlassShaderBinder.bindSurface(
            shader = shader,
            style = style,
            palette = palette,
            widthPx = widthPx.toFloat(),
            heightPx = heightPx.toFloat(),
            density = density,
            opacityBoost = policy.surfaceOpacityBoost,
            alpha = drawableAlpha / 255f
        )
        // The RuntimeShader update above discards its native shader instance; re-assigning it
        // gives the Paint (and therefore the recorded draw) the freshly bound instance.
        paint.shader = shader
        paint.colorFilter = colorFilter
    }

    /**
     * Flat, same-palette fallback for software canvases. RuntimeShader and RenderNode are
     * GPU-only; we deliberately do not fall back to a gradient XML.
     */
    private fun drawSoftwareFallback(canvas: Canvas, widthPx: Int, heightPx: Int) {
        val colors = palette.surfaceColors(style.role)
        val tint = style.tintOverride ?: style.tintTopOverride ?: colors.tintTop
        val maxRadius = min(widthPx, heightPx) * 0.5f
        val d = density
        val tl = (style.shape.topLeftDp * d).coerceIn(0f, maxRadius)
        val tr = (style.shape.topRightDp * d).coerceIn(0f, maxRadius)
        val br = (style.shape.bottomRightDp * d).coerceIn(0f, maxRadius)
        val bl = (style.shape.bottomLeftDp * d).coerceIn(0f, maxRadius)
        fallbackRect.set(bounds)
        fallbackPath.reset()
        fallbackPath.addRoundRect(
            fallbackRect,
            floatArrayOf(tl, tl, tr, tr, br, br, bl, bl),
            Path.Direction.CW
        )
        val a = alphaOf(tint) * (drawableAlpha / 255f) * style.opacity.coerceIn(0f, 1f)
        fallbackPaint.color = withAlpha(tint, a)
        canvas.drawPath(fallbackPath, fallbackPaint)
    }

    companion object {
        /** Convenience factory: `GlassSurfaceDrawable.of(context, GlassRole.PANEL)`. */
        @JvmStatic
        @JvmOverloads
        fun of(
            context: Context,
            role: GlassRole,
            palette: GlassPalette = GlassPalettes.from(context)
        ): GlassSurfaceDrawable = GlassSurfaceDrawable(context, null, GlassSurfaceStyle.of(role), palette)
    }
}
