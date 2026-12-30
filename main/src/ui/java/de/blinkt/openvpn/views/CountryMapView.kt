package de.blinkt.openvpn.views

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.BlurMaskFilter.Blur
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.util.Locale

/**
 * Stylized Europe/Türkiye map drawn on canvas. Landmasses are coarse
 * lon/lat polygons (intentionally simplified, rendered faint like the
 * reference). The selected server country is filled with a violet
 * gradient plus a blurred glow halo; a white pin pulses while connected.
 */
class CountryMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        const val STATE_IDLE = 0
        const val STATE_ACTIVE = 1
        const val STATE_CONNECTED = 2

        private const val LON_MIN = -12.0
        private const val LON_MAX = 47.0
        private const val LAT_MIN = 34.0
        private const val LAT_MAX = 65.0

        private fun poly(vararg pts: Pair<Double, Double>) = pts.toList()

        private val BRITAIN = poly(
            -4.7 to 50.2, -3.0 to 53.3, -4.8 to 55.0, -5.7 to 58.1, -3.1 to 58.6,
            -1.0 to 57.0, 0.3 to 54.5, 1.4 to 51.3, -0.5 to 50.8
        )
        private val TURKIYE = poly(
            26.0 to 40.1, 26.9 to 40.4, 27.3 to 41.0, 26.6 to 41.9, 27.8 to 42.1,
            29.0 to 41.9, 29.8 to 41.5, 31.5 to 41.6, 33.5 to 42.0, 35.0 to 41.8,
            36.8 to 41.3, 38.5 to 41.2, 40.0 to 41.5, 41.6 to 41.6, 41.9 to 42.0,
            42.8 to 40.5, 44.0 to 39.3, 44.8 to 38.5, 43.5 to 37.4, 41.5 to 37.2,
            39.5 to 37.0, 37.5 to 36.9, 36.0 to 36.2, 34.8 to 36.3, 33.2 to 36.4,
            31.0 to 36.8, 29.5 to 36.7, 28.0 to 36.9, 27.2 to 37.2, 26.7 to 38.2,
            26.2 to 39.3
        )
        private val ITALY = poly(
            6.8 to 44.0, 9.8 to 44.3, 12.6 to 45.5, 13.8 to 45.7, 11.5 to 44.3,
            12.8 to 42.0, 14.2 to 41.0, 16.2 to 39.8, 18.2 to 40.1, 16.8 to 38.8,
            15.8 to 38.2, 16.4 to 39.8, 14.8 to 40.7, 13.0 to 41.6, 11.0 to 42.6,
            9.8 to 43.9
        )

        /**
         * One contiguous Eurasia perimeter (Iberia -> Italy -> Greece ->
         * Black Sea -> top edge -> Finland -> Sweden -> Denmark ->
         * Low Countries -> France), plus Britain, Türkiye, North Africa,
         * the Levant/Middle East and Cyprus. Islands/connectivity are
         * stylized: narrow straits become thin land joins at this scale.
         */
        private val EURASIA = poly(
            -9.0 to 43.5, -9.5 to 38.5, -8.9 to 37.0, -6.0 to 36.0, -2.2 to 36.7,
            0.3 to 39.0, 3.2 to 42.4, 6.0 to 43.4, 9.5 to 44.2, 10.3 to 43.0,
            11.0 to 42.3, 12.8 to 41.2, 14.0 to 40.8, 15.8 to 38.2, 16.5 to 39.0,
            16.2 to 40.0, 18.3 to 40.2, 16.0 to 42.0, 14.8 to 44.5, 13.8 to 45.6,
            15.0 to 44.0, 16.5 to 42.5, 19.0 to 41.8, 20.0 to 39.8, 21.5 to 38.0,
            22.5 to 37.0, 23.5 to 38.0, 24.0 to 39.5, 23.0 to 40.5, 26.0 to 40.5,
            27.5 to 42.0, 28.5 to 43.0, 31.0 to 44.0, 33.0 to 44.8, 36.0 to 45.3,
            38.0 to 46.5, 40.5 to 46.8, 41.5 to 44.5, 44.0 to 46.0, 47.0 to 48.0,
            47.0 to 65.0, 24.0 to 65.0, 27.0 to 64.0, 25.0 to 62.0, 23.0 to 61.0,
            21.5 to 60.5, 17.5 to 59.5, 16.8 to 58.8, 12.5 to 58.2, 10.5 to 57.2,
            8.2 to 55.2, 8.5 to 53.8, 5.0 to 53.3, 3.5 to 51.6, 1.5 to 50.9,
            -1.5 to 49.6, -4.8 to 48.4, -2.0 to 46.5, -4.0 to 43.8, -7.0 to 43.8
        )

        /** Faint landmasses (same fill, overlaps are invisible). */
        private val LAND: List<List<Pair<Double, Double>>> = listOf(
            BRITAIN,
            TURKIYE,
            EURASIA,
            poly( // North Africa (Mediterranean south shore)
                -10.0 to 35.9, -6.0 to 35.0, -2.0 to 35.2, 2.0 to 36.8, 6.0 to 37.0,
                10.0 to 37.1, 11.2 to 34.2, 10.0 to 32.0, 5.0 to 31.2, 0.0 to 29.8,
                -5.0 to 29.2, -9.7 to 31.4
            ),
            poly( // Levant / Middle East, joined to Türkiye's east
                36.0 to 36.2, 35.0 to 35.0, 34.5 to 33.0, 34.5 to 31.0, 36.0 to 29.0,
                39.0 to 28.8, 42.0 to 29.5, 45.0 to 30.0, 47.0 to 32.0, 47.0 to 39.0,
                44.5 to 38.8, 42.0 to 37.3, 39.5 to 37.0, 38.0 to 36.8, 36.5 to 36.4
            ),
            poly(32.3 to 35.3, 33.4 to 35.7, 34.6 to 35.4, 33.2 to 35.1) // Cyprus
        )

        /** Highlightable country outlines by uppercase code. */
        private val COUNTRIES: Map<String, List<Pair<Double, Double>>> = mapOf(
            "TR" to TURKIYE,
            "GB" to BRITAIN,
            "IT" to ITALY,
            "DE" to poly(
                6.2 to 53.4, 8.5 to 53.6, 8.7 to 55.0, 10.5 to 54.0, 12.0 to 54.2,
                14.2 to 53.9, 14.5 to 52.5, 13.0 to 51.0, 12.0 to 50.2, 10.0 to 50.5,
                8.8 to 49.8, 7.8 to 49.5, 6.8 to 50.5, 6.2 to 51.8
            ),
            "NL" to poly(
                3.4 to 51.3, 5.0 to 51.9, 6.9 to 53.3, 5.2 to 53.4, 4.8 to 52.5, 3.9 to 51.9
            ),
            "FR" to poly(
                -4.8 to 48.4, -1.8 to 49.7, 1.5 to 50.9, 4.5 to 51.2, 6.0 to 49.5,
                7.5 to 48.8, 7.0 to 46.5, 6.5 to 44.0, 3.2 to 43.2, 0.0 to 42.5,
                -2.0 to 43.5, -4.5 to 43.8
            ),
            "ES" to poly(
                -9.3 to 43.0, -9.0 to 38.8, -6.3 to 36.0, -2.2 to 36.7, 0.2 to 38.9,
                3.1 to 42.4, 0.0 to 44.0, -2.0 to 43.5, -5.0 to 43.5
            ),
            "CH" to poly(
                6.0 to 47.6, 7.5 to 47.6, 8.5 to 47.8, 10.5 to 47.3, 9.8 to 46.5,
                8.0 to 46.3, 6.5 to 46.4
            ),
            "SE" to poly(
                11.0 to 58.5, 12.5 to 59.0, 16.0 to 58.8, 17.0 to 60.0, 18.5 to 62.0,
                21.0 to 64.0, 24.0 to 65.5, 22.0 to 66.0, 17.0 to 64.0, 12.0 to 63.0,
                11.0 to 60.0
            ),
            "FI" to poly(
                21.0 to 60.5, 23.0 to 61.0, 25.0 to 62.0, 27.0 to 64.0, 29.0 to 66.0,
                31.0 to 65.0, 29.0 to 63.0, 25.0 to 60.5
            ),
            "PL" to poly(
                14.2 to 53.9, 18.0 to 54.5, 21.0 to 54.8, 23.0 to 54.0, 23.5 to 52.0,
                21.0 to 50.8, 19.0 to 49.8, 17.0 to 49.5, 14.5 to 51.0, 14.0 to 52.5
            ),
            "AT" to poly(
                9.8 to 47.3, 13.0 to 47.8, 16.5 to 48.3, 15.0 to 46.8, 12.0 to 46.5,
                10.0 to 47.0
            ),
            "GR" to poly(
                19.5 to 40.2, 21.5 to 39.8, 23.0 to 38.5, 23.6 to 36.9, 22.4 to 37.2,
                21.8 to 38.3, 20.5 to 39.6, 19.8 to 40.0
            ),
            "DK" to poly(
                8.2 to 55.0, 10.5 to 57.2, 12.5 to 55.8, 11.0 to 55.0, 8.5 to 54.8
            )
        )
    }

    private val density = resources.displayMetrics.density
    private val landFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(116, 102, 255)
        maskFilter = BlurMaskFilter(16f * density, Blur.NORMAL)
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1f * density
    }
    private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.5f * density
    }
    private val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    private var highlightKey: String? = null
    private var pinLon: Double? = null
    private var pinLat: Double? = null
    private var state = STATE_IDLE
    private var glowLevel = 0f // animated 0..1 (idle/connecting/connected)
    private var pulsePhase = 0f

    private var glowAnimator: ValueAnimator? = null
    private var pulseAnimator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }

    /** Highlight a country (uppercase code) with a pin; nulls clear. */
    fun setHighlight(countryKey: String?, pinLon: Double?, pinLat: Double?) {
        if (highlightKey == countryKey && this.pinLon == pinLon && this.pinLat == pinLat) return
        highlightKey = countryKey
        this.pinLon = pinLon
        this.pinLat = pinLat
        invalidate()
    }

    fun setConnectionState(newState: Int) {
        if (state == newState) return
        state = newState
        val target = when (state) {
            STATE_CONNECTED -> 1f
            STATE_ACTIVE -> 0.45f
            else -> 0f
        }
        glowAnimator?.cancel()
        glowAnimator = ValueAnimator.ofFloat(glowLevel, target).apply {
            duration = 350
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { glowLevel = it.animatedValue as Float; invalidate() }
            start()
        }
        updatePulse()
    }

    private fun animatorsEnabled(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled(context)
        } else {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            ) != 0f
        }
    }

    private fun updatePulse() {
        val shouldPulse = state == STATE_CONNECTED && animatorsEnabled()
        if (shouldPulse && pulseAnimator == null) {
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1800
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                interpolator = DecelerateInterpolator()
                addUpdateListener { pulsePhase = it.animatedValue as Float; invalidate() }
                start()
            }
        } else if (!shouldPulse) {
            pulseAnimator?.cancel()
            pulseAnimator = null
            pulsePhase = 0f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updatePulse()
    }

    override fun onDetachedFromWindow() {
        glowAnimator?.cancel(); glowAnimator = null
        pulseAnimator?.cancel(); pulseAnimator = null
        super.onDetachedFromWindow()
    }

    private fun xFor(lon: Double) = ((lon - LON_MIN) / (LON_MAX - LON_MIN) * width).toFloat()
    private fun yFor(lat: Double) = ((LAT_MAX - lat) / (LAT_MAX - LAT_MIN) * height).toFloat()

    private fun pathFor(pts: List<Pair<Double, Double>>): Path {
        val path = Path()
        pts.forEachIndexed { i, (lon, lat) ->
            if (i == 0) path.moveTo(xFor(lon), yFor(lat)) else path.lineTo(xFor(lon), yFor(lat))
        }
        path.close()
        return path
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return

        landFill.alpha = (16 + glowLevel * 16).toInt()
        for (land in LAND) canvas.drawPath(pathFor(land), landFill)

        val country = highlightKey?.let { COUNTRIES[it] }
        if (country != null && glowLevel > 0f) {
            val path = pathFor(country)
            val cx = country.map { xFor(it.first) }.average().toFloat()
            val cy = country.map { yFor(it.second) }.average().toFloat()

            // Soft violet halo behind the country.
            val haloRadius = maxOf(width, height) * 0.42f
            haloPaint.shader = RadialGradient(
                cx, cy, haloRadius,
                intArrayOf(
                    Color.argb((110 * glowLevel).toInt(), 116, 102, 255),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, haloRadius, haloPaint)

            // Blurred glow copy of the outline.
            glowPaint.alpha = (190 * glowLevel).toInt()
            canvas.save()
            canvas.translate(cx, cy); canvas.scale(1.03f, 1.03f); canvas.translate(-cx, -cy)
            canvas.drawPath(path, glowPaint)
            canvas.restore()

            // Solid gradient core.
            val bounds = android.graphics.RectF()
            path.computeBounds(bounds, true)
            corePaint.shader = LinearGradient(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                Color.rgb(139, 124, 255), Color.rgb(102, 88, 245), Shader.TileMode.CLAMP
            )
            corePaint.alpha = (90 + 165 * glowLevel).toInt()
            canvas.drawPath(path, corePaint)

            edgePaint.alpha = (70 * glowLevel).toInt()
            canvas.drawPath(path, edgePaint)
        } else if (country != null) {
            // Idle: faint violet tint so the selected country stays visible.
            corePaint.shader = null
            corePaint.color = Color.rgb(116, 102, 255)
            corePaint.alpha = 46
            canvas.drawPath(pathFor(country), corePaint)
        }

        drawPin(canvas)
    }

    private fun drawPin(canvas: Canvas) {
        val lon = pinLon ?: return
        val lat = pinLat ?: return
        if (lon < LON_MIN || lon > LON_MAX || lat < LAT_MIN || lat > LAT_MAX) return
        val x = xFor(lon)
        val y = yFor(lat)
        val headR = 4.5f * density
        val headY = y - 11f * density

        if (state == STATE_CONNECTED) {
            val maxR = 26f * density
            listOf(pulsePhase, (pulsePhase + 0.5f) % 1f).forEach { phase ->
                ringPaint.alpha = ((1f - phase) * 130 * glowLevel).toInt()
                canvas.drawCircle(x, headY, headR + phase * maxR, ringPaint)
            }
        }
        stemPaint.alpha = (70 + 170 * glowLevel).toInt()
        canvas.drawLine(x, y, x, headY, stemPaint)
        pinPaint.alpha = (140 + 115 * glowLevel).toInt()
        canvas.drawCircle(x, headY, headR, pinPaint)
    }
}
object CountryLocator {
    data class Located(val countryCode: String, val pinLon: Double, val pinLat: Double)

