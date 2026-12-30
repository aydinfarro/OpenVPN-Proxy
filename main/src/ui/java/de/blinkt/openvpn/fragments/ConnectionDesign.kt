package de.blinkt.openvpn.fragments

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.graphics.RectF
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.PathParser
import kotlinx.coroutines.*
import de.blinkt.openvpn.R

@Composable
internal fun ConnectionTheme(content: @Composable () -> Unit) {
    val base = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    val accent = colorResource(R.color.home_blue)
    val ink = colorResource(R.color.home_ink)
    val surface = colorResource(R.color.home_surface)
    MaterialTheme(colorScheme = base.copy(
        primary = accent, onPrimary = surface, secondary = accent, onSecondary = surface,
        secondaryContainer = colorResource(R.color.home_halo), onSecondaryContainer = accent,
        surface = surface, onSurface = ink, background = colorResource(R.color.home_canvas),
        onBackground = ink, onSurfaceVariant = colorResource(R.color.home_secondary),
        surfaceVariant = colorResource(R.color.home_track), outlineVariant = colorResource(R.color.home_divider),
        error = colorResource(R.color.home_danger)
    )) { CompositionLocalProvider(LocalContentColor provides ink, content = content) }
}

private data class Region(val code: String, val path: Path, val bounds: RectF)

// Natural Earth 1:110m. Profile titles provide hints only, never device coordinates.
private object Atlas {
    @Volatile private var cached: List<Region>? = null
    @Synchronized fun load(resources: android.content.res.Resources): List<Region> {
        cached?.let { return it }
        return resources.openRawResource(R.raw.countries).bufferedReader().useLines { lines ->
            lines.map { line ->
                val path = requireNotNull(PathParser.createPathFromPathData(line.substringAfter(' ')))
                val bounds = RectF()
                path.computeBounds(bounds, true)
                Region(line.substringBefore(' '), path.asComposePath(), bounds)
            }.toList()
        }.also { cached = it }
    }
}

@Composable
internal fun ProfileMap(name: String?) {
    val resources = LocalContext.current.resources
    val regions by produceState(emptyList<Region>()) {
        value = withContext(Dispatchers.IO) { Atlas.load(resources) }
    }
    val pinColor = colorResource(android.R.color.white)
    val code = remember(name) { name?.let(Servers::country) }
    val focus = remember(regions, code) {
        regions.filter { it.code == code }.maxByOrNull { it.bounds.width() * it.bounds.height() }?.bounds
    }
    val colors = MaterialTheme.colorScheme
    val glow = colorResource(R.color.home_glow)
    Canvas(Modifier.fillMaxWidth().height(156.dp)) {
        val zoom = if (focus == null) size.width / 3600f else minOf(
            size.width * .42f / focus.width(), size.height * .57f / focus.height(), 4.dp.toPx())
        val x = center.x - (focus?.centerX() ?: 0f) * zoom
        val y = center.y - (focus?.centerY() ?: -180f) * zoom
        clipRect {
            withTransform({ translate(x, y); scale(zoom, zoom, Offset.Zero) }) {
                for ((country, path, bounds) in regions) {
                    if (bounds.right * zoom + x < 0 || bounds.left * zoom + x > size.width ||
                        bounds.bottom * zoom + y < 0 || bounds.top * zoom + y > size.height) continue
                    drawPath(path, if (country == code) glow else colors.surfaceVariant.copy(alpha = .65f))
                    drawPath(path, colors.background, style = Stroke(.85.dp.toPx() / zoom))
                }
            }
            if (focus != null) {
                val pin = center - Offset(0f, 19.dp.toPx())
                drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = .38f), Color.Transparent),
                    center, 76.dp.toPx()), 76.dp.toPx())
                drawLine(pinColor, pin, center, 1.5.dp.toPx(), StrokeCap.Round)
                drawCircle(pinColor, 4.dp.toPx(), pin)
            }
            val bg = colors.background
            drawRect(Brush.verticalGradient(listOf(bg, Color.Transparent, Color.Transparent, bg)))
            drawRect(Brush.horizontalGradient(listOf(bg, Color.Transparent, Color.Transparent, bg)))
        }
    }
}

@Composable
internal fun RowScope.SpeedGauge(label: Int, bytes: Long) {
    val mbps = bytes.coerceAtLeast(0) / 125000.0
    val colors = MaterialTheme.colorScheme
    val glow = colorResource(R.color.home_glow)
    Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, colors.outlineVariant)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(label), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            Canvas(Modifier.padding(vertical = 8.dp).size(92.dp, 44.dp)) {
                val line = 8.dp.toPx()
                val arc = Size(size.width - line, (size.height - line) * 2)
                val origin = Offset(line / 2, line / 2)
                val stroke = Stroke(line, cap = StrokeCap.Round)
                drawArc(colors.surfaceVariant, 180f, 180f, false, origin, arc, style = stroke)
                // A soft scale keeps low speeds visible without claiming a measured maximum.
                if (mbps > 0) drawArc(glow, 180f, (180 * mbps / (mbps + 20)).toFloat(),
                    false, origin, arc, style = stroke)
            }
            val value = String.format(if (mbps > 0.0 && mbps < 10) "%.2f" else "%.0f", mbps)
            Text(stringResource(R.string.speed_mbps, value), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold)
        }
    }
}
