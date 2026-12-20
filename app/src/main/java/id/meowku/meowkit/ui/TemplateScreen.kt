package id.meowku.meowkit.ui

import android.view.LayoutInflater

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import id.meowku.meowkit.R
import id.meowku.meowkit.data.TemplateApi
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.nextCatalogOffset
import id.meowku.meowkit.render.CATALOG_AUTOPLAY_IDLE_MS
import id.meowku.meowkit.render.catalogAutoplayReady
import id.meowku.meowkit.render.selectCatalogAutoplay
import id.meowku.meowkit.render.RenderStatus
import id.meowku.meowkit.storage.RenderStore
import androidx.compose.runtime.collectAsState
import id.meowku.meowkit.render.catalogHeaderCollapsed
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class TemplateFilter(val label: String, val app: String?) {
    SEMUA("Semua", null),
    CAPCUT("CapCut", "capcut"),
    ALIGHT("Alight Motion", "alight-motion")
}

/**
 * State katalog yang hidup di luar layar katalog (dipegang MainActivity),
 * supaya daftar, posisi scroll, filter, dan pencarian tetap persis
 * seperti terakhir ditinggal saat kembali dari detail/editor/tab lain.
 */
class CatalogState {
    var items by mutableStateOf<List<TemplateItem>>(emptyList())
    var nextOffset by mutableStateOf<Int?>(0)
    var total by mutableIntStateOf(0)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var filter by mutableStateOf(TemplateFilter.SEMUA)
    var query by mutableStateOf("")
    val gridState = LazyGridState()
    var loadJob: Job? = null
    // Seed tetap selama satu rangkaian pagination; ganti seed di
    // tengah jalan bikin item terlewat/duplikat (urutan server
    // bergantung seed).
    val seed: Int = (0..15).random()
    var pagesLoaded: Int = 0

    val fullyLoaded: Boolean get() = nextOffset == null && items.isNotEmpty()
}

