package id.meowku.meowkit.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.ExportResult
import id.meowku.meowkit.render.RenderPlan
import id.meowku.meowkit.render.RenderSession
import id.meowku.meowkit.render.TemplateRendererProvider
import id.meowku.meowkit.render.formatTimeLabel
import id.meowku.meowkit.render.outputSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Layar editor template: isi foto per kotak slot, preview video langsung
 * memainkan hasil dengan foto user (play/pause, scrubber, musik ikut),
 * lalu Export Video. Preview dan export memakai jalur render yang sama.
 */
@Composable
fun UseTemplateScreen(item: TemplateItem, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val renderer = TemplateRendererProvider.current

    var plan by remember(item.id) { mutableStateOf<RenderPlan?>(null) }
    val slotCount = (plan?.slotCount ?: item.slots).coerceAtLeast(1)
    var photos by remember(item.id) {
        mutableStateOf<List<Uri?>>(List(item.slots.coerceAtLeast(1)) { null })
    }
    var session by remember(item.id) { mutableStateOf<RenderSession?>(null) }
    var preparing by remember(item.id) { mutableStateOf(false) }
    var frameBitmap by remember(item.id) { mutableStateOf<Bitmap?>(null) }
    var playing by remember(item.id) { mutableStateOf(true) }
    var positionUs by remember(item.id) { mutableLongStateOf(0L) }
    var scrubbing by remember(item.id) { mutableStateOf(false) }
    var pendingSlot by remember(item.id) { mutableIntStateOf(-1) }
    var slotMenu by remember(item.id) { mutableIntStateOf(-1) }
    var exporting by remember(item.id) { mutableStateOf(false) }
    var progress by remember(item.id) { mutableIntStateOf(0) }
    var stage by remember(item.id) { mutableStateOf("") }
    var result by remember(item.id) { mutableStateOf<ExportResult?>(null) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var exportJob by remember(item.id) { mutableStateOf<Job?>(null) }

    val durationUs = ((plan?.durationS ?: item.durationS) * 1_000_000).toLong()
        .coerceAtLeast(1_000_000L)
    val filledCount = photos.count { it != null }
    val allFilled = filledCount >= slotCount

    // Musik template untuk preview.
    val musicPlayer = remember(item.id) { ExoPlayer.Builder(context).build() }
    DisposableEffect(musicPlayer) {
        onDispose { musicPlayer.release() }
    }
    LaunchedEffect(plan?.audioUrl) {
        val url = plan?.audioUrl
        if (url != null) {
            try {
                musicPlayer.setMediaItem(MediaItem.fromUri(url))
                musicPlayer.prepare()
            } catch (e: Exception) {
                // Musik preview gagal bukan alasan editor berhenti.
            }
        }
    }

    LaunchedEffect(item.id) {
        plan = renderer.loadPlan(item)
    }

    // Sesuaikan jumlah kotak slot dengan rencana render.
    LaunchedEffect(slotCount) {
        if (photos.size != slotCount) {
            photos = List(slotCount) { photos.getOrNull(it) }
        }
    }

    // Siapkan ulang sesi render tiap foto berubah.
    LaunchedEffect(plan, photos) {
        val currentPlan = plan ?: return@LaunchedEffect
        if (photos.size != currentPlan.slotCount) return@LaunchedEffect
        preparing = true
        delay(250)
        val old = session
        session = null
        old?.release()
        try {
            session = renderer.prepareSession(
                context.applicationContext, item, currentPlan, photos
            )
            result = null
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = "Preview gagal disiapkan: ${e.message ?: "kesalahan tidak dikenal"}"
        } finally {
            preparing = false
        }
    }

    DisposableEffect(item.id) {
        onDispose {
            val s = session
            session = null
            if (s != null) {
                // Scope komposisi ikut mati saat layar ditutup, jadi
                // pelepasan sesi memakai scope lepas.
                kotlinx.coroutines.CoroutineScope(
                    kotlinx.coroutines.Dispatchers.Default
                ).launch { s.release() }
            }
        }
    }

    fun syncMusic(posUs: Long, forceSeek: Boolean = false) {
        val currentPlan = plan ?: return
        if (currentPlan.audioUrl == null) return
        val targetMs = (currentPlan.audioStartS * 1000).toLong() + posUs / 1000
        try {
            if (forceSeek || kotlin.math.abs(musicPlayer.currentPosition - targetMs) > 600) {
                musicPlayer.seekTo(targetMs)
            }
            if (playing && !scrubbing) musicPlayer.play() else musicPlayer.pause()
        } catch (e: Exception) {
            // Abaikan: sinkron musik bersifat usaha terbaik.
        }
    }

    // Loop preview: posisi mengikuti jam dinding, frame yang lambat
    // dirender dilewati supaya tetap real-time di HP.
    LaunchedEffect(session, playing, scrubbing) {
        val currentSession = session ?: return@LaunchedEffect
        if (!playing || scrubbing || exporting) {
            try {
                frameBitmap = currentSession.renderPreviewFrame(positionUs)
            } catch (e: Exception) {
                // Frame preview gagal sesekali tidak menghentikan editor.
            }
            syncMusic(positionUs)
            return@LaunchedEffect
        }
        var startPos = positionUs
        var startNanos = System.nanoTime()
        syncMusic(startPos, forceSeek = true)
        while (true) {
            val elapsedUs = (System.nanoTime() - startNanos) / 1000
            var pos = startPos + elapsedUs
            if (pos >= durationUs) {
                pos %= durationUs
                startPos = pos
                startNanos = System.nanoTime()
                syncMusic(pos, forceSeek = true)
            }
            positionUs = pos
            try {
                frameBitmap = currentSession.renderPreviewFrame(pos)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(100)
            }
        }
    }

    val singlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val slot = pendingSlot
        if (uri != null && slot in photos.indices) {
            photos = photos.toMutableList().also { it[slot] = uri }
        }
        pendingSlot = -1
    }
    val multiPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(slotCount.coerceAtLeast(2))
    ) { uris ->
        if (uris.isNotEmpty()) {
            photos = List(slotCount) { uris.getOrNull(it) }
        }
    }

    BackHandler {
        if (exporting) exportJob?.cancel() else onBack()
    }

    val ratio = if ((plan?.width ?: item.width) > 0 && (plan?.height ?: item.height) > 0) {
        ((plan?.width ?: item.width).toFloat() / (plan?.height ?: item.height).toFloat())
            .coerceIn(0.45f, 1.8f)
    } else {
        9f / 16f
    }

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        MkTopBar(
            title = "Editor Template",
            subtitle = item.title,
            onBack = if (exporting) null else onBack
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            // ---- Preview video dengan foto user ----
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black)
            ) {
                val bmp = frameBitmap
                if (bmp != null) {
                    AndroidView(
                        factory = { ctx ->
                            ImageView(ctx).apply {
                                scaleType = ImageView.ScaleType.FIT_XY
                                setBackgroundColor(android.graphics.Color.BLACK)
                            }
                        },
                        update = { it.setImageBitmap(bmp) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 500.dp)
                            .aspectRatio(ratio)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 500.dp)
                            .aspectRatio(ratio),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = Color.White)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                if (plan == null) "Membaca info template…"
                                else "Menyiapkan preview…",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }
                    }
                }
                if (preparing && bmp != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                    ) {
                        MkBadge("Memperbarui preview…", dark = true)
                    }
                }
                if (!allFilled) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp)
                    ) {
                        MkBadge(
                            "Preview penanda: ${slotCount - filledCount} slot kosong",
                            dark = true
                        )
                    }
                }
            }

            // ---- Kontrol preview: play/pause + scrubber + waktu ----
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Mk.Ink)
                        .clickable(enabled = session != null && !exporting) {
                            playing = !playing
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (playing) "❚❚" else "▶",
                        color = Color.White,
                        fontSize = if (playing) 13.sp else 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Slider(
                    value = (positionUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { value ->
                        scrubbing = true
                        positionUs = (value * durationUs).toLong()
                    },
                    onValueChangeFinished = {
                        scrubbing = false
                        syncMusic(positionUs, forceSeek = true)
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Mk.Accent,
                        activeTrackColor = Mk.Accent,
                        inactiveTrackColor = Mk.Border
                    ),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(
                    "${formatTimeLabel(positionUs / 1_000_000.0)} / " +
                        formatTimeLabel(durationUs / 1_000_000.0),
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }
            if (plan?.audioUrl == null && plan != null) {
                Text(
                    "Template ini tanpa musik yang bisa diambil.",
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }

            Spacer(Modifier.height(18.dp))

            // ---- Slot foto per kotak ----
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Foto kamu",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Mk.Ink
                )
                Text(
                    "$filledCount dari $slotCount terisi",
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Ketuk tiap kotak untuk memilih, mengganti, atau menghapus " +
                    "foto slot itu saja.",
                fontSize = 12.sp,
                color = Mk.Muted
            )
            Spacer(Modifier.height(10.dp))

            val rows = (slotCount + 2) / 3
            for (r in 0 until rows) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    for (c in 0 until 3) {
                        val index = r * 3 + c
                        if (index >= slotCount) {
                            Spacer(Modifier.weight(1f))
                        } else {
                            SlotBox(
                                index = index,
                                uri = photos.getOrNull(index),
                                enabled = !exporting,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (photos.getOrNull(index) == null) {
                                    pendingSlot = index
                                    singlePicker.launch(
                                        PickVisualMediaRequest(
                                            ActivityResultContracts.PickVisualMedia.ImageOnly
                                        )
                                    )
                                } else {
                                    slotMenu = index
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (slotCount > 1) {
                MkSecondaryButton(
                    text = "Pilih semua sekaligus",
                    enabled = !exporting
                ) {
                    multiPicker.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                }
                Spacer(Modifier.height(14.dp))
            }

            PlanCard(plan, session)

            val done = result
            if (done != null && !exporting) {
                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Mk.Radius))
                        .background(Mk.SuccessSoft)
                        .padding(14.dp)
                ) {
                    Column {
                        Text(
                            "Video jadi!",
                            fontWeight = FontWeight.Bold,
                            color = Mk.Ink,
                            fontSize = 16.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Tersimpan di galeri folder Movies/Meowkit " +
                                "(${done.displayName})." +
                                if (done.audioIncluded) " Musik template ikut."
                                else " Tanpa musik.",
                            color = Mk.Ink,
                            fontSize = 13.sp
                        )
                        for (note in done.notes) {
                            Spacer(Modifier.height(4.dp))
                            Text("• $note", color = Mk.Muted, fontSize = 12.sp)
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(modifier = Modifier.weight(1f)) {
                                MkSecondaryButton(text = "Buka Video") {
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
                            }
                            Box(modifier = Modifier.weight(1f)) {
                                MkSecondaryButton(text = "Bagikan") {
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
            }

            val errorText = error
            if (errorText != null && !exporting) {
                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Mk.Radius))
                        .background(Mk.DangerSoft)
                        .padding(14.dp)
                ) {
                    Text(errorText, color = Mk.Ink, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        // ---- Export (selalu selebar penuh, menempel di bawah) ----
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Mk.Surface)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            if (exporting) {
                Text(
                    stage,
                    color = Mk.Ink,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0, 100) / 100f },
                    color = Mk.Accent,
                    trackColor = Mk.SurfaceMuted,
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
                Spacer(Modifier.height(6.dp))
                Text("$progress%", color = Mk.Muted, fontSize = 12.sp)
                Spacer(Modifier.height(10.dp))
                MkButton(text = "Batalkan Export", danger = true) {
                    exportJob?.cancel()
                }
            } else {
                MkButton(
                    text = "Export Video",
                    enabled = allFilled && session != null && !preparing
                ) {
                    val currentSession = session ?: return@MkButton
                    playing = false
                    try {
                        musicPlayer.pause()
                    } catch (e: Exception) {
                        // Abaikan.
                    }
                    exporting = true
                    progress = 0
                    stage = "Memulai export…"
                    result = null
                    error = null
                    exportJob = scope.launch {
                        try {
                            result = renderer.export(
                                context.applicationContext, currentSession
                            ) { percent, label ->
                                progress = percent
                                stage = label
                            }
                        } catch (e: CancellationException) {
                            error = "Export dibatalkan. Video belum tersimpan."
                        } catch (e: Exception) {
                            error = "Export gagal: " +
                                "${e.message ?: "kesalahan tidak dikenal"}. " +
                                "Coba lagi, atau pilih foto lain kalau fotonya bermasalah."
                        } finally {
                            exporting = false
                        }
                    }
                }
                if (!allFilled) {
                    Spacer(Modifier.height(8.dp))
                    val missing = photos.indices
                        .filter { photos[it] == null }
                        .joinToString(", ") { "Foto ${it + 1}" }
                    Text(
                        "Isi dulu semua kotak untuk export. Masih kosong: $missing.",
                        color = Mk.Muted,
                        fontSize = 12.sp
                    )
                } else if (preparing || session == null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Menyiapkan preview dan efek template…",
                        color = Mk.Muted,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }

    // Menu slot terisi: ganti / hapus slot itu saja.
    if (slotMenu >= 0) {
        val index = slotMenu
        AlertDialog(
            onDismissRequest = { slotMenu = -1 },
            title = { Text("Foto ${index + 1}") },
            text = { Text("Mau diapakan foto di kotak ini?") },
            confirmButton = {
                TextButton(onClick = {
                    slotMenu = -1
                    pendingSlot = index
                    singlePicker.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.ImageOnly
                        )
                    )
                }) { Text("Ganti foto") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        photos = photos.toMutableList().also { it[index] = null }
                        slotMenu = -1
                    }) { Text("Hapus", color = Mk.Danger) }
                    TextButton(onClick = { slotMenu = -1 }) { Text("Batal") }
                }
            }
        )
    }
}

@Composable
private fun SlotBox(
    index: Int,
    uri: Uri?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(14.dp))
            .background(if (uri == null) Mk.Surface else Mk.SurfaceMuted)
            .border(
                width = if (uri == null) 1.5.dp else 1.dp,
                color = if (uri == null) Mk.Border else Mk.SurfaceMuted,
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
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
                    .padding(6.dp)
            ) {
                MkBadge("${index + 1}", dark = true)
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("+", fontSize = 26.sp, color = Mk.Accent, fontWeight = FontWeight.Bold)
                Text(
                    "Foto ${index + 1}",
                    fontSize = 12.sp,
                    color = Mk.Muted,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Kartu jujur: mode render, efek yang didukung, dan yang belum. */
@Composable
private fun PlanCard(plan: RenderPlan?, session: RenderSession?) {
    MkCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            if (plan == null) {
                Text("Membaca info template…", color = Mk.Muted, fontSize = 13.sp)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MkBadge(plan.modeLabel, accent = true)
                    val (outW, outH) = outputSize(plan.width, plan.height)
                    MkBadge("$outW×$outH")
                    MkBadge(formatTimeLabel(plan.durationS))
                    MkBadge(if (plan.audioUrl != null) "Ada musik" else "Tanpa musik")
                }
                Spacer(Modifier.height(8.dp))
                Text(plan.modeDescription, color = Mk.Ink, fontSize = 13.sp)
                if (plan.supportedEffects.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Efek template yang ikut dirender (${plan.supportedEffects.size}):",
                        fontWeight = FontWeight.SemiBold,
                        color = Mk.Ink,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        plan.supportedEffects.joinToString(", "),
                        color = Mk.Muted,
                        fontSize = 12.sp
                    )
                }
                val unsupported = plan.unsupported + (session?.notes ?: emptyList()) +
                    (session?.runtimeNotes() ?: emptyList())
                if (unsupported.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Belum ikut / catatan:",
                        fontWeight = FontWeight.SemiBold,
                        color = Mk.Ink,
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        unsupported.distinct().joinToString("\n") { "• $it" },
                        color = Mk.Muted,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}
