package id.meowku.meowkit.render

import id.meowku.meowkit.data.TemplateItem
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Renderer template CapCut native (v0.6.2), sejajar [AmPlan]/[SimplePlan].
 *
 * Membaca draft CapCut dari job templateviral dengan semantik sendiri
 * (bukan mesin/bundle/shader CapCut): track + segmen video/foto/overlay,
 * keyframe transform/alpha/scale/rotation + easing, urutan layer dari
 * render_index, crop, chroma key, mask garis/lingkaran/kotak, transisi
 * Campur/Pull Out/Blur Traverse, animasi masuk/keluar dasar, teks dasar,
 * filter color-adjust, dan musik dari semua segmen audio yang terdengar
 * (segmen mute dibuang, segmen berurutan digabung).
 *
 * Geometri terverifikasi harness frame (template 166/267/202/22/9124/14,
 * tools/fidelity/capcut.py):
 * - Media pada scale=1 memenuhi canvas dengan cover-fit (contain kalah
 *   jauh di MAE harness), lalu scale segmen mengalikan ukuran itu.
 * - transform x/y dalam satuan setengah canvas: x=2 menggeser selebar
 *   canvas (slide-in template 267), x=-1,038 mengeluarkan foto selebar
 *   canvas (template 14). y positif ke bawah (gradient overlay 202).
 * - Urutan gambar render_index menaik, lalu indeks track. Overlay
 *   ber-render_index tinggi (watermark 267 ri=17, gradient/stars 202
 *   ri=7/8 dengan blend screen) memang di depan, bukan latar.
 * - Nilai keyframe absolut menggantikan nilai clip (alpha clip=0 dengan
 *   keyframe alpha 0->1 tampil; scale keyframe 1,05->1,4).
 *
 * Efek dominan katalog dirender shader pendekatan tulisan sendiri dari
 * nama + parameter efek (lihat [capCutEffectParams] + GlRenderer):
 * Pantulan Segala Arah, Kaca/Lensa Pembesar (+ alias Magnifying
 * Glass), Ritme Layar (+ Screen Pulse), Peregangan Piksel, Kabur
 * Miring (+ Oblique/Jitter Blur), Cermin, Ruang Berputar
 * (+ Spinning Space), Guncang, Riak (+ Ripple), Kabur Krom/Color
 * Glitch, Pertajam. Parameter draft (keyframe intensity/shift/blur/
 * distortion/rotate) benar-benar menggerakkan efek; pemetaan hasil
 * sensus 21 template + harness frame foto-beda yang mengisolasi efek
 * (tools/fidelity/capcut.py). Efek lain (face effect, Border
 * Elektrik/Electro Border, Astral, Kilauan/Sparkle, Gempa Matahari,
 * Bayangan cahaya, Bermain pendulum, LUT/color-wheels/HSL/kurva
 * warna, font asli, overlay compound) tidak ditiru persis dan
 * dilabeli jujur per template lewat [RenderPlan.unsupported] /
 * [RenderPlan.supportedEffects] untuk ditampilkan di Detail.
 */

/** Satu titik keyframe CapCut: waktu relatif segmen (us) + nilai + kurva. */
data class CcKeyframe(val timeUs: Long, val value: Float, val curve: String)

/** Easing kurva keyframe CapCut. Bounce = easeOutBounce standar. */
fun capCutEase(curve: String, f: Float): Float {
    val x = f.coerceIn(0f, 1f)
    return when {
        curve == "Line" || curve.isEmpty() -> x
        curve == "CurveIn" -> x * x
        curve == "CurveOut" -> 1f - (1f - x) * (1f - x)
        curve.contains("Bounce", ignoreCase = true) -> {
            val n1 = 7.5625f
            val d1 = 2.75f
            when {
                x < 1f / d1 -> n1 * x * x
                x < 2f / d1 -> {
                    val y = x - 1.5f / d1
                    n1 * y * y + 0.75f
                }
                x < 2.5f / d1 -> {
                    val y = x - 2.25f / d1
                    n1 * y * y + 0.9375f
                }
                else -> {
                    val y = x - 2.625f / d1
                    n1 * y * y + 0.984375f
                }
            }
        }
        // CurveInOut dan kurva lain: smoothstep sebagai pendekatan aman.
        else -> x * x * (3f - 2f * x)
    }
}

/** Track keyframe satu properti; nilai absolut, di-clamp di ujung. */
class CcTrack(val points: List<CcKeyframe>) {
    val varies: Boolean get() = points.map { it.value }.distinct().size > 1

    fun at(relUs: Long, default: Float): Float {
        if (points.isEmpty()) return default
        if (relUs <= points.first().timeUs) return points.first().value
        if (relUs >= points.last().timeUs) return points.last().value
        for (i in 1 until points.size) {
            val b = points[i]
            if (relUs <= b.timeUs) {
                val a = points[i - 1]
                val span = max(1L, b.timeUs - a.timeUs)
                val f = (relUs - a.timeUs).toFloat() / span.toFloat()
                return a.value + (b.value - a.value) * capCutEase(b.curve, f)
            }
        }
        return points.last().value
    }
}

enum class CcEffectKind {
    MIRROR_GHOST, FLIP, RADIAL, PULSE, PIXEL_STRETCH, BLUR_DIR,
    SWIRL, JITTER, RIPPLE, SHARPEN, COLOR, CHROMATIC, NONE
}

/**
 * Nama efek CapCut -> shader pendekatan sendiri; null = tidak ditiru
 * (dilabeli unsupported per template). Alias Inggris wajib ada:
 * sensus 21 template katalog (19 Des 2026) menemukan Magnifying
 * Glass (32 segmen), Screen Pulse, Ripple, Oblique Blur, Spinning
 * Space, Smart Sharpen yang sebelumnya jatuh ke unsupported padahal
 * efeknya sama dengan nama Indonesia-nya.
 */
