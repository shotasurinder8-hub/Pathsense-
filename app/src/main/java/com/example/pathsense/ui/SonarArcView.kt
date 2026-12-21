package com.example.pathsense.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.example.R
import com.example.pathsense.model.HazardLevel
import kotlin.math.min

/**
 * Lightweight animated ultrasonic sonar arc visualization rendered directly on Canvas.
 * Reflects live obstacle distance and hazard urgency with zero extra library overhead.
 */
class SonarArcView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var accentColor: Int = ContextCompat.getColor(context, R.color.ps_cyan)
    private var distanceMeters: Double = 1.45
    private var hazardLevel: HazardLevel = HazardLevel.CAUTION
    private var pulsePhase: Float = 0f

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()

    private var pulseAnimator: ValueAnimator? = null

    fun setTelemetry(distance: Double?, level: HazardLevel) {
        val nextColorRes = when (level) {
            HazardLevel.DANGER -> R.color.ps_red
            HazardLevel.CAUTION -> R.color.ps_amber
            HazardLevel.SAFE -> R.color.ps_green
            HazardLevel.UNKNOWN -> R.color.ps_cyan
        }
        val nextColor = ContextCompat.getColor(context, nextColorRes)
        val levelChanged = hazardLevel != level
        accentColor = nextColor
        hazardLevel = level
        distanceMeters = (distance ?: 5.0).coerceIn(0.0, 5.0)
        if (levelChanged) {
            restartPulseAnimator()
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restartPulseAnimator()
    }

    override fun onDetachedFromWindow() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        super.onDetachedFromWindow()
    }

    private fun restartPulseAnimator() {
        pulseAnimator?.cancel()
        val durationMs = when (hazardLevel) {
            HazardLevel.DANGER -> 900L
            HazardLevel.CAUTION -> 1500L
            HazardLevel.SAFE -> 2400L
            HazardLevel.UNKNOWN -> 2800L
        }
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                pulsePhase = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Anchor sonar origin cleanly near top-right corner for balanced asymmetric hero framing.
        val cx = w * 0.86f
        val cy = h * 0.56f
        val maxRadius = min(w, h) * 0.92f
        val dp = resources.displayMetrics.density

        // Ambient soft glow
        glowPaint.shader = RadialGradient(
            cx,
            cy,
            maxRadius * 0.88f,
            withAlpha(accentColor, 58),
            withAlpha(accentColor, 0),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, maxRadius * 0.88f, glowPaint)

        // Concentric reference guide arcs (4 zones)
        val ringCount = 4
        arcPaint.strokeWidth = 1.4f * dp
        for (i in 1..ringCount) {
            val r = maxRadius * (i.toFloat() / ringCount)
            arcPaint.color = withAlpha(accentColor, 34 + (ringCount - i) * 14)
            arcRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(arcRect, 145f, 140f, false, arcPaint)
        }

        // Animated travelling pulse wave
        val pulseR = maxRadius * (0.14f + 0.86f * pulsePhase)
        val pulseAlpha = ((1f - pulsePhase) * 140f).toInt().coerceIn(0, 160)
        arcPaint.strokeWidth = 2.6f * dp
        arcPaint.color = withAlpha(accentColor, pulseAlpha)
        arcRect.set(cx - pulseR, cy - pulseR, cx + pulseR, cy + pulseR)
        canvas.drawArc(arcRect, 142f, 146f, false, arcPaint)

        // Live obstacle distance marker arc (closer = tighter, bolder ring)
        val normalizedDist = (distanceMeters / 5.0).toFloat().coerceIn(0.08f, 1.0f)
        val markerR = maxRadius * (0.16f + 0.78f * normalizedDist)
        markerPaint.strokeWidth = 4.2f * dp
        markerPaint.color = withAlpha(accentColor, 225)
        arcRect.set(cx - markerR, cy - markerR, cx + markerR, cy + markerR)
        canvas.drawArc(arcRect, 175f, 80f, false, markerPaint)

        // Crisp emitter beacon core
        dotPaint.color = withAlpha(accentColor, 90)
        canvas.drawCircle(cx, cy, 10f * dp, dotPaint)
        dotPaint.color = accentColor
        canvas.drawCircle(cx, cy, 4.5f * dp, dotPaint)
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
    }
}
