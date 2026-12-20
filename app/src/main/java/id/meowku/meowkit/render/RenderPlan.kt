package id.meowku.meowkit.render

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Logika murni renderer (tanpa Android) supaya bisa diuji unit test JVM.
 *
 * Bukti format Alight Motion (template 208, dicek 19 Des 2026):
 * - `scene.root.layers[]` urut depan-ke-belakang; gambar dari belakang:
 *   urutkan z menaik, lalu indeks array menurun.
 * - `prelude.acLayerToScreen` matriks 4x4 row-major koordinat GL
 *   BOTTOM-origin: acLayerCenterNorm = [cx/W, 1-cy/H] (terbukti data
 *   template 295, 19 Des 2026). Memperlakukan-nya top-origin membuat
 *   posisi y tercermin vertikal (teks embed tampil kiri-atas padahal
 *   aslinya kiri-bawah). Affine.fromMatrix16 mengonversi ke
 *   top-origin canvas: x'=a*u-b*v+(tx+b), y'=-c*u+d*v+(1-ty-d),
 *   dengan (u,v) lokal v ke bawah. Ukuran/skala tidak berubah.
 * - Nilai animasi di-bake per frame di tracks.bin.gz (Float32 LE):
 *   referensi {t, s} dibaca buf[t + frameRelatif * s + i].
 */

/** Transformasi affine 2D: x' = a*x + b*y + tx, y' = c*x + d*y + ty. */
data class Affine(
    val a: Float, val b: Float, val tx: Float,
    val c: Float, val d: Float, val ty: Float
) {
    fun mapX(x: Float, y: Float): Float = a * x + b * y + tx
    fun mapY(x: Float, y: Float): Float = c * x + d * y + ty

    companion object {
        val IDENTITY = Affine(1f, 0f, 0f, 0f, 1f, 0f)

        /**
         * Matriks acLayerToScreen (GL bottom-origin) -> affine
         * top-origin untuk canvas/quad. Scale/pivot/center sudah
         * baked di matriks, jangan diterapkan ulang. held adalah
         * rect clip norm scene, bukan input transform.
         */
        fun fromMatrix16(m: FloatArray): Affine {
            if (m.size < 8) return IDENTITY
            val a = m[0]; val b = m[1]; val tx = m[3]
            val c = m[4]; val d = m[5]; val ty = m[7]
            return Affine(a, -b, tx + b, -c, d, 1f - ty - d)
        }
    }
}

/** Referensi track animasi per frame di tracks.bin.gz. */
data class TrackRef(val offset: Int, val stride: Int) {
    /** Indeks float pertama untuk frame relatif [relFrame], aman dari overflow. */
    fun indexAt(relFrame: Int, bufferSize: Int): Int {
        val rel = max(0, relFrame)
        val idx = offset.toLong() + rel.toLong() * stride.toLong()
        val maxIdx = max(0, bufferSize - stride)
        return idx.coerceIn(0L, maxIdx.toLong()).toInt()
    }
}

/** Animasi satu potong teks dari track parts.mb pada satu frame. */
data class PartAnim(val rotationDeg: Float, val offsetY: Float, val alpha: Float)

/**
 * parts.mb = track stride-4 [rotasiDerajat, offsetY, alpha, 0],
 * baked per frame (terbukti template 295/357: hanya alpha reveal
 * bergiliran per potong; 59: rotasi -15->0 + offset meluruh).
 * Tanpa mb -> statis penuh (perilaku lama).
 */
fun partAnimAt(mb: ParamValue?, relFrame: Int, tracks: FloatArray?): PartAnim {
    if (mb == null) return PartAnim(0f, 0f, 1f)
    val v = mb.at(relFrame, tracks)
    return PartAnim(
        rotationDeg = v.getOrElse(0) { 0f },
        offsetY = v.getOrElse(1) { 0f },
        alpha = v.getOrElse(2) { 1f }.coerceIn(0f, 1f)
    )
}

/**
 * Kunci urutan gambar layer: z menaik, pinnedLast paling depan,
 * indeks menaik. Array layer job adalah belakang-ke-depan (terbukti
 * template 295: foto slot indeks 0-58, embed teks 69, adjustment/
 * watermark 71-74 paling akhir = paling depan). Menggambar indeks
 * menurun membuat foto menutupi teks dan adjustment.
 */