fun capCutEffectKind(name: String): CcEffectKind? = when (name.trim().lowercase()) {
    "pantulan segala arah" -> CcEffectKind.MIRROR_GHOST
    "cermin" -> CcEffectKind.FLIP
    "kaca pembesar", "lensa pembesar", "magnifying glass",
    "sudut lebar", "perbesar lambat" -> CcEffectKind.RADIAL
    "ritme layar", "screen pulse", "dorongan close-up" -> CcEffectKind.PULSE
    "peregangan piksel" -> CcEffectKind.PIXEL_STRETCH
    "kabur miring", "oblique blur", "jitter blur", "blur" ->
        CcEffectKind.BLUR_DIR
    "ruang berputar", "spinning space" -> CcEffectKind.SWIRL
    "guncang" -> CcEffectKind.JITTER
    "riak", "ripple" -> CcEffectKind.RIPPLE
    "pertajam cerdas", "smart sharpen", "mempertajam tepi" ->
        CcEffectKind.SHARPEN
    "kabur krom", "color glitch 2" -> CcEffectKind.CHROMATIC
    "vignette" -> CcEffectKind.COLOR
    else -> null
}

/**
 * Parameter shader pendekatan dari parameter efek draft, dievaluasi
 * pada [timeUs] (keyframe parameter ikut). Pemetaan hasil sensus
 * parameter 21 template + frame referensi (tools/fidelity/capcut.py
 * mencerminkan rumus yang sama persis):
 *
 * - Pantulan: sumbu lipat cermin di (shiftX, shiftY) yang bergetar
 *   lewat keyframe; kekuatan dari range. Sebelumnya hantu cermin
 *   konstan 0,28 mengabaikan semua parameter.
 * - Kaca/Magnifying: intensity keyframe kecil (±0,05) adalah denyut
 *   zoom di pusat shift yang bergerak; size = radius. Lensa memakai
 *   range (0..0,17) sebagai intensity; Sudut Lebar intensity positif
 *   jadi pinch (negatif); Perbesar Lambat range jadi zoom pelan.
 * - Ritme/Screen Pulse/Dorongan: zoom dari waveform keyframe
 *   intensity+size (sudah selaras beat), bukan sinus bebas yang
 *   fasenya ngawur. Segmen bertumpuk menguatkan secara alami.
 * - Peregangan: distortion normal 0..0,16; distortion negatif besar
 *   (template 267, -6..-20) terbukti bersih di referensi, jadi
 *   di-clamp ke 0, bukan |distortion| yang menyeret piksel.
 *   Arah regangan dari rotate (putaran) + jangkar shift.
 * - Kabur Miring/Oblique/Jitter: blur keyframe 0..1 (denyut),
 *   rotate = arah blur dalam putaran; Jitter Blur menambah jitter
 *   dari intensity.
 * - Ruang Berputar: rotate keyframe berosilasi ±0,6; nilai statis
 *   raksasa (17,45 / -20,91 di template 254) terbukti bersih di
 *   referensi, jadi sudut di-clamp kecil, bukan (rotate-0,5)*1,6
 *   yang menghancurkan frame jadi pusaran.
 * - Guncang: amplitudo dari intensity (0,05/0,1), frekuensi speed.
 * - Riak: amplitudo distortion keyframe 0..1, fase dari speed.
 */
fun capCutEffectParams(effect: CcEffect, timeUs: Long): FloatArray {
    fun p(name: String, default: Float): Float =
        effect.paramAt("effects_adjust_$name", timeUs, default)
    val name = effect.name.trim().lowercase()
    return when (effect.kind) {
        CcEffectKind.MIRROR_GHOST -> floatArrayOf(
            p("horizontal_shift", 0.5f).coerceIn(0f, 1f),
            p("vertical_shift", 0.5f).coerceIn(0f, 1f),
            0.3f * p("range", 1f).coerceIn(0f, 1f),
            p("blur", 0f).coerceIn(0f, 1f)
        )
        CcEffectKind.RADIAL -> when (name) {
            "lensa pembesar" -> floatArrayOf(
                0.5f, 0.5f,
                p("range", 0f).coerceIn(0f, 0.5f) * 2.2f, 1.2f
            )
            "sudut lebar" -> floatArrayOf(
                0.5f, 0.5f,
                -p("intensity", 0f).coerceIn(0f, 1f) * 0.55f, 2.4f
            )
            "perbesar lambat" -> floatArrayOf(
                p("horizontal_shift", 0.5f), p("vertical_shift", 0.5f),
                p("range", 0f).coerceIn(0f, 0.5f) * 0.9f, 3.0f
            )
            else -> floatArrayOf(
                p("horizontal_shift", 0.5f).coerceIn(0f, 1f),
                p("vertical_shift", 0.5f).coerceIn(0f, 1f),
                p("intensity", 0f).coerceIn(-0.6f, 1f),
                max(0.4f, p("size", 1f))
            )
        }
        CcEffectKind.PULSE -> if (name == "dorongan close-up") {
            floatArrayOf(
                1f + p("size", 0f).coerceIn(0f, 1f) * 0.09f, 0f, 0f, 0f
            )
        } else {
            val intensity = p("intensity", 0f).coerceIn(-1.25f, 1f)
            val size = p("size", 0.1f).coerceIn(0f, 1.6f)
            floatArrayOf(
                1f + intensity * 0.12f * (0.4f + 0.6f * min(size, 1f)),
                0f, 0f, 0f
            )
        }
        CcEffectKind.PIXEL_STRETCH -> floatArrayOf(
            p("horizontal_shift", 0f).coerceIn(0f, 1f),
            p("vertical_shift", 0f).coerceIn(0f, 1f),
            p("distortion", 0f).coerceIn(0f, 0.25f) * 2.2f,
            p("rotate", 0f)
        )
        CcEffectKind.BLUR_DIR -> floatArrayOf(
            abs(p("blur", 0f)).coerceIn(0f, 1.2f),
            p("rotate", 0f),
            if (name == "jitter blur") {
                abs(p("intensity", 0f)).coerceIn(0f, 1f) * 0.012f
            } else {
                0f
            },
            0f
        )
        CcEffectKind.SWIRL -> floatArrayOf(
            p("rotate", 0f).coerceIn(-1f, 1f) * 0.35f *
                p("distortion", 1f).coerceIn(0f, 1f),
            max(0.4f, p("size", 1f)),
            0f, 0f
        )
        CcEffectKind.JITTER -> floatArrayOf(
            p("intensity", 0.05f).coerceIn(0f, 0.5f) * 0.18f,
            30f + p("speed", 1f).coerceIn(0f, 2f) * 25f,
            0f, 0f
        )
        CcEffectKind.RIPPLE -> floatArrayOf(
            p("distortion", 0f).coerceIn(0f, 1f) * 0.012f +
                p("intensity", 0f).coerceIn(0f, 1f) * 0.010f,
            6f + p("speed", 0f).coerceIn(-2f, 2f) * 8f,
            0f, 0f
        )
        CcEffectKind.SHARPEN -> floatArrayOf(
            p("sharpen", 0.3f).coerceIn(0f, 1f), 0f, 0f, 0f
        )
        CcEffectKind.CHROMATIC -> floatArrayOf(
            abs(p("blur", 0f)).coerceIn(0f, 1.2f),
            (p("horizontal_chromatic", 0.5f) - 0.5f).coerceIn(-0.5f, 0.5f),
            (p("vertical_chromatic", 0.5f) - 0.5f).coerceIn(-0.5f, 0.5f),
            p("speed", 0f).coerceIn(0f, 1f)
        )
        CcEffectKind.COLOR -> floatArrayOf(
            // Vignette: texture = kekuatan vignette.
            p("texture", 0f).coerceIn(0f, 1f), 0f, 0f, 0f
        )
        else -> floatArrayOf(0f, 0f, 0f, 0f)
    }
}

