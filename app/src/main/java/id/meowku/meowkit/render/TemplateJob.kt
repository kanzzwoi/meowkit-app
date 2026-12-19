package id.meowku.meowkit.render

import android.graphics.Color
import android.net.Uri
import id.meowku.meowkit.data.TemplateItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Rencana render satu template, hasil membaca GET /api/t/{id}/job.
 *
 * Dua mode jujur:
 * - [AmPlan]: subset layer Alight Motion dirender native (timing, urutan,
 *   opacity, transform matriks, fill media/warna/gradien). Efek shader dan
 *   fitur lain yang belum didukung didaftar di [RenderPlan.unsupported].
 * - [SimplePlan]: foto tampil full-frame mengikuti timing slot (CapCut,
 *   atau fallback bila data layer tidak bisa dibaca).
 */
sealed interface RenderPlan {
    val durationS: Double
    val width: Int
    val height: Int
    val slotCount: Int
    val audioUrl: String?
    val audioStartS: Double
    val modeLabel: String
    val modeDescription: String
    val unsupported: List<String>
}

class AmPlan(
    override val durationS: Double,
    override val width: Int,
    override val height: Int,
    override val slotCount: Int,
    override val audioUrl: String?,
    override val audioStartS: Double,
    override val unsupported: List<String>,
    val fps: Int,
    val frames: Int,
    val bgColor: Int,
    val layers: List<AmLayer>,
    val tracksFile: String?,
    val slotStartsUs: List<Long>
) : RenderPlan {
    override val modeLabel: String = "Mode layer template"
    override val modeDescription: String =
        "Foto kamu mengikuti gerakan, timing, dan susunan layer template " +
            "aslinya. Efek shader di bawah belum ikut dirender, jadi hasil " +
            "bisa beda dari preview di bagian efeknya."
}

class SimplePlan(
    override val durationS: Double,
    override val width: Int,
    override val height: Int,
    override val slotCount: Int,
    override val audioUrl: String?,
    override val audioStartS: Double,
    override val unsupported: List<String>,
    val slotStartsUs: List<Long>,
    val reason: String
) : RenderPlan {
    override val modeLabel: String = "Mode sederhana"
    override val modeDescription: String =
        "Mode sederhana: efek template belum ikut, foto tampil full-frame " +
            "mengikuti timing template dengan transisi fade dan zoom pelan. " +
            reason
}

enum class FillKind { MEDIA_SLOT, MEDIA_ASSET, COLOR, GRADIENT, NONE }

class AmLayer(
    val index: Int,
    val start: Int,
    val stop: Int,
    val orderKey: LayerOrderKey,
    val blending: String,
    val opacityConst: Float,
    val opacityTrack: TrackRef?,
    val matrixConst: Affine?,
    val matrixTrack: TrackRef?,
    val shape: String,
    val radius: Float,
    val layerWidth: Float,
    val fill: FillKind,
    val slotIndex: Int,
    val assetFile: String?,
    val mediaWidth: Int,
    val mediaHeight: Int,
    val mediaFill: String,
    val fillColor: Int,
    val gradient: GradientSpec?,
    val strokeColor: Int,
    val strokeSize: Float
) {
    fun matrixAt(relFrame: Int, tracks: FloatArray?): Affine {
        matrixConst?.let { return it }
        val ref = matrixTrack ?: return Affine.IDENTITY
        if (tracks == null || tracks.isEmpty()) return Affine.IDENTITY
        val base = ref.indexAt(relFrame, tracks.size)
        val m = FloatArray(16)
        for (i in 0 until 16) {
            m[i] = if (base + i < tracks.size) tracks[base + i] else 0f
        }
        return Affine.fromMatrix16(m)
    }

    fun opacityAt(relFrame: Int, tracks: FloatArray?): Float {
        val ref = opacityTrack ?: return opacityConst
        if (tracks == null || tracks.isEmpty()) return opacityConst
        val idx = ref.indexAt(relFrame, tracks.size)
        return if (idx < tracks.size) tracks[idx].coerceIn(0f, 1f) else opacityConst
    }
}

class GradientSpec(
    val startX: Float, val startY: Float,
    val endX: Float, val endY: Float,
    val startColor: Int, val endColor: Int
)

object TemplateJob {

    suspend fun loadPlan(item: TemplateItem): RenderPlan = withContext(Dispatchers.IO) {
        try {
            val body = httpGetText("${TemplateItem.BASE}/api/t/${item.id}/job")
            parsePlan(item, JSONObject(body))
        } catch (e: Exception) {
            SimplePlan(
                durationS = if (item.durationS > 0) item.durationS else 10.0,
                width = if (item.width > 0) item.width else 720,
                height = if (item.height > 0) item.height else 1280,
                slotCount = item.slots.coerceAtLeast(1),
                audioUrl = null,
                audioStartS = 0.0,
                unsupported = listOf("efek template", "musik template (info template gagal diambil)"),
                slotStartsUs = emptyList(),
                reason = "Info detail template gagal diambil dari server, " +
                    "jadi timing foto dibagi rata dan tanpa musik."
            )
        }
    }

