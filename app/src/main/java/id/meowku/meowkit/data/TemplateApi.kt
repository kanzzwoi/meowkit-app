package id.meowku.meowkit.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class TemplateItem(
    val id: String,
    val title: String,
    val app: String, // "capcut" | "alight-motion"
    val ratio: String,
    val width: Int,
    val height: Int,
    val durationS: Double,
    val slots: Int,
    val tier: String
) {
    val coverUrl: String get() = "$BASE/api/t/$id/cover"
    val previewUrl: String get() = "$BASE/api/t/$id/preview"
    val appLabel: String get() = if (app == "capcut") "CapCut" else "Alight Motion"
    val durationLabel: String
        get() {
            val total = durationS.toInt()
            return if (total >= 60) "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
            else "$total dtk"
        }

    companion object {
        const val BASE = "https://templateviral.web.id"
    }
}

data class TemplatePage(
    val items: List<TemplateItem>,
    val nextOffset: Int?,
    val total: Int
)

/**
 * Katalog template diambil langsung dari API templateviral, tidak ditanam di APK.
 * GET https://templateviral.web.id/api/templates?limit=60&offset={n}
 * (server membatasi limit maks 60 per halaman; katalog penuh diambil
 * halaman demi halaman sampai `next` kosong.)
 */
object TemplateApi {

    const val PAGE_SIZE = 60

    suspend fun fetchPage(offset: Int, limit: Int = PAGE_SIZE): TemplatePage =
        withContext(Dispatchers.IO) {
            val url = URL("${TemplateItem.BASE}/api/templates?limit=$limit&offset=$offset")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "MeowkitApp/0.3.0 (Android)")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Server template balas kode $code")
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                parsePage(JSONObject(body))
            } finally {
                conn.disconnect()
            }
        }

    private fun parsePage(root: JSONObject): TemplatePage {
        val arr = root.optJSONArray("items")
        val items = mutableListOf<TemplateItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                items += TemplateItem(
                    id = o.optString("id"),
                    title = o.optString("title", "Tanpa judul"),
                    app = o.optString("app"),
                    ratio = o.optString("ratio"),
                    width = o.optInt("width"),
                    height = o.optInt("height"),
                    durationS = o.optDouble("duration_s", 0.0),
                    slots = o.optInt("slots", 0),
                    tier = o.optString("tier")
                )
            }
        }
        val nextRaw = if (root.isNull("next")) null else root.optString("next")
        val nextOffset = nextRaw?.toIntOrNull()
        val total = root.optJSONObject("counts")?.optInt("all", 0) ?: 0
        return TemplatePage(items, nextOffset, total)
    }
}
