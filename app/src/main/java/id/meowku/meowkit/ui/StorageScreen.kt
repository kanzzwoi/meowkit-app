package id.meowku.meowkit.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.view.LayoutInflater
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import id.meowku.meowkit.R
import id.meowku.meowkit.render.RenderStatus
import id.meowku.meowkit.render.VideoExporter
import id.meowku.meowkit.render.fittedCanvasSize
import id.meowku.meowkit.render.formatTimeLabel
import id.meowku.meowkit.render.storageVideoHeightDp
import id.meowku.meowkit.render.queuePosition
import id.meowku.meowkit.render.storageRemainingLabel
import id.meowku.meowkit.storage.RenderJobRecord
import id.meowku.meowkit.storage.RenderService
import id.meowku.meowkit.storage.RenderStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tab Storage: antrean + hasil render.
 * Video selesai TIDAK otomatis masuk galeri; tersimpan di sini 24 jam
 * dari selesai lalu terhapus otomatis. Ketuk video untuk preview,
 * lalu simpan ke galeri / bagikan bila mau permanen.
 */
@Composable
fun StorageScreen(openJobId: String? = null, onOpenJobConsumed: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        RenderStore.init(context)
        RenderStore.reconcileAndCleanup(context)
        RenderService.scheduleCleanupAlarm(context)
        if (RenderStore.jobs.value.any { it.status == RenderStatus.QUEUED }) {
            RenderService.start(context)
        }
    }
    val jobs by RenderStore.jobs.collectAsState()
    var selectedId by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            nowMs = System.currentTimeMillis()
            RenderStore.reconcileAndCleanup(context)
        }
    }
    LaunchedEffect(openJobId, jobs) {
        if (openJobId != null && jobs.any { it.id == openJobId }) {
            selectedId = openJobId
            onOpenJobConsumed()
        }
    }

    val sorted = jobs.sortedWith(
        compareBy<RenderJobRecord> {
            when (it.status) {
                RenderStatus.RUNNING -> 0
                RenderStatus.QUEUED -> 1
                else -> 2
            }
        }.thenBy { it.createdAtMs }
            .thenByDescending { it.finishedAtMs }
    )
    val selected = jobs.firstOrNull { it.id == selectedId }

    Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.meowkit_logo),
                    contentDescription = "Logo Meowkit",
                    modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp))
                )
                Spacer(Modifier.size(8.dp))
                Column {
                    Text(
                        "Storage",
                        fontSize = 21.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                    )
                    Text(
                        "Antrean & hasil render kamu",
                        fontSize = 12.sp, color = Mk.Muted
                    )
                }
            }

            MkCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Video selesai tersimpan di sini selama 24 jam, lalu terhapus " +
                            "otomatis. Video tidak otomatis masuk galeri — ketuk video " +
                            "untuk preview, lalu Simpan ke galeri atau Bagikan sebelum " +
                            "24 jam kalau mau permanen.",
                        fontSize = 13.sp, color = Mk.Ink
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Render berjalan satu per satu di latar belakang; menghapus " +
                            "aplikasi dari recent apps tidak menghentikannya. Force stop " +
                            "dari Pengaturan tetap menghentikan render (batas Android) — " +
                            "rendernya tercatat Terhenti di sini dan bisa dicoba lagi.",
                        fontSize = 12.sp, color = Mk.Muted
                    )
                }
            }
            Spacer(Modifier.height(12.dp))

            if (message != null) {
                Text(
                    message!!,
                    fontSize = 13.sp, color = Mk.Danger, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            if (sorted.isEmpty()) {
                Box(
                    Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "Belum ada video",
                            fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Export template dari tab Template, hasilnya muncul di sini.",
                            fontSize = 13.sp, color = Mk.Muted
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp, end = 16.dp, bottom = 20.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(sorted, key = { it.id }) { job ->
                        StorageRow(
                            job = job,
                            queuePos = queuePosition(
                                jobs.map { it.status },
                                jobs.map { it.createdAtMs },
                                jobs.indexOf(job)
                            ),
                            nowMs = nowMs,
                            onClick = { selectedId = job.id }
                        )
                    }
                }
            }
        }

        if (selected != null) {
            StorageDetail(
                job = selected,
                nowMs = nowMs,
                onBack = { selectedId = null },
                onMessage = { message = it },
                onDeleted = { selectedId = null },
                scope = scope
            )
        }
    }
}

