package id.meowku.meowkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Identitas Meowkit: neo-brutalism kuning khas Meowsic/Meowkit.
 * Latar krem, permukaan putih, kuning tegas, border hitam 2dp,
 * bayangan offset hitam yang rapi (bukan blok hitam sisa layout).
 */
object Mk {
    val Bg = Color(0xFFFFF6DE)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceMuted = Color(0xFFFFEFC4)
    val Ink = Color(0xFF141414)
    val Muted = Color(0xFF5C5747)
    val Faint = Color(0xFF9A937C)
    val Border = Color(0xFF141414)
    val Accent = Color(0xFFFFC800)
    val AccentSoft = Color(0xFFFFE58A)
    val Danger = Color(0xFFD64545)
    val DangerSoft = Color(0xFFFDECEC)
    val Success = Color(0xFF1E8E5A)
    val SuccessSoft = Color(0xFFE5F4EC)
    val Radius = 14.dp
}

/** Wadah bayangan offset neo-brutalism: bayangan hitam bergeser 4dp. */
@Composable
fun MkShadowBox(
    modifier: Modifier = Modifier,
    radius: androidx.compose.ui.unit.Dp = Mk.Radius,
    content: @Composable () -> Unit
) {
    Box(modifier = modifier.padding(end = 4.dp, bottom = 4.dp)) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .offset(x = 4.dp, y = 4.dp)
                .clip(RoundedCornerShape(radius))
                .background(Mk.Ink)
        )
        content()
    }
}

/** Tombol utama kuning: selebar penuh wadahnya, teks di tengah. */
@Composable
fun MkButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        !enabled -> Color(0xFFE8E2D2)
        danger -> Mk.Danger
        else -> Mk.Accent
    }
    MkShadowBox(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(Mk.Radius))
                .background(bg)
                .border(2.dp, Mk.Ink, RoundedCornerShape(Mk.Radius))
                .clickable(enabled = enabled) { onClick() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = if (!enabled) Mk.Faint else if (danger) Color.White else Mk.Ink,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp
            )
        }
    }
}

/** Tombol sekunder putih border hitam, selebar penuh. */
@Composable
fun MkSecondaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    MkShadowBox(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(Mk.Radius))
                .background(Mk.Surface)
                .border(2.dp, Mk.Ink, RoundedCornerShape(Mk.Radius))
                .clickable(enabled = enabled) { onClick() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                color = if (enabled) Mk.Ink else Mk.Faint,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
fun MkCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    MkShadowBox(modifier = modifier) {
        var m = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Mk.Radius))
            .background(Mk.Surface)
            .border(2.dp, Mk.Ink, RoundedCornerShape(Mk.Radius))
        if (onClick != null) m = m.clickable { onClick() }
        Box(modifier = m) { content() }
    }
}

/** Label kecil kuning border hitam. */
@Composable
fun MkBadge(text: String, dark: Boolean = false, accent: Boolean = false) {
    val bg = when {
        dark -> Mk.Ink
        accent -> Mk.Accent
        else -> Mk.Surface
    }
    val fg = if (dark) Mk.Accent else Mk.Ink
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.5.dp, Mk.Ink, RoundedCornerShape(999.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = fg)
    }
}

/** Bar atas: tombol kembali kotak kuning + judul. */
@Composable
fun MkTopBar(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Mk.Accent)
                    .border(2.dp, Mk.Ink, RoundedCornerShape(10.dp))
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", fontSize = 22.sp, color = Mk.Ink, fontWeight = FontWeight.Bold)
            }
            Box(Modifier.size(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = Mk.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(subtitle, fontSize = 12.sp, color = Mk.Muted, maxLines = 1)
            }
        }
    }
}
