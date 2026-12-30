package de.blinkt.openvpn.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.max

/**
 * Semicircular speed gauge (180° arc). The fragment owns the animation
 * (retargeting from the currently displayed value); this view only draws
 * [displayedMbps] against an adaptive full scale.
 */
class SpeedGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val strokeWidth = 10f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(42, 42, 51)
        strokeWidth = this@SpeedGaugeView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = this@SpeedGaugeView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }

    /** Value currently drawn (animated by the caller). */
    var displayedMbps: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    /** Latest target; grows the full scale when exceeded. */
    var targetMbps: Float = 0f
        private set

    private var maxScaleMbps = 100f

    fun setTargetMbps(value: Float) {
        targetMbps = value
        if (value > maxScaleMbps) {
            maxScaleMbps = max(100f, ceil(value / 50f) * 50f)
        }
        invalidate()
    }

    private val arcRect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = strokeWidth / 2f + 2f * density
        // Semicircle: use the full width, centred vertically on the bottom edge.
        arcRect.set(
            inset,
            max(inset, h - w / 2f - inset),
            w - inset,
            h - inset
        )
        progressPaint.shader = LinearGradient(
            arcRect.left, 0f, arcRect.right, 0f,
            Color.rgb(139, 124, 255), Color.rgb(102, 88, 245),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0 || arcRect.isEmpty) return

        canvas.drawArc(arcRect, 180f, 180f, false, trackPaint)

        val fraction = if (maxScaleMbps > 0f) {
            (displayedMbps / maxScaleMbps).coerceIn(0f, 1f)
        } else 0f
        if (fraction > 0f) {
            canvas.drawArc(arcRect, 180f, 180f * fraction, false, progressPaint)
        }
    }
}