@Composable
fun TemplateScreen(state: CatalogState, isActive: Boolean = true, onOpenTemplate: (TemplateItem) -> Unit) {
    val scope = rememberCoroutineScope()

    // Katalog tampil SEMUA (v0.6.8, koreksi user): metadata kartu
    // ringan, jadi seluruh halaman dimuat mengikuti `next` sampai
    // null (509+ template). Efek/font/aset baru dimuat saat masuk
    // editor, bukan di katalog. Lazy per halaman v0.6.7 salah
    // tangkap dan membuat katalog terlihat berhenti di 180.
    fun loadPages(maxPages: Int) {
        if (state.loading || state.nextOffset == null) return
        state.loading = true
        state.loadJob = scope.launch {
            try {
                var loadedPages = 0
                while (loadedPages < maxPages) {
                    val offset = state.nextOffset ?: break
                    var page: id.meowku.meowkit.data.TemplatePage? = null
                    var lastError: Exception? = null
                    for (attempt in 0 until 3) {
                        try {
                            page = TemplateApi.fetchPage(offset, seed = state.seed)
                            break
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            lastError = e
                            if (attempt < 2) delay(800L * (attempt + 1))
                        }
                    }
                    val loaded = page ?: throw (lastError
                        ?: IllegalStateException("Katalog gagal dimuat"))
                    val known = state.items.map { it.id }.toSet()
                    state.items = state.items + loaded.items.filter { it.id !in known }
                    state.pagesLoaded++
                    loadedPages++
                    state.nextOffset = nextCatalogOffset(
                        offset, loaded.nextOffset, state.pagesLoaded
                    )
                    // Total hanya dari hasil muat tuntas; field counts
                    // server tidak bisa diandalkan (absen di respons
                    // publik). Label tidak mengklaim total sebelum
                    // semua halaman tiba.
                    if (state.nextOffset == null) state.total = state.items.size
                    state.error = null
                    if (loaded.items.isEmpty()) break
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (state.items.isEmpty()) {
                    state.error =
                        "Katalog template gagal dimuat. Cek internet kamu, lalu coba lagi."
                }
                // Sebagian sudah termuat: nextOffset tetap menunjuk
                // halaman yang gagal, dilanjutkan saat tab aktif lagi.
            } finally {
                state.loading = false
            }
        }
    }

    // Muat SELURUH katalog metadata saat tab aktif; lanjutkan sisa
    // halaman yang belum termuat setiap tab aktif lagi (mis. halaman
    // gagal di tengah). Grid langsung bisa dipakai sejak halaman
    // pertama tiba, label total akurat setelah tuntas.
    LaunchedEffect(isActive) { if (isActive) loadPages(Int.MAX_VALUE) }

    val visible = state.items.filter { item ->
        (state.filter.app == null || item.app == state.filter.app) &&
            (state.query.isBlank() ||
                item.title.contains(state.query.trim(), ignoreCase = true))
    }
    var variantChoice by remember { mutableStateOf<Pair<String, List<id.meowku.meowkit.data.TemplateVariant>>?>(null) }
    var importLink by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
    var importStep by remember { mutableStateOf<String?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    fun openVariant(variant: id.meowku.meowkit.data.TemplateVariant) {
        scope.launch {
            try {
                onOpenTemplate(TemplateApi.fetchDetail(variant.id))
            } catch (e: Exception) {
                importError = "Template gagal dibuka: ${e.message ?: "coba lagi"}"
            }
        }
    }
    // Preview katalog v0.6.6 ala templateviral: kartu yang terlihat
    // otomatis muter preview-nya (muted, loop), maks 4 pemutar
    // bersamaan di HP kelas realme C25 (situs maks 6). Ketuk kartu
    // langsung buka detail; ketuk-1x play/pause v0.6.5 dihapus atas
    // permintaan user. Scroll cepat tidak memulai pemutar baru
    // (yang sudah jalan dan masih terlihat diteruskan), pindah tab
    // / buka detail menghentikan semua.
    var playingIds by remember { mutableStateOf<List<String>>(emptyList()) }
    val visibleKeys by remember {
        derivedStateOf {
            state.gridState.layoutInfo.visibleItemsInfo
                .mapNotNull { it.key as? String }
        }
    }
    val scrolling by remember {
        derivedStateOf { state.gridState.isScrollInProgress }
    }
    // Saat render export berjalan, autoplay katalog berhenti total:
    // 4 decoder preview + encoder export berebut codec di HP kelas
    // realme C25 bisa membuat export kosong/rusak (v0.6.8).
    val renderJobs by RenderStore.jobs.collectAsState()
    val renderRunning = renderJobs.any { it.status == RenderStatus.RUNNING }
    // v0.6.9 permintaan user: preview katalog menunggu kartu
    // berhenti terlihat 3 detik, tidak langsung keplay. Scroll
    // lanjut / kartu berubah membatalkan hitungan (efek restart).
    // Pilihan stabil v0.6.8 dipertahankan setelah idle tercapai.
    LaunchedEffect(visibleKeys, isActive, scrolling, renderRunning) {
        when {
            !isActive || renderRunning -> playingIds = emptyList()
            scrolling -> playingIds = playingIds.filter { it in visibleKeys }
            else -> {
                val since = System.currentTimeMillis()
                playingIds = playingIds.filter { it in visibleKeys }
                kotlinx.coroutines.delay(CATALOG_AUTOPLAY_IDLE_MS)
                if (catalogAutoplayReady(
                        visibleSinceMs = since,
                        nowMs = System.currentTimeMillis(),
                        scrolling = false,
                        isActive = true,
                        renderRunning = false
                    )
                ) {
                    playingIds = selectCatalogAutoplay(
                        visibleKeys, isActive = true, current = playingIds
                    )
                }
            }
        }
    }
    val headerCollapsed by remember {
        derivedStateOf {
            catalogHeaderCollapsed(
                state.gridState.firstVisibleItemIndex,
                state.gridState.firstVisibleItemScrollOffset
            )
        }
    }
    var infoExpanded by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        // Header ringkas: menyusut saat scroll supaya area template luas.
        // Saat menyusut yang tersisa hanya baris filter di bawah.
        androidx.compose.animation.AnimatedVisibility(visible = !headerCollapsed) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // Logo sama dengan logo Meowkit di web (pojok kiri atas).
                Image(
                    painter = painterResource(R.drawable.meowkit_logo),
                    contentDescription = "Logo Meowkit",
                    modifier = Modifier.size(34.dp).clip(RoundedCornerShape(8.dp))
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    "Template Viral",
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                    color = Mk.Ink
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    when {
                        state.fullyLoaded -> "· ${state.items.size} template"
                        state.items.isNotEmpty() ->
                            "· memuat ${state.items.size} template…"
                        else -> ""
                    },
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = state.query,
                onValueChange = { state.query = it },
                placeholder = { Text("Cari judul template…", color = Mk.Faint) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Mk.Surface,
                    unfocusedContainerColor = Mk.Surface,
                    focusedBorderColor = Mk.Accent,
                    unfocusedBorderColor = Mk.Border
                ),
                modifier = Modifier.fillMaxWidth().height(50.dp)
            )
            Spacer(Modifier.height(8.dp))
            // Tempel link template lain (CapCut/Alight Motion/TikTok/YouTube).
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = importLink,
                    onValueChange = { importLink = it; importError = null },
                    placeholder = { Text("Tempel link template…", color = Mk.Faint) },
                    singleLine = true,
                    enabled = !importing,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Mk.Surface,
                        unfocusedContainerColor = Mk.Surface,
                        focusedBorderColor = Mk.Ink,
                        unfocusedBorderColor = Mk.Ink
                    ),
                    modifier = Modifier.weight(1f).height(50.dp)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (importing || importLink.isBlank()) Mk.SurfaceMuted else Mk.Accent)
                        .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
                        .clickable(enabled = !importing && importLink.isNotBlank()) {
                            importing = true
                            importError = null
                            importStep = "Mengirim link…"
                            scope.launch {
                                try {
                                    val result = TemplateApi.importLink(context, importLink) { step ->
                                        importStep = step
                                    }
                                    importLink = ""
                                    if (result.variants.size > 1) {
                                        variantChoice = result.title to result.variants
                                    } else {
                                        openVariant(result.variants.first())
                                    }
                                } catch (e: Exception) {
                                    importError = e.message ?: "Impor gagal, coba lagi."
                                } finally {
                                    importing = false
                                    importStep = null
                                }
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(
                        if (importing) "…" else "Impor",
                        fontWeight = FontWeight.Bold, color = Mk.Ink, fontSize = 14.sp
                    )
                }
            }
            Spacer(Modifier.height(5.dp))
            Text(
                importStep ?: importError
                    ?: if (infoExpanded) {
                        "Punya template lain? Tempel link CapCut / Alight Motion / " +
                            "TikTok / YouTube di atas, nanti langsung bisa diedit di sini. Ketuk untuk tutup."
                    } else {
                        "Punya template lain? Tempel link-nya di atas ⓘ"
                    },
                fontSize = 12.sp,
                color = if (importError != null) Mk.Danger else Mk.Muted,
                modifier = Modifier.clickable { infoExpanded = !infoExpanded }
            )
        }
        }
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TemplateFilter.entries.forEach { f ->
                    val selected = state.filter == f
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) Mk.Accent else Mk.Surface)
                            .border(2.dp, Mk.Ink, RoundedCornerShape(999.dp))
                            .clickable { state.filter = f }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            f.label,
