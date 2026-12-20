package id.meowku.meowkit.render

import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Data glyph teks asli template (scene.liveText, mis. assets/text-data.bin).
 *
 * Format terverifikasi dari unduhan nyata (template 355/59, 19 Des 2026):
 * 4 byte panjang header uint32 LE, JSON {programs, glyphs, outlines},
 * lalu piksel glyph mentah. programs dikunci content.files[0] layer teks
 * (mis. "assets/text-mask-0.amtext"): {size, origin, layoutSize,
 * draws:[[glyphIdx,x,y,mode]], painted, trim, crop}. glyphs:
 * [[offset,w,h,channels]], channels 1 = mask alpha, 3 = RGB painted.
 * Render program 355 text-mask-0 terbukti menghasilkan teks "deixa"
 * terbaca, dan rasio size program sama dengan rasio box layer-nya,
 * jadi bitmap program digambar pas ke box layer.
 */
class LiveTextData private constructor(
    private val programs: Map<String, Program>,
    private val glyphs: List<Glyph>,
    private val pixels: ByteArray
) {
    private class Glyph(val offset: Int, val w: Int, val h: Int, val channels: Int)
    private class Program(
        val width: Int,
        val height: Int,
        val painted: Boolean,
        val draws: List<IntArray> // glyphIdx, x, y, mode
    )

    private val bitmapCache = mutableMapOf<String, Bitmap?>()

    fun hasProgram(key: String?): Boolean = key != null && programs.containsKey(key)

    /**
     * Bitmap teks program [key] ditint [fillColor] untuk glyph mask;
     * glyph painted (RGB) dipakai apa adanya. Null bila tidak ada.
     */
    fun programBitmap(key: String?, fillColor: Int): Bitmap? {
        if (key == null) return null
        val cacheKey = "$key:${fillColor}"
        if (bitmapCache.containsKey(cacheKey)) return bitmapCache[cacheKey]
        val program = programs[key]
        val bitmap = if (program == null) null else renderProgram(program, fillColor)
        bitmapCache[cacheKey] = bitmap
        return bitmap
    }

    /**
     * Bitmap program dengan isi gradient linear (kelas 1 layer
     * katalog, template 306): warna per piksel diinterpolasi
     * sepanjang sumbu start->end dalam fraksi ukuran program.
     */
    fun programBitmapGradient(
        key: String?,
        startColor: Int,
        endColor: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Bitmap? {
        if (key == null) return null
        val cacheKey = "$key:grad:$startColor:$endColor:$startX:$startY:$endX:$endY"
        if (bitmapCache.containsKey(cacheKey)) return bitmapCache[cacheKey]
        val program = programs[key]
        val bitmap = if (program == null) {
            null
        } else {
            val mask = renderProgram(program, Color.WHITE)
            if (mask == null) {
                null
            } else {
                val w = mask.width
                val h = mask.height
                val out = IntArray(w * h)
                val dx = endX - startX
                val dy = endY - startY
                val denom = (dx * dx + dy * dy).takeIf { it > 0f } ?: 1f
                fun lerp(a: Int, b: Int, t: Float): Int =
                    (a + (b - a) * t).toInt().coerceIn(0, 255)
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val src = mask.getPixel(x, y)
                        val a = Color.alpha(src)
                        if (a == 0) continue
                        val fx = if (w > 1) x.toFloat() / (w - 1) else 0f
                        val fy = if (h > 1) y.toFloat() / (h - 1) else 0f
                        val t = (((fx - startX) * dx + (fy - startY) * dy) /
                            denom).coerceIn(0f, 1f)
                        out[y * w + x] = Color.argb(
                            a,
                            lerp(Color.red(startColor), Color.red(endColor), t),
                            lerp(Color.green(startColor), Color.green(endColor), t),
                            lerp(Color.blue(startColor), Color.blue(endColor), t)
                        )
                    }
                }
                Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
            }
        }
        bitmapCache[cacheKey] = bitmap
        return bitmap
    }

    private fun renderProgram(program: Program, fillColor: Int): Bitmap? {
        val w = program.width.coerceIn(1, 4096)
        val h = program.height.coerceIn(1, 4096)
        val out = IntArray(w * h)
        val fillA = Color.alpha(fillColor)
        val fillR = Color.red(fillColor)
        val fillG = Color.green(fillColor)
        val fillB = Color.blue(fillColor)
        for (draw in program.draws) {
            val glyph = glyphs.getOrNull(draw[0]) ?: continue
            val baseX = draw[1]
            val baseY = draw[2]
            for (row in 0 until glyph.h) {
                val y = baseY + row
                if (y < 0 || y >= h) continue
                for (col in 0 until glyph.w) {
                    val x = baseX + col
                    if (x < 0 || x >= w) continue
                    val idx = glyph.offset + (row * glyph.w + col) * glyph.channels
                    if (idx < 0 || idx + glyph.channels > pixels.size) continue
                    // painted=false: glyph adalah MASK, alpha ada di
                    // channel pertama (1 channel = nilai alpha; 3 channel
                    // = merah alpha, hijau/biru nol, terbukti template
                    // 295/357). Membacanya sebagai RGB opak menghasilkan
                    // blok merah/hitam, bukan teks. painted=true baru
                    // RGB asli dipakai apa adanya.
                    val pixel = if (program.painted && glyph.channels >= 3) {
                        Color.argb(
                            255,
                            pixels[idx].toInt() and 0xFF,
                            pixels[idx + 1].toInt() and 0xFF,
                            pixels[idx + 2].toInt() and 0xFF
                        )
                    } else {
                        val a = (pixels[idx].toInt() and 0xFF) * fillA / 255
                        if (a == 0) continue
                        Color.argb(a, fillR, fillG, fillB)
                    }
                    // Alpha-over sederhana di atas piksel sebelumnya.
                    val dst = out[y * w + x]
                    out[y * w + x] = if (Color.alpha(dst) == 0) pixel else blendOver(pixel, dst)
                }
            }
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun blendOver(src: Int, dst: Int): Int {
        val sa = Color.alpha(src) / 255f
        val da = Color.alpha(dst) / 255f
        val oa = sa + da * (1f - sa)
        if (oa <= 0f) return Color.TRANSPARENT
        fun ch(s: Int, d: Int): Int =
            ((s * sa + d * da * (1f - sa)) / oa).toInt().coerceIn(0, 255)
        return Color.argb(
            (oa * 255).toInt().coerceIn(0, 255),
            ch(Color.red(src), Color.red(dst)),
            ch(Color.green(src), Color.green(dst)),
            ch(Color.blue(src), Color.blue(dst))
        )
    }

    companion object {
        fun parse(bytes: ByteArray): LiveTextData? {
            return try {
                if (bytes.size < 8) return null
                val headerLen = ByteBuffer.wrap(bytes, 0, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int
                if (headerLen <= 0 || 4 + headerLen > bytes.size) return null
                val header = JSONObject(String(bytes, 4, headerLen, Charsets.UTF_8))
                val glyphArr = header.optJSONArray("glyphs") ?: return null
                val glyphs = mutableListOf<Glyph>()
                for (i in 0 until glyphArr.length()) {
                    val g = glyphArr.optJSONArray(i) ?: continue
                    glyphs += Glyph(
                        offset = g.optInt(0, 0),
                        w = g.optInt(1, 0),
                        h = g.optInt(2, 0),
                        channels = g.optInt(3, 1).coerceIn(1, 4)
                    )
                }
                val programs = mutableMapOf<String, Program>()
                val progObj = header.optJSONObject("programs") ?: return null
                val keys = progObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val p = progObj.optJSONObject(key) ?: continue
                    val size = p.optJSONArray("size")
                    val draws = mutableListOf<IntArray>()
                    val drawArr = p.optJSONArray("draws")
                    if (drawArr != null) {
                        for (i in 0 until drawArr.length()) {
                            val d = drawArr.optJSONArray(i) ?: continue
                            draws += intArrayOf(
                                d.optInt(0, -1), d.optInt(1, 0),
                                d.optInt(2, 0), d.optInt(3, 0)
                            )
                        }
                    }
                    programs[key] = Program(
                        width = size?.optInt(0, 0) ?: 0,
                        height = size?.optInt(1, 0) ?: 0,
                        painted = p.optBoolean("painted", false),
                        draws = draws
                    )
                }
                if (programs.isEmpty()) return null
                LiveTextData(
                    programs, glyphs,
                    bytes.copyOfRange(4 + headerLen, bytes.size)
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