data class LayerOrderKey(val pinnedLast: Boolean, val z: Float, val index: Int) :
    Comparable<LayerOrderKey> {
    override fun compareTo(other: LayerOrderKey): Int {
        if (pinnedLast != other.pinnedLast) return if (pinnedLast) 1 else -1
        if (z != other.z) return z.compareTo(other.z)
        return index.compareTo(other.index)
    }
}

/** Frame scene pada waktu tertentu (mikrodetik), dibatasi [0, totalFrames-1]. */
fun sceneFrameAt(timeUs: Long, sceneFps: Int, totalFrames: Int): Int {
    if (totalFrames <= 0 || sceneFps <= 0) return 0
    val frame = floor(timeUs.toDouble() * sceneFps / 1_000_000.0).toInt()
    return frame.coerceIn(0, totalFrames - 1)
}

/**
 * Ukuran output export: perkecil proporsional, sisi panjang maks 1280,
 * sisi pendek maks 720 (setara 720x1280), tidak pernah upscale, genap.
 */
fun outputSize(sceneWidth: Int, sceneHeight: Int): Pair<Int, Int> {
    val w = max(2, sceneWidth)
    val h = max(2, sceneHeight)
    val longSide = max(w, h).toFloat()
    val shortSide = min(w, h).toFloat()
    var scale = min(1280f / longSide, 720f / shortSide)
    if (scale > 1f) scale = 1f
    fun even(v: Float): Int {
        val r = (v * scale).roundToInt()
        val e = if (r % 2 == 0) r else r - 1
        return max(144, e)
    }
    return even(w.toFloat()) to even(h.toFloat())
}

/** Bitrate video kasar untuk AVC 30fps, dibatasi 2..12 Mbps. */
fun videoBitrate(width: Int, height: Int, fps: Int): Int {
    val bps = (width.toLong() * height * fps * 0.18).toLong()
    return bps.coerceIn(2_000_000L, 12_000_000L).toInt()
}

/** Satu segmen foto pada mode sederhana. */
data class SlotSegment(val photoIndex: Int, val startUs: Long, val endUs: Long) {
    val durationUs: Long get() = max(1L, endUs - startUs)
}

/**
 * Bangun segmen mode sederhana dari start_us tiap slot.
 * - Foto pertama selalu mulai di 0 (tidak ada layar hitam di awal).
 * - Slot dengan start sama (kolase) dibagi rata sampai start berbeda berikutnya.
 * - Data tidak valid -> bagi rata durasi ke semua foto.
 */
fun buildSlotSegments(startsUs: List<Long>, durationUs: Long, photoCount: Int): List<SlotSegment> {
    val count = max(1, photoCount)
    val duration = max(1_000_000L, durationUs)
    val usable = startsUs.size == count && startsUs.all { it in 0..duration }
    val starts: List<Long> = if (usable) {
        startsUs.map { it.coerceIn(0L, duration) }
    } else {
        (0 until count).map { duration * it / count }
    }
    // Urutkan indeks foto berdasarkan start, urutan asli jadi penentu seri.
    val order = (0 until count).sortedWith(compareBy({ starts[it] }, { it }))
    val segments = mutableListOf<SlotSegment>()
    var i = 0
    while (i < order.size) {
        // Kelompok dengan start yang sama.
        var j = i
        while (j + 1 < order.size && starts[order[j + 1]] == starts[order[i]]) j++
        val groupStart = if (i == 0) 0L else starts[order[i]]
        val groupEnd = if (j + 1 < order.size) starts[order[j + 1]] else duration
        val groupSize = j - i + 1
        val span = max(groupSize.toLong(), groupEnd - groupStart)
        for (k in 0 until groupSize) {
            val segStart = groupStart + span * k / groupSize
            val segEnd = if (k == groupSize - 1) groupEnd else groupStart + span * (k + 1) / groupSize
            segments += SlotSegment(order[i + k], segStart, max(segStart + 1, segEnd))
        }
        i = j + 1
    }
    // Pastikan menutup sampai akhir durasi.
    if (segments.isNotEmpty() && segments.last().endUs < duration) {
        val last = segments.last()
        segments[segments.lastIndex] = last.copy(endUs = duration)
    }
    return segments
}