color = Mk.Ink,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    }
                }
            }
            // Total template selalu terlihat, menempel di baris filter yang
            // tetap tampil saat header menyusut karena scroll.
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    !state.fullyLoaded && state.query.isBlank() &&
                        state.filter == TemplateFilter.SEMUA ->
                        "Memuat ${state.items.size} template…"
                    state.query.isNotBlank() -> "${visible.size} hasil pencarian" +
                        if (state.fullyLoaded) "" else " (katalog masih dimuat…)"
                    state.filter == TemplateFilter.CAPCUT ->
                        "${visible.size} template CapCut" +
                            if (state.fullyLoaded) "" else " (katalog masih dimuat…)"
                    state.filter == TemplateFilter.ALIGHT ->
                        "${visible.size} template Alight Motion" +
                            if (state.fullyLoaded) "" else " (katalog masih dimuat…)"
                    else -> "${state.items.size} template"
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Mk.Muted
            )
        }

        when {
            state.items.isEmpty() && state.loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Mk.Accent)
                        Spacer(Modifier.height(12.dp))
                        Text("Memuat katalog template…", color = Mk.Muted)
                    }
                }
            }
            state.items.isEmpty() && state.error != null -> {
                Box(
                    Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "Yah, gagal dimuat",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Mk.Ink
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            state.error!!,
                            color = Mk.Muted,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(16.dp))
                        MkButton(text = "Coba lagi") {
                            state.error = null
                            state.nextOffset = 0
                            state.pagesLoaded = 0
                            loadPages(Int.MAX_VALUE)
                        }
                    }
                }
            }
            else -> {
                Box(Modifier.fillMaxSize()) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    state = state.gridState,
                    contentPadding = PaddingValues(
                        start = 16.dp, end = 16.dp, top = 2.dp, bottom = 20.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(visible, key = { it.id }) { item ->
                        TemplateCard(
                            item = item,
                            variantCount = item.projects.size,
                            playing = isActive && item.id in playingIds,
                            onOpen = {
                                playingIds = emptyList()
                                if (item.projects.size > 1) {
                                    variantChoice = item.title to item.projects
                                } else {
                                    onOpenTemplate(item)
                                }
                            }
                        )
                    }
                    if (state.loading && state.items.isNotEmpty()) {
                        item(span = { GridItemSpan(2) }) {
                            Box(
                                Modifier.fillMaxWidth().padding(14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = Mk.Accent)
                            }
                        }
                    }
                    if (!state.loading && visible.isEmpty()) {
                        item(span = { GridItemSpan(2) }) {
                            Text(
                                "Tidak ada template yang cocok. Coba kata kunci lain.",
                                color = Mk.Muted,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(20.dp)
                            )
                        }
                    }
                }
                // Tombol kecil panah ke atas: muncul setelah scroll jauh,
                // ketuk = langsung balik ke paling atas katalog.
                val showBackToTop by remember {
                    derivedStateOf { state.gridState.firstVisibleItemIndex >= 8 }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = showBackToTop,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 18.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Mk.Accent)
                            .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
                            .clickable {
                                scope.launch {
                                    state.gridState.animateScrollToItem(0)
                                }
                            }
                    ) {
                        Text(
                            "↑",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = Mk.Ink
                        )
                    }
                }
                }
            }
        }
    }

    val choice = variantChoice
    if (choice != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { variantChoice = null },
            containerColor = Mk.Bg,
            title = {
                Column {
                    Text(
                        choice.first,
                        fontWeight = FontWeight.Bold, color = Mk.Ink, fontSize = 17.sp
                    )
                    Text(
                        "Pilih salah satu untuk diedit",
                        fontSize = 13.sp, color = Mk.Muted
                    )
                }
            },
            text = {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (variant in choice.second) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Mk.Surface)
                                .border(2.dp, Mk.Ink, RoundedCornerShape(14.dp))
                                .clickable {
                                    variantChoice = null
                                    openVariant(variant)
                                }
                                .padding(8.dp)
                        ) {
                            AsyncImage(
                                model = variant.coverUrl,
                                contentDescription = variant.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(3f / 4f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Mk.SurfaceMuted)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                variant.title,
                                fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Mk.Ink,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                variant.ratio.ifBlank { "Ukuran template" },
                                fontSize = 12.sp, color = Mk.Muted
                            )
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { variantChoice = null }) {
                    Text("Batal", color = Mk.Muted, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun TemplateCard(
    item: TemplateItem,
    variantCount: Int = 1,
    playing: Boolean = false,
    onOpen: () -> Unit
) {
    MkCard {
        Column(modifier = Modifier.clickable { onOpen() }) {
            // Area video autoplay saat kartu terlihat; ketuk di mana
            // pun di kartu membuka detail.
            Box {
                AsyncImage(
                    model = item.coverUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(3f / 4f)
                        .background(Mk.SurfaceMuted)
                )
                if (playing) {
                    CatalogPreview(item)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                ) {
                    MkBadge(item.durationLabel, dark = true)
                }
                if (variantCount > 1) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                    ) {
                        MkBadge("$variantCount ukuran", accent = true)
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    MkBadge(item.appLabel, dark = true)
                }
            }
            // Papan putih deskripsi.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp)
            ) {
                Text(
                    item.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Mk.Ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(5.dp))
                Text(
                    "${item.slots} foto" +
                        if (item.ratio.isNotBlank()) "  •  ${item.ratio}" else "",
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }
        }
    }
}


/** Decoder AV1 perangkat ini ada? Dicek sekali; realme C25 umumnya tidak. */
private val deviceSupportsAv1: Boolean by lazy {
    try {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            .codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any {
                    it.equals("video/av01", ignoreCase = true)
                }
            }
    } catch (e: Exception) {
        false
    }
}

