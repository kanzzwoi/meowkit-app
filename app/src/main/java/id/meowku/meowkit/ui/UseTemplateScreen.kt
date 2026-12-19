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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.ExportResult
import id.meowku.meowkit.render.ExportSettings
import id.meowku.meowkit.render.RenderPlan
import id.meowku.meowkit.render.RenderSession
import id.meowku.meowkit.render.TemplateRendererProvider
import id.meowku.meowkit.render.EXPORT_FPS_OPTIONS
import id.meowku.meowkit.render.estimatedExportMb
import id.meowku.meowkit.render.fittedCanvasSize
import id.meowku.meowkit.render.previewPositionAt
import id.meowku.meowkit.render.withFps
import id.meowku.meowkit.render.formatTimeLabel
import id.meowku.meowkit.render.outputSizeFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/**
 * Editor template v0.4: tata letak seperti templateviral/CapCut
 * (bar atas X + judul + Export, canvas besar, kontrol waktu,
 * strip slot foto di bawah, satu layar), desain neo-brutalism
 * kuning khas Meowkit.
 */
@OptIn(ExperimentalMaterial3Api::class)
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
    var ended by remember(item.id) { mutableStateOf(false) }
    var muted by remember(item.id) { mutableStateOf(false) }
    var positionUs by remember(item.id) { mutableLongStateOf(0L) }
    var scrubbing by remember(item.id) { mutableStateOf(false) }
    var pendingSlot by remember(item.id) { mutableIntStateOf(-1) }
    // Slot yang masih berisi foto bawaan template (belum diganti user).
    var defaultSlots by remember(item.id) { mutableStateOf<Set<Int>>(emptySet()) }
    var slotMenu by remember(item.id) { mutableIntStateOf(-1) }
    var cropSlot by remember(item.id) { mutableIntStateOf(-1) }
    var exporting by remember(item.id) { mutableStateOf(false) }
    var progress by remember(item.id) { mutableIntStateOf(0) }
    var stage by remember(item.id) { mutableStateOf("") }
    var result by remember(item.id) { mutableStateOf<ExportResult?>(null) }
    var showResult by remember(item.id) { mutableStateOf(false) }
    var showExportSheet by remember(item.id) { mutableStateOf(false) }
    var exportSettings by remember(item.id) { mutableStateOf(ExportSettings.HD) }
    var exportFps by remember(item.id) { mutableIntStateOf(30) }
    var showInfo by remember(item.id) { mutableStateOf(false) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var exportJob by remember(item.id) { mutableStateOf<Job?>(null) }

    val durationUs = ((plan?.durationS ?: item.durationS) * 1_000_000).toLong()
        .coerceAtLeast(1_000_000L)
    val filledCount = photos.count { it != null }
    val allFilled = filledCount >= slotCount
    val canExport = allFilled && session != null && !preparing && !exporting

    val musicPlayer = remember(item.id) {
        // Buffer besar: musik editor tidak patah-patah berebut jaringan
        // dengan render preview di HP kentang.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 60_000, 2_500, 5_000)
            .build()
        ExoPlayer.Builder(context).setLoadControl(loadControl).build().apply {
            repeatMode = ExoPlayer.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(musicPlayer) { onDispose { musicPlayer.release() } }
    fun syncMusic(posUs: Long, forceSeek: Boolean = false) {
        val currentPlan = plan ?: return
        if (currentPlan.audioUrl == null) return
        val timelineStartMs = (currentPlan.audioTimelineStartS * 1000).toLong()
        val posMs = posUs / 1000
        val targetMs = (currentPlan.audioStartS * 1000).toLong() +
            (posMs - timelineStartMs).coerceAtLeast(0L)
        try {
            // Koreksi drift jangan memotong bunyi: seek hanya bila
            // meleset jauh dan player tidak sedang buffering. Seek
            // berulang saat buffering = lagu patah-patah/hilang.
            val buffering = musicPlayer.playbackState ==
                androidx.media3.common.Player.STATE_BUFFERING
            if (forceSeek ||
                (!buffering &&
                    kotlin.math.abs(musicPlayer.currentPosition - targetMs) > 750)
            ) {
                musicPlayer.seekTo(targetMs)
            }
            // Musik hanya bunyi di jendela timeline-nya dan berhenti di akhir.
            if (playing && !ended && !scrubbing && !exporting && posMs >= timelineStartMs) {
                musicPlayer.play()
            } else {
                musicPlayer.pause()
            }
        } catch (e: Exception) {
            // Sinkron musik usaha terbaik.
        }
    }

    var loadedAudioUrl by remember(item.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(plan?.audioUrl) {
        val url = plan?.audioUrl ?: return@LaunchedEffect
        if (url == loadedAudioUrl) return@LaunchedEffect
        try {
            // Unduh musik sekali ke cache lalu putar dari file lokal:
            // streaming sambil render GL bikin lagu patah-patah/hilang.
            val cacheFile = withContext(Dispatchers.IO) {
                val dir = java.io.File(context.cacheDir, "template-audio")
                    .apply { mkdirs() }
                val file = java.io.File(dir, "${item.id}.bin")
                if (!file.exists() || file.length() == 0L) {
                    val bytes = id.meowku.meowkit.render.TemplateJob
                        .downloadBytes(url)
                    file.writeBytes(bytes)
                }
                file
            }
            musicPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(cacheFile)))
            musicPlayer.prepare()
            loadedAudioUrl = url
            syncMusic(positionUs, forceSeek = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Cache gagal: jatuh ke streaming langsung.
            try {
                musicPlayer.setMediaItem(MediaItem.fromUri(url))
                musicPlayer.prepare()
                loadedAudioUrl = url
            } catch (e2: Exception) {
                // Musik preview gagal bukan alasan editor berhenti.
            }
        }
    }
    LaunchedEffect(muted) { musicPlayer.volume = if (muted) 0f else 1f }

    LaunchedEffect(item.id) { plan = renderer.loadPlan(item) }
    // Slot awal terisi foto bawaan template, sama seperti preview
    // (templateviral begitu): user tinggal ganti/crop yang mau diubah.
    LaunchedEffect(plan) {
        val currentPlan = plan ?: return@LaunchedEffect
        val defaults = currentPlan.defaultSlotPhotoUrls
        if (defaults.isEmpty()) return@LaunchedEffect
        if (photos.any { it != null }) return@LaunchedEffect
        val filled = withContext(Dispatchers.IO) {
            val dir = java.io.File(context.cacheDir, "default-slots")
                .apply { mkdirs() }
            defaults.mapIndexed { index, url ->
                if (url == null) {
                    null
                } else {
                    try {
                        val file = java.io.File(dir, "${item.id}-$index.jpg")
                        if (!file.exists() || file.length() == 0L) {
                            file.writeBytes(
                                id.meowku.meowkit.render.TemplateJob
                                    .downloadBytes(url)
                            )
                        }
                        Uri.fromFile(file)
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }
        if (photos.none { it != null } && filled.any { it != null }) {
            val size = maxOf(slotCount, filled.size)
            photos = List(size) { filled.getOrNull(it) }
            defaultSlots = filled.indices
                .filter { filled[it] != null }.toSet()
        }
    }
    LaunchedEffect(slotCount) {
        if (photos.size != slotCount) photos = List(slotCount) { photos.getOrNull(it) }
    }
    LaunchedEffect(plan, photos) {
        val currentPlan = plan ?: return@LaunchedEffect
        if (photos.size != currentPlan.slotCount) return@LaunchedEffect
        preparing = true
        delay(250)
        val old = session
        session = null
        old?.release()
        try {
            session = renderer.prepareSession(context.applicationContext, item, currentPlan, photos)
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
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
                    .launch { s.release() }
            }
        }
    }

    LaunchedEffect(session, playing, scrubbing, exporting) {
        val currentSession = session ?: return@LaunchedEffect
        if (!playing || scrubbing || exporting) {
            try {
                frameBitmap = currentSession.renderPreviewFrame(positionUs)
            } catch (e: Exception) {
                // Frame sesekali gagal tidak menghentikan editor.
            }
            syncMusic(positionUs)
            return@LaunchedEffect
        }
        var startPos = positionUs
        var startNanos = System.nanoTime()
        var lastSyncMs = 0L
        syncMusic(startPos, forceSeek = true)
        while (true) {
            val elapsedUs = (System.nanoTime() - startNanos) / 1000
            val state = previewPositionAt(startPos, elapsedUs, durationUs)
            positionUs = state.positionUs
            try {
                frameBitmap = currentSession.renderPreviewFrame(state.positionUs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(100)
            }
            if (state.ended) {
                // Durasi habis: berhenti, tidak loop. User pencet play
                // lagi untuk memutar ulang dari awal.
                ended = true
                playing = false
                try {
                    musicPlayer.pause()
                } catch (e: Exception) {
                    // Abaikan.
                }
                break
            }
            // Jaga sinkron musik selama jalan (drift >250ms dikoreksi).
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastSyncMs >= 1_000) {
                lastSyncMs = nowMs
                syncMusic(state.positionUs)
            }
        }
    }

    // Setelah ganti/crop/hapus foto, sesi render dibangun ulang dan
    // musik bisa tertinggal pause/hilang: sinkronkan ulang eksplisit
    // begitu foto berubah, tanpa workaround matikan-nyalakan suara.
    LaunchedEffect(photos) {
        delay(350)
        syncMusic(positionUs, forceSeek = true)
    }

    val singlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val slot = pendingSlot
        if (uri != null && slot in photos.indices) {
            photos = photos.toMutableList().also { it[slot] = uri }
            defaultSlots = defaultSlots - slot
        }
        pendingSlot = -1
    }
    fun pickPhoto(slot: Int) {
        pendingSlot = slot
        singlePicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    BackHandler { if (exporting) exportJob?.cancel() else onBack() }

    val ratio = if ((plan?.width ?: item.width) > 0 && (plan?.height ?: item.height) > 0) {
        ((plan?.width ?: item.width).toFloat() / (plan?.height ?: item.height).toFloat())
            .coerceIn(0.45f, 1.8f)
    } else {
        9f / 16f
    }

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        // ---- Bar atas: X, judul, Export ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Mk.Surface)
                    .border(2.dp, Mk.Ink, RoundedCornerShape(10.dp))
                    .clickable(enabled = !exporting) { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Text("✕", fontSize = 16.sp, color = Mk.Ink, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(12.dp))
            Text(
                item.title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = Mk.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (canExport) Mk.Accent else Color(0xFFE8E2D2))
                    .border(2.dp, Mk.Ink, RoundedCornerShape(12.dp))
                    .clickable(enabled = canExport) { showExportSheet = true }
                    .padding(horizontal = 18.dp, vertical = 9.dp)
            ) {
                Text(
                    "Export",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (canExport) Mk.Ink else Mk.Faint
                )
            }
        }

        // ---- Canvas preview besar, pas rasio template (tanpa bar hitam) ----
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            val (canvasW, canvasH) = fittedCanvasSize(
                maxWidth.value, maxHeight.value, ratio
            )
            MkShadowBox(radius = 18.dp) {
                Box(
                    modifier = Modifier
                        .width(canvasW.dp)
                        .height(canvasH.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.Black)
                        .border(2.dp, Mk.Ink, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center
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
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = Mk.Accent)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                if (plan == null) "Membaca info template…"
                                else "Menyiapkan preview…",
                                color = Color.White,
                                fontSize = 13.sp
                            )
                        }
                    }
                    if (!allFilled && bmp != null) {
                        Box(modifier = Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                            MkBadge("${slotCount - filledCount} slot kosong", dark = true)
                        }
                    }
                    if (preparing && bmp != null) {
                        Box(modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)) {
                            MkBadge("Memperbarui…", dark = true)
                        }
                    }
                }
            }
        }

        // ---- Kontrol waktu: waktu, play/pause, suara ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                formatTimeLabel(positionUs / 1_000_000.0),
                fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
            )
            Text(
                " · ${formatTimeLabel(durationUs / 1_000_000.0)}",
                fontSize = 13.sp, color = Mk.Muted
            )
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Mk.Accent)
                    .border(2.dp, Mk.Ink, CircleShape)
                    .clickable(enabled = session != null && !exporting) {
                        if (ended) {
                            // Putar ulang dari awal.
                            ended = false
                            positionUs = 0L
                            playing = true
                        } else {
                            playing = !playing
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (playing) "❚❚" else "▶",
                    color = Mk.Ink,
                    fontSize = if (playing) 13.sp else 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Mk.Surface)
                    .border(2.dp, Mk.Ink, RoundedCornerShape(10.dp))
                    .clickable { muted = !muted },
                contentAlignment = Alignment.Center
            ) {
                Text(if (muted) "🔇" else "🔊", fontSize = 15.sp)
            }
        }
        Slider(
            value = (positionUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f),
            onValueChange = { value ->
                scrubbing = true
                positionUs = (value * durationUs).toLong()
                if (positionUs < durationUs) ended = false
            },
            onValueChangeFinished = {
                scrubbing = false
                syncMusic(positionUs, forceSeek = true)
            },
            colors = SliderDefaults.colors(
                thumbColor = Mk.Ink,
                activeTrackColor = Mk.Accent,
                inactiveTrackColor = Mk.SurfaceMuted
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(28.dp)
        )
        Text(
            "Preview bisa terlihat kurang tajam dibanding hasil export HD",
            fontSize = 11.sp,
            color = Mk.Muted,
            modifier = Modifier.padding(horizontal = 16.dp)
        )

        // ---- Strip slot foto ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            for (index in 0 until slotCount) {
                SlotStripBox(
                    index = index,
                    uri = photos.getOrNull(index),
                    enabled = !exporting,
                    isDefault = index in defaultSlots
                ) {
                    if (photos.getOrNull(index) == null) pickPhoto(index) else slotMenu = index
                }
            }
        }

        // ---- Info kecil satu baris ----
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val info = when {
                error != null -> error!!
                plan == null -> "Membaca info template…"
                !allFilled -> "Ketuk kotak untuk isi foto · $filledCount dari $slotCount terisi"
                defaultSlots.isNotEmpty() ->
                    "Foto bawaan template · ketuk kotak untuk ganti/crop"
                preparing || session == null -> "Menyiapkan efek template…"
                plan?.audioUrl == null -> "Siap export · template tanpa musik"
                else -> "Siap export · musik template ikut"
            }
            Text(
                info,
                fontSize = 12.sp,
                color = if (error != null) Mk.Danger else Mk.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (plan != null) {
                Text(
                    "Detail ⓘ",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Mk.Ink,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Mk.AccentSoft)
                        .border(1.5.dp, Mk.Ink, RoundedCornerShape(8.dp))
                        .clickable { showInfo = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }

    // ---- Sheet pilihan export ----
    if (showExportSheet) {
        ModalBottomSheet(
            onDismissRequest = { showExportSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Mk.Bg
        ) {
            Column(modifier = Modifier.padding(horizontal = 18.dp).padding(bottom = 24.dp)) {
                Text("Export video", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Pilih resolusi. Makin tinggi makin tajam, makin lama dan besar filenya.",
                    fontSize = 13.sp, color = Mk.Muted
                )
                Spacer(Modifier.height(12.dp))
                Text("Frame rate", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (fps in EXPORT_FPS_OPTIONS) {
                        val selectedFps = exportFps == fps
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selectedFps) Mk.Accent else Mk.Surface)
                                .border(2.dp, Mk.Ink, RoundedCornerShape(12.dp))
                                .clickable { exportFps = fps }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$fps fps" + if (fps == 60) " · mulus" else " · standar",
                                fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                            )
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                for (option in ExportSettings.ALL) {
                    val currentPlan = plan
                    val (w, h) = if (currentPlan != null) {
                        outputSizeFor(currentPlan.width, currentPlan.height, option)
                    } else {
                        0 to 0
                    }
                    val est = if (currentPlan != null) {
                        estimatedExportMb(w, h, option.withFps(exportFps), currentPlan.durationS)
                    } else {
                        0.0
                    }
                    val selected = exportSettings == option
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) Mk.Accent else Mk.Surface)
                            .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
                            .clickable { exportSettings = option }
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    option.label,
                                    fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                                )
                                Text(
                                    "$w×$h · $exportFps fps · ±${"%.1f".format(est)} MB",
                                    fontSize = 12.sp, color = Mk.Muted
                                )
                            }
                            Text(if (selected) "●" else "○", fontSize = 18.sp, color = Mk.Ink)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                if (plan?.audioUrl == null) {
                    Text(
                        "⚠ Template ini tidak punya musik yang bisa diambil, " +
                            "hasil export akan tanpa suara.",
                        fontSize = 13.sp, color = Mk.Danger, fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(10.dp))
                }
                MkButton(text = "Export sekarang", enabled = canExport) {
                    val currentSession = session ?: return@MkButton
                    showExportSheet = false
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
                    val settings = exportSettings.withFps(exportFps)
                    exportJob = scope.launch {
                        try {
                            val done = renderer.export(
                                context.applicationContext, currentSession, settings
                            ) { percent, label ->
                                progress = percent
                                stage = label
                            }
                            result = done
                            showResult = true
                        } catch (e: CancellationException) {
                            error = "Export dibatalkan. Video belum tersimpan."
                        } catch (e: Exception) {
                            error = "Export gagal: ${e.message ?: "kesalahan tidak dikenal"}. " +
                                "Coba lagi, atau pilih foto lain kalau fotonya bermasalah."
                        } finally {
                            exporting = false
                        }
                    }
                }
            }
        }
    }

    // ---- Overlay progres export ----
    if (exporting) {
        AlertDialog(
            onDismissRequest = { },
            containerColor = Mk.Bg,
            title = { Text("Mengexport video…", fontWeight = FontWeight.Bold, color = Mk.Ink) },
            text = {
                Column {
                    Text(stage, fontSize = 13.sp, color = Mk.Muted)
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0, 100) / 100f },
                        color = Mk.Accent,
                        trackColor = Mk.SurfaceMuted,
                        modifier = Modifier.fillMaxWidth().height(10.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .border(1.5.dp, Mk.Ink, RoundedCornerShape(999.dp))
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("$progress%", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
                }
            },
            confirmButton = {
                TextButton(onClick = { exportJob?.cancel() }) {
                    Text("Batalkan", color = Mk.Danger, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // ---- Sheet hasil export: berhasil + bagikan ----
    val done = result
    if (showResult && done != null && !exporting) {
        ModalBottomSheet(
            onDismissRequest = { showResult = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Mk.Bg
        ) {
            Column(modifier = Modifier.padding(horizontal = 18.dp).padding(bottom = 24.dp)) {
                Text(
                    "🎉 Video berhasil diexport!",
                    fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Tersimpan di galeri folder Movies/Meowkit (${done.displayName})." +
                        if (done.audioIncluded) " Musik template ikut."
                        else " Tanpa musik.",
                    fontSize = 13.sp, color = Mk.Muted
                )
                for (note in done.notes.distinct()) {
                    Spacer(Modifier.height(4.dp))
                    Text("• $note", fontSize = 12.sp, color = Mk.Muted)
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ShareChip("WhatsApp", Modifier.weight(1f)) {
                        shareVideo(context, done.uri, "com.whatsapp") {
                            error = "WhatsApp tidak terpasang di HP ini."
                        }
                    }
                    ShareChip("Instagram", Modifier.weight(1f)) {
                        shareVideo(context, done.uri, "com.instagram.android") {
                            error = "Instagram tidak terpasang di HP ini."
                        }
                    }
                    ShareChip("Lainnya", Modifier.weight(1f)) {
                        shareVideo(context, done.uri, null) {
                            error = "Tidak ada aplikasi untuk membagikan video."
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                MkButton(text = "Putar Video") {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(done.uri, "video/mp4")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(intent)
                    } catch (e: ActivityNotFoundException) {
                        error = "Tidak ada aplikasi pemutar video. Buka dari galeri Movies/Meowkit."
                    }
                }
                Spacer(Modifier.height(10.dp))
                MkSecondaryButton(text = "Tutup") { showResult = false }
            }
        }
    }

    // ---- Info detail template (efek dll) ----
    if (showInfo && plan != null) {
        val currentPlan = plan!!
        AlertDialog(
            onDismissRequest = { showInfo = false },
            containerColor = Mk.Bg,
            title = { Text("Info template", fontWeight = FontWeight.Bold, color = Mk.Ink) },
            text = {
                Column {
                        Text(currentPlan.modeLabel, fontWeight = FontWeight.Bold, color = Mk.Ink)
                        Spacer(Modifier.height(6.dp))
                        Text(currentPlan.modeDescription, fontSize = 13.sp, color = Mk.Muted)
                        if (currentPlan.supportedEffects.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "Efek yang ikut dirender (${currentPlan.supportedEffects.size}):",
                                fontWeight = FontWeight.SemiBold, color = Mk.Ink, fontSize = 13.sp
                            )
                            Text(
                                currentPlan.supportedEffects.joinToString(", "),
                                fontSize = 12.sp, color = Mk.Muted
                            )
                        }
                        val unsupported = (currentPlan.unsupported +
                            (session?.notes ?: emptyList()) +
                            (session?.runtimeNotes() ?: emptyList())).distinct()
                        if (unsupported.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "Belum ikut / catatan:",
                                fontWeight = FontWeight.SemiBold, color = Mk.Ink, fontSize = 13.sp
                            )
                            Text(
                                unsupported.joinToString("\n") { "• $it" },
                                fontSize = 12.sp, color = Mk.Muted
                            )
                        }
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) {
                    Text("Tutup", color = Mk.Ink, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // ---- Menu slot terisi: Ganti / Crop / Hapus ----
    if (slotMenu >= 0) {
        val index = slotMenu
        AlertDialog(
            onDismissRequest = { slotMenu = -1 },
            containerColor = Mk.Bg,
            title = { Text("Foto ${index + 1}", fontWeight = FontWeight.Bold, color = Mk.Ink) },
            text = { Text("Mau diapakan foto di kotak ini?", color = Mk.Muted) },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        slotMenu = -1
                        pickPhoto(index)
                    }) { Text("Ganti", color = Mk.Ink, fontWeight = FontWeight.Bold) }
                    TextButton(onClick = {
                        slotMenu = -1
                        cropSlot = index
                    }) { Text("Crop", color = Mk.Ink, fontWeight = FontWeight.Bold) }
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        photos = photos.toMutableList().also { it[index] = null }
                        defaultSlots = defaultSlots - index
                        slotMenu = -1
                    }) { Text("Hapus", color = Mk.Danger) }
                    TextButton(onClick = { slotMenu = -1 }) {
                        Text("Batal", color = Mk.Muted)
                    }
                }
            }
        )
    }

    // ---- Crop foto slot terpilih ----
    val cropIndex = cropSlot
    val cropUri = if (cropIndex >= 0) photos.getOrNull(cropIndex) else null
    if (cropIndex >= 0 && cropUri != null) {
        CropPhotoDialog(
            uri = cropUri,
            frameAspect = ratio,
            onDismiss = { cropSlot = -1 },
            onCropped = { croppedUri ->
                photos = photos.toMutableList().also { it[cropIndex] = croppedUri }
                defaultSlots = defaultSlots - cropIndex
                cropSlot = -1
            }
        )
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

private fun shareVideo(
    context: android.content.Context,
    uri: Uri,
    targetPackage: String?,
    onMissing: () -> Unit
) {
    try {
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
    }
}

@Composable
private fun SlotStripBox(
    index: Int,
    uri: Uri?,
    enabled: Boolean,
    isDefault: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .width(76.dp)
            .height(96.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (uri == null) Mk.Surface else Mk.SurfaceMuted)
            .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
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
        } else {
            Text("+", fontSize = 26.sp, color = Mk.Muted, fontWeight = FontWeight.Bold)
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(5.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Mk.Ink)
                .padding(horizontal = 6.dp, vertical = 1.dp)
        ) {
            Text("${index + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Mk.Accent)
        }
        if (isDefault) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Mk.Ink)
                    .padding(horizontal = 5.dp, vertical = 1.dp)
            ) {
                Text(
                    "Bawaan", fontSize = 9.sp,
                    fontWeight = FontWeight.Bold, color = Mk.Accent
                )
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(5.dp)
                .size(24.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Mk.Accent)
                .border(1.5.dp, Mk.Ink, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text("✎", fontSize = 12.sp, color = Mk.Ink, fontWeight = FontWeight.Bold)
        }
    }
}