/** Satu segmen efek (terikat klip atau global apply_target_type=2). */
class CcEffect(
    val name: String,
    val kind: CcEffectKind?,
    val startUs: Long,
    val durationUs: Long,
    val renderIndex: Int,
    val params: Map<String, Float>,
    val paramTracks: Map<String, CcTrack>
) {
    fun activeAt(timeUs: Long): Boolean =
        timeUs >= startUs && timeUs < startUs + durationUs

    fun paramAt(name: String, timeUs: Long, default: Float): Float {
        val track = paramTracks[name]
        val base = params[name] ?: default
        return track?.at(timeUs - startUs, base) ?: base
    }
}

/** Animasi masuk/keluar/kombo dari material_animations. */
class CcAnimation(
    val type: String, // in | out | combo
    val name: String,
    val durationUs: Long,
    val startUs: Long // relatif segmen
)

/** Transisi ke segmen berikutnya di track yang sama. */
class CcTransition(val name: String, val durationUs: Long)

/** Color-adjust dasar dari material effects (filter track / per klip). */
class CcAdjust(
    val brightness: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    val temperature: Float = 0f,
    val fade: Float = 0f,
    val vignette: Float = 0f,
    val sharpen: Float = 0f,
    val highlight: Float = 0f,
    val shadow: Float = 0f
) {
    val isIdentity: Boolean
        get() = listOf(
            brightness, contrast, saturation, temperature, fade,
            vignette, sharpen, highlight, shadow
        ).all { abs(it) < 0.001f }

    fun merged(other: CcAdjust): CcAdjust = CcAdjust(
        brightness + other.brightness, contrast + other.contrast,
        saturation + other.saturation, temperature + other.temperature,
        fade + other.fade, vignette + other.vignette,
        sharpen + other.sharpen, highlight + other.highlight,
        shadow + other.shadow
    )
}

enum class CcBlend { NORMAL, SCREEN, LIGHTEN, MULTIPLY, OVERLAY, DARKEN }

/** Nama blend mode (mix_mode) CapCut bahasa Indonesia -> blend kita. */
fun capCutBlend(name: String): CcBlend = when (name.trim().lowercase()) {
    "filter", "screen", "saring" -> CcBlend.SCREEN
    "percerah", "lighten", "terang" -> CcBlend.LIGHTEN
    // Bukti template 22: overlay putih "Geser" netral di preview,
    // konsisten dengan multiply (overlay putih akan mencuci frame).
    "geser", "multiply", "perkalian" -> CcBlend.MULTIPLY
    "overlay", "tumpang tindih" -> CcBlend.OVERLAY
    "gelap", "darken" -> CcBlend.DARKEN
    else -> CcBlend.NORMAL
}

class CcChroma(val colorArgb: Int, val intensity: Float, val shadow: Float)

class CcMask(
    val shape: String, // line | circle | rect | lainnya
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val rotationDeg: Float,
    val feather: Float,
    val invert: Boolean,
    val roundCorner: Float
)

class CcText(
    val text: String,
    val colorArgb: Int,
    val fontSize: Float,
    val bold: Boolean,
    // Nama font draft (fonts[0].title, mis. Montserrat di template
    // 178, satu-satunya CapCut berteks). Path font lokal CapCut
    // tidak bisa diunduh, jadi nama ini untuk pendekatan keluarga
    // font + label jujur, bukan font asli.
    val fontName: String = ""
)

