package id.meowku.meowkit.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebSettings
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.io.FileOutputStream

const val MEOWKIT_WEB_URL = "https://meowkit.zone.id"

/** Host yang boleh dimuat sebagai halaman di dalam WebView aplikasi. */
private const val MEOWKIT_HOST = "meowkit.zone.id"

/** Batas base64 jembatan unduhan blob (±150 MB berkas). */
private const val MAX_BASE64_CHARS = 200_000_000

/** Ekstensi yang tidak pernah diunduh aplikasi (berkas install/eksekusi). */
private val BLOCKED_DOWNLOAD_EXTENSIONS =
    setOf("apk", "aab", "xapk", "apks", "exe", "msi", "dex", "jar", "sh", "bat")

private fun isBlockedDownloadName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() in BLOCKED_DOWNLOAD_EXTENSIONS

private fun isMeowkitHost(host: String?): Boolean =
    host != null && (host == MEOWKIT_HOST || host.endsWith(".$MEOWKIT_HOST"))

const val APP_USER_AGENT_MARKER = "MeowkitApp/0.3.0"

/** Jembatan JS untuk unduhan blob: (hasil fitur downloader/HD di web). */
class BlobDownloadBridge(private val context: Context) {
    @JavascriptInterface
    fun saveBase64(fileName: String, mimeType: String, base64Data: String) {
        try {
            // Jembatan ini hanya untuk hasil unduhan media dari web Meowkit:
            // batasi ukuran dan tolak berkas yang bisa dieksekusi/diinstall.
            if (base64Data.length > MAX_BASE64_CHARS) {
                throw IllegalStateException("File terlalu besar untuk diunduh dari aplikasi")
            }
            val safeName = fileName.ifBlank { "meowkit-unduhan" }
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            if (isBlockedDownloadName(safeName)) {
                throw IllegalStateException("Jenis file ini tidak diunduh dari aplikasi")
            }
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: throw IllegalStateException("MediaStore menolak file")
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                dir.mkdirs()
                FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
            }
            toast(context, "Selesai diunduh: $safeName (folder Download)")
        } catch (e: Exception) {
            toast(context, "Unduhan gagal disimpan: ${e.message}")
        }
    }

    @JavascriptInterface
    fun onError(message: String) {
        toast(context, "Unduhan gagal: $message")
    }

    private fun toast(ctx: Context, msg: String) {
        (ctx as? Activity)?.runOnUiThread {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(isActiveTab: Boolean) {
    val context = LocalContext.current
    var progress by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var fileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileCallback
        fileCallback = null
        if (callback != null) {
            val uris = if (result.resultCode == Activity.RESULT_OK) {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            } else {
                null
            }
            callback.onReceiveValue(uris)
        }
    }

    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // WebView hanya memuat web Meowkit lewat HTTPS: akses berkas lokal,
            // konten campuran, dan jendela popup otomatis dimatikan.
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                settings.safeBrowsingEnabled = true
            }
            settings.userAgentString = settings.userAgentString + " " + APP_USER_AGENT_MARKER

            addJavascriptInterface(BlobDownloadBridge(context), "MeowkitBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    val url = uri.toString()
                    // Iframe/embed (mis. pemutar) bukan navigasi halaman utama.
                    if (!request.isForMainFrame) return false
                    if (uri.scheme == "https" && isMeowkitHost(uri.host)) {
                        return false // halaman Meowkit tetap di dalam aplikasi
                    }
                    if (uri.scheme == "https" || uri.scheme == "http") {
                        // Tautan ke situs luar dibuka di browser, tidak dimuat
                        // di WebView aplikasi.
                        return try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                            true
                        } catch (e: Exception) {
                            Toast.makeText(context, "Tidak ada browser untuk membuka tautan itu", Toast.LENGTH_SHORT).show()
                            true
                        }
                    }
                    // Skema komunikasi umum boleh dilempar ke aplikasi luar;
                    // skema lain (intent:, file:, javascript:, data:) diblokir.
                    if (uri.scheme in setOf("tel", "mailto", "sms", "whatsapp", "tg")) {
                        return try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            true
                        } catch (e: Exception) {
                            Toast.makeText(context, "Tidak ada aplikasi untuk membuka tautan itu", Toast.LENGTH_SHORT).show()
                            true
                        }
                    }
                    Toast.makeText(context, "Tautan ini tidak dibuka dari aplikasi", Toast.LENGTH_SHORT).show()
                    return true
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        loadError = "Halaman gagal dimuat. Cek koneksi internet kamu, lalu coba lagi."
                    }
                }

                override fun onPageFinished(view: WebView, url: String) {
                    loadError = null
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, newProgress: Int) {
                    progress = newProgress
                }

                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try {
                        fileChooserLauncher.launch(params.createIntent())
                        true
                    } catch (e: Exception) {
                        fileCallback = null
                        Toast.makeText(context, "Tidak bisa membuka pemilih file", Toast.LENGTH_SHORT).show()
                        false
                    }
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                when {
                    isBlockedDownloadName(fileName) -> Toast.makeText(
                        context,
                        "Jenis file ini tidak diunduh dari aplikasi",
                        Toast.LENGTH_SHORT
                    ).show()
                    url.startsWith("blob:") -> downloadBlob(this, url, fileName)
                    // Unduhan berkas yang user picu dari fitur web (termasuk
                    // /api/download) tetap jalan selama HTTPS.
                    url.startsWith("https://") ->
                        downloadWithManager(context, url, userAgent, fileName, mimeType)
                    else -> Toast.makeText(
                        context,
                        "Unduhan ini tidak didukung dari aplikasi",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            loadUrl(MEOWKIT_WEB_URL)
        }
    }

    BackHandler(enabled = isActiveTab) {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            (context as? Activity)?.finish()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Mk.Bg)) {
        AndroidView(factory = { webView }, modifier = Modifier.fillMaxSize())

        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                color = Mk.Accent,
                trackColor = Mk.AccentSoft,
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
            )
        }

        loadError?.let { msg ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Mk.Bg)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(Modifier.height(80.dp))
                Text("Yah, gagal dimuat", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Mk.Ink)
                Spacer(Modifier.height(8.dp))
                Text(msg, color = Mk.Muted, textAlign = TextAlign.Center)
                Spacer(Modifier.height(20.dp))
                MkButton(text = "Coba lagi") {
                    loadError = null
                    webView.reload()
                }
            }
        }
    }
}