    private fun parsePlan(item: TemplateItem, root: JSONObject): RenderPlan {
        val slots = root.optJSONArray("slots")
        val slotStarts = mutableListOf<Long>()
        val slotAmKeys = mutableListOf<String>()
        if (slots != null) {
            for (i in 0 until slots.length()) {
                val s = slots.optJSONObject(i) ?: continue
                slotStarts += s.optLong("start_us", 0L)
                slotAmKeys += s.optString("am_key", "")
            }
        }
        val slotCount = maxOf(item.slots, slotStarts.size).coerceAtLeast(1)
        val engine = root.optString("engine")
        val scene = root.optJSONObject("scene")
        return if (engine == "am" && scene != null) {
            parseAm(item, root, scene, slotStarts, slotAmKeys, slotCount)
        } else {
            parseSimple(item, root, slotStarts, slotCount)
        }
    }

    private fun parseSimple(
        item: TemplateItem,
        root: JSONObject,
        slotStarts: List<Long>,
        slotCount: Int
    ): RenderPlan {
        val meta = root.optJSONObject("meta")
        val draft = root.optJSONObject("draft")
        var durationS = meta?.optDouble("duration_s", 0.0) ?: 0.0
        if (durationS <= 0 && draft != null) {
            durationS = draft.optLong("duration", 0L) / 1_000_000.0
        }
        if (durationS <= 0) durationS = if (item.durationS > 0) item.durationS else 10.0
        val width = meta?.optInt("width", 0)?.takeIf { it > 0 } ?: item.width.takeIf { it > 0 } ?: 720
        val height = meta?.optInt("height", 0)?.takeIf { it > 0 } ?: item.height.takeIf { it > 0 } ?: 1280

        // Musik CapCut: material audio pertama, diunduh lewat /media/{id}.
        var audioUrl: String? = null
        val audios = draft?.optJSONObject("materials")?.optJSONArray("audios")
        if (audios != null && audios.length() > 0) {
            val audioId = audios.optJSONObject(0)?.optString("id", "") ?: ""
            if (audioId.isNotBlank()) {
                audioUrl = "${TemplateItem.BASE}/api/t/${item.id}/media/${Uri.encode(audioId)}"
            }
        }
        val unsupported = mutableListOf("efek, animasi, dan transisi CapCut")
        if (audioUrl == null) unsupported += "musik template (tidak ditemukan)"
        return SimplePlan(
            durationS = durationS,
            width = width,
            height = height,
            slotCount = slotCount,
            audioUrl = audioUrl,
            audioStartS = 0.0,
            unsupported = unsupported,
            slotStartsUs = slotStarts,
            reason = "Template CapCut dirender dengan mode ini karena mesin " +
                "render CapCut tidak bisa ditiru persis di aplikasi ini."
        )
    }

