package id.meowku.meowkit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Gaya neo-brutalism ringan, konsisten dengan web Meowkit. */
object Neo {
    val Bg = Color(0xFFFFF8E7)
    val Yellow = Color(0xFFFFD02F)
    val Ink = Color(0xFF111111)
    val White = Color(0xFFFFFFFF)
    val Muted = Color(0xFF5A5548)
    val Red = Color(0xFFFF5A5A)
}

@Composable
fun NeoCard(
    modifier: Modifier = Modifier,
    background: Color = Neo.White,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Box(modifier = modifier.padding(end = 4.dp, bottom = 4.dp)) {
        // bayangan keras khas neo-brutalism
        Box(
            modifier = Modifier
                .matchParentSize()
                .padding(start = 4.dp, top = 4.dp)
                .background(Neo.Ink)
        )
        var inner = Modifier
            .background(background)
            .border(2.dp, Neo.Ink)
        if (onClick != null) inner = inner.clickable { onClick() }
        Box(modifier = inner) { content() }
    }
}

@Composable
fun NeoButton(
    text: String,
    modifier: Modifier = Modifier,
    background: Color = Neo.Yellow,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    NeoCard(
        modifier = modifier,
        background = if (enabled) background else Color(0xFFE8E2D2),
        onClick = if (enabled) onClick else null
    ) {
        Text(
            text = text,
            color = if (enabled) Neo.Ink else Neo.Muted,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        )
    }
}

@Composable
fun NeoBadge(text: String, background: Color = Neo.Yellow) {
    Box(
        modifier = Modifier
            .background(background)
            .border(1.5.dp, Neo.Ink)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(text, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Neo.Ink)
    }
}