private fun downloadWithManager(
    context: Context,
    url: String,
    userAgent: String?,
    fileName: String,
    mimeType: String?
) {
    try {
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setMimeType(mimeType)
            addRequestHeader("User-Agent", userAgent ?: APP_USER_AGENT_MARKER)
            // Cookie sesi hanya diteruskan ke host Meowkit sendiri.
            if (isMeowkitHost(Uri.parse(url).host)) {
                CookieManager.getInstance().getCookie(url)?.let {
                    addRequestHeader("Cookie", it)
                }
            }
            setTitle(fileName)
            setDescription("Mengunduh dari Meowkit")
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        Toast.makeText(
            context,
            "Mengunduh $fileName — cek notifikasi / folder Download",
            Toast.LENGTH_LONG
        ).show()
    } catch (e: Exception) {
        Toast.makeText(context, "Unduhan gagal dimulai: ${e.message}", Toast.LENGTH_LONG).show()
    }
}

private fun downloadBlob(webView: WebView, blobUrl: String, fileName: String) {
    Toast.makeText(webView.context, "Menyiapkan unduhan $fileName...", Toast.LENGTH_SHORT).show()
    val safeName = fileName.replace("'", "")
    val js = """
        (function() {
          fetch('$blobUrl').then(function(r) { return r.blob(); }).then(function(b) {
            var reader = new FileReader();
            reader.onloadend = function() {
              var base64 = reader.result.split(',')[1];
              MeowkitBridge.saveBase64('$safeName', b.type, base64);
            };
            reader.readAsDataURL(b);
          }).catch(function(e) { MeowkitBridge.onError(String(e)); });
        })();
    """.trimIndent()
    webView.evaluateJavascript(js, null)
}