    private fun parseAm(
        item: TemplateItem,
        root: JSONObject,
        scene: JSONObject,
        slotStarts: List<Long>,
        slotAmKeys: List<String>,
        slotCount: Int
    ): RenderPlan {
        val width = scene.optInt("width", 720).coerceAtLeast(2)
        val height = scene.optInt("height", 1280).coerceAtLeast(2)
        val fps = scene.optInt("fps", 30).coerceIn(1, 120)
        val frames = scene.optInt("frames", 0)
        val durationS = if (frames > 0) frames.toDouble() / fps
        else if (item.durationS > 0) item.durationS else 10.0
        val bgColor = colorFromArray(scene.optJSONArray("bg")) ?: Color.BLACK

        // Musik: track audio pertama. Track tambahan dicatat belum didukung.
        var audioUrl: String? = null
        var audioStartS = 0.0
        var extraAudio = false
        val audioArr = scene.optJSONArray("audio")
        if (audioArr != null && audioArr.length() > 0) {
            val first = audioArr.optJSONObject(0)
            val file = first?.optString("file", "") ?: ""
            if (file.isNotBlank()) {
                audioUrl = amAssetUrl(item.id, file)
                audioStartS = first?.optDouble("start", 0.0) ?: 0.0
            }
            extraAudio = audioArr.length() > 1
        }

        val effectIds = linkedSetOf<String>()
        val features = linkedSetOf<String>()
        if (extraAudio) features += "track musik tambahan"
        if (audioUrl == null) features += "musik template (tidak ditemukan)"
        val texts = root.optJSONArray("texts")
        if (texts != null && texts.length() > 0) features += "teks template"

        val layers = mutableListOf<AmLayer>()
        val layerArr = scene.optJSONObject("root")?.optJSONArray("layers")
        if (layerArr != null) {
            for (i in 0 until layerArr.length()) {
                val l = layerArr.optJSONObject(i) ?: continue
                parseLayer(i, l, slotAmKeys, effectIds, features)?.let { layers += it }
            }
        }
        val unsupported = mutableListOf<String>()
        unsupported += effectIds.map { "efek ${prettyEffectName(it)}" }
        unsupported += features

        if (layers.none { it.fill == FillKind.MEDIA_SLOT }) {
            return SimplePlan(
                durationS = durationS, width = width, height = height,
                slotCount = slotCount, audioUrl = audioUrl, audioStartS = audioStartS,
                unsupported = unsupported, slotStartsUs = slotStarts,
                reason = "Layer foto template ini tidak terbaca, jadi dipakai mode sederhana."
            )
        }
        return AmPlan(
            durationS = durationS, width = width, height = height,
            slotCount = slotCount, audioUrl = audioUrl, audioStartS = audioStartS,
            unsupported = unsupported, fps = fps,
            frames = if (frames > 0) frames else (durationS * fps).toInt(),
            bgColor = bgColor, layers = layers,
            tracksFile = scene.optString("tracks", "").ifBlank { null },
            slotStartsUs = slotStarts
        )
    }

    private fun parseLayer(
        index: Int,
        l: JSONObject,
        slotAmKeys: List<String>,
        effectIds: MutableSet<String>,
        features: MutableSet<String>
    ): AmLayer? {
        val effects = l.optJSONArray("effects")
        if (effects != null) {
            for (i in 0 until effects.length()) {
                val id = effects.optJSONObject(i)?.optString("id", "") ?: ""
                if (id.isNotBlank()) effectIds += id
            }
        }
        val kind = l.optString("kind", "shape")
        if (kind != "shape") {
            features += when (kind) {
                "text" -> "teks template"
                "embed" -> "grup/overlay bersarang"
                else -> "layer jenis $kind"
            }
            return null
        }
        if (!l.isNull("copies") && l.optJSONObject("copies") != null) {
            features += "penggandaan layer (copies)"
        }
        val blending = l.optString("blending", "normal")
        if (blending !in KNOWN_BLENDS) features += "mode blend $blending"

        val content = l.optJSONObject("content") ?: return null
        val shape = content.optString("shape", ".rect")
        if (shape !in KNOWN_SHAPES) {
            features += "bentuk khusus ($shape)"
            return null
        }
        val prelude = l.optJSONObject("prelude")
        val layerSize = prelude?.optJSONArray("acLayerSize")
        val layerWidth = layerSize?.optDouble(0, 0.0)?.toFloat() ?: 0f

        var matrixConst: Affine? = null
        var matrixTrack: TrackRef? = null
        when (val m = prelude?.opt("acLayerToScreen")) {
            is JSONObject -> matrixTrack = trackRef(m)
            is JSONArray -> {
                val arr = FloatArray(m.length()) { m.optDouble(it, 0.0).toFloat() }
                matrixConst = Affine.fromMatrix16(arr)
            }
            else -> matrixConst = Affine.IDENTITY
        }

        var opacityConst = 1f
        var opacityTrack: TrackRef? = null
        when (val o = l.opt("opacity")) {
            is JSONObject -> opacityTrack = trackRef(o)
            is Number -> opacityConst = o.toFloat().coerceIn(0f, 1f)
        }

        val fillName = content.optString("fill", "none")
        var fill = FillKind.NONE
        var slotIndex = -1
        var assetFile: String? = null
        var mediaWidth = 0
        var mediaHeight = 0
        var mediaFill = "fill"
        var fillColor = Color.TRANSPARENT
        var gradient: GradientSpec? = null

        when (fillName) {
            "media" -> {
                val media = content.optJSONObject("media") ?: return null
                mediaWidth = media.optInt("width", 0)
                mediaHeight = media.optInt("height", 0)
                mediaFill = content.optString("mediaFill", "fill")
                val slotKey = media.optString("slotKey", "")
                val file = media.optString("file", "")
                if (slotKey.isNotBlank()) {
                    slotIndex = slotAmKeys.indexOf(slotKey)
                    if (slotIndex < 0) slotIndex = parseSlotNumber(slotKey)
                    if (slotIndex < 0) return null
                    fill = FillKind.MEDIA_SLOT
                } else if (media.optString("kind", "image") == "image" && file.isNotBlank()) {
                    assetFile = file
                    fill = FillKind.MEDIA_ASSET
                } else {
                    features += "video bawaan template"
                    return null
                }
            }
            "color" -> {
                fill = FillKind.COLOR
                fillColor = colorFromArray(content.optJSONArray("fillColor")) ?: Color.TRANSPARENT
            }
            "gradient" -> {
                val g = content.optJSONObject("gradient")
                if (g == null || g.optString("type", "linear") != "linear") {
                    features += "gradien non-linear"
                    return null
                }
                val start = g.optJSONArray("start")
                val end = g.optJSONArray("end")
                gradient = GradientSpec(
                    startX = start?.optDouble(0, 0.0)?.toFloat() ?: 0f,
                    startY = start?.optDouble(1, 0.0)?.toFloat() ?: 0f,
                    endX = end?.optDouble(0, 1.0)?.toFloat() ?: 1f,
                    endY = end?.optDouble(1, 1.0)?.toFloat() ?: 1f,
                    startColor = colorFromArray(g.optJSONArray("startColor")) ?: Color.BLACK,
                    endColor = colorFromArray(g.optJSONArray("endColor")) ?: Color.WHITE
                )
                fill = FillKind.GRADIENT
            }
            "none" -> fill = FillKind.NONE
            else -> {
                features += "fill $fillName"
                return null
            }
        }

        var strokeColor = Color.TRANSPARENT
        var strokeSize = 0f
        val stroke = content.optJSONObject("stroke")
        if (stroke != null) {
            strokeColor = colorFromArray(stroke.optJSONArray("color")) ?: Color.TRANSPARENT
            strokeSize = stroke.optDouble("size", 0.0).toFloat()
        }
        if (fill == FillKind.NONE && strokeSize <= 0f) return null

        return AmLayer(
            index = index,
            start = l.optInt("start", 0),
            stop = l.optInt("stop", 0),
            orderKey = LayerOrderKey(
                pinnedLast = l.optBoolean("pinnedLast", false),
                z = l.optInt("z", 0),
                index = index
            ),
            blending = blending,
            opacityConst = opacityConst,
            opacityTrack = opacityTrack,
            matrixConst = matrixConst,
            matrixTrack = matrixTrack,
            shape = shape,
            radius = content.optDouble("radius", 0.0).toFloat(),
            layerWidth = layerWidth,
            fill = fill,
            slotIndex = slotIndex,
            assetFile = assetFile,
            mediaWidth = mediaWidth,
            mediaHeight = mediaHeight,
            mediaFill = mediaFill,
            fillColor = fillColor,
            gradient = gradient,
            strokeColor = strokeColor,
            strokeSize = strokeSize
        )
    }

