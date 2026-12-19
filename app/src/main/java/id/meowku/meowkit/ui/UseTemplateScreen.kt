package id.meowku.meowkit.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.TemplateRendererProvider

@Composable
fun UseTemplateScreen(item: TemplateItem, onBack: () -> Unit) {
    val slots = item.slots.coerceAtLeast(1)
    var photos by remember(item.id) { mutableStateOf<List<Uri>>(emptyList()) }
    var showExportInfo by remember { mutableStateOf(false) }
    val renderer = TemplateRendererProvider.current

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(slots)
    ) { uris ->
        if (uris.isNotEmpty()) {
            photos = uris.take(slots)
            showExportInfo = false
        }
    }

    BackHandler { onBack() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Neo.Bg)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        NeoButton(text = "← Kembali", background = Neo.White) { onBack() }
        Spacer(Modifier.height(14.dp))

        Text("Pakai Template", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = Neo.Ink)
        Spacer(Modifier.height(4.dp))
        Text(item.title, color = Neo.Muted, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))

        NeoCard(modifier = Modifier.fillMaxWidth(), background = Neo.Yellow) {
            Text(
                "Template ini butuh $slots foto. Pilih dari galeri, urutannya " +
                    "sesuai urutan kamu memilih.",
                color = Neo.Ink,
                fontSize = 14.sp,
                modifier = Modifier.padding(14.dp)
            )
        }
        Spacer(Modifier.height(16.dp))

        // Pratinjau slot foto
        val rows = (slots + 2) / 3
        for (r in 0 until rows) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                for (c in 0 until 3) {
                    val index = r * 3 + c
                    if (index >= slots) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(3f / 4f)
                                .background(Neo.White)
                                .border(2.dp, Neo.Ink),
                            contentAlignment = Alignment.Center
                        ) {
                            val uri = photos.getOrNull(index)
                            if (uri != null) {
                                AsyncImage(
                                    model = uri,
                                    contentDescription = "Foto ${index + 1}",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(4.dp)
                                ) {
                                    NeoBadge("${index + 1}")
                                }
                            } else {
                                Text(
                                    "${index + 1}",
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Neo.Muted
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        Text(
            "Terpilih ${photos.size} dari $slots foto",
            color = Neo.Muted,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(12.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NeoButton(
                text = if (photos.isEmpty()) "Pilih Foto" else "Ganti Foto",
                background = Neo.White
            ) {
                picker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
            if (photos.isNotEmpty()) {
                NeoButton(text = "Hapus", background = Neo.White) {
                    photos = emptyList()
                    showExportInfo = false
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        NeoButton(
            text = "Export Video",
            modifier = Modifier.fillMaxWidth(),
            enabled = photos.size >= slots
        ) {
            // v1: renderer scene belum tersedia, jelaskan dengan jujur.
            showExportInfo = true
        }
        if (photos.size < slots) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Pilih dulu $slots foto untuk lanjut export.",
                color = Neo.Muted,
                fontSize = 12.sp
            )
        }

        if (!renderer.isAvailable) {
            Spacer(Modifier.height(16.dp))
            NeoCard(
                modifier = Modifier.fillMaxWidth(),
                background = if (showExportInfo) Neo.Red else Neo.White
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        "Status export di versi ini",
                        fontWeight = FontWeight.Bold,
                        color = Neo.Ink,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        renderer.unavailableMessage,
                        color = Neo.Ink,
                        fontSize = 13.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
