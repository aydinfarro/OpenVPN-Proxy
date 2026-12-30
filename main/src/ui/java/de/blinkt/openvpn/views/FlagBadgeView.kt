package de.blinkt.openvpn.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * Circular location badge. Draws the Turkish flag properly; other
 * countries show their code on a violet disc; unknown shows a globe.
 */
class FlagBadgeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val globePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.6f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    var countryCode: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f
        val code = countryCode

        if (code == "TR") {
            drawTurkishFlag(canvas, cx, cy, r)
        } else {
            fillPaint.color = Color.rgb(116, 102, 255)
            canvas.drawCircle(cx, cy, r, fillPaint)
            if (code.isNullOrBlank()) {
                drawGlobe(canvas, cx, cy, r * 0.62f)
            } else {
                textPaint.textSize = r * 0.78f
                val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(code, cx, baseline, textPaint)
            }
        }
    }

    private fun drawTurkishFlag(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        fillPaint.color = Color.rgb(227, 10, 23)
        canvas.drawCircle(cx, cy, r, fillPaint)

        // Crescent: white disc with a red disc punched towards the fly.
        canvas.drawCircle(cx - r * 0.10f, cy, r * 0.62f, whitePaint)
        fillPaint.color = Color.rgb(227, 10, 23)
        canvas.drawCircle(cx - r * 0.10f + r * 0.16f, cy, r * 0.50f, fillPaint)

        // Five-pointed star, one point facing away from the crescent.
        val starCx = cx + r * 0.42f
        val outer = r * 0.26f
        val inner = r * 0.11f
        val star = Path()
        for (i in 0 until 10) {
            val angle = Math.toRadians(-90.0 + i * 36.0)
            val radius = if (i % 2 == 0) outer else inner
            val px = starCx + (radius * cos(angle)).toFloat()
            val py = cy + (radius * sin(angle)).toFloat()
            if (i == 0) star.moveTo(px, py) else star.lineTo(px, py)
        }
        star.close()
        canvas.drawPath(star, whitePaint)
    }

    private fun drawGlobe(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        canvas.drawCircle(cx, cy, r, globePaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, globePaint)
        canvas.drawLine(cx, cy - r, cx, cy + r, globePaint)
        canvas.drawOval(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r, globePaint)
    }
}