/** Satu segmen visual (foto slot, overlay bawaan, atau teks). */
class CcSegment(
    val trackIndex: Int,
    val renderIndex: Int,
    val startUs: Long,
    val durationUs: Long,
    val sourceStartUs: Long,
    val speed: Float,
    /** Indeks slot foto user, -1 bila media bawaan/teks. */
    val slotIndex: Int,
    /** Material id media bawaan (kunci aset sesi), null bila slot/teks. */
    val assetId: String?,
    val isVideoAsset: Boolean,
    val mediaWidth: Int,
    val mediaHeight: Int,
    val crop: FloatArray, // left, top, right, bottom fraksi
    val alpha: Float,
    val rotationDeg: Float,
    val scaleX: Float,
    val scaleY: Float,
    val posX: Float,
    val posY: Float,
    val flipH: Boolean,
    val flipV: Boolean,
    val keyframes: Map<String, CcTrack>,
    val boundEffects: List<CcEffect>,
    val animations: List<CcAnimation>,
    val transitionIn: CcTransition?,
    val chroma: CcChroma?,
    val mask: CcMask?,
    val blend: CcBlend,
    val adjust: CcAdjust,
    val text: CcText?
) {
    fun activeAt(timeUs: Long): Boolean =
        timeUs >= startUs && timeUs < startUs + durationUs

    private fun kf(name: String, relUs: Long, default: Float): Float =
        keyframes[name]?.takeIf { it.points.isNotEmpty() }?.at(relUs, default)
            ?: default

    /** Transform ter-evaluasi pada [timeUs] (keyframe + animasi + transisi). */
    fun transformAt(timeUs: Long): CcTransform {
        val rel = timeUs - startUs
        var alpha = kf("KFTypeAlpha", rel, alpha).coerceIn(0f, 1f)
        var px = kf("KFTypePositionX", rel, posX)
        var py = kf("KFTypePositionY", rel, posY)
        // Scale keyframe hanya menggantikan clip bila nilainya berubah;
        // track scale konstan 1 pada klip scale 1,4 adalah sisa template.
        val sxTrack = keyframes["KFTypeScaleX"]
        val syTrack = keyframes["KFTypeScaleY"]
        var sx = if (sxTrack != null && sxTrack.varies) {
            sxTrack.at(rel, scaleX)
        } else {
            scaleX
        }
        var sy = if (syTrack != null && syTrack.varies) {
            syTrack.at(rel, scaleY)
        } else {
            scaleY
        }
        var rot = kf("KFTypeRotation", rel, rotationDeg)
        var blur = 0f

        for (anim in animations) {
            val dur = max(1L, anim.durationUs)
            val local = when (anim.type) {
                "in" -> rel - anim.startUs
                "out" -> rel - (durationUs - dur - anim.startUs)
                else -> rel - anim.startUs
            }
            if (local < 0 || local > dur) continue
            val f = capCutEase("CurveInOut", local.toFloat() / dur.toFloat())
            val name = anim.name.lowercase()
            // progress: 0 di awal animasi masuk, 1 selesai; keluar kebalikannya.
            val shown = if (anim.type == "out") 1f - f else f
            when {
                name.contains("pudar") || name.contains("fade") -> alpha *= shown
                name.contains("getaran") || name.contains("shake") ||
                    name.contains("guncang") -> {
                    val amp = (1f - f) * 0.03f
                    px += sin(local / 1_000_000f * 47f) * amp
                    py += cos(local / 1_000_000f * 39f) * amp
                }
                name.contains("zoom") || name.contains("perbesar") -> {
                    val s = 0.6f + 0.4f * shown
                    sx *= s; sy *= s; alpha *= shown.coerceAtLeast(0.15f)
                }
                name.contains("geser") || name.contains("slide") ||
                    name.contains("masuk") -> {
                    px += (1f - shown) * 0.8f
                    alpha *= shown.coerceAtLeast(0.1f)
                }
                name.contains("putar") || name.contains("spin") ||
                    name.contains("rotate") -> {
                    rot += (1f - shown) * 30f
                    alpha *= shown.coerceAtLeast(0.1f)
                }
                else -> alpha *= shown.coerceAtLeast(0.1f)
            }
        }

        val trans = transitionIn
        if (trans != null && rel in 0 until trans.durationUs) {
            val f = rel.toFloat() / max(1L, trans.durationUs).toFloat()
            val e = capCutEase("CurveInOut", f)
            when (trans.name.lowercase()) {
                "campur", "mix", "dissolve" -> alpha *= e
                "pull out", "tarik keluar" -> {
                    val s = 1.18f - 0.18f * e
                    sx *= s; sy *= s; alpha *= (0.35f + 0.65f * e)
                }
                "blur traverse", "kabur melintas" -> {
                    alpha *= e
                    blur = 1f - e
                    px += (1f - e) * 0.25f
                }
                else -> alpha *= e
            }
        }
        return CcTransform(alpha, px, py, sx, sy, rot, blur)
    }
}

data class CcTransform(
    val alpha: Float,
    val posX: Float,
    val posY: Float,
    val scaleX: Float,
    val scaleY: Float,
    val rotationDeg: Float,
    val blur: Float
)

/**
 * Sudut quad segmen dalam NDC GL (x kanan, y atas) untuk urutan
 * kiri-atas, kanan-atas, kiri-bawah, kanan-bawah (triangle strip),
 * plus rect UV cover-fit media ke canvas.
 *
 * Pusat segmen: (0,5 + posX/2, 0,5 + posY/2) fraksi canvas dari
 * kiri-atas; ukuran: (scaleX, scaleY) fraksi canvas. Rotasi searah
 * jarum jam di layar.
 */
fun capCutQuad(
    t: CcTransform,
    canvasAspect: Float,
    mediaAspect: Float,
    crop: FloatArray,
    flipH: Boolean,
    flipV: Boolean
): Pair<FloatArray, FloatArray> {
    val cx = 0.5f + t.posX / 2f
    val cy = 0.5f + t.posY / 2f
    val hw = t.scaleX / 2f
    val hh = t.scaleY / 2f
    val rad = Math.toRadians(t.rotationDeg.toDouble())
    val cosR = cos(rad).toFloat()
    val sinR = sin(rad).toFloat()
    val corners = arrayOf(
        -hw to -hh, hw to -hh, -hw to hh, hw to hh
    )
    val positions = FloatArray(8)
    for (i in corners.indices) {
        val (dx, dy) = corners[i]
        // Rotasi di ruang piksel supaya tidak gepeng di canvas non-persegi:
        // dx dalam fraksi lebar, dy fraksi tinggi.
        val px = dx * canvasAspect
        val py = dy
        val rx = (px * cosR - py * sinR) / canvasAspect
        val ry = px * sinR + py * cosR
        positions[i * 2] = (cx + rx) * 2f - 1f
        positions[i * 2 + 1] = 1f - (cy + ry) * 2f
    }
    // UV cover: potong sisi media yang berlebih terhadap aspek canvas.
    var u0 = crop.getOrElse(0) { 0f }
    var v0 = crop.getOrElse(1) { 0f }
    var u1 = crop.getOrElse(2) { 1f }
    var v1 = crop.getOrElse(3) { 1f }
    val cropAspect = mediaAspect * (u1 - u0) / max(0.001f, v1 - v0)
    if (cropAspect > canvasAspect) {
        val keep = canvasAspect / cropAspect
        val mid = (u0 + u1) / 2f
        val half = (u1 - u0) * keep / 2f
        u0 = mid - half; u1 = mid + half
    } else if (cropAspect < canvasAspect) {
        val keep = cropAspect / canvasAspect
        val mid = (v0 + v1) / 2f
        val half = (v1 - v0) * keep / 2f
        v0 = mid - half; v1 = mid + half
    }
    if (flipH) { val tmp = u0; u0 = u1; u1 = tmp }
    if (flipV) { val tmp = v0; v0 = v1; v1 = tmp }
    // UV tekstur bottom-origin: baris atas gambar di v=1.
    val uvs = floatArrayOf(
        u0, 1f - v0,
        u1, 1f - v0,
        u0, 1f - v1,
        u1, 1f - v1
    )
    return positions to uvs
}

/**
 * Gabung segmen audio: buang yang mute (volume 0, duplikat beat di
 * banyak template), lalu gabung yang berurutan di timeline dan sumber
 * dengan url/volume/speed sama. 117 segmen per-beat yang berurutan
 * menjadi sedikit spec untuk mixer AAC yang ada.
 */
