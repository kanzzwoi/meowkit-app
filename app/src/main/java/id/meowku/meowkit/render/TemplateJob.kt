package id.meowku.meowkit.render

import android.graphics.Color
import android.net.Uri
import id.meowku.meowkit.data.TemplateApi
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
 * - [AmPlan]: scene Alight Motion dirender native termasuk efek shader
 *   aslinya (.frag diunduh runtime dari server, tidak ditanam di APK),
 *   grup bersarang (embed), dan teks yang digambar ulang. Fitur yang
 *   benar-benar belum bisa dirender didaftar di [RenderPlan.unsupported].
 * - [SimplePlan]: foto tampil full-frame mengikuti timing slot (CapCut,
 *   atau fallback bila data layer tidak bisa dibaca).
 */
/** Satu track musik template: posisi timeline, titik mulai di file, volume. */
class AudioTrackSpec(
    val url: String,
    val startS: Double,
    val durS: Double,
    val srcS: Double,
    val volume: Float,
    // Keyframe volume [waktuDetik, volume] bila ada (fade in/out).
    val volumeKeyframes: List<FloatArray> = emptyList(),
    // Kecepatan putar segmen (CapCut speed); mixer me-resample PCM.
    val speed: Double = 1.0
)

sealed interface RenderPlan {
    val durationS: Double
    val width: Int
    val height: Int
    val slotCount: Int
    val audioUrl: String?
    val audioStartS: Double
    val audioTimelineStartS: Double
    val modeLabel: String
    val modeDescription: String
    val unsupported: List<String>
    val supportedEffects: List<String>
    val audioTracks: List<AudioTrackSpec> get() = emptyList()
    /** URL foto bawaan per slot (sama seperti preview), null bila tidak ada. */
    val defaultSlotPhotoUrls: List<String?> get() = emptyList()
    /** Tanda tangan aset (?s=) untuk unduhan /am/..., /media/..., /font/. */
    val assetSig: String get() = ""
}

class AmPlan(
    override val durationS: Double,
    override val width: Int,
    override val height: Int,
    override val slotCount: Int,
    override val audioUrl: String?,
    override val audioStartS: Double,
    override val audioTimelineStartS: Double = 0.0,
    override val unsupported: List<String>,
    override val supportedEffects: List<String>,
    val fps: Int,
    val frames: Int,
    val bgColor: Int,
    val root: AmScene,
    val tracksFile: String?,
    val shaderFiles: Map<String, String>,
    val slotStartsUs: List<Long>,
    val liveTextFile: String? = null,
    override val audioTracks: List<AudioTrackSpec> = emptyList(),
    override val defaultSlotPhotoUrls: List<String?> = emptyList(),
    override val assetSig: String = ""
) : RenderPlan {
    override val modeLabel: String = "Mode layer + efek template"
    override val modeDescription: String =
        "Foto kamu mengikuti gerakan, timing, susunan layer, dan efek " +
            "template aslinya. Preview dan export memakai jalur render yang sama."
}

class SimplePlan(
    override val durationS: Double,
    override val width: Int,
    override val height: Int,
    override val slotCount: Int,
    override val audioUrl: String?,
    override val audioStartS: Double,
    override val audioTimelineStartS: Double = 0.0,
    override val unsupported: List<String>,
    val slotStartsUs: List<Long>,
    val reason: String,
    override val defaultSlotPhotoUrls: List<String?> = emptyList(),
    override val assetSig: String = ""
) : RenderPlan {
    override val supportedEffects: List<String> = emptyList()
    override val modeLabel: String = "Mode sederhana"
    override val modeDescription: String =
        "Mode sederhana: efek template belum ikut, foto tampil full-frame " +
            "mengikuti timing template dengan transisi fade dan zoom pelan. " +
            reason
}

enum class FillKind { MEDIA_SLOT, MEDIA_ASSET, COLOR, GRADIENT, NONE }
enum class LayerKind { SHAPE, EMBED, TEXT }

/** Satu scene (root atau isi grup/embed). */
class AmScene(
    val width: Int,
    val height: Int,
    val bgColor: Int,
    val overdraw: ParamValue?,
    val layers: List<AmLayer>
) {
    fun overdrawAt(frame: Int, tracks: FloatArray?): Float =
        (overdraw?.scalarAt(frame, tracks) ?: 0f).coerceIn(0f, 0.5f)
}

/** Satu pass shader dalam grup efek. */
class EffectPass(
    val src: String,
    val target: String,
    val blend: String,
    val textures: List<EffectTexture>,
    val subEffect: AmEffect?
)

class EffectTexture(val id: String, val srcType: String, val downsample: Int)

class EffectGroup(
    val shaderKey: String,
    val on: ParamValue?,
    val iters: ParamValue?,
    val passes: List<EffectPass>
) {
    fun isOn(relFrame: Int, tracks: FloatArray?): Boolean =
        on?.boolAt(relFrame, tracks) ?: true

    fun iterCount(relFrame: Int, tracks: FloatArray?): Int =
        (iters?.scalarAt(relFrame, tracks)?.toInt() ?: 1).coerceIn(1, 8)
}

class AmEffect(
    val id: String,
    val groups: List<EffectGroup>,
    val params: Map<String, ParamValue>
)

/**
 * Satu potong teks per-huruf/per-baris: [tile] = potongan strip glyph
 * program liveText (fraksi ukuran program), [rect] = posisi potongan
 * itu di layer (fraksi ukuran layer). Kelas teks ini (mis. template
 * 295 "Yukaapleset") program-nya strip panjang 2090x102, bukan bitmap
 * teks utuh, jadi menggambar program utuh ke box menghasilkan strip
 * gepeng yang tidak terbaca.
 */
class TextPart(
    val tile: FloatArray,
    val rect: FloatArray,
    // Track animasi per potong [rotasi, offsetY, alpha, 0]; null = statis.
    val mb: ParamValue? = null,
    // Warna isi per potong [r,g,b,a] konstan/track; null = fill layer.
    val fc: ParamValue? = null,
    // Matriks affine potong [a,b,c,d] konstan/track; null = identitas.
    val ma: ParamValue? = null
)