@Composable
private fun StorageRow(
    job: RenderJobRecord,
    queuePos: Int,
    nowMs: Long,
    onClick: () -> Unit
) {
    MkCard(onClick = onClick) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(width = 54.dp, height = 72.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Mk.SurfaceMuted)
                    .border(2.dp, Mk.Ink, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                if (job.thumbPath.isNotBlank() && File(job.thumbPath).exists()) {
                    AsyncImage(
                        model = File(job.thumbPath),
                        contentDescription = job.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        when (job.status) {
                            RenderStatus.RUNNING -> "${job.progress}%"
                            RenderStatus.QUEUED -> "Antre"
                            RenderStatus.FAILED, RenderStatus.INTERRUPTED -> "!"
                            RenderStatus.DONE -> "▶"
                        },
                        fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                    )
                }
            }
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    job.title,
                    fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Mk.Ink,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    statusLine(job, queuePos, nowMs),
                    fontSize = 12.sp,
                    color = when (job.status) {
                        RenderStatus.FAILED, RenderStatus.INTERRUPTED -> Mk.Danger
                        RenderStatus.DONE -> Mk.Success
                        else -> Mk.Muted
                    },
                    fontWeight = FontWeight.SemiBold
                )
                if (job.status == RenderStatus.RUNNING) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { job.progress.coerceIn(0, 100) / 100f },
                        color = Mk.Accent,
                        trackColor = Mk.SurfaceMuted,
                        modifier = Modifier.fillMaxWidth().height(8.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .border(1.5.dp, Mk.Ink, RoundedCornerShape(999.dp))
                    )
                }
            }
            Text("›", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Mk.Muted)
        }
    }
}

private fun statusLine(job: RenderJobRecord, queuePos: Int, nowMs: Long): String =
    when (job.status) {
        RenderStatus.RUNNING -> "Merender ${job.progress}% · ${job.stage}"
        RenderStatus.QUEUED ->
            if (queuePos > 0) "Antre nomor $queuePos · menunggu render sebelumnya selesai"
            else "Antre · menunggu render sebelumnya selesai"
        RenderStatus.DONE -> {
            val date = SimpleDateFormat("d MMM, HH:mm", Locale("id", "ID"))
                .format(Date(job.finishedAtMs))
            "Selesai $date · ${formatSize(job.sizeBytes)} · " +
                "${formatTimeLabel(job.durationS)} · terhapus " +
                storageRemainingLabel(job.finishedAtMs, nowMs)
        }
        RenderStatus.FAILED -> "Gagal · ketuk untuk coba lagi"
        RenderStatus.INTERRUPTED -> "Terhenti · ketuk untuk coba lagi"
    }

private fun formatSize(bytes: Long): String = when {
    bytes <= 0 -> "0 MB"
    bytes < 1_000_000 -> "${bytes / 1000} KB"
    else -> "%.1f MB".format(bytes / 1_000_000.0)
}

