package id.meowku.meowkit.render

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Logika murni hemat preview v0.6.6 (tanpa Android, bisa unit test):
 * deteksi efek identitas yang aman dilewati dan rect kebutuhan
 * (demand-rect) layer untuk scissor/upload sebagian.
 *
 * Prinsipnya exact, bukan aproksimasi: efek hanya dilewati bila
 * parameter frame ini terbukti menghasilkan copy persis; rect hanya
 * dipakai untuk membatasi raster/upload isi layer dan pass yang
 * hasilnya tidak bisa keluar rect itu. Tile TIDAK pernah identitas
 * di sini: scale=1 pun mengulang isi layer memenuhi layar.
 */

/** Nama efek pendek dari id, mis. com.alightcreative.effects.exposure -> exposure. */
fun effectShortName(effectId: String): String =
    effectId.substringAfterLast('.').lowercase()

/**
 * True bila efek dengan parameter [params] pada frame ini adalah
 * copy persis. [velocityX]/[velocityY] dalam piksel scene per frame
 * (prelude acVelocity), [scaleVelocity] acScaleVelocity.
 * Parameter yang tidak dikenal = tidak identitas (aman).
 */
fun isIdentityEffect(
    effectId: String,
    params: Map<String, Float>,
    velocityX: Float = 0f,
    velocityY: Float = 0f,
    scaleVelocity: Float = 0f
): Boolean {
    val name = effectShortName(effectId)
    fun p(key: String): Float? = params[key]
    fun nearZero(v: Float?, eps: Float = 0.0001f): Boolean =
        v != null && abs(v) <= eps
    fun nearOne(v: Float?, eps: Float = 0.0001f): Boolean =
        v != null && abs(v - 1f) <= eps
    return when {
        name == "exposure" ->
            nearZero(p("exposure")) && nearOne(p("gamma")) && nearZero(p("offset"))
        name.startsWith("motionblur") -> {
            // Kecepatan hampir nol: blur arah tidak menggeser apa pun.
            // tune menggandakan panjang blur; perhitungkan juga.
            val tune = p("tune") ?: 1f
            val speed = max(abs(velocityX), abs(velocityY)) * abs(tune)
            speed <= 0.25f && abs(scaleVelocity) <= 0.0005f
        }
        name in setOf(
            "gaussianblur", "boxblur3", "dblur", "innerblur", "lensblur2",
            "glow", "sharpen", "vignette", "shadow"
        ) -> nearZero(p("strength")) || nearZero(p("amount")) ||
            nearZero(p("radius"), eps = 0.01f) && name != "sharpen"
        name == "wavewarp2" || name == "circularripple2" ->
            nearZero(p("amplitude")) || nearZero(p("strength")) ||
                nearZero(p("amount"))
        name == "hueshift" ->
            nearZero(p("hue")) || nearZero(p("angle")) || nearZero(p("shift"))
        name == "chromaticaberration" || name == "rgbsep" ->
            nearZero(p("strength")) || nearZero(p("amount")) ||
                nearZero(p("offset"))
        else -> false
    }
}

/** Rect piksel [x, y, w, h] dalam backing, y dari atas (top-origin). */
data class PixelRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    val isEmpty: Boolean get() = w <= 0 || h <= 0
    val area: Int get() = max(0, w) * max(0, h)
}

/**
 * Rect kebutuhan isi layer: bounding box empat sudut layer (ruang
 * normal layar 0..1, y ke bawah, boleh keluar 0..1 karena overdraw)
 * dipetakan ke piksel backing, diperluas [marginPx] untuk stroke/AA,
 * lalu di-clamp ke backing. Layer yang memenuhi layar menghasilkan
 * rect penuh (tidak ada penghematan, tidak ada risiko).
 */
fun layerDemandRect(
    cornersNorm: List<Pair<Float, Float>>,
    overdraw: Float,
    backingW: Int,
    backingH: Int,
    marginPx: Int = 4
): PixelRect {
    if (cornersNorm.isEmpty() || backingW <= 0 || backingH <= 0) {
        return PixelRect(0, 0, max(0, backingW), max(0, backingH))
    }
    val span = 1f + 2f * overdraw
    var minX = Float.MAX_VALUE
    var minY = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    for ((nx, ny) in cornersNorm) {
        val px = (nx + overdraw) / span * backingW
        val py = (ny + overdraw) / span * backingH
        if (px < minX) minX = px
        if (py < minY) minY = py
        if (px > maxX) maxX = px
        if (py > maxY) maxY = py
    }
    val x0 = (minX.toInt() - marginPx).coerceIn(0, backingW)
    val y0 = (minY.toInt() - marginPx).coerceIn(0, backingH)
    val x1 = (maxX.toInt() + 1 + marginPx).coerceIn(0, backingW)
    val y1 = (maxY.toInt() + 1 + marginPx).coerceIn(0, backingH)
    return PixelRect(x0, y0, max(0, x1 - x0), max(0, y1 - y0))
}

/** True bila rect cukup kecil dibanding backing sehingga scissor untung. */
fun demandRectWorthwhile(rect: PixelRect, backingW: Int, backingH: Int): Boolean {
    if (rect.isEmpty) return false
    val full = backingW.toLong() * backingH.toLong()
    return rect.area.toLong() * 100L <= full * 85L
}

/** Gabungan dua rect (untuk demand sesudah efek menyebar). */
fun unionRect(a: PixelRect, b: PixelRect): PixelRect {
    if (a.isEmpty) return b
    if (b.isEmpty) return a
    val x0 = min(a.x, b.x)
    val y0 = min(a.y, b.y)
    val x1 = max(a.x + a.w, b.x + b.w)
    val y1 = max(a.y + a.h, b.y + b.h)
    return PixelRect(x0, y0, x1 - x0, y1 - y0)
}

/**
 * Demand-rect hanya aman untuk layer shape (v0.6.7). Layer teks
 * dan embed (yang bisa berisi teks) selalu diraster/dikomposit
 * penuh: isi teks bisa menjalar keluar kotak unit layer (parts
 * offset/rotasi, stroke, glow), dan memotongnya dengan rect
 * perkiraan menghilangkan huruf (keluhan user template 59).
 */
fun demandRectAllowedForKind(kind: LayerKind): Boolean =
    kind == LayerKind.SHAPE