class TextSpec(
    val text: String,
    val align: String,
    val fontName: String,
    val fillColor: Int,
    val strokeColor: Int,
    val box: FloatArray, // x, y, w, h dalam koordinat normal layer
    val rect: FloatArray = box, // batas teks normal layer (fallback box nol)
    val layerWidthPx: Float = 0f, // acLayerSize: box anisotropik thd ini
    val layerHeightPx: Float = 0f,
    val programKey: String? = null, // kunci program glyph liveText (content.files[0])
    val fontKey: String? = null, // font_key texts[]: font asli /api/t/{id}/font/{key}
    // Mask teks teranimasi per frame (48 layer/20 template sensus
    // v0.6.7): files banyak + frameFile memetakan frame relatif
    // layer ke indeks file. Tanpa ini mask frame pertama dipakai
    // selamanya dan animasi teksnya membeku/salah.
    val programFiles: List<String> = emptyList(),
    val frameFile: IntArray? = null,
    val gradient: GradientSpec? = null, // gradient isi teks (1 layer katalog)
    val parts: List<TextPart> = emptyList(),
    // Warna isi animasi (fillColor bisa track {t,s:4}); null = statis.
    val fillColorPv: ParamValue? = null
) {
    fun fillColorAt(relFrame: Int, tracks: FloatArray?): Int =
        fillColorPv?.let { colorFromVec4(it.at(relFrame, tracks)) } ?: fillColor

    /** Program glyph frame ini (frameFile untuk mask teranimasi). */
    fun programKeyAt(relFrame: Int): String? {
        if (programFiles.isEmpty()) return programKey
        val ff = frameFile
        val idx = if (ff != null && ff.isNotEmpty()) {
            ff[relFrame.coerceIn(0, ff.lastIndex)]
        } else {
            0
        }
        return programFiles[idx.coerceIn(0, programFiles.lastIndex)]
    }
}

/** Warna vec4 [r,g,b,a] 0..1 -> ARGB. */
fun colorFromVec4(v: FloatArray): Int {
    fun ch(i: Int): Int = ((v.getOrElse(i) { 0f }) * 255).toInt().coerceIn(0, 255)
    return Color.argb(if (v.size > 3) ch(3) else 255, ch(0), ch(1), ch(2))
}

/** Penggandaan layer (copies): count copy, data 24 float per copy. */
class CopiesSpec(
    val count: Int,
    val staticData: FloatArray?,
    val dataTrack: TrackRef?
) {
    /** 24*count float copy pada frame relatif layer. */
    fun dataAt(relFrame: Int, tracks: FloatArray?): FloatArray? {
        staticData?.let { return it }
        val ref = dataTrack ?: return null
        if (tracks == null || tracks.isEmpty()) return null
        val base = ref.indexAt(relFrame, tracks.size)
        val end = minOf(tracks.size, base + count * 24)
        if (end - base < 24) return null
        return tracks.copyOfRange(base, end)
    }
}

class AmLayer(
    val index: Int,
    val kind: LayerKind,
    val start: Int,
    val stop: Int,
    val orderKey: LayerOrderKey,
    val blending: String,
    val blendShaderKey: String?,
    val opacity: ParamValue?,
    val prelude: Map<String, ParamValue>,
    val effects: List<AmEffect>,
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
    val strokeSize: Float,
    val embedScene: AmScene?,
    val textSpec: TextSpec?,
    val layerHeight: Float = 0f,
    // Titik poligon shape "poly": koordinat piksel layer berpusat, y ke atas.
    val polyPoints: FloatArray? = null,
    // Mask SDF: file outline + box [x,y,w,h] piksel layer berpusat.
    val sdfFile: String? = null,
    val sdfBox: FloatArray? = null,
    // Video bawaan: waktu frame sumber (ms) per frame relatif layer.
    val videoTimesMs: IntArray? = null,
    // v0.6.3: kelas layer yang sebelumnya hilang/aproksimasi.
    val copies: CopiesSpec? = null,
    val clips: List<AmLayer> = emptyList(),
    val sdfFiles: List<String> = emptyList(),
    val sdfFrameFile: IntArray? = null,
    val sdfBoxPv: ParamValue? = null,
    val sdfReach: Float = 8f,
    val polyContours: List<PolyContour> = emptyList(),
    val polyPointsTrack: TrackRef? = null,
    val fillColorPv: ParamValue? = null,
    val strokeColorPv: ParamValue? = null,
    val strokeSizePv: ParamValue? = null,
    val radiusPv: ParamValue? = null,
    val zPv: ParamValue? = null,
    val strokeCap: String = "round",
    val strokeJoin: String = "round"
) {
    fun fillColorAt(relFrame: Int, tracks: FloatArray?): Int =
        fillColorPv?.let { colorFromVec4(it.at(relFrame, tracks)) } ?: fillColor

    fun strokeColorAt(relFrame: Int, tracks: FloatArray?): Int =
        strokeColorPv?.let { colorFromVec4(it.at(relFrame, tracks)) } ?: strokeColor

    fun strokeSizeAt(relFrame: Int, tracks: FloatArray?): Float =
        strokeSizePv?.scalarAt(relFrame, tracks)?.coerceAtLeast(0f) ?: strokeSize

    fun radiusAt(relFrame: Int, tracks: FloatArray?): Float =
        radiusPv?.scalarAt(relFrame, tracks) ?: radius

    /** Kunci urut gambar pada frame scene ini (z bisa track). */
    fun orderKeyAt(frame: Int, tracks: FloatArray?): LayerOrderKey {
        val pv = zPv ?: return orderKey
        val rel = maxOf(0, frame - start)
        return LayerOrderKey(orderKey.pinnedLast, pv.scalarAt(rel, tracks), index)
    }

    /** Box SDF [x,y,w,h] piksel layer berpusat pada frame ini. */
    fun sdfBoxAt(relFrame: Int, tracks: FloatArray?): FloatArray? =
        sdfBoxPv?.at(relFrame, tracks) ?: sdfBox

    /** Salinan layer tanpa copies (isi satu copy). */
    fun withoutCopies(): AmLayer = AmLayer(
        index = index, kind = kind, start = start, stop = stop,
        orderKey = orderKey, blending = blending,
        blendShaderKey = blendShaderKey, opacity = opacity,
        prelude = prelude, effects = effects, shape = shape,
        radius = radius, layerWidth = layerWidth, fill = fill,
        slotIndex = slotIndex, assetFile = assetFile,
        mediaWidth = mediaWidth, mediaHeight = mediaHeight,
        mediaFill = mediaFill, fillColor = fillColor, gradient = gradient,
        strokeColor = strokeColor, strokeSize = strokeSize,
        embedScene = embedScene, textSpec = textSpec,
        layerHeight = layerHeight, polyPoints = polyPoints,
        sdfFile = sdfFile, sdfBox = sdfBox, videoTimesMs = videoTimesMs,
        copies = null, clips = clips, sdfFiles = sdfFiles,
        sdfFrameFile = sdfFrameFile, sdfBoxPv = sdfBoxPv,
        sdfReach = sdfReach, polyContours = polyContours,
        polyPointsTrack = polyPointsTrack, fillColorPv = fillColorPv,
        strokeColorPv = strokeColorPv, strokeSizePv = strokeSizePv,
        radiusPv = radiusPv, zPv = zPv, strokeCap = strokeCap,
        strokeJoin = strokeJoin
    )

    /** File outline SDF frame ini (frameFile memetakan frame->file). */
    fun sdfFileAt(relFrame: Int): String? {
        if (sdfFiles.isEmpty()) return sdfFile
        val ff = sdfFrameFile
        val idx = if (ff != null && ff.isNotEmpty()) {
            ff[relFrame.coerceIn(0, ff.lastIndex)]
        } else {
            0
        }
        return sdfFiles[idx.coerceIn(0, sdfFiles.lastIndex)]
    }
    /** Ukuran layer piksel frame ini (acLayerSize bisa track). */
    fun layerWidthAt(relFrame: Int, tracks: FloatArray?): Float {
        val pv = prelude["acLayerSize"] ?: return layerWidth
        val v = pv.at(relFrame, tracks)
        return if (v.isNotEmpty() && v[0] > 0f) v[0] else layerWidth
    }

    fun layerHeightAt(relFrame: Int, tracks: FloatArray?): Float {
        val pv = prelude["acLayerSize"] ?: return layerHeight
        val v = pv.at(relFrame, tracks)
        return if (v.size > 1 && v[1] > 0f) v[1] else layerHeight
    }

    fun matrixAt(relFrame: Int, tracks: FloatArray?): Affine {
        val m = prelude["acLayerToScreen"] ?: return Affine.IDENTITY
        return Affine.fromMatrix16(m.at(relFrame, tracks))
    }

    fun opacityAt(relFrame: Int, tracks: FloatArray?): Float =
        (opacity?.scalarAt(relFrame, tracks) ?: 1f).coerceIn(0f, 1f)

    val needsTracks: Boolean
        get() = opacity?.needsTracks == true ||
            copies?.dataTrack != null ||
            clips.any { it.needsTracks } ||
            sdfBoxPv?.needsTracks == true ||
            polyPointsTrack != null ||
            fillColorPv?.needsTracks == true ||
            strokeColorPv?.needsTracks == true ||
            strokeSizePv?.needsTracks == true ||
            radiusPv?.needsTracks == true ||
            zPv?.needsTracks == true ||
            textSpec?.fillColorPv?.needsTracks == true ||
            prelude.values.any { it.needsTracks } ||
            effects.any { e ->
                e.params.values.any { it.needsTracks } ||
                    e.groups.any { it.on?.needsTracks == true || it.iters?.needsTracks == true }
            } ||
            (textSpec?.parts?.any {
                it.mb?.needsTracks == true || it.fc?.needsTracks == true ||
                    it.ma?.needsTracks == true
            } == true) ||
            (embedScene?.layers?.any { it.needsTracks } == true) ||
            embedScene?.overdraw?.needsTracks == true
}

