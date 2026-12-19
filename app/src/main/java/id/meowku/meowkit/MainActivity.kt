package id.meowku.meowkit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.ui.CatalogState
import id.meowku.meowkit.ui.DetailScreen
import id.meowku.meowkit.ui.Mk
import id.meowku.meowkit.ui.TemplateScreen
import id.meowku.meowkit.ui.UseTemplateScreen
import id.meowku.meowkit.storage.RenderService
import id.meowku.meowkit.storage.RenderStore
import id.meowku.meowkit.ui.StorageScreen
import id.meowku.meowkit.ui.WebScreen

class MainActivity : ComponentActivity() {
    // Ketuk notifikasi selesai/gagal membuka tab Storage item itu.
    private val openStorageJob = androidx.compose.runtime.mutableStateOf<String?>(null)
    private val openStorageTab = androidx.compose.runtime.mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rekonsiliasi render terhenti + hapus Storage lewat 24 jam
        // setiap aplikasi dibuka; antrean lama dilanjutkan.
        RenderStore.init(this)
        RenderStore.reconcileAndCleanup(this)
        RenderService.scheduleCleanupAlarm(this)
        if (RenderStore.jobs.value.any {
                it.status == id.meowku.meowkit.render.RenderStatus.QUEUED
            }
        ) {
            RenderService.start(this)
        }
        handleStorageIntent(intent)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Mk.Accent,
                    background = Mk.Bg,
                    surface = Mk.Surface,
                    onBackground = Mk.Ink,
                    onSurface = Mk.Ink
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Mk.Bg) {
                    MeowkitApp(openStorageTab, openStorageJob)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStorageIntent(intent)
    }

    private fun handleStorageIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(RenderService.EXTRA_OPEN_STORAGE, false) == true) {
            openStorageTab.value = true
            openStorageJob.value =
                intent.getStringExtra(RenderService.EXTRA_JOB_ID)
        }
    }
}

@Composable
fun MeowkitApp(
    openStorageTab: androidx.compose.runtime.MutableState<Boolean>,
    openStorageJob: androidx.compose.runtime.MutableState<String?>
) {
    var tab by remember { mutableIntStateOf(0) } // 0 Beranda, 1 Template, 2 Storage
    androidx.compose.runtime.LaunchedEffect(openStorageTab.value) {
        if (openStorageTab.value) {
            tab = 2
            openStorageTab.value = false
        }
    }
    var selected by remember { mutableStateOf<TemplateItem?>(null) }
    var usingTemplate by remember { mutableStateOf(false) }
    // State katalog dipegang di sini supaya daftar, posisi scroll,
    // filter, dan pencarian tidak hilang saat pindah tab / buka detail.
    val catalog = remember { CatalogState() }

    Column(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            // WebView selalu hidup supaya halaman tidak reload saat ganti tab.
            WebScreen(isActiveTab = tab == 0)

            if (tab == 1) {
                Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
                    // Katalog tetap terpasang di bawah detail/editor,
                    // jadi posisi scroll-nya persis seperti terakhir ditinggal.
                    TemplateScreen(
                        state = catalog,
                        isActive = selected == null,
                        onOpenTemplate = { selected = it }
                    )
                    val current = selected
                    if (current != null && usingTemplate) {
                        Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
                            UseTemplateScreen(
                                item = current,
                                onBack = { usingTemplate = false },
                                onOpenStorage = {
                                    usingTemplate = false
                                    selected = null
                                    tab = 2
                                }
                            )
                        }
                    } else if (current != null) {
                        Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
                            DetailScreen(
                                item = current,
                                onBack = { selected = null },
                                onUseTemplate = { usingTemplate = true }
                            )
                        }
                    }
                }
            }
            if (tab == 2) {
                Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
                    StorageScreen(
                        openJobId = openStorageJob.value,
                        onOpenJobConsumed = { openStorageJob.value = null }
                    )
                }
            }
        }

        // Navigasi bawah; disembunyikan saat editor terbuka (satu layar penuh).
        if (!(tab == 1 && usingTemplate)) Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Mk.Surface)
                .padding(horizontal = 24.dp, vertical = 8.dp)
        ) {
            BottomTab(
                label = "Beranda",
                icon = "⌂",
                selected = tab == 0,
                modifier = Modifier.weight(1f)
            ) { tab = 0 }
            BottomTab(
                label = "Template",
                icon = "▦",
                selected = tab == 1,
                modifier = Modifier.weight(1f)
            ) { tab = 1 }
            BottomTab(
                label = "Storage",
                icon = "▤",
                selected = tab == 2,
                modifier = Modifier.weight(1f)
            ) { tab = 2 }
        }
    }
}

@Composable
private fun BottomTab(
    label: String,
    icon: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) Mk.Accent else Mk.Surface)
            .clickable { onClick() }
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                icon,
                fontSize = 17.sp,
                color = Mk.Ink,
                fontWeight = FontWeight.Bold
            )
            Text(
                label,
                fontSize = 12.sp,
                color = Mk.Ink,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            )
        }
    }
}