@Composable
private fun StorageDetail(
    job: RenderJobRecord,
    nowMs: Long,
    onBack: () -> Unit,
    onMessage: (String?) -> Unit,
    onDeleted: () -> Unit,
    scope: kotlinx.coroutines.CoroutineScope
) {
    val context = LocalContext.current
    var confirmDelete by remember(job.id) { mutableStateOf(false) }
    var saving by remember(job.id) { mutableStateOf(false) }
    var savedToGallery by remember(job.id) { mutableStateOf(false) }
    val videoFile = File(job.outputPath)
    val canPlay = job.status == RenderStatus.DONE &&
        job.outputPath.isNotBlank() && videoFile.exists()

    // v0.6.6: video dibatasi tinggi area yang tersisa dan tombol
    // Simpan/Bagikan/Hapus nempel di bawah, selalu terlihat tanpa
    // scroll (keluhan user: video 1:1 kegedean, tombol simpan
    // tenggelam). Rasio 1:1 dan 9:16 sama-sama muat di 360px.
    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        MkTopBar(title = job.title, subtitle = statusLine(job, 0, nowMs), onBack = onBack)

        Column(
            modifier = Modifier.weight(1f).padding(horizontal = 16.dp)
        ) {
            if (canPlay) {
                BoxWithConstraints(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    val ratio = if (job.width > 0 && job.height > 0) {
                        job.width.toFloat() / job.height.toFloat()
                    } else {
                        9f / 16f
                    }
                    // Tinggi video juga tidak melewati 52% area detail
                    // walau layarnya tinggi, supaya info + tombol
                    // selalu kebagian tempat.
                    val cappedH = storageVideoHeightDp(
                        maxWidth.value, maxHeight.value / 0.52f,
                        job.width, job.height
                    )
                    val (videoW, videoH) = fittedCanvasSize(
                        maxWidth.value,
                        minOf(maxHeight.value, cappedH),
                        ratio
                    )
                    StoragePlayer(videoFile, videoW, videoH)
                }
                Spacer(Modifier.height(8.dp))
            } else if (job.status == RenderStatus.RUNNING ||
                job.status == RenderStatus.QUEUED
            ) {
                MkCard {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            if (job.status == RenderStatus.RUNNING) {
                                "Sedang merender ${job.progress}% — ${job.stage}"
                            } else {
                                "Menunggu antrean. Render berjalan satu per satu; " +
                                    "yang ini mulai setelah render sebelumnya selesai."
                            },
                            fontSize = 14.sp, color = Mk.Ink, fontWeight = FontWeight.SemiBold
                        )
                        if (job.status == RenderStatus.RUNNING) {
                            Spacer(Modifier.height(10.dp))
                            LinearProgressIndicator(
                                progress = { job.progress.coerceIn(0, 100) / 100f },
                                color = Mk.Accent,
                                trackColor = Mk.SurfaceMuted,
                                modifier = Modifier.fillMaxWidth().height(10.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .border(1.5.dp, Mk.Ink, RoundedCornerShape(999.dp))
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Kamu bisa keluar aplikasi / hapus dari recent apps, " +
                                "render tetap jalan. Force stop tetap menghentikannya.",
                            fontSize = 12.sp, color = Mk.Muted
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            if (job.error.isNotBlank() &&
                (job.status == RenderStatus.FAILED ||
                    job.status == RenderStatus.INTERRUPTED)
            ) {
                Text(
                    job.error,
                    fontSize = 13.sp, color = Mk.Danger, fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(12.dp))
            }

            if (job.status == RenderStatus.DONE) {
                Text(
                    "Selesai ${SimpleDateFormat("d MMM yyyy, HH:mm", Locale("id", "ID"))
                        .format(Date(job.finishedAtMs))} · ${formatSize(job.sizeBytes)} · " +
                        "durasi ${formatTimeLabel(job.durationS)} · " +
                        if (job.audioIncluded) "musik ikut" else "tanpa musik",
                    fontSize = 13.sp, color = Mk.Muted, maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Terhapus otomatis ${storageRemainingLabel(job.finishedAtMs, nowMs)} " +
                        "(24 jam dari selesai). Simpan ke galeri / bagikan sebelum itu " +
                        "kalau mau permanen.",
                    fontSize = 13.sp, color = Mk.Ink, fontWeight = FontWeight.SemiBold,
                    maxLines = 3, overflow = TextOverflow.Ellipsis
                )
                for (note in job.notes.distinct().take(2)) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "• $note", fontSize = 12.sp, color = Mk.Muted,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // Bar aksi nempel di bawah: selalu terlihat.
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (job.status == RenderStatus.DONE) {
                MkButton(
                    text = when {
                        saving -> "Menyimpan…"
                        savedToGallery -> "Tersimpan di galeri ✓"
                        else -> "Simpan ke galeri"
                    },
                    enabled = canPlay && !saving && !savedToGallery
                ) {
                    saving = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                VideoExporter.saveToGallery(
                                    context, videoFile,
                                    "meowkit-${job.templateId}-${job.finishedAtMs}.mp4"
                                )
                            }
                            savedToGallery = true
                            onMessage(null)
                        } catch (e: Exception) {
                            onMessage(
                                "Gagal simpan ke galeri: ${e.message ?: "coba lagi"}"
                            )
                        } finally {
                            saving = false
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ShareChip("WhatsApp", Modifier.weight(1f)) {
                        shareStorageVideo(context, videoFile, "com.whatsapp") {
                            onMessage("WhatsApp tidak terpasang di HP ini.")
                        }
                    }
                    ShareChip("Instagram", Modifier.weight(1f)) {
                        shareStorageVideo(context, videoFile, "com.instagram.android") {
                            onMessage("Instagram tidak terpasang di HP ini.")
                        }
                    }
                    ShareChip("Lainnya", Modifier.weight(1f)) {
                        shareStorageVideo(context, videoFile, null) {
                            onMessage("Tidak ada aplikasi untuk membagikan video.")
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (job.status == RenderStatus.FAILED ||
                job.status == RenderStatus.INTERRUPTED
            ) {
                MkButton(text = "Coba lagi") {
                    val problem = RenderStore.retry(context, job.id)
                    if (problem != null) {
                        onMessage(problem)
                    } else {
                        onMessage(null)
                        RenderService.start(context)
                        onBack()
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (job.status == RenderStatus.QUEUED ||
                job.status == RenderStatus.RUNNING
            ) {
                MkButton(
                    text = if (job.status == RenderStatus.QUEUED) {
                        "Batalkan antrean"
                    } else {
                        "Batalkan render"
                    },
                    danger = true
                ) {
                    RenderService.cancel(context, job.id)
                    if (job.status == RenderStatus.QUEUED) onDeleted()
                }
                Spacer(Modifier.height(10.dp))
            }

            if (job.status != RenderStatus.RUNNING) {
                MkSecondaryButton(text = "Hapus dari Storage") {
                    confirmDelete = true
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = Mk.Bg,
            title = {
                Text("Hapus video ini?", fontWeight = FontWeight.Bold, color = Mk.Ink)
            },
            text = {
                Text(
                    "\"${job.title}\" akan dihapus dari Storage sekarang. " +
                        "Kalau belum disimpan ke galeri/dibagikan, video ini hilang permanen.",
                    color = Mk.Muted
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    if (job.status == RenderStatus.QUEUED) {
                        RenderService.cancel(context, job.id)
                    } else {
                        RenderStore.delete(context, job.id)
                    }
                    onDeleted()
                }) {
                    Text("Hapus", color = Mk.Danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text("Batal", color = Mk.Muted, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun StoragePlayer(videoFile: File, widthDp: Float, heightDp: Float) {
    val context = LocalContext.current
    var playing by remember(videoFile.absolutePath) { mutableStateOf(false) }
    val player = remember(videoFile.absolutePath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(videoFile)))
            repeatMode = ExoPlayer.REPEAT_MODE_OFF
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    MkShadowBox(radius = 18.dp) {
        Box(
            modifier = Modifier.width(widthDp.dp).height(heightDp.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color.Black)
                .border(2.dp, Mk.Ink, RoundedCornerShape(18.dp))
                .clickable {
                    if (player.playbackState ==
                        androidx.media3.common.Player.STATE_ENDED
                    ) {
                        player.seekTo(0)
                    }
                    playing = !playing
                    player.playWhenReady = playing
                },
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    (LayoutInflater.from(ctx)
                        .inflate(R.layout.player_texture_view, null) as PlayerView).apply {
                        this.player = player
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                update = { view ->
                    if (view.player !== player) view.player = player
                    view.useController = false
                },
                onRelease = { view ->
                    if (view.player === player) view.player = null
                },
                modifier = Modifier.fillMaxSize()
            )
            if (!playing) {
                Box(
                    modifier = Modifier.size(56.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Mk.Accent)
                        .border(2.dp, Mk.Ink, RoundedCornerShape(999.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("▶", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
                }
            }
        }
    }
}

@Composable
private fun ShareChip(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Mk.Surface)
            .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
    }
}

private fun shareStorageVideo(
    context: android.content.Context,
    file: File,
    targetPackage: String?,
    onMissing: () -> Unit
) {
    try {
        val uri = FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (targetPackage != null) setPackage(targetPackage)
        }
        if (targetPackage == null) {
            context.startActivity(Intent.createChooser(intent, "Bagikan video"))
        } else {
            context.startActivity(intent)
        }
    } catch (e: ActivityNotFoundException) {
        onMissing()
    } catch (e: Exception) {
        onMissing()
    }
}