class GradientSpec(
    val type: String,
    val startX: Float, val startY: Float,
    val endX: Float, val endY: Float,
    val startColor: Int, val endColor: Int
)

object TemplateJob {

    // Cache plan per template (job) dalam sesi aplikasi, TTL
    // 10 menit: prefetch kartu katalog yang berhenti terlihat
    // membuat klik terasa instan, dan buka ulang template sama
    // tidak mengunduh job lagi. Plan gagal (SimplePlan) tidak
    // di-cache supaya percobaan berikutnya benar-benar mencoba.
    private val planCache = mutableMapOf<String, Pair<Long, RenderPlan>>()

    suspend fun loadPlan(item: TemplateItem): RenderPlan = withContext(Dispatchers.IO) {
        synchronized(planCache) {
            val cached = planCache[item.id]
            if (cached != null &&
                System.currentTimeMillis() - cached.first < 600_000L
            ) {
                return@withContext cached.second
            }
        }
        try {
            val root = TemplateApi.fetchJob(item.id)
            parsePlan(item, root).also { plan ->
                if (plan !is SimplePlan) {
                    synchronized(planCache) {
                        planCache[item.id] =
                            System.currentTimeMillis() to plan
                    }
                }
            }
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
        val assetSig = root.optString("assetSig", "")
        val slots = root.optJSONArray("slots")
        val slotStarts = mutableListOf<Long>()
        val slotAmKeys = mutableListOf<String>()
        val defaultPhotoUrls = mutableListOf<String?>()
        if (slots != null) {
            for (i in 0 until slots.length()) {
                val s = slots.optJSONObject(i) ?: continue
                slotStarts += s.optLong("start_us", 0L)
                val amKey = s.optString("am_key", "")
                slotAmKeys += amKey
                // Foto bawaan slot = foto yang tampil di preview template.
                // AM memakai am_key; CapCut memakai material pertama slot
                // lewat endpoint media yang sama dengan overlay/musik.
                val slotMaterial = s.optJSONArray("materials")
                    ?.optString(0, "") ?: ""
                defaultPhotoUrls += when {
                    amKey.isNotBlank() -> amAssetUrl(item.id, amKey, assetSig)
                    slotMaterial.isNotBlank() ->
                        CapCutParser.mediaUrl(item.id, slotMaterial, assetSig)
                    else -> null
                }
            }
        }
        val slotCount = maxOf(item.slots, slotStarts.size).coerceAtLeast(1)
        val engine = root.optString("engine")
        val scene = root.optJSONObject("scene")
        if (engine == "am" && scene != null) {
            return parseAm(
                item, root, scene, slotStarts, slotAmKeys, slotCount,
                defaultPhotoUrls, assetSig
            )
        }
        // CapCut: renderer pendekatan native dari draft-nya sendiri.
        // Gagal parse / tidak ada segmen visual -> mode sederhana lama.
        val capCut = try {
            CapCutParser.parse(item, root, slotCount, defaultPhotoUrls, assetSig)
        } catch (e: Exception) {
            null
        }
        return capCut ?: parseSimple(
            item, root, slotStarts, slotCount, defaultPhotoUrls, assetSig
        )
    }

    private fun parseSimple(
        item: TemplateItem,
        root: JSONObject,
        slotStarts: List<Long>,
        slotCount: Int,
        defaultPhotoUrls: List<String?> = emptyList(),
        assetSig: String = ""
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

        var audioUrl: String? = null
        val audios = draft?.optJSONObject("materials")?.optJSONArray("audios")
        if (audios != null && audios.length() > 0) {
            val audioId = audios.optJSONObject(0)?.optString("id", "") ?: ""
            if (audioId.isNotBlank()) {
                audioUrl = CapCutParser.mediaUrl(item.id, audioId, assetSig)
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
                "render CapCut tidak bisa ditiru persis di aplikasi ini.",
            defaultSlotPhotoUrls = defaultPhotoUrls,
            assetSig = assetSig
        )
    }

    private class ParseCtx(
        val slotAmKeys: List<String>,
        val textsById: Map<String, JSONObject>,
        val shaderFiles: Map<String, String>,
        val hasLiveText: Boolean = false
    ) {
        val supportedEffects = linkedSetOf<String>()
        val unsupportedEffects = linkedSetOf<String>()
        val features = linkedSetOf<String>()
        var slotLayerFound = false
    }

    private fun parseAm(
        item: TemplateItem,
        root: JSONObject,
        scene: JSONObject,
        slotStarts: List<Long>,
        slotAmKeys: List<String>,
        slotCount: Int,
        defaultPhotoUrls: List<String?> = emptyList(),
        assetSig: String = ""
    ): RenderPlan {
        val width = scene.optInt("width", 720).coerceAtLeast(2)
        val height = scene.optInt("height", 1280).coerceAtLeast(2)
        val fps = scene.optInt("fps", 30).coerceIn(1, 120)
        val frames = scene.optInt("frames", 0)
        val durationS = if (frames > 0) frames.toDouble() / fps
        else if (item.durationS > 0) item.durationS else 10.0
        val bgColor = colorFromArray(scene.optJSONArray("bg")) ?: Color.BLACK

        var audioUrl: String? = null
        var audioStartS = 0.0
        var audioTimelineStartS = 0.0
        val audioTracks = mutableListOf<AudioTrackSpec>()
        val audioArr = scene.optJSONArray("audio")
        if (audioArr != null) {
            for (i in 0 until audioArr.length()) {
                val entry = audioArr.optJSONObject(i) ?: continue
                val file = entry.optString("file", "")
                if (file.isBlank()) continue
                // src = titik mulai di dalam file musik; start = titik
                // mulai di timeline video. Keduanya beda, jangan tertukar.
                val keyframes = mutableListOf<FloatArray>()
                val kfArr = entry.optJSONObject("keyframes")
                    ?.optJSONArray("KFTypeVolume")
                if (kfArr != null) {
                    for (k in 0 until kfArr.length()) {
                        val pair = kfArr.optJSONArray(k) ?: continue
                        if (pair.length() >= 2) {
                            keyframes += floatArrayOf(
                                pair.optDouble(0, 0.0).toFloat(),
                                pair.optDouble(1, 1.0).toFloat()
                            )
                        }
                    }
                }
                audioTracks += AudioTrackSpec(
                    url = amAssetUrl(item.id, file, assetSig),
                    startS = entry.optDouble("start", 0.0),
                    durS = entry.optDouble("dur", 0.0),
                    srcS = entry.optDouble("src", 0.0),
                    volume = entry.optDouble("volume", 1.0).toFloat(),
                    volumeKeyframes = keyframes
                )
            }
            audioTracks.firstOrNull()?.let { first ->
                audioUrl = first.url
                audioStartS = first.srcS
                audioTimelineStartS = first.startS
            }
        }

        val shaderFiles = mutableMapOf<String, String>()
        val shadersObj = scene.optJSONObject("shaders")
        if (shadersObj != null) {
            val keys = shadersObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = shadersObj.optString(k, "")
                if (v.isNotBlank()) shaderFiles[k] = v
            }
        }

        val textsById = mutableMapOf<String, JSONObject>()
        val texts = root.optJSONArray("texts")
        if (texts != null) {
            for (i in 0 until texts.length()) {
                val t = texts.optJSONObject(i) ?: continue
                val id = t.optString("id", "")
                if (id.isNotBlank()) textsById[id] = t
            }
        }

        val ctx = ParseCtx(
            slotAmKeys, textsById, shaderFiles,
            hasLiveText = scene.optString("liveText", "").isNotBlank()
        )
        if (audioUrl == null) ctx.features += "musik template (tidak ditemukan)"

        val rootObj = scene.optJSONObject("root")
        val rootScene = if (rootObj != null) {
            parseScene(rootObj, ctx, depth = 0)
        } else {
            AmScene(width, height, bgColor, null, emptyList())
        }

        val unsupported = mutableListOf<String>()
        unsupported += ctx.unsupportedEffects.map { "efek ${prettyEffectName(it)}" }
        unsupported += ctx.features

        if (!ctx.slotLayerFound) {
            return SimplePlan(
                durationS = durationS, width = width, height = height,
                slotCount = slotCount, audioUrl = audioUrl, audioStartS = audioStartS,
                audioTimelineStartS = audioTimelineStartS,
                unsupported = unsupported, slotStartsUs = slotStarts,
                reason = "Layer foto template ini tidak terbaca, jadi dipakai mode sederhana.",
                defaultSlotPhotoUrls = defaultPhotoUrls,
                assetSig = assetSig
            )
        }
        return AmPlan(
            durationS = durationS, width = width, height = height,
            slotCount = slotCount, audioUrl = audioUrl, audioStartS = audioStartS,
                audioTimelineStartS = audioTimelineStartS,
            unsupported = unsupported,
            supportedEffects = ctx.supportedEffects.map { prettyEffectName(it) }.distinct(),
            fps = fps,
            frames = if (frames > 0) frames else (durationS * fps).toInt(),
            bgColor = bgColor, root = rootScene,
            tracksFile = scene.optString("tracks", "").ifBlank { null },
            shaderFiles = shaderFiles,
            slotStartsUs = slotStarts,
            liveTextFile = scene.optString("liveText", "").ifBlank { null },
            audioTracks = audioTracks,
            defaultSlotPhotoUrls = defaultPhotoUrls,
            assetSig = assetSig
        )
    }

    private fun parseScene(obj: JSONObject, ctx: ParseCtx, depth: Int): AmScene {
        val layers = mutableListOf<AmLayer>()
        val arr = obj.optJSONArray("layers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                parseLayer(i, l, ctx, depth)?.let { layers += it }
            }
        }
        return AmScene(
            width = obj.optInt("width", 720).coerceAtLeast(2),
            height = obj.optInt("height", 1280).coerceAtLeast(2),
            bgColor = colorFromArray(obj.optJSONArray("bg")) ?: Color.TRANSPARENT,
            overdraw = parseParamValue("float", obj.opt("overdraw")),
            layers = layers
        )
    }

