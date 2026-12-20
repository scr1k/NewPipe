/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.views

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Slow, low-contrast aurora blobs drawn above the static glass window background.
 *
 * The view is deliberately non-interactive and very cheap: four radial gradients are pre-built
 * when the size changes and only two gradient renders are translated per frame. It pauses when
 * detached and respects the system animator scale / remove-animations setting. The static window
 * background already provides the complete look, so this is purely an enhancement and safe to
 * lose when animations are disabled.
 */
class LiquidGlassBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blobs = ArrayList<Blob>(4)
    private var phase = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val animationsEnabled = Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            ValueAnimator.areAnimatorsEnabled()
        if (animationsEnabled) {
            startAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        if (width == 0 || height == 0) {
            return
        }
        blobs.clear()
        val unit = max(width, height).toFloat()
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (night) {
            addBlob(0.08f, 0.05f, 0.56f, Color.argb(42, 34, 211, 238), width, height, unit)
            addBlob(0.96f, 0.16f, 0.52f, Color.argb(34, 236, 72, 153), width, height, unit)
            addBlob(0.10f, 0.82f, 0.58f, Color.argb(40, 79, 70, 229), width, height, unit)
            addBlob(0.92f, 0.90f, 0.54f, Color.argb(34, 56, 189, 248), width, height, unit)
        } else {
            addBlob(0.08f, 0.05f, 0.56f, Color.argb(54, 143, 211, 255), width, height, unit)
            addBlob(0.96f, 0.16f, 0.52f, Color.argb(44, 255, 198, 229), width, height, unit)
            addBlob(0.10f, 0.82f, 0.58f, Color.argb(48, 185, 181, 255), width, height, unit)
            addBlob(0.92f, 0.90f, 0.54f, Color.argb(44, 128, 242, 221), width, height, unit)
        }
    }

    private fun addBlob(
        x: Float,
        y: Float,
        radius: Float,
        color: Int,
        width: Int,
        height: Int,
        unit: Float
    ) {
        val radiusPx = unit * radius
        val shader = RadialGradient(
            0f,
            0f,
            radiusPx,
            color,
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        blobs.add(Blob(x * width, y * height, radiusPx, 0.55f + 0.7f * x, shader))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (blob in blobs) {
            val offsetX = cos(phase * blob.frequency + blob.frequency * PI).toFloat() * width * 0.07f
            val offsetY = sin(phase * blob.frequency + blob.phase).toFloat() * height * 0.06f
            paint.shader = blob.shader
            canvas.save()
            canvas.translate(blob.centerX + offsetX, blob.centerY + offsetY)
            canvas.drawCircle(0f, 0f, blob.radius, paint)
            canvas.restore()
        }
        paint.shader = null
    }

    private fun startAnimation() {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
            duration = 30_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private data class Blob(
        val centerX: Float,
        val centerY: Float,
        val radius: Float,
        val frequency: Float,
        val shader: RadialGradient,
        val phase: Float = (centerX + centerY) / 400f
    )
}