    private data class Entry(
        val keywords: List<String>,
        val code: String,
        val lon: Double,
        val lat: Double
    )

    private fun e(code: String, lon: Double, lat: Double, vararg keywords: String) =
        Entry(keywords.toList(), code, lon, lat)

    // First match wins: cities (precise pins) precede generic country names.
    private val TABLE = listOf(
        e("TR", 28.98, 41.01, "istanbul"),
        e("TR", 32.86, 39.93, "ankara"),
        e("TR", 27.14, 38.42, "izmir"),
        e("TR", 30.71, 36.88, "antalya"),
        e("TR", 32.86, 39.93, "türkiye", "turkiye", "turkey"),
        e("DE", 8.68, 50.11, "frankfurt"),
        e("DE", 13.40, 52.52, "berlin"),
        e("DE", 11.58, 48.14, "munich", "münchen"),
        e("DE", 9.99, 53.55, "hamburg"),
        e("DE", 13.40, 52.52, "germany", "deutschland"),
        e("NL", 4.90, 52.37, "amsterdam"),
        e("NL", 4.47, 51.92, "rotterdam"),
        e("NL", 4.90, 52.37, "netherlands", "nederland", "holland"),
        e("FR", 2.35, 48.86, "paris"),
        e("FR", 5.37, 43.30, "marseille"),
        e("FR", 2.35, 48.86, "france"),
        e("GB", -0.13, 51.51, "london"),
        e("GB", -2.24, 53.48, "manchester"),
        e("GB", -0.13, 51.51, "united kingdom", "england", "great britain"),
        e("CH", 8.54, 47.37, "zurich", "zürich"),
        e("CH", 6.14, 46.20, "geneva", "genève"),
        e("CH", 8.54, 47.37, "switzerland", "schweiz", "suisse"),
        e("SE", 18.07, 59.33, "stockholm"),
        e("SE", 18.07, 59.33, "sweden", "sverige"),
        e("FI", 24.94, 60.17, "helsinki"),
        e("FI", 24.94, 60.17, "finland"),
        e("ES", -3.70, 40.42, "madrid"),
        e("ES", 2.17, 41.39, "barcelona"),
        e("ES", -3.70, 40.42, "spain", "españa", "espana"),
        e("IT", 12.50, 41.90, "rome", "roma"),
        e("IT", 9.19, 45.46, "milan", "milano"),
        e("IT", 12.50, 41.90, "italy", "italia"),
        e("PL", 21.01, 52.23, "warsaw", "warszawa"),
        e("PL", 21.01, 52.23, "poland", "polska"),
        e("AT", 16.37, 48.21, "vienna", "wien"),
        e("AT", 16.37, 48.21, "austria", "österreich", "osterreich"),
        e("GR", 23.73, 37.98, "athens"),
        e("GR", 23.73, 37.98, "greece"),
        e("DK", 12.57, 55.68, "copenhagen"),
        e("DK", 12.57, 55.68, "denmark"),
        e("BE", 4.35, 50.85, "brussels", "bruxelles", "brussel"),
        e("BE", 4.35, 50.85, "belgium"),
        e("NO", 10.75, 59.91, "oslo"),
        e("NO", 10.75, 59.91, "norway"),
        e("PT", -9.14, 38.72, "lisbon"),
        e("PT", -9.14, 38.72, "portugal"),
        e("US", -74.00, 40.71, "new york"),
        e("US", -118.24, 34.05, "los angeles"),
        e("US", -87.62, 41.88, "chicago"),
        e("US", -77.04, 38.91, "united states"),
        e("JP", 139.69, 35.69, "tokyo"),
        e("JP", 139.69, 35.69, "japan"),
        e("SG", 103.82, 1.35, "singapore"),
        e("AU", 151.21, -33.87, "sydney"),
        e("AU", 149.13, -35.28, "australia"),
        e("CA", -79.38, 43.65, "toronto"),
        e("CA", -79.38, 43.65, "canada"),
        e("IN", 72.88, 19.08, "mumbai"),
        e("IN", 77.21, 28.61, "india"),
        e("KR", 126.98, 37.57, "seoul"),
        e("KR", 126.98, 37.57, "korea")
    )

    fun locate(profileName: String?, serverHost: String?): Located? {
        val haystack = lowercaseOrEmpty(profileName) + " " + lowercaseOrEmpty(serverHost)
        if (haystack.isBlank()) return null
        for (entry in TABLE) {
            if (entry.keywords.any { haystack.contains(it) }) {
                return Located(entry.code, entry.lon, entry.lat)
            }
        }
        return null
    }

    private fun lowercaseOrEmpty(value: String?) =
        value?.trim()?.lowercase(Locale.ROOT) ?: ""
}
