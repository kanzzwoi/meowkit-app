package id.meowku.meowkit.ui

import androidx.compose.foundation.background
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
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateApi
import id.meowku.meowkit.data.TemplateItem
import kotlinx.coroutines.Job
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

    val fullyLoaded: Boolean get() = nextOffset == null && items.isNotEmpty()
}

@Composable
fun TemplateScreen(state: CatalogState, onOpenTemplate: (TemplateItem) -> Unit) {
    val scope = rememberCoroutineScope()

    fun loadAllPages() {
        if (state.loading || state.nextOffset == null) return
        state.loading = true
        state.loadJob = scope.launch {
            try {
                // Muat seluruh katalog halaman demi halaman (60 per halaman)
                // di latar belakang; grid langsung bisa dipakai sejak halaman
                // pertama tiba dan terus bertambah sampai habis.
                while (true) {
                    val offset = state.nextOffset ?: break
                    val page = TemplateApi.fetchPage(offset)
                    val known = state.items.map { it.id }.toSet()
                    state.items = state.items + page.items.filter { it.id !in known }
                    state.nextOffset = page.nextOffset
                    if (page.total > 0) state.total = page.total
                    state.error = null
                    if (page.items.isEmpty()) break
                }
            } catch (e: Exception) {
                if (state.items.isEmpty()) {
                    state.error =
                        "Katalog template gagal dimuat. Cek internet kamu, lalu coba lagi."
                }
            } finally {
                state.loading = false
            }
        }
    }

    LaunchedEffect(Unit) { loadAllPages() }

    val visible = state.items.filter { item ->
        (state.filter.app == null || item.app == state.filter.app) &&
            (state.query.isBlank() ||
                item.title.contains(state.query.trim(), ignoreCase = true))
    }

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text(
                "Template Viral",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = Mk.Ink
            )
            Spacer(Modifier.height(2.dp))
            Text(
                when {
                    state.total > 0 && state.fullyLoaded ->
                        "${state.total} template siap dipakai"
                    state.total > 0 ->
                        "Memuat ${state.items.size} dari ${state.total} template…"
                    else -> "Ketuk template untuk lihat preview-nya"
                },
                fontSize = 13.sp,
                color = Mk.Muted
            )
            Spacer(Modifier.height(12.dp))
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
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TemplateFilter.entries.forEach { f ->
                    val selected = state.filter == f
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) Mk.Ink else Mk.Surface)
                            .clickable { state.filter = f }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            f.label,
                            color = if (selected) androidx.compose.ui.graphics.Color.White
                            else Mk.Muted,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                    }
                }
            }
            if (state.query.isNotBlank() || state.filter != TemplateFilter.SEMUA) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${visible.size} template cocok",
                    fontSize = 12.sp,
                    color = Mk.Muted
                )
            }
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
                            loadAllPages()
                        }
                    }
                }
            }
            else -> {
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
                        TemplateCard(item) { onOpenTemplate(item) }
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
            }
        }
    }
}

@Composable
private fun TemplateCard(item: TemplateItem, onClick: () -> Unit) {
    MkCard(onClick = onClick) {
        Column {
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
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                ) {
                    MkBadge(item.durationLabel, dark = true)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    MkBadge(item.appLabel, dark = true)
                }
            }
            Column(modifier = Modifier.padding(10.dp)) {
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
