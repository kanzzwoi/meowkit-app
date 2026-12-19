package id.meowku.meowkit.ui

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import id.meowku.meowkit.data.TemplateApi
import id.meowku.meowkit.data.TemplateItem
import kotlinx.coroutines.launch

enum class TemplateFilter(val label: String, val app: String?) {
    SEMUA("Semua", null),
    CAPCUT("CapCut", "capcut"),
    ALIGHT("Alight Motion", "alight-motion")
}

@Composable
fun TemplateScreen(onOpenTemplate: (TemplateItem) -> Unit) {
    var items by remember { mutableStateOf<List<TemplateItem>>(emptyList()) }
    var nextOffset by remember { mutableStateOf<Int?>(0) }
    var total by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf(TemplateFilter.SEMUA) }
    var query by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()

    fun loadMore() {
        val offset = nextOffset ?: return
        if (loading) return
        loading = true
        scope.launch {
            try {
                val page = TemplateApi.fetchPage(offset)
                val known = items.map { it.id }.toSet()
                items = items + page.items.filter { it.id !in known }
                nextOffset = page.nextOffset
                total = page.total
                error = null
            } catch (e: Exception) {
                error = "Katalog template gagal dimuat. Cek internet kamu, lalu coba lagi."
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { loadMore() }

    val visible by remember(items, filter, query) {
        derivedStateOf {
            items.filter { item ->
                (filter.app == null || item.app == filter.app) &&
                    (query.isBlank() || item.title.contains(query.trim(), ignoreCase = true))
            }
        }
    }

    // Filter/pencarian client-side: kalau hasil yang tampil sedikit,
    // ambil halaman berikutnya supaya grid tidak kosong melompong.
    LaunchedEffect(visible.size, filter, query, loading) {
        if (!loading && nextOffset != null && items.isNotEmpty() && visible.size < 10) {
            loadMore()
        }
    }

    // Infinite scroll
    LaunchedEffect(gridState) {
        snapshotFlow {
            val info = gridState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= info.totalItemsCount - 6 && info.totalItemsCount > 0
        }.collect { nearEnd ->
            if (nearEnd) loadMore()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(Neo.Bg)) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(
                "Template Viral",
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Neo.Ink
            )
            Text(
                if (total > 0) "$total template siap dipakai. Ketuk untuk lihat preview-nya."
                else "Ketuk template untuk lihat preview-nya.",
                fontSize = 13.sp,
                color = Neo.Muted
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Cari judul template...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().background(Neo.White)
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TemplateFilter.entries.forEach { f ->
                    val selected = filter == f
                    Box(
                        modifier = Modifier
                            .background(if (selected) Neo.Ink else Neo.White)
                            .border(2.dp, Neo.Ink)
                            .clickable { filter = f }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            f.label,
                            color = if (selected) Neo.Yellow else Neo.Ink,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }

        when {
            items.isEmpty() && loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Neo.Ink)
                        Spacer(Modifier.height(12.dp))
                        Text("Memuat katalog template...", color = Neo.Muted)
                    }
                }
            }
            items.isEmpty() && error != null -> {
                Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Yah, gagal dimuat", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Neo.Ink)
                        Spacer(Modifier.height(8.dp))
                        Text(error!!, color = Neo.Muted, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(16.dp))
                        NeoButton(text = "Coba lagi") {
                            error = null
                            nextOffset = 0
                            loadMore()
                        }
                    }
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    state = gridState,
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(visible, key = { it.id }) { item ->
                        TemplateCard(item) { onOpenTemplate(item) }
                    }
                    if (loading && items.isNotEmpty()) {
                        item {
                            Box(
                                Modifier.fillMaxWidth().padding(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = Neo.Ink)
                            }
                        }
                    }
                    if (!loading && visible.isEmpty()) {
                        item {
                            Text(
                                "Tidak ada template yang cocok. Coba kata kunci lain.",
                                color = Neo.Muted,
                                modifier = Modifier.padding(16.dp)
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
    NeoCard(onClick = onClick) {
        Column {
            Box {
                AsyncImage(
                    model = item.coverUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(3f / 4f)
                        .background(Color(0xFFE8E2D2))
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    NeoBadge(item.appLabel)
                }
            }
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    item.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Neo.Ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    NeoBadge(item.durationLabel, Neo.White)
                    NeoBadge("${item.slots} foto", Neo.White)
                    if (item.ratio.isNotBlank()) NeoBadge(item.ratio, Neo.White)
                }
            }
        }
    }
}