/** Indeks segmen aktif pada waktu [timeUs]. */
fun segmentIndexAt(segments: List<SlotSegment>, timeUs: Long): Int {
    if (segments.isEmpty()) return 0
    var idx = 0
    for (i in segments.indices) {
        if (timeUs >= segments[i].startUs) idx = i else break
    }
    return idx
}

/** Alpha crossfade foto masuk (0..1) pada awal segmen; 1 bila tidak fade. */
fun crossfadeAlpha(segment: SlotSegment, timeUs: Long, fadeUs: Long = 350_000L): Float {
    val into = timeUs - segment.startUs
    if (into <= 0) return 0f
    if (into >= fadeUs) return 1f
    return into.toFloat() / fadeUs.toFloat()
}

/** Skala Ken Burns pelan: genap zoom-in 1.00->1.07, ganjil zoom-out. */
fun kenBurnsScale(photoIndex: Int, progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return if (photoIndex % 2 == 0) 1f + 0.07f * p else 1.07f - 0.07f * p
}

data class CropRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** Rect crop tengah (cover) dari sumber supaya aspeknya = [targetAspect] (w/h). */
fun coverCropRect(srcWidth: Int, srcHeight: Int, targetAspect: Float): CropRect {
    val sw = max(1, srcWidth)
    val sh = max(1, srcHeight)
    if (targetAspect <= 0f) return CropRect(0, 0, sw, sh)
    val srcAspect = sw.toFloat() / sh.toFloat()
    return if (srcAspect > targetAspect) {
        val w = max(1, (sh * targetAspect).roundToInt()).coerceAtMost(sw)
        val left = (sw - w) / 2
        CropRect(left, 0, left + w, sh)
    } else {
        val h = max(1, (sw / targetAspect).roundToInt()).coerceAtMost(sh)
        val top = (sh - h) / 2
        CropRect(0, top, sw, top + h)
    }
}

/** Nama efek Alight Motion yang enak dibaca user. */
fun prettyEffectName(effectId: String): String {
    val raw = effectId.substringAfterLast('.').lowercase()
    val known = mapOf(
        "tile" to "Tile (pola berulang)",
        "motionblur2" to "Motion Blur",
        "motionblur3" to "Motion Blur",
        "motionblur4" to "Motion Blur",
        "wavewarp2" to "Wave Warp",
        "gaussianblur" to "Gaussian Blur",
        "circularripple2" to "Circular Ripple",
        "lift" to "Lift",
        "wipe2" to "Wipe",
        "transform" to "Transform effect",
        "pixelate2" to "Pixelate",
        "lumakey3" to "Luma Key",
        "flip3" to "Flip",
        "exposure" to "Exposure",
        "satvib" to "Saturation/Vibrance",
        "displacemap3" to "Displacement Map",
        "rgbsep" to "RGB Split",
        "sharpen" to "Sharpen",
        "hueshift" to "Hue Shift",
        "vignette" to "Vignette",
        "squeeze" to "Squeeze",
        "fourcolorgradient" to "Four Color Gradient",
        "shadow" to "Shadow",
        "chromaticaberration" to "Chromatic Aberration",
        "glow" to "Glow",
        "blur" to "Blur"
    )
    known[raw]?.let { return it }
    val cleaned = raw.trimEnd { it.isDigit() }
    if (cleaned.isEmpty()) return raw
    return cleaned.replaceFirstChar { it.uppercase() }
}

/** Ukuran preview editor awal (sisi panjang 540, adaptif turun bila berat). */
fun previewSize(sceneWidth: Int, sceneHeight: Int): Pair<Int, Int> =
    previewSizeForLongSide(sceneWidth, sceneHeight, PREVIEW_LONG_SIDES.first())