fun mergeCapCutAudio(specs: List<AudioTrackSpec>): List<AudioTrackSpec> {
    val audible = specs.filter { it.volume > 0.001f && it.durS > 0.001 }
        .sortedBy { it.startS }
    val out = mutableListOf<AudioTrackSpec>()
    for (spec in audible) {
        val last = out.lastOrNull()
        val contiguous = last != null &&
            last.url == spec.url &&
            abs(last.volume - spec.volume) < 0.001f &&
            abs(last.speed - spec.speed) < 0.001 &&
            last.volumeKeyframes.isEmpty() && spec.volumeKeyframes.isEmpty() &&
            abs(last.startS + last.durS - spec.startS) < 0.02 &&
            abs(last.srcS + last.durS * last.speed - spec.srcS) < 0.02
        if (contiguous && last != null) {
            out[out.lastIndex] = AudioTrackSpec(
                url = last.url, startS = last.startS,
                durS = last.durS + spec.durS, srcS = last.srcS,
                volume = last.volume, speed = last.speed
            )
        } else {
            out += spec
        }
    }
    return out
}

class CapCutPlan(
    override val durationS: Double,
    override val width: Int,
    override val height: Int,
    override val slotCount: Int,
    override val audioUrl: String?,
    override val audioStartS: Double,
    override val audioTimelineStartS: Double = 0.0,
    override val unsupported: List<String>,
    override val supportedEffects: List<String>,
    val segments: List<CcSegment>,
    val globalEffects: List<CcEffect>,
    val filterAdjust: CcAdjust,
    val filterStartUs: Long,
    val filterDurationUs: Long,
    /** materialId -> URL media bawaan (foto/video overlay). */
    val assetUrls: Map<String, String>,
    val videoAssetIds: Set<String>,
    override val audioTracks: List<AudioTrackSpec> = emptyList(),
    override val defaultSlotPhotoUrls: List<String?> = emptyList(),
    override val assetSig: String = ""
) : RenderPlan {
    override val modeLabel: String = "Mode CapCut pendekatan"
    override val modeDescription: String =
        "Foto kamu mengikuti gerakan, susunan layer, overlay, dan musik " +
            "template CapCut-nya dengan renderer pendekatan Meowkit " +
            "(bukan mesin CapCut). Efek dominan ditiru mendekati aslinya; " +
            "yang belum bisa ditiru dilabeli di bawah. Preview dan export " +
            "memakai jalur render yang sama."
}

/** Parser draft CapCut dari job. Null bila tidak ada segmen visual. */
object CapCutParser {

    fun mediaUrl(templateId: String, materialId: String, assetSig: String = ""): String =
        "${TemplateItem.BASE}/api/t/$templateId/media/$materialId" +
            if (assetSig.isNotBlank()) "?s=$assetSig" else ""

    fun parse(
        item: TemplateItem,
        root: JSONObject,
        slotCount: Int,
        defaultSlotPhotoUrls: List<String?>,
        assetSig: String = ""
    ): CapCutPlan? {
        val draft = root.optJSONObject("draft") ?: return null
        val materials = draft.optJSONObject("materials") ?: return null
        val tracks = draft.optJSONArray("tracks") ?: return null

        val byId = mutableMapOf<String, Pair<String, JSONObject>>()
        val matKeys = materials.keys()
        while (matKeys.hasNext()) {
            val key = matKeys.next()
            val arr = materials.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id", "")
                if (id.isNotBlank()) byId[id] = key to m
            }
        }

        val slotByMaterial = mutableMapOf<String, Int>()
        val slots = root.optJSONArray("slots")
        if (slots != null) {
            for (i in 0 until slots.length()) {
                val s = slots.optJSONObject(i) ?: continue
                val mats = s.optJSONArray("materials") ?: continue
                for (j in 0 until mats.length()) {
                    slotByMaterial[mats.optString(j, "")] = i
                }
            }
        }

        val unsupported = linkedSetOf<String>()
        val supported = linkedSetOf<String>()

        // Segmen efek dulu: yang terikat klip dirujuk extra_material_refs,
        // apply_target_type=2 global di atas komposit.
        val effectSegByMaterial = mutableMapOf<String, CcEffect>()
        val globalEffects = mutableListOf<CcEffect>()
        for (ti in 0 until tracks.length()) {
            val track = tracks.optJSONObject(ti) ?: continue
            if (track.optString("type") != "effect") continue
            val segs = track.optJSONArray("segments") ?: continue
            for (si in 0 until segs.length()) {
                val seg = segs.optJSONObject(si) ?: continue
                val matId = seg.optString("material_id", "")
                val mat = byId[matId]?.second ?: continue
                val name = mat.optString("name", "efek")
                val kind = capCutEffectKind(name)
                if (kind != null) {
                    supported += "$name (pendekatan)"
                } else {
                    unsupported += "efek $name"
                }
                val tt = seg.optJSONObject("target_timerange")
                val effect = CcEffect(
                    name = name,
                    kind = kind,
                    startUs = tt?.optLong("start", 0L) ?: 0L,
                    durationUs = tt?.optLong("duration", 0L) ?: 0L,
                    renderIndex = seg.optInt("render_index", 0),
                    params = parseAdjustParams(mat),
                    paramTracks = parseKeyframes(seg)
                )
                effectSegByMaterial[matId] = effect
                if (mat.optInt("apply_target_type", 0) == 2) {
                    globalEffects += effect
                }
            }
        }
        globalEffects.sortBy { it.renderIndex }

        var filterAdjust = CcAdjust()
        var filterStartUs = 0L
        var filterDurationUs = Long.MAX_VALUE
        val segments = mutableListOf<CcSegment>()
        val assetUrls = linkedMapOf<String, String>()
        val videoAssetIds = linkedSetOf<String>()
        val audioSpecs = mutableListOf<AudioTrackSpec>()

