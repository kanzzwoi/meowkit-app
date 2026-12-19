package id.meowku.meowkit.ui

import android.content.ActivityNotFoundException
import android.content.Intent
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.ExportResult
import id.meowku.meowkit.render.RenderPlan
import id.meowku.meowkit.render.TemplateRendererProvider
import id.meowku.meowkit.render.outputSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun UseTemplateScreen(item: TemplateItem, onBack: () -> Unit) {
    val slots = item.slots.coerceAtLeast(1)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val renderer = TemplateRendererProvider.current

    var photos by remember(item.id) { mutableStateOf<List<Uri>>(emptyList()) }
    var plan by remember(item.id) { mutableStateOf<RenderPlan?>(null) }
    var exporting by remember(item.id) { mutableStateOf(false) }
    var progress by remember(item.id) { mutableIntStateOf(0) }
    var stage by remember(item.id) { mutableStateOf("") }
    var result by remember(item.id) { mutableStateOf<ExportResult?>(null) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var exportJob by remember(item.id) { mutableStateOf<Job?>(null) }

    LaunchedEffect(item.id) {
        plan = renderer.loadPlan(item)
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(slots)
    ) { uris ->
        if (uris.isNotEmpty()) {
            photos = uris.take(slots)
            result = null
            error = null
        }
    }

    BackHandler {
        if (exporting) {
            exportJob?.cancel()
        } else {
            onBack()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Neo.Bg)
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        NeoButton(text = "← Kembali", background = Neo.White, enabled = !exporting) { onBack() }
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
                background = Neo.White,
                enabled = !exporting
            ) {
                picker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
            if (photos.isNotEmpty()) {
                NeoButton(text = "Hapus", background = Neo.White, enabled = !exporting) {
                    photos = emptyList()
                    result = null
                    error = null
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        PlanCard(plan)

        Spacer(Modifier.height(20.dp))
        if (exporting) {
            Text(stage, color = Neo.Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp)
                    .background(Neo.White)
                    .border(2.dp, Neo.Ink)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.coerceIn(0, 100) / 100f)
                        .background(Neo.Yellow)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text("$progress%", color = Neo.Muted, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            NeoButton(text = "Batalkan Export", background = Neo.Red) {
                exportJob?.cancel()
            }
        } else {
            NeoButton(
                text = "Export Video",
                modifier = Modifier.fillMaxWidth(),
                enabled = photos.size >= slots && plan != null
            ) {
                val currentPlan = plan ?: return@NeoButton
                exporting = true
                progress = 0
                stage = "Memulai export…"
                result = null
                error = null
                exportJob = scope.launch {
                    try {
                        result = renderer.export(
                            context.applicationContext, item, currentPlan, photos
                        ) { percent, label ->
                            progress = percent
                            stage = label
                        }
                    } catch (e: CancellationException) {
                        error = "Export dibatalkan. Video belum tersimpan."
                    } catch (e: Exception) {
                        error = "Export gagal: ${e.message ?: "kesalahan tidak dikenal"}. " +
                            "Coba lagi, atau pilih foto lain kalau fotonya yang bermasalah."
                    } finally {
                        exporting = false
                    }
                }
            }
            if (photos.size < slots) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Pilih dulu $slots foto untuk lanjut export.",
                    color = Neo.Muted,
                    fontSize = 12.sp
                )
            } else if (plan == null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Menyiapkan info template…",
                    color = Neo.Muted,
                    fontSize = 12.sp
                )
            }
        }

        val done = result
        if (done != null && !exporting) {
            Spacer(Modifier.height(16.dp))
            NeoCard(modifier = Modifier.fillMaxWidth(), background = Neo.Yellow) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        "Video jadi! 🎉",
                        fontWeight = FontWeight.ExtraBold,
                        color = Neo.Ink,
                        fontSize = 16.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Tersimpan di galeri folder Movies/Meowkit " +
                            "(${done.displayName})." +
                            if (done.audioIncluded) " Musik template ikut." else " Tanpa musik.",
                        color = Neo.Ink,
                        fontSize = 13.sp
                    )
                    for (note in done.notes) {
                        Spacer(Modifier.height(4.dp))
                        Text("• $note", color = Neo.Ink, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        NeoButton(text = "Buka Video", background = Neo.White) {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(done.uri, "video/mp4")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(intent)
                            } catch (e: ActivityNotFoundException) {
                                error = "Tidak ada aplikasi pemutar video di HP ini. " +
                                    "Buka dari galeri folder Movies/Meowkit."
                            }
                        }
                        NeoButton(text = "Bagikan", background = Neo.White) {
                            try {
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "video/mp4"
                                    putExtra(Intent.EXTRA_STREAM, done.uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(intent, "Bagikan video")
                                )
                            } catch (e: ActivityNotFoundException) {
                                error = "Tidak ada aplikasi untuk membagikan video."
                            }
                        }
                    }
                }
            }
        }

        val errorText = error
        if (errorText != null && !exporting) {
            Spacer(Modifier.height(16.dp))
            NeoCard(modifier = Modifier.fillMaxWidth(), background = Neo.Red) {
                Text(
                    errorText,
                    color = Neo.Ink,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Kartu jujur sebelum export: mode render + yang belum didukung. */
@Composable
private fun PlanCard(plan: RenderPlan?) {
    NeoCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            if (plan == null) {
                Text(
                    "Membaca info template…",
                    color = Neo.Muted,
                    fontSize = 13.sp
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NeoBadge(plan.modeLabel)
                    val (outW, outH) = outputSize(plan.width, plan.height)
                    NeoBadge("$outW×$outH", Neo.White)
                    NeoBadge("${plan.durationS.toInt()} dtk", Neo.White)
                    NeoBadge(
                        if (plan.audioUrl != null) "Ada musik" else "Tanpa musik",
                        Neo.White
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(plan.modeDescription, color = Neo.Ink, fontSize = 13.sp)
                if (plan.unsupported.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Belum ikut dirender di versi ini:",
                        fontWeight = FontWeight.Bold,
                        color = Neo.Ink,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        plan.unsupported.joinToString("\n") { "• $it" },
                        color = Neo.Muted,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
