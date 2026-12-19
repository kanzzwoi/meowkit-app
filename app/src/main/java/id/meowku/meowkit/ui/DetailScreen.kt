package id.meowku.meowkit.ui

import android.view.LayoutInflater

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import id.meowku.meowkit.R
import id.meowku.meowkit.data.TemplateItem

@Composable
fun DetailScreen(
    item: TemplateItem,
    onBack: () -> Unit,
    onUseTemplate: (TemplateItem) -> Unit
) {
    val context = LocalContext.current
    var playing by remember(item.id) { mutableStateOf(true) }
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

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        MkTopBar(title = "Detail Template", onBack = onBack)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black)
                    .clickable {
                        playing = !playing
                        if (playing) player.play() else player.pause()
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        // Layout XML memaksa surface_type="texture_view";
                        // PlayerView programatik default-nya SurfaceView yang
                        // mengabaikan clip Compose saat resize zoom.
                        (LayoutInflater.from(ctx)
                            .inflate(R.layout.player_texture_view, null) as PlayerView).apply {
                            this.player = player
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            clipChildren = true
                            clipToPadding = true
                            setBackgroundColor(android.graphics.Color.BLACK)
                        }
                    },
                    update = { view ->
                        if (view.player !== player) view.player = player
                        view.useController = false
                        view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        view.clipChildren = true
                        view.clipToPadding = true
                    },
                    onReset = { view ->
                        if (view.player === player) view.player = null
                    },
                    onRelease = { view ->
                        if (view.player === player) view.player = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .aspectRatio(ratio)
                        // Pengaman kedua, radius sama dengan Box pembungkus.
                        .clip(RoundedCornerShape(20.dp))
                )
                if (!playing) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(CircleShape)
                            .background(Color(0x99000000))
                            .padding(horizontal = 20.dp, vertical = 14.dp)
                    ) {
                        Text("▶", color = Color.White, fontSize = 22.sp)
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(10.dp)
                ) {
                    MkBadge("Preview template", dark = true)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                item.title,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = Mk.Ink
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MkBadge(item.appLabel, accent = true)
                MkBadge(item.durationLabel)
                MkBadge("${item.slots} foto")
                if (item.ratio.isNotBlank()) MkBadge(item.ratio)
            }
            Spacer(Modifier.height(14.dp))

            MkCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    InfoRow("Aplikasi asal", item.appLabel)
                    InfoRow("Durasi", "${item.durationS} detik")
                    InfoRow("Jumlah foto", "${item.slots} foto")
                    if (item.width > 0) {
                        InfoRow("Resolusi", "${item.width} × ${item.height}")
                    }
                    if (item.ratio.isNotBlank()) InfoRow("Rasio", item.ratio)
                }
            }
            if (item.appLabel.contains("CapCut", ignoreCase = true)) {
                Spacer(Modifier.height(14.dp))
                MkCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            "Mode CapCut pendekatan",
                            color = Mk.Ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Foto, overlay, keyframe, transisi, dan musik mengikuti " +
                                "data draft template; efek dominan ditiru dengan shader " +
                                "pendekatan Meowkit, bukan mesin CapCut. Sebagian efek " +
                                "khusus (mis. efek wajah, Border Elektrik, Astral, LUT, " +
                                "font asli) bisa berbeda dari preview.",
                            color = Mk.Muted,
                            fontSize = 13.sp
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Text(
                "Ketuk Pakai Template, isi foto di tiap kotak, lalu lihat " +
                    "preview videonya langsung dengan foto kamu sebelum export.",
                fontSize = 13.sp,
                color = Mk.Muted
            )
            Spacer(Modifier.height(20.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Mk.Surface)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            MkButton(text = "Pakai Template") { onUseTemplate(item) }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = Mk.Muted, fontSize = 13.sp)
        Text(value, color = Mk.Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
    }
}