        for (ti in 0 until tracks.length()) {
            val track = tracks.optJSONObject(ti) ?: continue
            val type = track.optString("type")
            val segs = track.optJSONArray("segments") ?: continue
            var prevTransition: CcTransition? = null
            var prevEndUs = -1L
            for (si in 0 until segs.length()) {
                val seg = segs.optJSONObject(si) ?: continue
                if (seg.has("visible") && !seg.optBoolean("visible", true)) continue
                val matId = seg.optString("material_id", "")
                val (matKind, mat) = byId[matId] ?: ("" to JSONObject())
                val tt = seg.optJSONObject("target_timerange")
                val startUs = tt?.optLong("start", 0L) ?: 0L
                val durationUs = tt?.optLong("duration", 0L) ?: 0L
                val extras = seg.optJSONArray("extra_material_refs")

                when (type) {
                    "audio" -> {
                        parseAudioSegment(
                            item, seg, mat, startUs, durationUs, extras, byId, assetSig
                        )?.let { audioSpecs += it }
                    }
                    "filter" -> {
                        val adj = parseAdjustExtras(extras, byId, unsupported)
                        if (!adj.isIdentity) {
                            filterAdjust = filterAdjust.merged(adj)
                            filterStartUs = startUs
                            filterDurationUs = durationUs
                        }
                        parseUnsupportedExtras(extras, byId, unsupported)
                    }
                    "video", "text", "sticker" -> {
                        if (durationUs <= 0) continue
                        if (matKind == "drafts") {
                            unsupported += "overlay compound bersarang"
                            continue
                        }
                        val slotIndex = slotByMaterial[matId] ?: -1
                        val isText = type == "text" || matKind == "texts"
                        var assetId: String? = null
                        var isVideo = false
                        if (!isText && slotIndex < 0) {
                            if (matKind != "videos" && matKind != "images" &&
                                matKind != "stickers"
                            ) {
                                if (matKind.isNotBlank()) {
                                    unsupported += "layer $matKind"
                                }
                                continue
                            }
                            assetId = matId
                            isVideo = mat.optString("type") == "video"
                            assetUrls[matId] = mediaUrl(item.id, matId, assetSig)
                            if (isVideo) videoAssetIds += matId
                        }
                        val clip = seg.optJSONObject("clip")
                        val transform = clip?.optJSONObject("transform")
                        val scale = clip?.optJSONObject("scale")
                        val flip = clip?.optJSONObject("flip")
                        val cropObj = mat.optJSONObject("crop")
                        val bound = mutableListOf<CcEffect>()
                        var chroma: CcChroma? = null
                        var mask: CcMask? = null
                        var blend = CcBlend.NORMAL
                        var adjust = CcAdjust()
                        val animations = mutableListOf<CcAnimation>()
                        var ownTransition: CcTransition? = null
                        if (extras != null) {
                            for (ei in 0 until extras.length()) {
                                val ref = extras.optString(ei, "")
                                val (ek, em) = byId[ref] ?: continue
                                when (ek) {
                                    "video_effects" ->
                                        effectSegByMaterial[ref]?.let { bound += it }
                                    "chromas" -> chroma = CcChroma(
                                        parseHexColor(em.optString("color", "#000000FF")),
                                        em.optDouble("intensity_value", 0.2).toFloat(),
                                        em.optDouble("shadow_value", 0.0).toFloat()
                                    )
                                    "masks", "common_mask" ->
                                        mask = parseMask(em, unsupported)
                                    "material_animations" -> {
                                        val anims = em.optJSONArray("animations")
                                        if (anims != null) {
                                            for (ai in 0 until anims.length()) {
                                                val a = anims.optJSONObject(ai)
                                                    ?: continue
                                                animations += CcAnimation(
                                                    type = a.optString("type", "in"),
                                                    name = a.optString("name", ""),
                                                    durationUs = a.optLong("duration", 0L),
                                                    startUs = a.optLong("start", 0L)
                                                )
                                            }
                                        }
                                    }
                                    "transitions" -> ownTransition = CcTransition(
                                        em.optString("name", "Campur"),
                                        em.optLong("duration", 500_000L)
                                            .coerceIn(50_000L, 2_000_000L)
                                    )
                                    "effects" -> {
                                        if (em.optString("type") == "mix_mode") {
                                            blend = capCutBlend(em.optString("name", ""))
                                        } else {
                                            adjust = adjust.merged(
                                                adjustFromMaterial(em, unsupported)
                                            )
                                        }
                                    }
                                    // Kelas warna yang tidak ditiru persis
                                    // dilabeli, bukan hilang diam-diam.
                                    "color_curves" ->
                                        unsupported += "kurva warna (color curves)"
                                    "hsl", "hsl_curves" ->
                                        unsupported += "penyesuaian HSL"
                                    "primary_color_wheels", "log_color_wheels" ->
                                        unsupported += "color wheels"
                                }
                            }
                        }
                        val source = seg.optJSONObject("source_timerange")
                        val transitionIn = if (prevEndUs in 1..startUs + 50_000L &&
                            prevTransition != null
                        ) {
                            prevTransition
                        } else {
                            null
                        }
                        segments += CcSegment(
                            trackIndex = ti,
                            renderIndex = seg.optInt("render_index", 0),
                            startUs = startUs,
                            durationUs = durationUs,
                            sourceStartUs = source?.optLong("start", 0L) ?: 0L,
                            speed = seg.optDouble("speed", 1.0).toFloat()
                                .takeIf { it > 0f } ?: 1f,
                            slotIndex = slotIndex,
                            assetId = assetId,
                            isVideoAsset = isVideo,
                            mediaWidth = mat.optInt("width", 0),
                            mediaHeight = mat.optInt("height", 0),
                            crop = floatArrayOf(
                                cropObj?.optDouble("upper_left_x", 0.0)?.toFloat() ?: 0f,
                                cropObj?.optDouble("upper_left_y", 0.0)?.toFloat() ?: 0f,
                                cropObj?.optDouble("lower_right_x", 1.0)?.toFloat() ?: 1f,
                                cropObj?.optDouble("lower_right_y", 1.0)?.toFloat() ?: 1f
                            ),
                            alpha = clip?.optDouble("alpha", 1.0)?.toFloat() ?: 1f,
                            rotationDeg = clip?.optDouble("rotation", 0.0)?.toFloat() ?: 0f,
                            scaleX = scale?.optDouble("x", 1.0)?.toFloat() ?: 1f,
                            scaleY = scale?.optDouble("y", 1.0)?.toFloat() ?: 1f,
                            posX = transform?.optDouble("x", 0.0)?.toFloat() ?: 0f,
                            posY = transform?.optDouble("y", 0.0)?.toFloat() ?: 0f,
                            flipH = flip?.optBoolean("horizontal", false) ?: false,
                            flipV = flip?.optBoolean("vertical", false) ?: false,
                            keyframes = parseKeyframes(seg),
                            boundEffects = bound,
                            animations = animations,
                            transitionIn = transitionIn,
                            chroma = chroma,
                            mask = mask,
                            blend = blend,
                            adjust = adjust,
                            text = if (isText) parseText(mat, unsupported) else null
                        )
                        prevTransition = ownTransition
                        prevEndUs = startUs + durationUs
                    }
                }
            }
        }