    private fun parseEffects(l: JSONObject, ctx: ParseCtx): List<AmEffect> {
        val out = mutableListOf<AmEffect>()
        val arr = l.optJSONArray("effects") ?: return out
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            parseEffect(e, ctx)?.let { out += it }
        }
        return out
    }

    private fun parseEffect(e: JSONObject, ctx: ParseCtx): AmEffect? {
        val id = e.optString("id", "")
        if (id.isBlank()) return null
        val groups = mutableListOf<EffectGroup>()
        val gArr = e.optJSONArray("groups")
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                val g = gArr.optJSONObject(i) ?: continue
                val shaderKey = g.optString("shader", "")
                val passes = mutableListOf<EffectPass>()
                val pArr = g.optJSONArray("passes")
                if (pArr != null) {
                    for (j in 0 until pArr.length()) {
                        val p = pArr.optJSONObject(j) ?: continue
                        val textures = mutableListOf<EffectTexture>()
                        val tArr = p.optJSONArray("textures")
                        if (tArr != null) {
                            for (k in 0 until tArr.length()) {
                                val t = tArr.optJSONObject(k) ?: continue
                                textures += EffectTexture(
                                    id = t.optString("id", "inputImg"),
                                    srcType = t.optString("srcType", "content"),
                                    downsample = t.optInt("downsample", 1).coerceAtLeast(1)
                                )
                            }
                        }
                        val sub = p.optJSONObject("subEffect")?.let { parseEffect(it, ctx) }
                        passes += EffectPass(
                            src = p.optString("src", "-"),
                            target = p.optString("target", "-"),
                            blend = p.optString("blend", ""),
                            textures = textures,
                            subEffect = sub
                        )
                    }
                }
                groups += EffectGroup(
                    shaderKey = shaderKey,
                    on = parseParamValue("bool", g.opt("on")),
                    iters = parseParamValue("int", g.opt("iters")),
                    passes = passes
                )
            }
        }
        val params = mutableMapOf<String, ParamValue>()
        val pObj = e.optJSONObject("params")
        if (pObj != null) {
            val keys = pObj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val p = pObj.optJSONObject(name) ?: continue
                val type = p.optString("type", "float")
                parseParamValue(type, p.opt("value"))?.let { params[name] = it }
            }
        }
        val runnable = groups.isNotEmpty() && groups.all {
            it.shaderKey.isNotBlank() && ctx.shaderFiles.containsKey(it.shaderKey)
        }
        if (runnable) ctx.supportedEffects += id else ctx.unsupportedEffects += id
        return AmEffect(id, groups, params)
    }

    private fun parseLayer(
        index: Int,
        l: JSONObject,
        ctx: ParseCtx,
        depth: Int
    ): AmLayer? {
        val kindName = l.optString("kind", "shape")
        val effects = parseEffects(l, ctx)
        val blending = l.optString("blending", "normal")
        val blendShaderKey = if (l.isNull("blendShader")) null
        else l.optString("blendShader", "").ifBlank { null }
        // Mode blend dikenal dirender blendShader asli atau shader
        // fallback kita; nama asing saja yang dilabeli.
        if (blendModeOf(blending) == BlendMode.NORMAL &&
            blending != "normal" && blendShaderKey == null
        ) {
            ctx.features += "mode blend $blending"
        }
        // Copies: count copy, data list statis atau track stride
        // count*24 (24 float per copy per frame).
        var copies: CopiesSpec? = null
        val copiesObj = l.optJSONObject("copies")
        if (copiesObj != null) {
            val count = copiesObj.optInt("count", 0)
            val dataArr = copiesObj.optJSONArray("data")
            val dataObj = copiesObj.optJSONObject("data")
            copies = when {
                count <= 0 -> null
                dataArr != null -> CopiesSpec(
                    count,
                    FloatArray(dataArr.length()) { i ->
                        dataArr.optDouble(i, 0.0).toFloat()
                    },
                    null
                )
                dataObj != null && dataObj.has("t") -> CopiesSpec(
                    count, null,
                    TrackRef(
                        dataObj.optInt("t", 0),
                        dataObj.optInt("s", count * 24).coerceAtLeast(24)
                    )
                )
                else -> null
            }
            if (copies == null) ctx.features += "penggandaan layer (copies)"
        }
        // Clips: layer anak yang digambar di dalam bentuk layer ini,
        // di atas efek induk (terbukti template 1811 glass+teks).
        val clips = mutableListOf<AmLayer>()
        val clipsArr = l.optJSONArray("clips")
        if (clipsArr != null) {
            for (i in 0 until clipsArr.length()) {
                val cl = clipsArr.optJSONObject(i) ?: continue
                parseLayer(i, cl, ctx, depth + 1)?.let { clips += it }
            }
            if (clipsArr.length() > 0 && clips.isEmpty()) {
                ctx.features += "pemotongan layer (clips)"
            }
        }
        // held (content embed): rect bagian embed yang terlihat.
        // Matriks layer sudah memposisikan embed utuh; menafsirkan held
        // sebagai crop UV/quad membuat frame jauh lebih buruk di harness
        // (59: MAE 6,5 -> 39,8), jadi held metadata, bukan transform.
        val prelude = parsePrelude(l.optJSONObject("prelude"))
        val layerSize = prelude["acLayerSize"]?.constValues
        val layerWidth = layerSize?.getOrNull(0) ?: 0f
        val layerHeight = layerSize?.getOrNull(1) ?: 0f
        val opacity = parseParamValue("float", l.opt("opacity"))
        val content = l.optJSONObject("content")

        fun base(
            kind: LayerKind,
            shape: String = ".rect",
            radius: Float = 0f,
            fill: FillKind = FillKind.NONE,
            slotIndex: Int = -1,
            assetFile: String? = null,
            mediaWidth: Int = 0,
            mediaHeight: Int = 0,
            mediaFill: String = "fill",
            fillColor: Int = Color.TRANSPARENT,
            gradient: GradientSpec? = null,
            strokeColor: Int = Color.TRANSPARENT,
            strokeSize: Float = 0f,
            embedScene: AmScene? = null,
            textSpec: TextSpec? = null,
            polyPoints: FloatArray? = null,
            sdfFile: String? = null,
            sdfBox: FloatArray? = null,
            videoTimesMs: IntArray? = null,
            sdfFiles: List<String> = emptyList(),
            sdfFrameFile: IntArray? = null,
            sdfBoxPv: ParamValue? = null,
            sdfReach: Float = 8f,
            polyContours: List<PolyContour> = emptyList(),
            polyPointsTrack: TrackRef? = null,
            fillColorPv: ParamValue? = null,
            strokeColorPv: ParamValue? = null,
            strokeSizePv: ParamValue? = null,
            radiusPv: ParamValue? = null,
            strokeCap: String = "round",
            strokeJoin: String = "round"
        ) = AmLayer(
            index = index, kind = kind,
            start = l.optInt("start", 0), stop = l.optInt("stop", 0),
            orderKey = LayerOrderKey(
                pinnedLast = l.optBoolean("pinnedLast", false),
                // z bisa float negatif besar; optInt memotongnya.
                z = l.optDouble("z", 0.0).toFloat(),
                index = index
            ),
            blending = blending, blendShaderKey = blendShaderKey,
            opacity = opacity, prelude = prelude, effects = effects,
            shape = shape, radius = radius, layerWidth = layerWidth,
            fill = fill, slotIndex = slotIndex, assetFile = assetFile,
            mediaWidth = mediaWidth, mediaHeight = mediaHeight,
            mediaFill = mediaFill, fillColor = fillColor, gradient = gradient,
            strokeColor = strokeColor, strokeSize = strokeSize,
            embedScene = embedScene, textSpec = textSpec,
            layerHeight = layerHeight,
            polyPoints = polyPoints, sdfFile = sdfFile, sdfBox = sdfBox,
            videoTimesMs = videoTimesMs,
            copies = copies, clips = clips,
            sdfFiles = sdfFiles, sdfFrameFile = sdfFrameFile,
            sdfBoxPv = sdfBoxPv, sdfReach = sdfReach,
            polyContours = polyContours, polyPointsTrack = polyPointsTrack,
            fillColorPv = fillColorPv, strokeColorPv = strokeColorPv,
            strokeSizePv = strokeSizePv, radiusPv = radiusPv,
            zPv = parseParamValue("float", l.opt("z")),
            strokeCap = strokeCap, strokeJoin = strokeJoin
        )

        when (kindName) {
            "embed" -> {
                val sceneObj = content?.optJSONObject("scene")
                if (sceneObj == null || depth >= 6) {
                    ctx.features += "grup/overlay bersarang"
                    return null
                }
                return base(
                    kind = LayerKind.EMBED,
                    embedScene = parseScene(sceneObj, ctx, depth + 1)
                )
            }
            "text" -> {
                if (content == null) {
                    ctx.features += "teks template"
                    return null
                }
                // Layer teks kosong (1 di katalog, template 76):
                // memang tidak menggambar apa pun, bukan kelas hilang.
                if (content.optBoolean("empty", false)) return null
                val entry = ctx.textsById[l.optString("id", "")]
                val text = entry?.optString("text", "") ?: ""
                // Layer teks per-huruf (parts) tidak ada di texts[], tapi
                // program glyph-nya ada di liveText (content.files[0]).
                // Jangan dibuang: itu 28% layer teks di sampel nyata.
                val programFiles = mutableListOf<String>()
                val filesArr = content.optJSONArray("files")
                if (filesArr != null) {
                    for (i in 0 until filesArr.length()) {
                        filesArr.optString(i, "").ifBlank { null }
                            ?.let { programFiles += it }
                    }
                }
                val programKey = programFiles.firstOrNull()
                val frameFileArr = content.optJSONArray("frameFile")
                val frameFile = if (frameFileArr != null &&
                    frameFileArr.length() > 0
                ) {
                    IntArray(frameFileArr.length()) {
                        frameFileArr.optInt(it, 0)
                    }
                } else {
                    null
                }
                val gradientObj = content.optJSONObject("gradient")
                val textGradient = gradientObj?.let { g ->
                    val start = g.optJSONArray("start")
                    val end = g.optJSONArray("end")
                    GradientSpec(
                        type = g.optString("type", "linear"),
                        startX = start?.optDouble(0, 0.0)?.toFloat() ?: 0f,
                        startY = start?.optDouble(1, 0.0)?.toFloat() ?: 0f,
                        endX = end?.optDouble(0, 1.0)?.toFloat() ?: 1f,
                        endY = end?.optDouble(1, 1.0)?.toFloat() ?: 1f,
                        startColor = colorFromArray(
                            g.optJSONArray("startColor")
                        ) ?: Color.WHITE,
                        endColor = colorFromArray(
                            g.optJSONArray("endColor")
                        ) ?: Color.WHITE
                    )
                }
                if (text.isBlank() && programKey == null) {
                    ctx.features += "teks template"
                    return null
                }
                // Label jujur kelas font (v0.6.7): glyph asli hanya
                // ada bila template membawa data liveText dan layer
                // punya program-nya. Di luar itu teks digambar ulang
                // font bawaan dan bisa terasa aneh — sebutkan di
                // Detail, jangan diam-diam.
                val fontName = entry?.optString("font_name", "") ?: ""
                val fontKey = entry?.optString("font_key", "")
                    ?.ifBlank { null }
                if (programKey != null && !ctx.hasLiveText) {
                    ctx.features +=
                        "font asli teks (data glyph tidak dibawa template)"
                } else if (programKey == null && fontKey == null &&
                    fontName.isNotBlank() &&
                    fontName.lowercase() !in setOf(
                        "helvetica", "arial", "roboto", "sans-serif",
                        "default"
                    )
                ) {
                    ctx.features +=
                        "font asli teks $fontName (digambar font bawaan)"
                }
                fun rectOf(arr: org.json.JSONArray?): FloatArray? {
                    if (arr == null || arr.length() < 4) return null
                    val r = FloatArray(4) { i -> arr.optDouble(i, 0.0).toFloat() }
                    return if (r[2] > 0f && r[3] > 0f) r else null
                }
                val rect = rectOf(content.optJSONArray("rect"))
                // box bisa nol (kasus nyata) -> pakai rect.
                val box = rectOf(content.optJSONArray("box")) ?: rect
                    ?: floatArrayOf(0f, 0f, 1f, 1f)
                val fill = colorFromArray(content.optJSONArray("fillColor"))
                val stroke = colorFromArray(content.optJSONArray("strokeColor"))
                // Potongan per-huruf/per-baris: tile di strip glyph,
                // rect posisi di layer. Tanpa ini teks kelas strip
                // (template 295/357/59) tidak terbaca sama sekali.
                val parts = mutableListOf<TextPart>()
                val partsArr = content.optJSONArray("parts")
                if (partsArr != null) {
                    for (i in 0 until partsArr.length()) {
                        val p = partsArr.optJSONObject(i) ?: continue
                        val tile = rectOf(p.optJSONArray("tile")) ?: continue
                        val partRect = rectOf(p.optJSONArray("rect")) ?: continue
                        // mb: animasi per potong (alpha reveal/rotasi/
                        // offset), fc: warna isi per potong. Keduanya
                        // konstan atau track {t,s:4}. Tanpa mb teks
                        // tampil penuh sekaligus seperti PNG ditempel.
                        parts += TextPart(
                            tile, partRect,
                            mb = parseParamValue("vec4", p.opt("mb")),
                            fc = parseParamValue("vec4", p.opt("fc")),
                            ma = parseParamValue("vec4", p.opt("ma"))
                        )
                    }
                }
                return base(
                    kind = LayerKind.TEXT,
                    textSpec = TextSpec(
                        text = text,
                        align = entry?.optString("align", "center") ?: "center",
                        fontName = fontName,
                        fillColor = fill ?: Color.WHITE,
                        strokeColor = stroke ?: Color.TRANSPARENT,
                        box = box,
                        rect = rect ?: box,
                        layerWidthPx = layerSize?.getOrNull(0) ?: 0f,
                        layerHeightPx = layerSize?.getOrNull(1) ?: 0f,
                        programKey = programKey,
                        fontKey = fontKey,
                        programFiles = programFiles,
                        frameFile = frameFile,
                        gradient = textGradient,
                        parts = parts,
                        fillColorPv = parseParamValue(
                            "vec4", content.opt("fillColor")
                        )
                    )
                )
            }
            "shape" -> Unit
            "drawing" -> {
                // Drawing kosong tidak menggambar apa pun (sensus:
                // 3/3 drawing di katalog empty:true), jadi bukan kelas
                // hilang dan tidak dilabeli. Non-kosong dilabeli.
                if (content == null || content.optBoolean("empty", false)) {
                    return null
                }
                ctx.features += "layer gambar bebas (drawing)"
                return null
            }
            else -> {
                ctx.features += "layer jenis $kindName"
                return null
            }
        }

        if (content == null) return null
        val shape = content.optString("shape", ".rect")
        if (shape !in KNOWN_SHAPES) {
            ctx.features += "bentuk khusus ($shape)"
            return null
        }
        var polyPoints: FloatArray? = null
        var polyContours: List<PolyContour> = emptyList()
        var polyPointsTrack: TrackRef? = null
        var sdfFile: String? = null
        var sdfBox: FloatArray? = null
        var sdfFiles: List<String> = emptyList()
        var sdfFrameFile: IntArray? = null
        var sdfBoxPv: ParamValue? = null
        var sdfReach = 8f
        if (shape == "poly") {
            val poly = content.optJSONObject("poly")
            val contoursArr = poly?.optJSONArray("contours")
            if (contoursArr != null) {
                polyContours = (0 until contoursArr.length()).mapNotNull { i ->
                    val c = contoursArr.optJSONObject(i) ?: return@mapNotNull null
                    PolyContour(
                        base = c.optInt("base", 0),
                        count = c.optInt("count", 0),
                        closed = c.optBoolean("closed", true),
                        mode = c.optInt("mode", 0)
                    )
                }
            }
            val ptsArr = poly?.optJSONArray("points")
            val ptsObj = poly?.optJSONObject("points")
            when {
                ptsArr != null && ptsArr.length() >= 4 -> {
                    polyPoints = FloatArray(ptsArr.length()) { i ->
                        ptsArr.optDouble(i, 0.0).toFloat()
                    }
                }
                ptsObj != null && ptsObj.has("t") -> {
                    // Titik animasi per frame (stride vec4Count*4).
                    polyPointsTrack = TrackRef(
                        ptsObj.optInt("t", 0),
                        ptsObj.optInt("s", 4).coerceAtLeast(4)
                    )
                }
                else -> {
                    ctx.features += "bentuk khusus (poly)"
                    return null
                }
            }
        } else if (shape == "sdf") {
            val sdf = content.optJSONObject("sdf")
            val filesArr = sdf?.optJSONArray("files")
            if (filesArr != null) {
                sdfFiles = (0 until filesArr.length())
                    .map { filesArr.optString(it, "") }
                    .filter { it.isNotBlank() }
            }
            sdfFile = sdfFiles.firstOrNull()
            val ffArr = sdf?.optJSONArray("frameFile")
            if (ffArr != null && ffArr.length() > 0) {
                sdfFrameFile = IntArray(ffArr.length()) { ffArr.optInt(it, 0) }
            }
            // Box statis [x,y,w,h] atau track {t,s:4} (outline animasi,
            // mis. garis template 59 yang box-nya membesar per frame).
            sdfBoxPv = parseParamValue("vec4", sdf?.opt("box"))
            sdfBox = sdfBoxPv?.constValues
            sdfReach = sdf?.optDouble("reach", 8.0)?.toFloat() ?: 8f
            if (sdfFile == null || sdfBoxPv == null) {
                ctx.features += "bentuk khusus (sdf)"
                return null
            }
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
        var videoTimesMs: IntArray? = null
        var fillColorPv: ParamValue? = null

        when (fillName) {
            "media" -> {
                val media = content.optJSONObject("media") ?: return null
                mediaWidth = media.optInt("width", 0)
                mediaHeight = media.optInt("height", 0)
                mediaFill = content.optString("mediaFill", "fill")
                val slotKey = media.optString("slotKey", "")
                val file = media.optString("file", "")
                val timesArr = media.optJSONArray("timesMs")
                if (timesArr != null && timesArr.length() > 0) {
                    videoTimesMs = IntArray(timesArr.length()) { i ->
                        timesArr.optInt(i, 0)
                    }
                }
                if (slotKey.isNotBlank()) {
                    slotIndex = ctx.slotAmKeys.indexOf(slotKey)
                    if (slotIndex < 0) slotIndex = parseSlotNumber(slotKey)
                }
                when {
                    slotIndex >= 0 -> {
                        // Slot foto user (termasuk slot yang aslinya video:
                        // foto user menggantikannya).
                        fill = FillKind.MEDIA_SLOT
                        assetFile = file.ifBlank { null }
                        ctx.slotLayerFound = true
                    }
                    file.isNotBlank() -> {
                        // Media bawaan template, gambar maupun video.
                        // slotKey yang tidak ada di daftar slot user
                        // (mis. peta displacement video) masuk sini.
                        assetFile = file
                        fill = FillKind.MEDIA_ASSET
                    }
                    else -> return null
                }
            }
            "color" -> {
                fill = FillKind.COLOR
                fillColor = colorFromArray(content.optJSONArray("fillColor"))
                    ?: Color.TRANSPARENT
                fillColorPv = parseParamValue("vec4", content.opt("fillColor"))
            }
            "gradient" -> {
                val g = content.optJSONObject("gradient") ?: return null
                val start = g.optJSONArray("start")
                val end = g.optJSONArray("end")
                gradient = GradientSpec(
                    type = g.optString("type", "linear"),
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
                ctx.features += "fill $fillName"
                return null
            }
        }

        var strokeColor = Color.TRANSPARENT
        var strokeSize = 0f
        var strokeColorPv: ParamValue? = null
        var strokeSizePv: ParamValue? = null
        var strokeCap = "round"
        var strokeJoin = "round"
        val stroke = content.optJSONObject("stroke")
        if (stroke != null) {
            strokeColor = colorFromArray(stroke.optJSONArray("color")) ?: Color.TRANSPARENT
            strokeColorPv = parseParamValue("vec4", stroke.opt("color"))
            // size bisa angka atau track per frame.
            strokeSizePv = parseParamValue("float", stroke.opt("size"))
            strokeSize = strokeSizePv?.constValues?.firstOrNull() ?: 0f
            strokeCap = stroke.optString("cap", "round")
            strokeJoin = stroke.optString("join", "round")
        }
        if (fill == FillKind.NONE && strokeSize <= 0f &&
            strokeSizePv?.track == null
        ) return null

        return base(
            kind = LayerKind.SHAPE,
            shape = shape,
            radius = parseParamValue("float", content.opt("radius"))
                ?.constValues?.firstOrNull() ?: 0f,
            radiusPv = parseParamValue("float", content.opt("radius")),
            fill = fill, slotIndex = slotIndex, assetFile = assetFile,
            mediaWidth = mediaWidth, mediaHeight = mediaHeight,
            mediaFill = mediaFill, fillColor = fillColor, gradient = gradient,
            strokeColor = strokeColor, strokeSize = strokeSize,
            polyPoints = polyPoints, sdfFile = sdfFile, sdfBox = sdfBox,
            videoTimesMs = videoTimesMs,
            sdfFiles = sdfFiles, sdfFrameFile = sdfFrameFile,
            sdfBoxPv = sdfBoxPv, sdfReach = sdfReach,
            polyContours = polyContours, polyPointsTrack = polyPointsTrack,
            fillColorPv = fillColorPv, strokeColorPv = strokeColorPv,
            strokeSizePv = strokeSizePv,
            strokeCap = strokeCap, strokeJoin = strokeJoin
        )
    }

    private fun parsePrelude(obj: JSONObject?): Map<String, ParamValue> {
        if (obj == null) return emptyMap()
        val out = mutableMapOf<String, ParamValue>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val type = PRELUDE_TYPES[name] ?: continue
            parseParamValue(type, obj.opt(name))?.let { out[name] = it }
        }
        return out
    }

    /**
     * Nilai JSON -> ParamValue: angka/bool/array = konstan,
     * objek {t, s} = referensi track per frame.
     */
    fun parseParamValue(type: String, raw: Any?): ParamValue? {
        val components = paramComponents(type)
        return when (raw) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                if (!raw.has("t")) return null
                val stride = raw.optInt("s", components).coerceAtLeast(1)
                ParamValue(
                    type = type,
                    components = minOf(components, stride).coerceAtLeast(1),
                    constValues = null,
                    track = TrackRef(raw.optInt("t", 0), stride)
                )
            }
            is JSONArray -> {
                val values = FloatArray(components) { i ->
                    raw.optDouble(i, 0.0).toFloat()
                }
                ParamValue(type, components, values, null)
            }
            is Boolean -> ParamValue(
                type, components,
                floatArrayOf(if (raw) 1f else 0f), null
            )
            is Number -> ParamValue(
                type, components,
                FloatArray(components) { if (it == 0) raw.toFloat() else 0f }, null
            )
            else -> null
        }
    }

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

    /**
     * URL aset AM (/am/...). Sejak protokol v2 server mewajibkan
     * `?s={assetSig}` dari job; tanpa itu balas 403 bukan yg.
     */
    fun amAssetUrl(templateId: String, file: String, assetSig: String = ""): String =
        "${TemplateItem.BASE}/api/t/$templateId/am/${Uri.encode(file, "/")}" +
            if (assetSig.isNotBlank()) "?s=${Uri.encode(assetSig)}" else ""

    /** Kumpulkan semua file aset gambar yang dipakai layer (termasuk embed). */
    fun collectAssetFiles(scene: AmScene): List<String> {
        val out = linkedSetOf<String>()
        fun walk(s: AmScene) {
            for (layer in s.layers) {
                if (layer.fill == FillKind.MEDIA_ASSET) {
                    layer.assetFile?.let { out += it }
                }
                layer.sdfFile?.let { out += it }
                out += layer.sdfFiles
                layer.embedScene?.let { walk(it) }
                for (clip in layer.clips) walk(AmScene(2, 2, 0, null, listOf(clip)))
            }
        }
        walk(scene)
        return out.toList()
    }

    /**
     * Semua kunci program glyph teks (content.files[0]) di scene,
     * termasuk embed dan clips. Dipakai memverifikasi data liveText
     * yang terunduh benar-benar memuat glyph semua layer teks;
     * program yang hilang = teks itu hilang/font bawaan, harus
     * dilabeli, bukan diam-diam (keluhan user 20 Des 2026).
     */
    fun collectTextProgramKeys(scene: AmScene): List<String> {
        val out = linkedSetOf<String>()
        fun walk(s: AmScene) {
            for (layer in s.layers) {
                layer.textSpec?.let { spec ->
                    if (spec.programFiles.isNotEmpty()) {
                        out += spec.programFiles
                    } else {
                        spec.programKey?.let { out += it }
                    }
                }
                layer.embedScene?.let { walk(it) }
                for (clip in layer.clips) walk(AmScene(2, 2, 0, null, listOf(clip)))
            }
        }
        walk(scene)
        return out.toList()
    }

    /** Semua font_key teks di scene (font asli per template). */
    fun collectFontKeys(scene: AmScene): List<String> {
        val out = linkedSetOf<String>()
        fun walk(s: AmScene) {
            for (layer in s.layers) {
                layer.textSpec?.fontKey?.let { out += it }
                layer.embedScene?.let { walk(it) }
                for (clip in layer.clips) walk(AmScene(2, 2, 0, null, listOf(clip)))
            }
        }
        walk(scene)
        return out.toList()
    }

    /** True bila scene punya layer teks di mana pun (termasuk embed). */
    fun hasTextLayers(scene: AmScene): Boolean {
        fun walk(s: AmScene): Boolean = s.layers.any { layer ->
            layer.kind == LayerKind.TEXT ||
                (layer.embedScene?.let { walk(it) } == true) ||
                layer.clips.any { it.kind == LayerKind.TEXT }
        }
        return walk(scene)
    }

    /** Unduh tracks.bin.gz dan decode Float32 little-endian. */
    suspend fun downloadTracks(
        templateId: String,
        tracksFile: String,
        assetSig: String = ""
    ): FloatArray =
        withContext(Dispatchers.IO) {
            val bytes = httpGetBytes(amAssetUrl(templateId, tracksFile, assetSig))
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

    /** Unduh semua file .frag efek (runtime, tidak ditanam di APK). */
    suspend fun downloadShaders(
        templateId: String,
        shaderFiles: Map<String, String>,
        assetSig: String = ""
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val out = mutableMapOf<String, String>()
        for ((key, file) in shaderFiles) {
            try {
                out[key] = httpGetText(amAssetUrl(templateId, file, assetSig))
            } catch (e: Exception) {
                // Shader yang gagal diunduh: efeknya dilewati aman saat render
                // dan dicatat sebagai catatan sesi, bukan crash.
            }
        }
        out
    }

    private fun httpGetText(url: String): String = String(httpGetBytes(url), Charsets.UTF_8)

    private fun httpGetBytes(url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "MeowkitApp/0.5.0 (Android)")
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

    private val KNOWN_SHAPES = setOf(".rect", ".roundrect", ".circle", "poly", "sdf")

    private val PRELUDE_TYPES = mapOf(
        "acScreenSize" to "vec2",
        "acProjectSize" to "vec2",
        "acPreviewSize" to "vec2",
        "acLayerScale" to "vec2",
        "acLayerCenter" to "vec2",
        "acLayerCenterNorm" to "vec2",
        "acLayerPivot" to "vec2",
        "acLayerSize" to "vec2",
        "acLayerSizeNorm" to "vec2",
        "acVelocity" to "vec2",
        "acAngularVelocity" to "float",
        "acScaleVelocity" to "float",
        "acTime" to "float",
        "acStartTime" to "float",
        "acEndTime" to "float",
        "acScreenToLayer" to "mat4",
        "acLayerToScreen" to "mat4",
        "drawToLayer" to "mat4"
    )
}