/**
 * Preview video katalog autoplay (muted, loop) untuk kartu terlihat.
 * AV1 hanya bila template punya varian AV1 DAN decoder perangkat
 * mendukung; error putar jatuh sekali ke H.264 URL yang sama tanpa
 * codec=av1.
 */
@Composable
private fun CatalogPreview(item: TemplateItem) {
    val context = LocalContext.current
    var ready by remember(item.id) { mutableStateOf(false) }
    var fellBack by remember(item.id) { mutableStateOf(false) }
    val useAv1 = item.previewAv1 && deviceSupportsAv1
    val player = remember(item.id) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(
                MediaItem.fromUri(if (useAv1) item.previewAv1Url else item.previewUrl)
            )
            repeatMode = ExoPlayer.REPEAT_MODE_ONE
            // Kecepatan asli preview (satu putaran = durasi template),
            // ditegaskan eksplisit supaya tidak ikut setelan lain.
            setPlaybackSpeed(1f)
            volume = 0f
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) ready = true
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (useAv1 && !fellBack) {
                    fellBack = true
                    ready = false
                    player.setMediaItem(MediaItem.fromUri(item.previewUrl))
                    player.prepare()
                    player.playWhenReady = true
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            // Pengaman kedua: TextureView menghormati clip Compose, jadi
            // permukaan zoom tidak bisa tembus ke kartu sebelah.
            .clip(RoundedCornerShape(14.dp))
    ) {
        AndroidView(
            factory = { ctx ->
                // Layout XML memaksa surface_type="texture_view"; PlayerView
                // programatik default-nya SurfaceView yang mengabaikan clip.
                (LayoutInflater.from(ctx)
                    .inflate(R.layout.player_texture_view, null) as PlayerView).apply {
                    this.player = player
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    clipChildren = true
                    clipToPadding = true
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                }
            },
            update = { view ->
                // View dipakai ulang di grid: ikat ulang ke player item ini.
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
                .fillMaxSize()
                .clip(RoundedCornerShape(14.dp))
        )
        if (!ready) {
            // Loading di tengah kartu selagi preview disiapkan.
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(40.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Mk.Ink.copy(alpha = 0.72f))
                    .border(1.5.dp, Mk.Accent, RoundedCornerShape(999.dp)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = Mk.Accent,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}