        if (segments.isEmpty()) return null
        segments.sortWith(
            compareBy<CcSegment> { it.renderIndex }
                .thenBy { it.trackIndex }
                .thenBy { it.startUs }
        )

        val meta = root.optJSONObject("meta")
        val canvas = draft.optJSONObject("canvas_config")
        var durationS = meta?.optDouble("duration_s", 0.0) ?: 0.0
        if (durationS <= 0) durationS = draft.optLong("duration", 0L) / 1_000_000.0
        if (durationS <= 0) durationS = if (item.durationS > 0) item.durationS else 10.0
        val width = meta?.optInt("width", 0)?.takeIf { it > 0 }
            ?: canvas?.optInt("width", 0)?.takeIf { it > 0 }
            ?: item.width.takeIf { it > 0 } ?: 720
        val height = meta?.optInt("height", 0)?.takeIf { it > 0 }
            ?: canvas?.optInt("height", 0)?.takeIf { it > 0 }
            ?: item.height.takeIf { it > 0 } ?: 1280

        val mergedAudio = mergeCapCutAudio(audioSpecs)
        if (mergedAudio.isEmpty()) unsupported += "musik template (tidak ditemukan)"
        val firstAudio = mergedAudio.firstOrNull()

        return CapCutPlan(
            durationS = durationS,
            width = width,
            height = height,
            slotCount = slotCount,
            audioUrl = firstAudio?.url,
            audioStartS = firstAudio?.srcS ?: 0.0,
            audioTimelineStartS = firstAudio?.startS ?: 0.0,
            unsupported = unsupported.toList(),
            supportedEffects = supported.toList(),
            segments = segments,
            globalEffects = globalEffects,
            filterAdjust = filterAdjust,
            filterStartUs = filterStartUs,
            filterDurationUs = filterDurationUs,
            assetUrls = assetUrls,
            videoAssetIds = videoAssetIds,
            audioTracks = mergedAudio,
            defaultSlotPhotoUrls = defaultSlotPhotoUrls,
            assetSig = assetSig
        )
    }

    private fun parseKeyframes(seg: JSONObject): Map<String, CcTrack> {
        val out = mutableMapOf<String, CcTrack>()
        val arr = seg.optJSONArray("common_keyframes") ?: return out
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val property = entry.optString("property_type", "")
            if (property.isBlank()) continue
            val list = entry.optJSONArray("keyframe_list") ?: continue
            val points = mutableListOf<CcKeyframe>()
            for (j in 0 until list.length()) {
                val kf = list.optJSONObject(j) ?: continue
                val values = kf.optJSONArray("values") ?: continue
                if (values.length() == 0) continue
                points += CcKeyframe(
                    timeUs = kf.optLong("time_offset", 0L),
                    value = values.optDouble(0, 0.0).toFloat(),
                    curve = kf.optString("curveType", "Line")
                )
            }
            if (points.isNotEmpty()) {
                out[property] = CcTrack(points.sortedBy { it.timeUs })
            }
        }
        return out
    }

    private fun parseAdjustParams(mat: JSONObject): Map<String, Float> {
        val out = mutableMapOf<String, Float>()
        val arr = mat.optJSONArray("adjust_params") ?: return out
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val name = p.optString("name", "")
            if (name.isNotBlank()) out[name] = p.optDouble("value", 0.0).toFloat()
        }
        return out
    }

    private fun parseAudioSegment(
        item: TemplateItem,
        seg: JSONObject,
        mat: JSONObject,
        startUs: Long,
        durationUs: Long,
        extras: JSONArray?,
        byId: Map<String, Pair<String, JSONObject>>,
        assetSig: String = ""
    ): AudioTrackSpec? {
        val matId = seg.optString("material_id", "")
        if (matId.isBlank() || durationUs <= 0) return null
        val volume = seg.optDouble("volume", 1.0).toFloat()
        val source = seg.optJSONObject("source_timerange")
        val speed = seg.optDouble("speed", 1.0).takeIf { it > 0 } ?: 1.0
        val startS = startUs / 1_000_000.0
        val durS = durationUs / 1_000_000.0
        val keyframes = mutableListOf<FloatArray>()
        val volumeTrack = parseKeyframes(seg)["KFTypeVolume"]
        if (volumeTrack != null && volumeTrack.varies) {
            for (p in volumeTrack.points) {
                keyframes += floatArrayOf(
                    (startS + p.timeUs / 1_000_000.0).toFloat(),
                    p.value.coerceIn(0f, 2f)
                )
            }
        }
        if (extras != null) {
            for (i in 0 until extras.length()) {
                val (kind, em) = byId[extras.optString(i, "")] ?: continue
                if (kind != "audio_fades") continue
                val fadeIn = em.optLong("fade_in_duration", 0L) / 1_000_000.0
                val fadeOut = em.optLong("fade_out_duration", 0L) / 1_000_000.0
                if (fadeIn > 0.01) {
                    keyframes += floatArrayOf(startS.toFloat(), 0f)
                    keyframes += floatArrayOf((startS + fadeIn).toFloat(), volume)
                }
                if (fadeOut > 0.01 && durS > fadeOut) {
                    keyframes += floatArrayOf((startS + durS - fadeOut).toFloat(), volume)
                    keyframes += floatArrayOf((startS + durS).toFloat(), 0f)
                }
            }
        }
        keyframes.sortBy { it[0] }
        return AudioTrackSpec(
            url = mediaUrl(item.id, matId, assetSig),
            startS = startS,
            durS = durS,
            srcS = (source?.optLong("start", 0L) ?: 0L) / 1_000_000.0,
            volume = volume,
            volumeKeyframes = keyframes,
            speed = speed
        )
    }

    private fun adjustFromMaterial(
        em: JSONObject,
        unsupported: MutableSet<String>
    ): CcAdjust {
        val value = em.optDouble("value", 0.0).toFloat()
        return when (em.optString("type")) {
            "brightness" -> CcAdjust(brightness = value)
            "contrast" -> CcAdjust(contrast = value)
            "saturation" -> CcAdjust(saturation = value)
            "temperature", "tone" -> CcAdjust(temperature = value)
            "fade" -> CcAdjust(fade = value)
            "vignetting" -> CcAdjust(vignette = value)
            "sharpen" -> CcAdjust(sharpen = value)
            "highlight" -> CcAdjust(highlight = value)
            "shadow" -> CcAdjust(shadow = value)
            "filter" -> {
                val name = em.optString("name", "filter")
                if (name.isNotBlank() && name != "Filter") {
                    unsupported += "filter LUT $name (didekati saturasi/kontras)"
                }
                CcAdjust(saturation = value * 0.25f, contrast = value * 0.15f)
            }
            "mix_mode" -> CcAdjust()
            "lut" -> {
                unsupported += "filter LUT (didekati saturasi/kontras)"
                CcAdjust(saturation = value * 0.25f, contrast = value * 0.15f)
            }
            // Jenis adjust lain (light_sensation, white/black, clear,
            // particle, bloom, smart_color_adjust, ...) tidak ditiru
            // persis: labeli supaya tidak hilang diam-diam.
            else -> {
                val type = em.optString("type")
                if (type.isNotBlank()) {
                    unsupported += "penyesuaian warna $type"
                }
                CcAdjust()
            }
        }
    }

    private fun parseAdjustExtras(
        extras: JSONArray?,
        byId: Map<String, Pair<String, JSONObject>>,
        unsupported: MutableSet<String>
    ): CcAdjust {
        var out = CcAdjust()
        if (extras == null) return out
        for (i in 0 until extras.length()) {
            val (kind, em) = byId[extras.optString(i, "")] ?: continue
            if (kind == "effects") out = out.merged(adjustFromMaterial(em, unsupported))
        }
        return out
    }

    private fun parseUnsupportedExtras(
        extras: JSONArray?,
        byId: Map<String, Pair<String, JSONObject>>,
        unsupported: MutableSet<String>
    ) {
        if (extras == null) return
        for (i in 0 until extras.length()) {
            when (byId[extras.optString(i, "")]?.first) {
                "color_curves" -> unsupported += "kurva warna (color curves)"
                "hsl", "hsl_curves" -> unsupported += "penyesuaian HSL"
                "primary_color_wheels", "log_color_wheels" ->
                    unsupported += "color wheels"
            }
        }
    }

    private fun parseMask(
        em: JSONObject,
        unsupported: MutableSet<String>
    ): CcMask? {
        val cfg = em.optJSONObject("config") ?: return null
        val shape = when (em.optString("resource_type", "").lowercase()) {
            "line", "horizontal", "vertical" -> "line"
            "circle", "ellipse" -> "circle"
            "rectangle", "rect", "square" -> "rect"
            else -> em.optString("name", "").lowercase().let {
                when {
                    it.contains("horizontal") || it.contains("garis") -> "line"
                    it.contains("lingkaran") || it.contains("circle") -> "circle"
                    it.contains("kotak") || it.contains("rect") -> "rect"
                    else -> "line"
                }
            }
        }
        if (shape == "line" && em.optString("resource_type").isNotBlank() &&
            em.optString("resource_type").lowercase() !in
            setOf("line", "horizontal", "vertical")
        ) {
            unsupported += "mask ${em.optString("name", "khusus")} (didekati garis)"
        }
        return CcMask(
            shape = shape,
            centerX = cfg.optDouble("centerX", 0.0).toFloat(),
            centerY = cfg.optDouble("centerY", 0.0).toFloat(),
            width = cfg.optDouble("width", 0.5).toFloat(),
            height = cfg.optDouble("height", 0.5).toFloat(),
            rotationDeg = cfg.optDouble("rotation", 0.0).toFloat(),
            feather = cfg.optDouble("feather", 0.0).toFloat(),
            invert = cfg.optBoolean("invert", false),
            roundCorner = cfg.optDouble("roundCorner", 0.0).toFloat()
        )
    }

    private fun parseText(
        mat: JSONObject,
        unsupported: MutableSet<String>
    ): CcText? {
        // Nama font dari fonts[0].title bila ada (font_name sering
        // kosong, font_path lokal CapCut tidak bisa diunduh).
        val fontTitle = mat.optJSONArray("fonts")
            ?.optJSONObject(0)?.optString("title", "") ?: ""
        val fontName = mat.optString("font_name", "").ifBlank { fontTitle }
        unsupported += if (fontName.isNotBlank()) {
            "font asli teks $fontName (digambar font bawaan)"
        } else {
            "font asli teks (digambar ulang font bawaan)"
        }
        var text = ""
        var color = 0xFFFFFFFF.toInt()
        var fontSize = 15f
        val content = mat.optString("content", "")
        if (content.isNotBlank()) {
            try {
                val obj = JSONObject(content)
                text = obj.optString("text", "")
                val styles = obj.optJSONArray("styles")
                val style = styles?.optJSONObject(0)
                val fill = style?.optJSONObject("fill")
                    ?.optJSONObject("content")
                    ?.optJSONObject("solid")
                val colorArr = fill?.optJSONArray("color")
                if (colorArr != null && colorArr.length() >= 3) {
                    fun ch(i: Int): Int =
                        (colorArr.optDouble(i, 1.0) * 255).toInt().coerceIn(0, 255)
                    color = (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
                }
                fontSize = style?.optDouble("size", 15.0)?.toFloat() ?: 15f
            } catch (e: Exception) {
                text = content
            }
        }
        if (text.isBlank()) text = mat.optString("text", "")
        if (text.isBlank()) return null
        val colorStr = mat.optString("text_color", "")
        if (colorStr.startsWith("#")) color = parseHexColor(colorStr)
        return CcText(
            text = text,
            colorArgb = color,
            fontSize = mat.optDouble("font_size", fontSize.toDouble()).toFloat(),
            bold = mat.optBoolean("bold", false),
            fontName = fontName
        )
    }

    /** "#RRGGBB" atau "#RRGGBBAA" -> ARGB. */
    fun parseHexColor(hex: String): Int {
        val s = hex.trim().removePrefix("#")
        return try {
            when (s.length) {
                6 -> (0xFF shl 24) or s.toInt(16)
                8 -> {
                    val rgb = s.substring(0, 6).toInt(16)
                    val a = s.substring(6, 8).toInt(16)
                    (a shl 24) or rgb
                }
                else -> 0xFFFFFFFF.toInt()
            }
        } catch (e: Exception) {
            0xFFFFFFFF.toInt()
        }
    }
}
