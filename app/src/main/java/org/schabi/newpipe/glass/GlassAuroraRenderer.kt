/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.glass

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.RuntimeShader

/**
 * Draws the AGSL aurora through a [RenderNode].
 *
 * Why a RenderNode? The background is a hardware display list (one rect with a [RuntimeShader]
 * paint) recorded through [RenderNode.beginRecording] and replayed with [Canvas.drawRenderNode].
 * [GlassBackdropView] and [GlassWindowBackgroundDrawable] both host this renderer, so the window
 * background and an in-layout backdrop are pixel-identical.
 *
 * Recording strategy: a RuntimeShader uniform update discards the native shader instance, and both
 * recorded paint state and `RenderEffect`s capture a snapshot of that instance. Therefore the
 * display list is re-recorded when `time` (or geometry/palette) changes and **not** touched while
 * static. Re-recording one rect is cheap and guarantees the animation reflects every uniform.
 *
 * The renderer is main-thread only (RenderNode is thread-confined). It never allocates per frame
 * beyond the display-list recording itself.
 */
internal class GlassAuroraRenderer(palette: GlassPalette) {

    private val shader = RuntimeShader(GlassShaders.AURORA)
    private val node = RenderNode(NODE_NAME)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var palette: GlassPalette = palette
    private var widthPx = 0
    private var heightPx = 0
    private var timeSeconds = 0f
    private var motion = 1f
    private var calm = false
    private var alpha = 1f
    private var dirty = true

    init {
        node.setClipToBounds(true)
        node.setForceDarkAllowed(false)
        paint.shader = shader
    }

    fun setPalette(palette: GlassPalette, calm: Boolean = this.calm) {
        if (this.palette != palette || this.calm != calm) {
            this.palette = palette
            this.calm = calm
            dirty = true
        }
    }

    fun setCalm(calm: Boolean) {
        if (this.calm != calm) {
            this.calm = calm
            dirty = true
        }
    }

    fun setAlpha(alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        if (clamped != this.alpha) {
            this.alpha = clamped
            node.setAlpha(clamped)
        }
    }

    fun resize(widthPx: Int, heightPx: Int) {
        if (widthPx != this.widthPx || heightPx != this.heightPx) {
            this.widthPx = widthPx
            this.heightPx = heightPx
            node.setPosition(0, 0, widthPx, heightPx)
            dirty = true
        }
    }

    fun setTime(seconds: Float) {
        if (seconds != timeSeconds) {
            timeSeconds = seconds
            dirty = true
        }
    }

    /** Scales the flow speed (`1` = authored speed). Static mode simply stops advancing time. */
    fun setMotion(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped != motion) {
            motion = clamped
            dirty = true
        }
    }

    /**
     * Draws the aurora into [canvas]. The view/window must be hardware accelerated (always true
     * for app windows); a software canvas gets a flat palette colour because RuntimeShader and
     * RenderNode playback are GPU-only. There is no gradient fallback by design.
     */
    fun draw(canvas: Canvas) {
        if (widthPx <= 0 || heightPx <= 0) return
        if (!canvas.isHardwareAccelerated) {
            canvas.drawColor(fallbackColor())
            return
        }
        if (dirty) {
            record()
            dirty = false
        }
        canvas.drawRenderNode(node)
    }

    private fun record() {
        val p = palette
        val calmScale = if (calm) 0.84f else 1f
        val blobAlpha = (p.auroraBlobAlpha * calmScale).coerceIn(0f, 1f)
        val veilAlpha = (p.auroraVeilAlpha * calmScale).coerceIn(0f, 1f)

        shader.setFloatUniform("resolution", widthPx.toFloat(), heightPx.toFloat())
        shader.setFloatUniform("time", timeSeconds)
        shader.setFloatUniform("motion", motion)
        shader.setFloatUniform("dark", if (p.isDark) 1f else 0f)
        setRgb("baseTop", p.auroraTop, 1f)
        setRgb("baseMid", p.auroraMid, 1f)
        setRgb("baseBottom", p.auroraBottom, 1f)
        setRgb("c0", p.auroraCyan, blobAlpha)
        setRgb("c1", p.auroraPink, blobAlpha)
        setRgb("c2", p.auroraViolet, blobAlpha)
        setRgb("c3", p.auroraTeal, blobAlpha)
        setRgb("veil", p.auroraVeil, veilAlpha)
        shader.setFloatUniform("grain", 1f)

        // Re-assign the shader: this forces the paint to pick up the freshly updated native
        // RuntimeShader instance before the display list snapshot is taken.
        paint.shader = shader
        val canvas = node.beginRecording(widthPx, heightPx)
        try {
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), paint)
        } finally {
            node.endRecording()
        }
        node.setPosition(0, 0, widthPx, heightPx)
    }

    private fun setRgb(name: String, color: Int, alpha: Float) {
        shader.setFloatUniform(
            name,
            ((color shr 16) and 0xFF) / 255f,
            ((color shr 8) and 0xFF) / 255f,
            (color and 0xFF) / 255f,
            alpha
        )
    }

    private fun fallbackColor(): Int = palette.auroraMid or 0xFF000000.toInt()

    private companion object {
        const val NODE_NAME = "NewPipeGlassAurora"
    }
}