    private fun trackRef(o: JSONObject): TrackRef =
        TrackRef(o.optInt("t", 0), o.optInt("s", 1).coerceAtLeast(1))

    private fun parseSlotNumber(slotKey: String): Int {
        val match = Regex("slot-(\\d+)").find(slotKey) ?: return -1
        return (match.groupValues[1].toIntOrNull() ?: 0) - 1
    }

    /** Warna [r,g,b,a] float 0..1 -> ARGB. */
    private fun colorFromArray(arr: JSONArray?): Int? {
        if (arr == null || arr.length() < 3) return null
        fun ch(i: Int): Int = (arr.optDouble(i, 0.0) * 255).toInt().coerceIn(0, 255)
        val a = if (arr.length() > 3) ch(3) else 255
        return Color.argb(a, ch(0), ch(1), ch(2))
    }

    fun amAssetUrl(templateId: String, file: String): String =
        "${TemplateItem.BASE}/api/t/$templateId/am/${Uri.encode(file, "/")}"

    /** Unduh tracks.bin.gz dan decode Float32 little-endian. */
    suspend fun downloadTracks(templateId: String, tracksFile: String): FloatArray =
        withContext(Dispatchers.IO) {
            val bytes = httpGetBytes(amAssetUrl(templateId, tracksFile))
            val raw = if (bytes.size > 2 &&
                bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
            ) {
                GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
            } else {
                bytes
            }
            val count = raw.size / 4
            val out = FloatArray(count)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            out
        }

    suspend fun downloadBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        httpGetBytes(url)
    }

    private fun httpGetText(url: String): String = String(httpGetBytes(url), Charsets.UTF_8)

    private fun httpGetBytes(url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "MeowkitApp/0.2.0 (Android)")
            // Minta tanpa kompresi transport; file .gz tetap .gz apa adanya.
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server template balas kode $code")
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private val KNOWN_BLENDS = setOf("normal", "screen", "multiply", "overlay", "linear-dodge")
    private val KNOWN_SHAPES = setOf(".rect", ".roundrect", ".circle")
}
