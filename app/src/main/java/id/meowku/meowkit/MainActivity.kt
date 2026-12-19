package id.meowku.meowkit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.ui.DetailScreen
import id.meowku.meowkit.ui.Neo
import id.meowku.meowkit.ui.TemplateScreen
import id.meowku.meowkit.ui.UseTemplateScreen
import id.meowku.meowkit.ui.WebScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Neo.Ink,
                    background = Neo.Bg,
                    surface = Neo.White
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Neo.Bg) {
                    MeowkitApp()
                }
            }
        }
    }
}

@Composable
fun MeowkitApp() {
    var tab by remember { mutableIntStateOf(0) } // 0 = Beranda, 1 = Template
    var selected by remember { mutableStateOf<TemplateItem?>(null) }
    var usingTemplate by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().background(Neo.Bg)) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            // WebView selalu hidup supaya halaman tidak reload saat ganti tab.
            WebScreen(isActiveTab = tab == 0)

            if (tab == 1) {
                Box(modifier = Modifier.fillMaxSize().background(Neo.Bg)) {
                    val current = selected
                    when {
                        current != null && usingTemplate -> UseTemplateScreen(
                            item = current,
                            onBack = { usingTemplate = false }
                        )
                        current != null -> DetailScreen(
                            item = current,
                            onBack = { selected = null },
                            onUseTemplate = { usingTemplate = true }
                        )
                        else -> TemplateScreen(onOpenTemplate = { selected = it })
                    }
                }
            }
        }

        // Navigasi bawah
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Neo.White)
                .border(2.dp, Neo.Ink)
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
            .background(if (selected) Neo.Yellow else Neo.White)
            .clickable { onClick() }
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(icon, fontSize = 18.sp, color = Neo.Ink, fontWeight = FontWeight.Bold)
            Text(
                label,
                fontSize = 12.sp,
                color = Neo.Ink,
                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Normal
            )
        }
    }
}
