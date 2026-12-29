package de.blinkt.openvpn.fragments

import android.animation.ValueAnimator
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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

/** The dial is decorative. Only the service can signal a successful connection. */
@Composable
internal fun PowerDial(active: Boolean, online: Boolean, pending: Boolean, enabled: Boolean, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val accent by animateColorAsState(
        if (online) colorResource(R.color.home_success) else colors.primary, label = "dial")
    val fill by animateColorAsState(when {
        !enabled -> colors.surfaceVariant
        online -> colorResource(R.color.home_connected_fill)
        else -> colorResource(R.color.home_start)
    }, label = "power")
    val motion = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()
    Column(horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClick = action)) {
        Box(Modifier.size(176.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                drawCircle(accent.copy(alpha = .09f), radius = size.minDimension * .425f)
                repeat(60) { index ->
                    rotate(index * 6f) {
                        val major = index % 5 == 0
                        drawLine(accent.copy(alpha = if (major) .85f else .28f),
                            Offset(center.x, 2.dp.toPx()),
                            Offset(center.x, (if (major) 10.dp else 6.dp).toPx()),
                            strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
            }
            if (pending && motion)
                CircularProgressIndicator(Modifier.size(146.dp), color = accent, strokeWidth = 3.dp)
            Box(Modifier.size(128.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.home_power), null, Modifier.size(56.dp),
                    tint = if (enabled) colorResource(android.R.color.white) else colors.onSurfaceVariant)
            }
        }
        Text(stringResource(if (active) R.string.mode_disconnect else R.string.mode_connect),
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            color = colors.onSurface, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    }
}
