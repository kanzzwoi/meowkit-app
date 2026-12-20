package id.meowku.meowkit.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Satu varian ukuran dari paket template yang sama (field `projects`). */
data class TemplateVariant(
    val id: String,
    val title: String,
    val ratio: String
) {
    val coverUrl: String get() = "${TemplateItem.BASE}/api/t/$id/cover"
}

data class TemplateItem(
    val id: String,
    val title: String,
    val app: String, // "capcut" | "alight-motion"
    val ratio: String,
    val width: Int,
    val height: Int,
    val durationS: Double,
    val slots: Int,
    val tier: String,
    val projects: List<TemplateVariant> = emptyList(),
    val previewAv1: Boolean = false,
    val previewVersion: String = ""
) {
    val coverUrl: String get() = "$BASE/api/t/$id/cover"
    /** Preview kartu H.264 (selalu ada). */
    val previewUrl: String
        get() = "$BASE/api/t/$id/preview.mp4" +
            if (previewVersion.isNotBlank()) "?v=$previewVersion" else ""
    /** Preview kartu AV1 (474/509, ±separuh ukuran); hanya bila decoder mendukung. */
    val previewAv1Url: String
        get() = "$BASE/api/t/$id/preview.mp4?codec=av1" +
            if (previewVersion.isNotBlank()) "&v=$previewVersion" else ""
    /** URL media bawaan template (foto slot/overlay/musik) per material id. */
    fun mediaUrl(materialId: String): String = "$BASE/api/t/$id/media/$materialId"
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

/** Hasil impor link: daftar varian template yang siap diedit. */
data class ImportResult(
    val title: String,
    val variants: List<TemplateVariant>
)

/**
 * Katalog + impor template dari API templateviral, tidak ditanam di APK.
 *
 * Impor link (teruji 19 Des 2026):
 * - POST /api/imports {"url": link} menerima link CapCut / Alight Motion.
 *   Link TikTok/YouTube lewat POST /api/resolve-link dulu untuk mencari
 *   preset di deskripsi/komentar, lalu preset-nya diimpor.
 * - Respons POST memasang cookie guest; polling GET /api/imports/{id}
 *   WAJIB memakai cookie yang sama, tanpa itu server balas 404.
 *   Cookie disimpan persisten di SharedPreferences aplikasi.
 * - Hasil impor adalah id template biasa (status pending, tidak masuk
 *   katalog publik, preview video bisa 404; cover + job tetap jalan).
 */
object TemplateApi {

    const val PAGE_SIZE = 60
    private const val PREFS = "templateviral"
    private const val KEY_COOKIES = "guest_cookies"
    private const val KEY_IMPORTED_IDS = "imported_ids"

    // ------------------------------------------------------------ katalog

    /**
     * Satu halaman katalog. [seed] harus sama selama satu rangkaian
     * pagination (urutan server bergantung seed; ganti seed di tengah
     * bikin item terlewat/duplikat). Ikuti `next` sampai null:
     * total 20 Des 2026 = 509, bukan 300.
     */
    suspend fun fetchPage(
        offset: Int,
        limit: Int = PAGE_SIZE,
        seed: Int = 0
    ): TemplatePage =
        withContext(Dispatchers.IO) {
            val url = URL(
                "${TemplateItem.BASE}/api/templates?kind=all&limit=$limit" +
                    "&offset=$offset&seed=$seed"
            )
            val conn = open(url)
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

    /** Detail satu template (untuk varian terpilih / hasil impor). */
    suspend fun fetchDetail(id: String): TemplateItem = withContext(Dispatchers.IO) {
        val conn = open(URL("${TemplateItem.BASE}/api/t/$id"))
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Template tidak ditemukan (kode $code)")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            // Detail bisa terbungkus {"item": {...}} atau langsung objeknya.
            parseItem(root.optJSONObject("item") ?: root)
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
                items += parseItem(o)
            }
        }
        val nextRaw = if (root.isNull("next")) null else root.optString("next")
        val nextOffset = nextRaw?.toIntOrNull()
        val total = root.optJSONObject("counts")?.optInt("all", 0) ?: 0
        return TemplatePage(items, nextOffset, total)
    }

    private fun parseItem(o: JSONObject): TemplateItem {
        val projects = mutableListOf<TemplateVariant>()
        val arr = o.optJSONArray("projects")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                val vid = v.optString("id")
                if (vid.isNotBlank()) {
                    projects += TemplateVariant(
                        id = vid,
                        title = v.optString("title", "Tanpa judul"),
                        ratio = v.optString("ratio")
                    )
                }
            }
        }
        return TemplateItem(
            id = o.optString("id"),
            title = o.optString("title", "Tanpa judul"),
            app = o.optString("app"),
            ratio = o.optString("ratio"),
            width = o.optInt("width"),
            height = o.optInt("height"),
            durationS = o.optDouble("duration_s", 0.0),
            slots = o.optInt("slots", 0),
            tier = o.optString("tier"),
            projects = projects,
            previewAv1 = o.optBoolean("preview_av1", false),
            previewVersion = o.optString("preview_v")
        )
    }

    // ------------------------------------------------------------ impor link

    /**
     * Impor template dari link CapCut/Alight Motion/TikTok/YouTube.
     * [onStep] menerima label proses bahasa manusia untuk UI.
     */
    suspend fun importLink(
        context: Context,
        rawLink: String,
        onStep: (String) -> Unit
    ): ImportResult = withContext(Dispatchers.IO) {
        val link = normalizeLink(rawLink)
            ?: throw IllegalArgumentException(
                "Link tidak dikenali. Tempel link template CapCut, " +
                    "Alight Motion, TikTok, atau YouTube ya."
            )
        val isSocial = link.contains("tiktok.com") || link.contains("youtube.com") ||
            link.contains("youtu.be")
        if (isSocial) {
            onStep("Mencari link preset di video itu…")
            val preset = resolveSocialLink(context, link)
            importPreset(context, preset.first, preset.second, onStep)
        } else {
            importPreset(context, link, null, onStep)
        }
    }

    /** ID CapCut polos 15-25 digit dinormalisasi jadi link template-detail. */
    private fun normalizeLink(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // Ambil URL pertama dari teks tempelan (sering ada teks tambahan).
        val urlMatch = Regex("""https?://[^\s]+""").find(text)?.value
        if (urlMatch != null) return urlMatch.trimEnd('.', ',', ')')
        if (text.matches(Regex("""\d{15,25}"""))) {
            return "https://www.capcut.com/template-detail/$text"
        }
        return null
    }

    /** TikTok/YouTube -> link preset + source_post. Return preset link to source. */
    private suspend fun resolveSocialLink(
        context: Context,
        link: String
    ): Pair<String, JSONObject?> {
        val key = UUID.randomUUID().toString().replace("-", "")
        val body = JSONObject().put("url", link).put("key", key)
        val (code, json) = postJson(context, "/api/resolve-link", body)
        if (code !in 200..299 || json == null) {
            throw IllegalStateException(
                "Link video itu tidak bisa dibaca. Pastikan link TikTok/YouTube-nya benar."
            )
        }
        val presets = json.optJSONArray("presets")
        if (presets == null || presets.length() == 0) {
            throw IllegalStateException(
                "Tidak ketemu link preset CapCut/Alight Motion di video itu. " +
                    "Coba tempel link template-nya langsung."
            )
        }
        // Utamakan preset yang sudah jadi template / tidak menunggu review.
        var chosen: JSONObject? = null
        for (i in 0 until presets.length()) {
            val p = presets.optJSONObject(i) ?: continue
            if (p.optString("link").isBlank()) continue
            if (chosen == null) chosen = p
            if (!p.optBoolean("awaiting_review", false)) {
                chosen = p
                break
            }
        }
        val presetLink = chosen?.optString("link")?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException(
                "Preset di video itu belum bisa diimpor. Coba link template langsung."
            )
        val post = json.optJSONObject("post")
        val sourcePost = if (post != null) {
            JSONObject()
                .put("url", post.optString("url", link))
                .put("platform", post.optString("platform"))
                .put("author", post.optString("author"))
                .put("title", post.optString("title"))
                .put("found_in", chosen.optString("found_in"))
        } else {
            null
        }
        return presetLink to sourcePost
    }

    private suspend fun importPreset(
        context: Context,
        link: String,
        sourcePost: JSONObject?,
        onStep: (String) -> Unit
    ): ImportResult {
        onStep("Mengirim link ke server template…")
        val body = JSONObject().put("url", link)
        if (sourcePost != null) body.put("source_post", sourcePost)
        val (code, json) = postJson(context, "/api/imports", body)
        if (code == 400) {
            throw IllegalArgumentException(
                "Link itu bukan link template CapCut/Alight Motion. " +
                    "Tempel link template-nya, atau link video TikTok/YouTube-nya."
            )
        }
        if (json == null) {
            throw IllegalStateException("Server template tidak menjawab. Coba lagi sebentar.")
        }
        // Template sudah pernah diimpor: langsung dapat variannya.
        if (json.optString("status") == "exists") {
            val variants = parseVariants(json.optJSONArray("templates"))
            if (variants.isEmpty()) {
                throw IllegalStateException("Template itu sudah ada tapi datanya kosong.")
            }
            rememberImported(context, variants.map { it.id })
            return ImportResult(json.optString("title", variants.first().title), variants)
        }
        val importId = json.optString("id")
        if (importId.isBlank()) {
            throw IllegalStateException("Impor gagal dimulai. Coba tempel link-nya lagi.")
        }
        // Polling status dengan cookie guest yang sama (wajib).
        val deadline = System.currentTimeMillis() + 180_000L
        while (System.currentTimeMillis() < deadline) {
            delay(2_500L)
            val (pollCode, poll) = getJson(context, "/api/imports/$importId")
            if (pollCode == 404 || poll == null) {
                throw IllegalStateException(
                    "Sesi impor kedaluwarsa. Tempel link-nya lagi ya."
                )
            }
            when (poll.optString("status")) {
                "done" -> {
                    val variants = parseVariants(poll.optJSONArray("templates"))
                    if (variants.isEmpty()) {
                        throw IllegalStateException(
                            "Impor selesai tapi template-nya kosong. Coba link lain."
                        )
                    }
                    rememberImported(context, variants.map { it.id })
                    return ImportResult(
                        poll.optString("title", variants.first().title), variants
                    )
                }
                "error" -> throw IllegalStateException(
                    "Template dari link itu tidak bisa diimpor. " +
                        "Periksa link-nya, pastikan template-nya masih publik, lalu coba lagi."
                )
                else -> {
                    // Tampilkan antrean + tahap server apa adanya
                    // (queued/building + step), bukan spinner buta.
                    val status = poll.optString("status")
                    val queuePos = listOf(
                        "queue_position", "queuePosition", "position",
                        "queue", "ahead"
                    ).firstNotNullOfOrNull { key ->
                        poll.optInt(key, -1).takeIf { it >= 0 }
                    }
                    val stepLabel = when (poll.optString("step")) {
                        "Fetching template", "Downloading template" ->
                            "Mengambil template…"
                        "Reading the project" -> "Membaca proyek template…"
                        "Building template", "Preparing template" ->
                            "Menyiapkan template…"
                        "Checking fonts" -> "Memeriksa font…"
                        "Compiling effects" -> "Mengompilasi efek…"
                        "Importing template" -> "Mengimpor template…"
                        else -> poll.optString("step")
                            .ifBlank { "Memproses template…" }
                    }
                    onStep(
                        when {
                            status == "queued" && queuePos != null ->
                                "Antre di server (posisi $queuePos)…"
                            status == "queued" -> "Antre di server…"
                            queuePos != null -> "$stepLabel (antre $queuePos)"
                            else -> stepLabel
                        }
                    )
                }
            }
        }
        throw IllegalStateException(
            "Impor kelamaan (lebih dari 3 menit). Coba lagi, servernya lagi antre."
        )
    }

    private fun parseVariants(arr: JSONArray?): List<TemplateVariant> {
        val out = mutableListOf<TemplateVariant>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                val id = v.optString("id")
                if (id.isNotBlank()) {
                    out += TemplateVariant(
                        id = id,
                        title = v.optString("title", "Tanpa judul"),
                        ratio = v.optString("ratio")
                    )
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------ HTTP + cookie

    private fun open(url: URL): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "MeowkitApp/0.5.0 (Android)")
        }

    private fun loadCookies(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_COOKIES, null)

    private fun saveCookies(context: Context, conn: HttpURLConnection) {
        val setCookies = conn.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
        if (setCookies.isEmpty()) return
        val pairs = setCookies.mapNotNull { raw ->
            val first = raw.substringBefore(';').trim()
            if (first.contains('=')) first else null
        }
        if (pairs.isEmpty()) return
        // Gabung dengan cookie lama (nama sama ditimpa yang baru).
        val merged = LinkedHashMap<String, String>()
        loadCookies(context)?.split("; ")?.forEach { pair ->
            val name = pair.substringBefore('=')
            if (name.isNotBlank()) merged[name] = pair
        }
        for (pair in pairs) merged[pair.substringBefore('=')] = pair
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_COOKIES, merged.values.joinToString("; "))
            .apply()
    }

    private fun rememberImported(context: Context, ids: List<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = prefs.getString(KEY_IMPORTED_IDS, "") ?: ""
        val all = (old.split(",").filter { it.isNotBlank() } + ids).distinct()
        prefs.edit().putString(KEY_IMPORTED_IDS, all.joinToString(",")).apply()
    }

    private fun postJson(
        context: Context,
        path: String,
        body: JSONObject
    ): Pair<Int, JSONObject?> {
        val conn = open(URL(TemplateItem.BASE + path))
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            loadCookies(context)?.let { conn.setRequestProperty("Cookie", it) }
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            saveCookies(context, conn)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to runCatching { JSONObject(text) }.getOrNull()
        } finally {
            conn.disconnect()
        }
    }

    private fun getJson(context: Context, path: String): Pair<Int, JSONObject?> {
        val conn = open(URL(TemplateItem.BASE + path))
        try {
            loadCookies(context)?.let { conn.setRequestProperty("Cookie", it) }
            val code = conn.responseCode
            saveCookies(context, conn)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to runCatching { JSONObject(text) }.getOrNull()
        } finally {
            conn.disconnect()
        }
    }
}
