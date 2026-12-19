package id.meowku.meowkit.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import id.meowku.meowkit.data.TemplateItem

@Composable
fun DetailScreen(
    item: TemplateItem,
    onBack: () -> Unit,
    onUseTemplate: (TemplateItem) -> Unit
) {
    val context = LocalContext.current
    val player = remember(item.id) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(item.previewUrl))
            repeatMode = ExoPlayer.REPEAT_MODE_ONE
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    BackHandler { onBack() }

    val ratio = if (item.width > 0 && item.height > 0) {
        (item.width.toFloat() / item.height.toFloat()).coerceIn(0.45f, 1.8f)
    } else {
        9f / 16f
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Neo.Bg)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        NeoButton(text = "← Kembali", background = Neo.White) { onBack() }
        Spacer(Modifier.height(14.dp))

        NeoCard(modifier = Modifier.fillMaxWidth()) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(ratio)
                    .background(Color.Black)
            )
        }

        Spacer(Modifier.height(16.dp))
        Text(item.title, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Neo.Ink)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            NeoBadge(item.appLabel)
            NeoBadge(item.durationLabel, Neo.White)
            NeoBadge("${item.slots} foto", Neo.White)
            if (item.ratio.isNotBlank()) NeoBadge(item.ratio, Neo.White)
        }
        Spacer(Modifier.height(14.dp))

        NeoCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                InfoRow("Aplikasi asal", item.appLabel)
                InfoRow("Durasi", "${item.durationS} detik")
                InfoRow("Jumlah foto", "${item.slots} foto")
                if (item.width > 0) InfoRow("Resolusi", "${item.width} × ${item.height}")
                if (item.ratio.isNotBlank()) InfoRow("Rasio", item.ratio)
            }
        }

        Spacer(Modifier.height(18.dp))
        NeoButton(
            text = "Pakai Template",
            modifier = Modifier.fillMaxWidth()
        ) { onUseTemplate(item) }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = Neo.Muted, fontSize = 13.sp)
        Text(value, color = Neo.Ink, fontWeight = FontWeight.Bold, fontSize = 13.sp)
    }
}
