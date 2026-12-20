package id.meowku.meowkit.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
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
import id.meowku.meowkit.render.MusicPlayerState
import id.meowku.meowkit.render.MusicSyncAction
import id.meowku.meowkit.render.MusicSyncInput
import id.meowku.meowkit.render.MusicSyncStateHolder
import id.meowku.meowkit.render.audioCacheUsable
import id.meowku.meowkit.render.audioDownloadComplete
import id.meowku.meowkit.render.musicSyncDecision
import id.meowku.meowkit.render.neededAudioDurationMs
import id.meowku.meowkit.render.ExportSettings
import id.meowku.meowkit.render.RenderPlan
import id.meowku.meowkit.render.RenderSession
import id.meowku.meowkit.render.TemplateRendererProvider
import id.meowku.meowkit.render.EXPORT_FPS_OPTIONS
import id.meowku.meowkit.render.estimatedExportMb
import id.meowku.meowkit.render.fittedCanvasSize
import id.meowku.meowkit.render.AdaptivePreviewController
import id.meowku.meowkit.render.frameSkipTarget
import id.meowku.meowkit.render.previewSizeForLongSide
import id.meowku.meowkit.storage.RenderService
import id.meowku.meowkit.storage.RenderStore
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
fun UseTemplateScreen(
    item: TemplateItem,
    onBack: () -> Unit,
    onOpenStorage: () -> Unit = {}
) {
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
    // Preview render langsung ke TextureView (tanpa readback bitmap
    // tiap frame). Bitmap hanya fallback bila surface belum siap.
    // Frame pause digambar tajam (sisi panjang 1080), frame play
    // adaptif setelan v0.6.5: 540/360/270 (permintaan user v0.6.7).
    var previewSurface by remember(item.id) { mutableStateOf<Surface?>(null) }
    var hasPreviewFrame by remember(item.id) { mutableStateOf(false) }
    val previewTextureView = remember(item.id) { arrayOf<TextureView?>(null) }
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
    var enqueueing by remember(item.id) { mutableStateOf(false) }
    var showQueued by remember(item.id) { mutableStateOf(false) }
    var showNotifExplain by remember(item.id) { mutableStateOf(false) }
    var showExportSheet by remember(item.id) { mutableStateOf(false) }
    var exportSettings by remember(item.id) { mutableStateOf(ExportSettings.HD) }
    var exportFps by remember(item.id) { mutableIntStateOf(30) }
    var showInfo by remember(item.id) { mutableStateOf(false) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }

    val durationUs = ((plan?.durationS ?: item.durationS) * 1_000_000).toLong()
        .coerceAtLeast(1_000_000L)
    val filledCount = photos.count { it != null }
    val allFilled = filledCount >= slotCount
    val canExport = allFilled && session != null && !preparing && !enqueueing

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
    var loadedAudioUrl by remember(item.id) { mutableStateOf<String?>(null) }
    val musicSyncHolder = remember(item.id) { MusicSyncStateHolder() }
    // Resolusi preview adaptif 540 -> 360 -> 270 (v0.6.5) dari
    // frame time terukur; export tetap resolusi pilihan user.
    val adaptivePreview = remember(item.id) { AdaptivePreviewController() }
    val lastMusicSession = remember(item.id) { arrayOf<RenderSession?>(null) }
    /**
     * Satu-satunya jalur seek/play musik preview. Semua pemicu
     * (sinkron berkala 1 dtk, replay, selesai scrub, sesi render siap,
     * media baru dimuat) lewat sini; keputusan murninya di
     * [musicSyncDecision]: target ter-clamp ke durasi media, pause di
     * luar jendela audio, guard STATE_ENDED (tidak ada play() polos
     * yang me-restart lagu dari 0 — akar loop potongan awal tiap
     * ±1 detik), dan backoff bila seek koreksi gagal berulang.
     * Pause langsung di luar fungsi ini hanya pengaman berhenti
     * (rebuild sesi, export), tidak pernah seek/play.
     */
    fun syncMusic(posUs: Long, forceSeek: Boolean = false) {
        val currentPlan = plan ?: return
        if (currentPlan.audioUrl == null) return
        val timelineStartMs = (currentPlan.audioTimelineStartS * 1000).toLong()
        val firstTrack = currentPlan.audioTracks.firstOrNull()
        val timelineEndMs = if (firstTrack != null && firstTrack.durS > 0) {
            timelineStartMs + (firstTrack.durS * 1000).toLong()
        } else {
            0L
        }
        val audioStartMs = (currentPlan.audioStartS * 1000).toLong()
        val nowMs = System.currentTimeMillis()
        // Seek eksplisit ganda ke target sama dalam sekejap (mis.
        // selesai scrub lalu efek playback jalan lagi) cukup sekali;
        // yang kedua turun jadi sinkron biasa dan dijaga aturan
        // seek-pending di musicSyncDecision.
        val approxTargetMs = audioStartMs +
            (posUs / 1000 - timelineStartMs).coerceAtLeast(0L)
        val lastSeekTarget = musicSyncHolder.state.lastSeekTargetMs
        val duplicateForceSeek = forceSeek && lastSeekTarget != null &&
            kotlin.math.abs(lastSeekTarget - approxTargetMs) <= 250L &&
            nowMs - musicSyncHolder.state.lastSeekAtMs in 0..400L
        try {
            val playerState = when (musicPlayer.playbackState) {
                androidx.media3.common.Player.STATE_ENDED -> MusicPlayerState.ENDED
                androidx.media3.common.Player.STATE_BUFFERING -> MusicPlayerState.BUFFERING
                androidx.media3.common.Player.STATE_READY -> MusicPlayerState.READY
                else -> MusicPlayerState.IDLE
            }
            val decision = musicSyncDecision(
                MusicSyncInput(
                    positionMs = posUs / 1000,
                    timelineStartMs = timelineStartMs,
                    timelineEndMs = timelineEndMs,
                    templateDurationMs = durationUs / 1000,
                    audioStartMs = audioStartMs,
                    mediaDurationMs = musicPlayer.duration.takeIf { it > 0L },
                    playerPositionMs = musicPlayer.currentPosition.coerceAtLeast(0L),
                    playerState = playerState,
                    mediaLoaded = loadedAudioUrl != null,
                    // Musik hanya bunyi saat visual benar-benar jalan:
                    // pause selama scrub, export, dan rebuild sesi
                    // ganti foto supaya tidak mendahului visual yang
                    // membeku sampai ENDED lalu restart dari 0.
                    wantsPlay = playing && !ended && !scrubbing &&
                        !preparing && session != null,
                    muted = muted,
                    forceSeek = forceSeek && !duplicateForceSeek,
                    nowMs = nowMs,
                    state = musicSyncHolder.state
                )
            )
            musicSyncHolder.state = decision.nextState
            musicPlayer.volume = decision.volume
            when (decision.action) {
                MusicSyncAction.SEEK_AND_PLAY -> {
                    decision.seekToMs?.let { musicPlayer.seekTo(it) }
                    musicPlayer.play()
                }
                MusicSyncAction.SEEK_AND_PAUSE -> {
                    decision.seekToMs?.let { musicPlayer.seekTo(it) }
                    musicPlayer.pause()
                }
                MusicSyncAction.PLAY -> musicPlayer.play()
                MusicSyncAction.PAUSE -> musicPlayer.pause()
            }
        } catch (e: Exception) {
            // Sinkron musik usaha terbaik.
        }
    }

    LaunchedEffect(plan?.audioUrl) {
        val currentPlan = plan ?: return@LaunchedEffect
        val url = currentPlan.audioUrl ?: return@LaunchedEffect
        if (url == loadedAudioUrl) return@LaunchedEffect
        // Media lama tidak boleh bunyi untuk plan baru selama unduh.
        loadedAudioUrl = null
        try {
            musicPlayer.pause()
        } catch (e: Exception) {
            // Abaikan.
        }
        try {
            // Unduh musik sekali ke cache lalu putar dari file lokal:
            // streaming sambil render GL bikin lagu patah-patah/hilang.
            // Cache ditulis atomik dan tervalidasi (Content-Length +
            // durasi vs kebutuhan jendela); cache lama yang terpotong
            // diinvalidasi dan diunduh ulang, bukan dipakai selamanya
            // sampai seek gagal dan lagu ngeloop di awal.
            val timelineStartMs = (currentPlan.audioTimelineStartS * 1000).toLong()
            val firstTrack = currentPlan.audioTracks.firstOrNull()
            val timelineEndMs = if (firstTrack != null && firstTrack.durS > 0) {
                timelineStartMs + (firstTrack.durS * 1000).toLong()
            } else {
                0L
            }
            val neededMs = neededAudioDurationMs(
                audioStartMs = (currentPlan.audioStartS * 1000).toLong(),
                timelineStartMs = timelineStartMs,
                timelineEndMs = timelineEndMs,
                templateDurationMs = (currentPlan.durationS * 1000).toLong()
            )
            val cacheFile = withContext(Dispatchers.IO) {
                ensureValidatedAudioCache(context.cacheDir, item.id, url, neededMs)
            }
            musicPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(cacheFile)))
            musicPlayer.prepare()
            loadedAudioUrl = url
            syncMusic(positionUs, forceSeek = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Cache gagal/tidak utuh: jatuh ke streaming langsung,
            // tetap lewat guard sinkron yang sama.
            try {
                musicPlayer.setMediaItem(MediaItem.fromUri(url))
                musicPlayer.prepare()
                loadedAudioUrl = url
                syncMusic(positionUs, forceSeek = true)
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
        // Pause musik selama rebuild sesi (ganti/crop/hapus foto):
        // visual membeku, musik yang terus jalan akan mendahului
        // sampai ENDED lalu restart dari 0. Dilanjutkan lagi lewat
        // seek eksplisit syncMusic begitu sesi baru siap.
        try {
            musicPlayer.pause()
        } catch (e: Exception) {
            // Abaikan.
        }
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

    // Render satu frame preview ke surface bila siap, else bitmap.
    suspend fun renderPreviewFrame(
        currentSession: RenderSession,
        posUs: Long,
        longSide: Int
    ) {
        val surface = previewSurface
        val currentPlan = plan
        if (surface != null && surface.isValid && currentPlan != null) {
            val (w, h) = previewSizeForLongSide(
                currentPlan.width, currentPlan.height, longSide
            )
            previewTextureView[0]?.surfaceTexture?.setDefaultBufferSize(w, h)
            currentSession.renderPreviewToSurface(posUs, surface, longSide)
        } else {
            frameBitmap = currentSession.renderPreviewFrame(posUs, longSide)
        }
        hasPreviewFrame = true
    }

    LaunchedEffect(session, playing, scrubbing, previewSurface) {
        val currentSession = session ?: return@LaunchedEffect
        if (!playing || scrubbing) {
            try {
                // Pause/scrub: frame tajam, bukan resolusi play ringan.
                renderPreviewFrame(currentSession, positionUs, longSide = 1080)
            } catch (e: Exception) {
                // Frame sesekali gagal tidak menghentikan editor.
            }
            // Sesi baru siap sesudah rebuild: posisikan musik sekali
            // secara eksplisit walau sedang pause, supaya resume
            // langsung sinkron. Scrub tidak seek di sini; seek-nya
            // satu jalur saat scrub selesai.
            val sessionChanged = lastMusicSession[0] !== currentSession
            lastMusicSession[0] = currentSession
            syncMusic(positionUs, forceSeek = sessionChanged && !scrubbing)
            return@LaunchedEffect
        }
        lastMusicSession[0] = currentSession
        val startPos = positionUs
        val startNanos = System.nanoTime()
        var lastSyncMs = 0L
        var lastRenderedFrame = -1L
        syncMusic(startPos, forceSeek = true)
        while (true) {
            val frameStartNanos = System.nanoTime()
            val elapsedUs = (frameStartNanos - startNanos) / 1000
            // Frame-skip jam dinding: target selalu frame grid 30 fps
            // terbaru; backlog frame yang terlewat tidak dirender
            // satu-satu, jadi visual tetap sinkron musik.
            val target = frameSkipTarget(
                startPos, elapsedUs, durationUs,
                fps = 30, lastRenderedFrame = lastRenderedFrame
            )
            positionUs = target.positionUs
            if (target.frameIndex == lastRenderedFrame && !target.ended) {
                // Frame grid yang sama: jangan render ulang, tunggu
                // grid berikutnya (pacing, hemat CPU/GPU).
                delay(8)
                continue
            }
            try {
                renderPreviewFrame(
                    currentSession, target.positionUs, adaptivePreview.longSide
                )
                lastRenderedFrame = target.frameIndex
                val renderMs = (System.nanoTime() - frameStartNanos) / 1_000_000.0
                adaptivePreview.onFrame(renderMs, System.currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(100)
            }
            if (target.ended) {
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
            // Jaga sinkron musik selama jalan (drift >750ms dikoreksi).
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastSyncMs >= 1_000) {
                lastSyncMs = nowMs
                syncMusic(target.positionUs)
            }
            // Pacing maks ~30 fps: frame ringan tidak dirender
            // berulang-ulang secepat mungkin.
            val spentMs = (System.nanoTime() - frameStartNanos) / 1_000_000L
            if (spentMs < 33L) delay(33L - spentMs)
        }
    }

    // Sesudah ganti/crop/hapus foto tidak ada sinkron paksa berbasis
    // timer: musik pause selama rebuild (efek plan/photos di atas)
    // dan dilanjutkan seek eksplisit syncMusic saat sesi baru siap
    // (efek playback). Timer 350 ms lama memaksa play selagi visual
    // masih membeku, musik mendahului sampai ENDED lalu ngeloop.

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

    // Export v0.6.5 masuk antrean Storage (maks 1 render berjalan,
    // sisanya antre), jalan di latar belakang, hasil tidak otomatis
    // masuk galeri dan tersimpan 24 jam di Storage.
    fun enqueueExport() {
        if (enqueueing) return
        enqueueing = true
        error = null
        val settings = exportSettings.withFps(exportFps)
        val photosSnapshot = photos
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    RenderStore.enqueue(
                        context.applicationContext, item, photosSnapshot, settings
                    )
                }
                RenderService.start(context.applicationContext)
                showQueued = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = "Export gagal masuk antrean: " +
                    "${e.message ?: "kesalahan tidak dikenal"}"
            } finally {
                enqueueing = false
            }
        }
    }
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Diizinkan atau ditolak, render tetap jalan; bedanya hanya
        // notifikasi progres/selesai. Progres selalu ada di Storage.
        enqueueExport()
    }
    fun startExportFlow() {
        showExportSheet = false
        playing = false
        try {
            musicPlayer.pause()
        } catch (e: Exception) {
            // Abaikan.
        }
        val needsNotifPermission =
            android.os.Build.VERSION.SDK_INT >= 33 &&
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needsNotifPermission) {
            // Jelaskan dulu sebelum minta izin.
            showNotifExplain = true
        } else {
            enqueueExport()
        }
    }

    BackHandler { onBack() }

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
                    .clickable { onBack() },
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
                    // Surface preview langsung; bitmap fallback di
                    // bawahnya hanya tampil sebelum surface siap.
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                isOpaque = true
                                previewTextureView[0] = this
                                surfaceTextureListener =
                                    object : TextureView.SurfaceTextureListener {
                                        override fun onSurfaceTextureAvailable(
                                            surfaceTexture: SurfaceTexture,
                                            width: Int,
                                            height: Int
                                        ) {
                                            previewSurface = Surface(surfaceTexture)
                                        }

                                        override fun onSurfaceTextureSizeChanged(
                                            surfaceTexture: SurfaceTexture,
                                            width: Int,
                                            height: Int
                                        ) = Unit

                                        override fun onSurfaceTextureDestroyed(
                                            surfaceTexture: SurfaceTexture
                                        ): Boolean {
                                            previewSurface?.release()
                                            previewSurface = null
                                            return true
                                        }

                                        override fun onSurfaceTextureUpdated(
                                            surfaceTexture: SurfaceTexture
                                        ) = Unit
                                    }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (!hasPreviewFrame && bmp != null) {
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
                    }
                    if (!hasPreviewFrame && bmp == null) {
                        // Loading bertahap ala templateviral: poster
                        // cover langsung tampil, tahap + persen kasar
                        // per tahap, editor usable di frame pertama.
                        AsyncImage(
                            model = item.coverUrl,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(12.dp)
                        ) {
                            MkBadge(
                                when {
                                    plan == null ->
                                        "Tahap 1/3 · Membaca info template… 25%"
                                    preparing || session == null ->
                                        "Tahap 2/3 · Menyiapkan efek, font & aset… 60%"
                                    else ->
                                        "Tahap 3/3 · Frame pertama… 90%"
                                },
                                dark = true
                            )
                        }
                    }
                    if (!allFilled && hasPreviewFrame) {
                        Box(modifier = Modifier.align(Alignment.BottomStart).padding(10.dp)) {
                            MkBadge("${slotCount - filledCount} slot kosong", dark = true)
                        }
                    }
                    if (preparing && hasPreviewFrame) {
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
                    .clickable(enabled = session != null) {
                        if (ended) {
                            // Putar ulang dari awal: efek playback
                            // jalan lagi dan seek eksplisit syncMusic
                            // ke 0 (satu jalur, guard ENDED di sana).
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
                // Pause selama scrub; seek-nya sekali saat selesai.
                syncMusic(positionUs)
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
                    enabled = true,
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
            // Catatan sesi soal teks/font (glyph gagal unduh dll)
            // ditampilkan di sini, bukan cuma terkubur di Detail:
            // user harus tahu kenapa teks hilang/font beda.
            val textNote = session?.notes?.firstOrNull {
                it.contains("teks", ignoreCase = true) ||
                    it.contains("glyph", ignoreCase = true) ||
                    it.contains("font", ignoreCase = true)
            }
            val info = when {
                error != null -> error!!
                textNote != null -> textNote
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
                color = if (error != null || textNote != null) {
                    Mk.Danger
                } else {
                    Mk.Muted
                },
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
                    "Pilih resolusi. Makin tinggi makin tajam, makin lama dan besar filenya. " +
                        "Render jalan di latar belakang satu per satu (yang lain antre), " +
                        "hasil masuk tab Storage selama 24 jam — tidak otomatis ke galeri. " +
                        "Dari Storage kamu bisa putar, simpan ke galeri, atau bagikan.",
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
                MkButton(
                    text = if (enqueueing) "Memasukkan ke antrean…" else "Export sekarang",
                    enabled = canExport
                ) {
                    startExportFlow()
                }
            }
        }
    }

    // ---- Penjelasan izin notifikasi sebelum diminta ----
    if (showNotifExplain) {
        AlertDialog(
            onDismissRequest = { showNotifExplain = false },
            containerColor = Mk.Bg,
            title = {
                Text("Notifikasi render", fontWeight = FontWeight.Bold, color = Mk.Ink)
            },
            text = {
                Text(
                    "Meowkit mau menampilkan notifikasi progres render, tombol " +
                        "batal, dan kabar saat video selesai/gagal, supaya render " +
                        "aman jalan di latar belakang walau aplikasi dihapus dari " +
                        "recent apps. Kalau ditolak, render tetap jalan dan " +
                        "progresnya terlihat di tab Storage.",
                    color = Mk.Muted
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showNotifExplain = false
                    notifPermissionLauncher.launch(
                        android.Manifest.permission.POST_NOTIFICATIONS
                    )
                }) {
                    Text("Izinkan", color = Mk.Ink, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showNotifExplain = false
                    enqueueExport()
                }) {
                    Text("Nanti saja", color = Mk.Muted, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // ---- Sheet masuk antrean Storage ----
    if (showQueued) {
        ModalBottomSheet(
            onDismissRequest = { showQueued = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Mk.Bg
        ) {
            Column(modifier = Modifier.padding(horizontal = 18.dp).padding(bottom = 24.dp)) {
                Text(
                    "Render masuk antrean Storage",
                    fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Mk.Ink
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Render berjalan satu per satu di latar belakang; kalau ada " +
                        "render lain, yang ini menunggu giliran. Kamu boleh keluar " +
                        "aplikasi atau menghapusnya dari recent apps, render tetap " +
                        "jalan. Force stop dari Pengaturan tetap menghentikannya " +
                        "(batas Android) dan render tercatat Terhenti di Storage.",
                    fontSize = 13.sp, color = Mk.Muted
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Hasilnya tersimpan di Storage 24 jam, tidak otomatis masuk " +
                        "galeri. Ketuk videonya di Storage untuk putar, simpan ke " +
                        "galeri, atau bagikan sebelum terhapus otomatis.",
                    fontSize = 13.sp, color = Mk.Muted
                )
                Spacer(Modifier.height(16.dp))
                MkButton(text = "Lihat di Storage") {
                    showQueued = false
                    onOpenStorage()
                }
                Spacer(Modifier.height(10.dp))
                MkSecondaryButton(text = "Tetap di editor") { showQueued = false }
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

/**
 * Cache musik template yang atomik dan tervalidasi.
 *
 * File lama dari penulisan tidak atomik bisa terpotong di tengah
 * (app mati / unduhan putus) lalu dipakai selamanya: durasi media
 * jadi pendek, seek ke target timeline gagal mendarat, player ENDED,
 * dan lagu restart dari 0 tiap sinkron. Di sini:
 * - Cache hanya dipakai bila ukurannya cocok dengan catatan validasi
 *   (file `.meta` berisi URL + ukuran unduhan utuh), atau — untuk
 *   cache lama tanpa catatan — durasinya masuk akal vs kebutuhan
 *   jendela audio. Selain itu diinvalidasi dan diunduh ulang.
 * - Unduhan ditulis ke file `.tmp`, diverifikasi Content-Length dan
 *   durasi, baru di-rename ke nama final (atomik di direktori sama).
 *   Unduhan tidak utuh tidak pernah jadi cache; dicoba sekali lagi,
 *   lalu pemanggil jatuh ke streaming.
 */
private fun ensureValidatedAudioCache(
    cacheDir: java.io.File,
    itemId: String,
    url: String,
    neededDurationMs: Long
): java.io.File {
    val dir = java.io.File(cacheDir, "template-audio").apply { mkdirs() }
    val file = java.io.File(dir, "$itemId.bin")
    val metaFile = java.io.File(dir, "$itemId.bin.meta")
    val validatedBytes = readAudioCacheMeta(metaFile, url)
    if (file.exists()) {
        val durationMs = probeAudioDurationMs(file)
        if (audioCacheUsable(file.length(), validatedBytes, durationMs, neededDurationMs)) {
            if (validatedBytes == null) {
                // Cache lama terbukti utuh dari durasinya: adopsi
                // dengan catatan validasi supaya tidak dicek ulang
                // dengan curiga setiap kali.
                writeAudioCacheMeta(metaFile, url, file.length(), durationMs)
            }
            return file
        }
        // Cache terpotong / URL berubah / ukuran berubah: invalidasi.
        file.delete()
        metaFile.delete()
    }
    repeat(2) {
        val tmpFile = java.io.File(dir, "$itemId.bin.tmp")
        tmpFile.delete()
        try {
            val (bytesWritten, contentLength) = downloadAudioToFile(url, tmpFile)
            val durationMs = probeAudioDurationMs(tmpFile)
            if (audioDownloadComplete(
                    bytesWritten, contentLength, durationMs, neededDurationMs
                )
            ) {
                if (!tmpFile.renameTo(file)) {
                    file.delete()
                    check(tmpFile.renameTo(file)) { "Cache musik gagal disimpan" }
                }
                writeAudioCacheMeta(metaFile, url, file.length(), durationMs)
                return file
            }
            // Tidak utuh (Content-Length tidak cocok / durasi jauh
            // di bawah kebutuhan tanpa Content-Length): jangan cache.
            tmpFile.delete()
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }
    throw IllegalStateException("Unduhan musik tidak utuh")
}

/** Unduh [url] ke [target]; return (byte tertulis, Content-Length). */
private fun downloadAudioToFile(
    url: String,
    target: java.io.File
): Pair<Long, Long> {
    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 60_000
        setRequestProperty("User-Agent", "MeowkitApp (Android)")
        // Identity supaya Content-Length berarti byte file sebenarnya.
        setRequestProperty("Accept-Encoding", "identity")
    }
    try {
        val code = conn.responseCode
        check(code in 200..299) { "Server musik balas kode $code" }
        val contentLength = conn.contentLengthLong
        var written = 0L
        conn.inputStream.use { input ->
            java.io.FileOutputStream(target).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    written += n
                }
                output.flush()
                output.channel.force(true)
            }
        }
        return written to contentLength
    } finally {
        conn.disconnect()
    }
}

/** Durasi audio file (ms) via metadata; null bila tidak terbaca. */
private fun probeAudioDurationMs(file: java.io.File): Long? {
    val retriever = android.media.MediaMetadataRetriever()
    return try {
        retriever.setDataSource(file.absolutePath)
        retriever.extractMetadata(
            android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
        )?.toLongOrNull()?.takeIf { it > 0L }
    } catch (e: Exception) {
        null
    } finally {
        try {
            retriever.release()
        } catch (e: Exception) {
            // Abaikan.
        }
    }
}

/** Ukuran tervalidasi dari catatan cache; null bila tidak ada/URL beda. */
private fun readAudioCacheMeta(metaFile: java.io.File, url: String): Long? {
    return try {
        if (!metaFile.exists()) return null
        val fields = metaFile.readLines().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
        }.toMap()
        if (fields["url"] != url) null
        else fields["bytes"]?.toLongOrNull()?.takeIf { it > 0L }
    } catch (e: Exception) {
        null
    }
}

/** Tulis catatan validasi cache secara atomik (tmp + rename). */
private fun writeAudioCacheMeta(
    metaFile: java.io.File,
    url: String,
    bytes: Long,
    durationMs: Long?
) {
    try {
        val tmpFile = java.io.File(metaFile.parentFile, metaFile.name + ".tmp")
        tmpFile.writeText(
            "url=$url\nbytes=$bytes\ndurationMs=${durationMs ?: -1L}\n"
        )
        if (!tmpFile.renameTo(metaFile)) {
            metaFile.delete()
            tmpFile.renameTo(metaFile)
        }
    } catch (e: Exception) {
        // Catatan gagal ditulis bukan alasan musik gagal: cache akan
        // divalidasi ulang dari durasinya pada pemakaian berikutnya.
    }
}
