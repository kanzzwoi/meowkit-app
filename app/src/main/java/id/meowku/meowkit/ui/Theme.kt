package id.meowku.meowkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Bahasa desain Meowkit v0.3.0: bersih dan sederhana untuk HP.
 * Permukaan putih/abu sangat muda, satu aksen, sudut membulat,
 * tanpa bayangan keras dan tanpa blok warna kasar.
 */
object Mk {
    val Bg = Color(0xFFF6F6F8)
    val Surface = Color(0xFFFFFFFF)
    val SurfaceMuted = Color(0xFFEEEEF1)
    val Ink = Color(0xFF16161A)
    val Muted = Color(0xFF6E6E78)
    val Faint = Color(0xFF9A9AA3)
    val Border = Color(0xFFE4E4EA)
    val Accent = Color(0xFF5B5BD6)
    val AccentSoft = Color(0xFFECECFC)
    val Danger = Color(0xFFD64545)
    val DangerSoft = Color(0xFFFDECEC)
    val Success = Color(0xFF1E8E5A)
    val SuccessSoft = Color(0xFFE5F4EC)
    val Radius = 16.dp
}

/** Tombol utama: selalu selebar penuh wadahnya, teks di tengah. */
@Composable
fun MkButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val bg = when {
        !enabled -> Mk.SurfaceMuted
        danger -> Mk.Danger
        else -> Mk.Ink
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Color.White else Mk.Faint,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp
        )
    }
}

/** Tombol sekunder: permukaan putih, garis tipis, selebar penuh. */
@Composable
fun MkSecondaryButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Mk.Surface)
            .border(1.dp, Mk.Border, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Mk.Ink else Mk.Faint,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp
        )
    }
}

@Composable
fun MkCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    var m = modifier
        .clip(RoundedCornerShape(Mk.Radius))
        .background(Mk.Surface)
        .border(1.dp, Mk.Border, RoundedCornerShape(Mk.Radius))
    if (onClick != null) m = m.clickable { onClick() }
    Box(modifier = m) { content() }
}

/** Label kecil berbentuk pil. */
@Composable
fun MkBadge(text: String, dark: Boolean = false, accent: Boolean = false) {
    val bg = when {
        dark -> Color(0xB316161A)
        accent -> Mk.AccentSoft
        else -> Mk.SurfaceMuted
    }
    val fg = when {
        dark -> Color.White
        accent -> Mk.Accent
        else -> Mk.Muted
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = fg)
    }
}

/** Bar atas sederhana: tombol kembali bulat + judul. */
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
                    .clip(CircleShape)
                    .background(Mk.Surface)
                    .border(1.dp, Mk.Border, CircleShape)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", fontSize = 22.sp, color = Mk.Ink, fontWeight = FontWeight.SemiBold)
            }
            Box(Modifier.size(12.dp))
        }
        androidx.compose.foundation.layout.Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = Mk.Ink,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(subtitle, fontSize = 12.sp, color = Mk.Muted, maxLines = 1)
            }
        }
    }
}