/** Format waktu editor m:ss, mis. 0:07 / 1:05. */
fun formatTimeLabel(seconds: Double): String {
    val total = max(0, seconds.toInt())
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/**
 * Nilai satu parameter efek/prelude: konstan atau track per frame.
 * [components] = jumlah float per nilai (1 = skalar/bool/int, 2 = vec2,
 * 3 = vec3, 4 = vec4, 16 = mat4).
 */
class ParamValue(
    val type: String,
    val components: Int,
    val constValues: FloatArray?,
    val track: TrackRef?
) {
    /** Nilai pada frame relatif layer; array baru ukuran [components]. */
    fun at(relFrame: Int, tracks: FloatArray?): FloatArray {
        val out = FloatArray(components)
        val ref = track
        if (ref != null && tracks != null && tracks.isNotEmpty()) {
            val base = ref.indexAt(relFrame, tracks.size)
            for (i in 0 until components) {
                out[i] = if (base + i < tracks.size) tracks[base + i] else 0f
            }
            return out
        }
        constValues?.copyInto(out, 0, 0, min(components, constValues.size))
        return out
    }

    fun scalarAt(relFrame: Int, tracks: FloatArray?): Float = at(relFrame, tracks)[0]

    fun boolAt(relFrame: Int, tracks: FloatArray?): Boolean =
        scalarAt(relFrame, tracks) > 0.5f

    val needsTracks: Boolean get() = track != null
}

/** Jumlah komponen dari nama tipe parameter server. */
fun paramComponents(type: String): Int = when (type.lowercase()) {
    "vec2" -> 2
    "vec3" -> 3
    "vec4", "color" -> 4
    "mat4" -> 16
    else -> 1
}

/** Pilihan export seperti CapCut: resolusi mengikuti rasio template. */
data class ExportSettings(
    val label: String,
    val maxLongSide: Int,
    val maxShortSide: Int,
    val fps: Int = 30,
    val bitrateScale: Double = 1.0
) {
    companion object {
        val HEMAT = ExportSettings("540p · hemat", 960, 540, 30, 0.7)
        val HD = ExportSettings("720p · HD", 1280, 720, 30, 1.0)
        val FULL_HD = ExportSettings("1080p · Full HD", 1920, 1080, 30, 1.35)
        val ALL = listOf(HEMAT, HD, FULL_HD)
    }
}

/** Ukuran output untuk [settings]; tidak upscale melewati ukuran scene. */
fun outputSizeFor(sceneWidth: Int, sceneHeight: Int, settings: ExportSettings): Pair<Int, Int> {
    val w = max(2, sceneWidth)
    val h = max(2, sceneHeight)
    var scale = min(settings.maxLongSide.toFloat() / max(w, h), settings.maxShortSide.toFloat() / min(w, h))
    if (scale > 1f) scale = 1f
    fun even(v: Float): Int {
        val r = (v * scale).roundToInt()
        val e = if (r % 2 == 0) r else r - 1
        return max(144, e)
    }
    return even(w.toFloat()) to even(h.toFloat())
}

/** Perkiraan ukuran file export (MB) dari bitrate video+audio. */
fun estimatedExportMb(width: Int, height: Int, settings: ExportSettings, durationS: Double): Double {
    val videoBps = videoBitrate(width, height, settings.fps) * settings.bitrateScale
    val audioBps = 128_000.0
    return (videoBps + audioBps) * max(1.0, durationS) / 8.0 / 1_000_000.0
}

/** Rentang audio yang benar-benar ditulis ke MP4: [startUs, startUs+durationUs). */
fun audioWindowContains(samplePtsUs: Long, startUs: Long, durationUs: Long): Boolean =
    samplePtsUs >= startUs && samplePtsUs < startUs + durationUs

/** PTS output audio: posisi di file musik dikurangi titik mulai musik. */
fun audioOutputPtsUs(samplePtsUs: Long, startUs: Long): Long =
    max(0L, samplePtsUs - startUs)

/** Keputusan satu sampel audio terhadap jendela [startUs, startUs+durationUs). */
enum class AudioSampleDecision { SKIP_BEFORE, WRITE, DONE }

/**
 * Sampel AAC hasil priming encoder ber-PTS negatif (-46ms, -23ms pada
 * musik template 59). PTS negatif BUKAN akhir file: sampel sebelum
 * titik mulai dilewati, sampel berikutnya tetap ditulis. Menganggap
 * PTS negatif sebagai EOS membuat 0 sampel audio masuk file final
 * (bug export v0.6.10 di HP user). sampleTime -1 = EOS extractor.
 */
fun audioSampleDecision(
    samplePtsUs: Long,
    startUs: Long,
    durationUs: Long
): AudioSampleDecision = when {
    samplePtsUs == -1L -> AudioSampleDecision.DONE
    samplePtsUs < 0L -> AudioSampleDecision.SKIP_BEFORE
    samplePtsUs < startUs -> AudioSampleDecision.SKIP_BEFORE
    samplePtsUs >= startUs + durationUs -> AudioSampleDecision.DONE
    else -> AudioSampleDecision.WRITE
}

/** Jalur penggabungan musik, urut dari yang paling sederhana/kokoh. */
enum class AudioMuxPath(val label: String) {
    DIRECT_AAC_COPY("salin trek AAC asli"),
    MIX_TRANSCODE("campur+transcode AAC"),
    FIRST_TRACK_TRANSCODE("transcode trek pertama")
}

/**
 * Satu trek AAC-LC tanpa keyframe volume/speed: salin apa adanya
 * dulu (tanpa decode/encode, paling kokoh di HP lemah). Multi-track,
 * volume berubah, atau speed: campur dulu. Transcode trek pertama
 * selalu cadangan terakhir sebelum tanpa suara.
 */
fun audioMuxPathOrder(
    trackCount: Int,
    singleTrackIsAacLc: Boolean,
    hasVolumeKeyframes: Boolean,
    hasSpeedChange: Boolean
): List<AudioMuxPath> =
    if (trackCount == 1 && singleTrackIsAacLc &&
        !hasVolumeKeyframes && !hasSpeedChange
    ) {
        listOf(
            AudioMuxPath.DIRECT_AAC_COPY,
            AudioMuxPath.MIX_TRANSCODE,
            AudioMuxPath.FIRST_TRACK_TRANSCODE
        )
    } else {
        listOf(
            AudioMuxPath.MIX_TRANSCODE,
            AudioMuxPath.FIRST_TRACK_TRANSCODE,
            AudioMuxPath.DIRECT_AAC_COPY
        )
    }

/** Pilihan fps export yang didukung sheet export. */
val EXPORT_FPS_OPTIONS = listOf(30, 60)

/** Salin settings dengan fps baru (dibatasi ke pilihan yang didukung). */
fun ExportSettings.withFps(fps: Int): ExportSettings =
    copy(fps = if (fps in EXPORT_FPS_OPTIONS) fps else 30)

/** Jumlah frame export untuk durasi + fps tertentu. */
fun exportFrameCount(durationUs: Long, fps: Int): Int {
    val safeFps = if (fps in EXPORT_FPS_OPTIONS || fps == 24) fps else 30
    return max(1, ceil(durationUs.toDouble() * safeFps / 1_000_000.0).toInt())
}

/** Header katalog ringkas saat user sudah scroll melewati ambang. */
fun catalogHeaderCollapsed(firstVisibleIndex: Int, firstVisibleOffsetPx: Int): Boolean =
    firstVisibleIndex > 0 || firstVisibleOffsetPx > 24

/**
 * Keadaan akhir preview editor: berhenti di ujung, TIDAK loop.
 * Return posisi yang harus ditampilkan; [ended] true bila sudah habis.
 */
data class PreviewEndState(val positionUs: Long, val ended: Boolean)

fun previewPositionAt(startPosUs: Long, elapsedUs: Long, durationUs: Long): PreviewEndState {
    val duration = max(1L, durationUs)
    val pos = startPosUs + max(0L, elapsedUs)
    return if (pos >= duration) PreviewEndState(duration, ended = true)
    else PreviewEndState(max(0L, pos), ended = false)
}

/**
 * Transform crop foto per slot.
 * [scale] >= 1 zoom di atas cover-fit; [panX]/[panY] geseran pusat crop
 * dalam satuan fraksi ukuran frame (-0.5..0.5, 0 = tengah).
 */
data class CropTransform(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f
) {
    fun clamped(): CropTransform = CropTransform(
        scale = scale.coerceIn(1f, 4f),
        panX = panX.coerceIn(-0.5f, 0.5f),
        panY = panY.coerceIn(-0.5f, 0.5f)
    )
}

/**
 * Rect sumber hasil crop untuk frame berasio [frameAspect] (w/h) dengan
 * transform user. Basisnya cover-crop tengah, lalu zoom [CropTransform.scale]
 * mengecilkan rect dan pan menggeser pusatnya, selalu di dalam gambar.
 */
fun cropRectForTransform(
    srcWidth: Int,
    srcHeight: Int,
    frameAspect: Float,
    transform: CropTransform
): CropRect {
    val sw = max(1, srcWidth)
    val sh = max(1, srcHeight)
    val t = transform.clamped()
    val base = coverCropRect(sw, sh, frameAspect)
    val w = max(1, (base.width / t.scale).roundToInt()).coerceAtMost(sw)
    val h = max(1, (base.height / t.scale).roundToInt()).coerceAtMost(sh)
    val centerX = base.left + base.width / 2f + t.panX * base.width
    val centerY = base.top + base.height / 2f + t.panY * base.height
    val left = (centerX - w / 2f).roundToInt().coerceIn(0, sw - w)
    val top = (centerY - h / 2f).roundToInt().coerceIn(0, sh - h)
    return CropRect(left, top, left + w, top + h)
}

/** Ukuran canvas editor yang pas rasio di dalam ruang tersedia (tanpa bar hitam). */
fun fittedCanvasSize(
    availableWidth: Float,
    availableHeight: Float,
    ratio: Float
): Pair<Float, Float> {
    val aw = max(1f, availableWidth)
    val ah = max(1f, availableHeight)
    val r = ratio.coerceIn(0.2f, 5f)
    return if (aw / ah > r) (ah * r) to ah else aw to (aw / r)
}

/**
 * Mode blend Alight Motion yang dirender shader composite kita bila
 * layer tidak membawa blendShader asli (atau shadernya gagal jalan).
 * Sensus 479 template (19 Des 2026): mode selain mask/screen/exclude
 * selalu membawa blendShader asli; fallback ini menutup sisanya supaya
 * tidak diam-diam jadi normal. Urutan ordinal = uniform uMode shader.
 */
enum class BlendMode {
    NORMAL, SCREEN, MULTIPLY, OVERLAY, DARKEN, LIGHTEN, DIFF, EXCLUSION,
    LINEAR_DODGE, SUBTRACT, HARD_LIGHT, SOFT_LIGHT, COLOR_DODGE,
    SOFT_OVERLAY, HUE, SATURATION, COLOR, LUMINANCE, LIGHTER_COLOR,
    DARKER_COLOR, MASK, EXCLUDE
}

fun blendModeOf(name: String): BlendMode = when (name.trim().lowercase()) {
    "screen" -> BlendMode.SCREEN
    "multiply" -> BlendMode.MULTIPLY
    "overlay" -> BlendMode.OVERLAY
    "darken" -> BlendMode.DARKEN
    "lighten" -> BlendMode.LIGHTEN
    "diff", "difference" -> BlendMode.DIFF
    "exclusion" -> BlendMode.EXCLUSION
    "linear-dodge", "add" -> BlendMode.LINEAR_DODGE
    "subtract" -> BlendMode.SUBTRACT
    "hard-light" -> BlendMode.HARD_LIGHT
    "soft-light" -> BlendMode.SOFT_LIGHT
    "color-dodge" -> BlendMode.COLOR_DODGE
    "soft-overlay" -> BlendMode.SOFT_OVERLAY
    "hue" -> BlendMode.HUE
    "saturation" -> BlendMode.SATURATION
    "color" -> BlendMode.COLOR
    "luminance" -> BlendMode.LUMINANCE
    "lighter-color" -> BlendMode.LIGHTER_COLOR
    "darker-color" -> BlendMode.DARKER_COLOR
    "mask" -> BlendMode.MASK
    "exclude" -> BlendMode.EXCLUDE
    else -> BlendMode.NORMAL
}

/** Mode yang sudah tepat lewat glBlendFunc (premultiplied). */
fun BlendMode.usesGlBlendFunc(): Boolean = when (this) {
    BlendMode.NORMAL, BlendMode.MASK, BlendMode.EXCLUDE, BlendMode.SCREEN,
    BlendMode.MULTIPLY, BlendMode.LINEAR_DODGE, BlendMode.SUBTRACT -> true
    else -> false
}

/** Komposisi affine: hasil = outer ∘ inner (inner diterapkan dulu). */
fun composeAffine(outer: Affine, inner: Affine): Affine = Affine(
    a = outer.a * inner.a + outer.b * inner.c,
    b = outer.a * inner.b + outer.b * inner.d,
    tx = outer.a * inner.tx + outer.b * inner.ty + outer.tx,
    c = outer.c * inner.a + outer.d * inner.c,
    d = outer.c * inner.b + outer.d * inner.d,
    ty = outer.c * inner.tx + outer.d * inner.ty + outer.ty
)

/**
 * Satu copy layer: 24 float per copy per frame (copies.data track
 * stride count*24, atau list statis count*24). [0..15] mat4 row-major
 * memetakan koordinat lokal ternormalisasi berpusat (X=u-0,5,
 * Y=0,5-v, y ke atas) ke offset piksel dari pusat layer; [16] alpha
 * copy; [20..23] warna RGBA. Terbukti harness template 100 (lingkaran
 * glow) dan 590 (jejak teks)): MAE membaik, bentuk di posisi referensi.
 */
fun copyAffine(layerWidth: Float, layerHeight: Float, v: FloatArray, offset: Int): Affine {
    val lw = if (layerWidth > 0f) layerWidth else 1f
    val lh = if (layerHeight > 0f) layerHeight else lw
    val a = v[offset]; val b = v[offset + 1]; val tx = v[offset + 3]
    val c = v[offset + 4]; val d = v[offset + 5]; val ty = v[offset + 7]
    return Affine(
        a = a / lw, b = -b / lw,
        tx = tx / lw + 0.5f - a / (2f * lw) + b / (2f * lw),
        c = -c / lh, d = d / lh,
        ty = 0.5f - ty / lh + c / (2f * lh) - d / (2f * lh)
    )
}

fun copyAlpha(v: FloatArray, offset: Int): Float =
    (v[offset + 16] * v[offset + 23]).coerceIn(0f, 1f)

/**
 * SDF outline: gambar grayscale signed distance, 128 di tepi bentuk,
 * <128 di dalam, >128 di luar, jangkauan reach piksel layer.
 * [dist] > 0 di dalam (piksel layer), [aa] lebar transisi anti-alias.
 */
fun sdfDist(gray: Int, reach: Float): Float = (128f - gray) / 127f * reach

fun sdfFillAlpha(dist: Float, aa: Float): Float =
    (0.5f + dist / max(0.001f, aa)).coerceIn(0f, 1f)

/** Alpha pita stroke selebar [strokeSize] piksel layer di sekitar tepi. */
fun sdfStrokeAlpha(dist: Float, strokeSize: Float, aa: Float): Float =
    (0.5f + (strokeSize / 2f - kotlin.math.abs(dist)) / max(0.001f, aa))
        .coerceIn(0f, 1f)

/** Satu kontur poly: potongan points[base..base+count), tertutup/terbuka. */
data class PolyContour(val base: Int, val count: Int, val closed: Boolean, val mode: Int)

/**
 * Titik poly frame ini dari list statis atau track (stride =
 * vec4Count*4 float, pasangan x,y piksel layer berpusat y-ke-atas).
 * Points statis bisa punya padding (0,0) di ujung: kontur yang
 * menentukan titik sah, bukan panjang array.
 */
fun polyPointsAt(
    staticPoints: FloatArray?,
    track: TrackRef?,
    relFrame: Int,
    tracks: FloatArray?
): FloatArray {
    if (track != null && tracks != null && tracks.isNotEmpty()) {
        val base = track.indexAt(relFrame, tracks.size)
        val end = min(tracks.size, base + track.stride)
        return tracks.copyOfRange(base, max(base, end))
    }
    return staticPoints ?: FloatArray(0)
}

/**
 * Tangga setelan export v0.6.9: pilihan user dulu, lalu jalur yang
 * benar-benar lebih ringan (540p, lalu 360p 24fps) supaya retry
 * tidak mengulang kegagalan encoder yang sama di HP lemah.
 */
fun exportAttemptSettings(user: ExportSettings): List<ExportSettings> {
    val lighter = ExportSettings("540p · ringan", 960, 540, 30, 0.7)
    val lightest = ExportSettings("360p · paling ringan", 640, 360, 24, 0.6)
    val list = mutableListOf(user)
    if (user.maxLongSide > lighter.maxLongSide) list += lighter
    list += lightest
    return list.distinctBy { it.maxLongSide to it.fps }
}

/** Jalur frame masuk encoder video. */
enum class EncoderInputMode(val label: String) {
    SURFACE("surface"),
    BYTE_BUFFER("byte-buffer YUV")
}

/** Satu percobaan export: setelan + jalur input encoder-nya. */
data class ExportAttempt(
    val settings: ExportSettings,
    val mode: EncoderInputMode
)

/**
 * Tangga percobaan v0.6.11. Jalur surface terbukti merender video di
 * HP user (v0.6.10 percobaan 1 sampai verifikasi); byte-buffer
 * menghasilkan 0 sampel, jadi dibuang dari tangga. Percobaan
 * berikutnya surface setelan lebih ringan. Kegagalan audio tidak
 * me-render ulang video: muxFinal mencoba jalur audio lain pada
 * video temp yang sama.
 */
fun exportAttempts(user: ExportSettings): List<ExportAttempt> {
    val lighter = ExportSettings("540p · ringan", 960, 540, 30, 0.7)
    val lightest = ExportSettings("360p · paling ringan", 640, 360, 24, 0.6)
    val list = mutableListOf(ExportAttempt(user, EncoderInputMode.SURFACE))
    if (user.maxLongSide > lighter.maxLongSide) {
        list += ExportAttempt(lighter, EncoderInputMode.SURFACE)
    }
    list += ExportAttempt(lightest, EncoderInputMode.SURFACE)
    return list.distinctBy { Triple(it.settings.maxLongSide, it.settings.fps, it.mode) }
}

/** Presentation time frame export (ns), frame 0 = 0 eksplisit. */
fun exportPresentationTimeNs(frame: Int, fps: Int): Long {
    val safeFps = if (fps > 0) fps else 30
    return frame.toLong() * 1_000_000_000L / safeFps
}

/** Sampel encoder yang dihitung frame nyata (bukan codec-config). */
fun isCountableEncoderSample(flags: Int, size: Int): Boolean =
    size > 0 && flags and 2 == 0 // BUFFER_FLAG_CODEC_CONFIG = 2

/**
 * Konversi piksel ARGB ke plane YUV420 (BT.601 limited range) untuk
 * input byte-buffer MediaCodec COLOR_FormatYUV420Flexible. Stride
 * dan pixelStride plane dihormati (NV12 pixelStride 2, I420 1).
 * Kroma dirata-rata dari blok 2x2.
 */
fun argbToYuv420Planes(
    pixels: IntArray,
    width: Int,
    height: Int,
    yPlane: java.nio.ByteBuffer,
    yRowStride: Int,
    uPlane: java.nio.ByteBuffer,
    uRowStride: Int,
    uPixelStride: Int,
    vPlane: java.nio.ByteBuffer,
    vRowStride: Int,
    vPixelStride: Int
) {
    fun clamp(v: Float): Int = v.toInt().coerceIn(0, 255)
    for (y in 0 until height) {
        val rowBase = y * width
        val yBase = y * yRowStride
        for (x in 0 until width) {
            val p = pixels[rowBase + x]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val yy = 16f + (65.481f * r + 128.553f * g + 24.966f * b) / 255f
            yPlane.put(yBase + x, clamp(yy).toByte())
        }
    }
    val chromaW = (width + 1) / 2
    val chromaH = (height + 1) / 2
    for (cy in 0 until chromaH) {
        for (cx in 0 until chromaW) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            var count = 0
            for (dy in 0..1) {
                for (dx in 0..1) {
                    val x = min(width - 1, cx * 2 + dx)
                    val y = min(height - 1, cy * 2 + dy)
                    val p = pixels[y * width + x]
                    rSum += (p shr 16) and 0xFF
                    gSum += (p shr 8) and 0xFF
                    bSum += p and 0xFF
                    count++
                }
            }
            val r = rSum / count
            val g = gSum / count
            val b = bSum / count
            val u = 128f + (-37.797f * r - 74.203f * g + 112f * b) / 255f
            val v = 128f + (112f * r - 93.786f * g - 18.214f * b) / 255f
            uPlane.put(cy * uRowStride + cx * uPixelStride, clamp(u).toByte())
            vPlane.put(cy * vRowStride + cx * vPixelStride, clamp(v).toByte())
        }
    }
}
