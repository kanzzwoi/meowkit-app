package id.meowku.meowkit.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Mesin render OpenGL ES 2 untuk scene Alight Motion.
 *
 * Cara kerja (sama untuk preview editor dan export):
 * 1. Isi tiap layer (foto user / warna / gradien / teks / grup embed)
 *    digambar ke tekstur seukuran layar + overdraw, dalam ruang
 *    koordinat normal layar template (0..1, y ke bawah).
 * 2. Efek layer dijalankan memakai file .frag asli template yang
 *    diunduh runtime dari server: grup -> pass -> buffer ping-pong,
 *    uniform dari parameter efek + prelude layer (termasuk track
 *    animasi per frame), tekstur content/comp/buffer sesuai data job.
 * 3. Hasil layer dikomposit ke comp dengan blending-nya (shader blend
 *    asli bila ada, mode mask/exclude/screen/dll bila tidak).
 * Semua warna premultiplied alpha, sesuai asumsi shader efeknya.
 * Shader yang gagal compile di HP dilewati aman (layer tetap tampil
 * tanpa efek itu) dan dicatat di [failedShaders], bukan crash/hitam.
 *
 * Konvensi tekstur internal: BOTTOM-origin seperti shader efeknya
 * (acScreenNorm y=0 di bawah, matriks acLayerToScreen/acScreenToLayer
 * mentah dari job). Baris atas gambar ada di v=1. Isi layer digambar
 * Canvas top-origin lalu dibalik vertikal saat masuk tekstur; hasil
 * akhir dibalik lagi saat readback/blit ke encoder. Konvensi lama
 * (top-origin + matriks mentah) membuat efek berbasis acLayerNorm
 * (tile/wipe/wavewarp/flip/gradient) salah lipat pada layer miring:
 * diagonal 28dtk template 295 bertepi keras dan split foto-3 lemah.
 * Terbukti harness tools/fidelity: MAE 295 17,0 -> 6,6.
 */
class GlEngine(
    private val shaderSources: Map<String, String>,
    private val liveText: LiveTextData? = null,
    // Frame video bawaan template: (file, waktuMs) -> bitmap.
    private val videoFrameProvider: ((String, Int) -> Bitmap?)? = null
) {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private val programs = mutableMapOf<String, Int>()
    val failedShaders = linkedSetOf<String>()
    private var blitProgram = 0
    private var quadProgram = 0
    private var screenProgram = 0

    private val pool = mutableMapOf<Long, MutableList<RenderTarget>>()
    private val contentBitmaps = mutableMapOf<Long, Bitmap>()
    private val croppedCache = mutableMapOf<String, Bitmap>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val canvasMatrix = Matrix()
    private val path = Path()

    class RenderTarget(val tex: Int, val fbo: Int, val width: Int, val height: Int)

    fun init() {
        if (context !== EGL14.EGL_NO_CONTEXT) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display !== EGL14.EGL_NO_DISPLAY) { "EGL display tidak tersedia" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize gagal" }
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID (untuk surface encoder)
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0
        ) { "EGL config tidak ditemukan" }
        config = configs[0]
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        check(context !== EGL14.EGL_NO_CONTEXT) { "eglCreateContext gagal" }
        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE
        )
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
        check(pbuffer !== EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface gagal" }
        makeCurrentPbuffer()
        blitProgram = buildProgram(VS_FULL, FS_BLIT)
        quadProgram = buildProgram(VS_QUAD, FS_BLIT)
        screenProgram = buildProgram(VS_SCREEN, FS_BLIT)
    }

    fun makeCurrentPbuffer() {
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            "eglMakeCurrent (pbuffer) gagal"
        }
    }

    /** Gambar tekstur [target] (crop overdraw) ke surface encoder. */
    fun blitToSurface(
        target: RenderTarget,
        surface: Surface,
        width: Int,
        height: Int,
        overdraw: Float,
        presentationTimeNs: Long
    ) {
        if (windowSurface === EGL14.EGL_NO_SURFACE) {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            windowSurface = EGL14.eglCreateWindowSurface(display, config, surface, attribs, 0)
            check(windowSurface !== EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface gagal" }
        }
        check(EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            "eglMakeCurrent (encoder) gagal"
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawBlit(screenProgram, target, cropRect(overdraw), 1f)
        EGLExt.eglPresentationTimeANDROID(display, windowSurface, presentationTimeNs)
        check(EGL14.eglSwapBuffers(display, windowSurface)) { "eglSwapBuffers gagal" }
        makeCurrentPbuffer()
    }

    fun releaseSurface() {
        if (windowSurface !== EGL14.EGL_NO_SURFACE) {
            makeCurrentPbuffer()
            EGL14.eglDestroySurface(display, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun release() {
        if (display === EGL14.EGL_NO_DISPLAY) return
        try {
            makeCurrentPbuffer()
            for ((_, list) in pool) {
                for (t in list) deleteTarget(t)
            }
            pool.clear()
            for ((_, prog) in programs) GLES20.glDeleteProgram(prog)
            programs.clear()
        } catch (e: Exception) {
            // Cleanup GL gagal tidak boleh menggagalkan penutupan sesi.
        }
        EGL14.eglMakeCurrent(
            display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
        )
        if (windowSurface !== EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, windowSurface)
        }
        if (pbuffer !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        if (context !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        for ((_, bmp) in contentBitmaps) if (!bmp.isRecycled) bmp.recycle()
        contentBitmaps.clear()
        for ((_, bmp) in croppedCache) if (!bmp.isRecycled) bmp.recycle()
        croppedCache.clear()
    }

    // ------------------------------------------------------------ target pool

    private fun sizeKey(w: Int, h: Int): Long = (w.toLong() shl 32) or h.toLong()

    fun acquire(width: Int, height: Int): RenderTarget {
        val w = max(2, width)
        val h = max(2, height)
        val list = pool[sizeKey(w, h)]
        if (list != null && list.isNotEmpty()) return list.removeAt(list.lastIndex)
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val tex = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, tex, 0
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return RenderTarget(tex, fbos[0], w, h)
    }

    fun releaseTarget(target: RenderTarget) {
        val list = pool.getOrPut(sizeKey(target.width, target.height)) { mutableListOf() }
        if (list.size >= 6) deleteTarget(target) else list += target
    }

    private fun deleteTarget(target: RenderTarget) {
        GLES20.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
        GLES20.glDeleteTextures(1, intArrayOf(target.tex), 0)
    }

    private fun bindTarget(target: RenderTarget) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.fbo)
        GLES20.glViewport(0, 0, target.width, target.height)
    }

    private fun clearTarget(target: RenderTarget, argb: Int) {
        bindTarget(target)
        val a = android.graphics.Color.alpha(argb) / 255f
        GLES20.glClearColor(
            android.graphics.Color.red(argb) / 255f * a,
            android.graphics.Color.green(argb) / 255f * a,
            android.graphics.Color.blue(argb) / 255f * a,
            a
        )
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    // ------------------------------------------------------------ scene render

    /**
     * Render satu scene pada [frame] ke target comp seukuran
     * output + overdraw. Pemanggil wajib [releaseTarget] hasilnya.
     */
    fun renderScene(
        scene: AmScene,
        frame: Int,
        outWidth: Int,
        outHeight: Int,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>,
        tracks: FloatArray?
    ): RenderTarget {
        val od = scene.overdrawAt(frame, tracks)
        val backingW = max(2, (outWidth * (1f + 2f * od)).roundToInt())
        val backingH = max(2, (outHeight * (1f + 2f * od)).roundToInt())
        var comp = acquire(backingW, backingH)
        clearTarget(comp, scene.bgColor)
        val pixelScale = outWidth.toFloat() / max(1, scene.width).toFloat()

        val sorted = scene.layers.sortedBy { it.orderKey }
        for (layer in sorted) {
            val active = frame >= layer.start &&
                (layer.stop <= layer.start || frame < layer.stop)
            if (!active) continue
            val relFrame = frame - layer.start
            val opacity = layer.opacityAt(relFrame, tracks)
            if (opacity <= 0.001f) continue

            var content = renderLayerContent(
                layer, relFrame, scene, od, backingW, backingH,
                outWidth, outHeight, photos, assetBitmaps, tracks
            ) ?: continue

            for (effect in layer.effects) {
                content = applyEffect(
                    effect, content, comp, layer, relFrame, tracks,
                    od, backingW, backingH, pixelScale, outWidth, outHeight
                )
            }

            comp = compositeLayer(
                content, comp, layer, relFrame, tracks,
                od, backingW, backingH, pixelScale, outWidth, outHeight, opacity
            )
            releaseTarget(content)
        }
        return comp
    }

    private fun renderLayerContent(
        layer: AmLayer,
        relFrame: Int,
        scene: AmScene,
        od: Float,
        backingW: Int,
        backingH: Int,
        outWidth: Int,
        outHeight: Int,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>,
        tracks: FloatArray?
    ): RenderTarget? {
        val target = acquire(backingW, backingH)
        clearTarget(target, android.graphics.Color.TRANSPARENT)
        val affine = layer.matrixAt(relFrame, tracks)

        if (layer.kind == LayerKind.EMBED) {
            val embed = layer.embedScene ?: run {
                releaseTarget(target)
                return null
            }
            val scale = outWidth.toFloat() / max(1, scene.width).toFloat()
            val childW = max(64, (embed.width * scale).roundToInt())
            val childH = max(64, (embed.height * scale).roundToInt())
            val childFrame = relFrame
            val childOd = embed.overdrawAt(childFrame, tracks)
            val child = renderScene(
                embed, childFrame, childW, childH, photos, assetBitmaps, tracks
            )
            bindTarget(target)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            // Sudut layer (0,0)-(1,1) -> norm layar induk -> clip.
            val corners = arrayOf(
                0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f
            )
            val positions = FloatArray(8)
            val uvs = FloatArray(8)
            val crop = cropRect(childOd)
            for (i in corners.indices) {
                val (u, v) = corners[i]
                val nx = affine.mapX(u, v)
                val ny = affine.mapY(u, v)
                positions[i * 2] = ((nx + od) / (1f + 2f * od)) * 2f - 1f
                // VS_QUAD membalik gl_Position.y; posisi di sini
                // top-origin, jadi tandanya dibalik untuk pipeline
                // bottom-origin. UV anak juga dibalik (v=1 di atas).
                positions[i * 2 + 1] = ((ny + od) / (1f + 2f * od)) * 2f - 1f
                uvs[i * 2] = crop[0] + u * (crop[2] - crop[0])
                uvs[i * 2 + 1] = crop[3] - v * (crop[3] - crop[1])
            }
            drawQuad(quadProgram, child, positions, uvs, 1f)
            GLES20.glDisable(GLES20.GL_BLEND)
            releaseTarget(child)
            return target
        }

        // Shape / teks: gambar lewat Canvas ke bitmap seukuran backing.
        val bitmap = contentBitmap(backingW, backingH)
        val canvas = Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        // Gambar terbalik vertikal: tekstur bottom-origin (baris atas
        // gambar di v=1), canvas tetap top-origin.
        canvas.save()
        canvas.translate(0f, backingH.toFloat())
        canvas.scale(1f, -1f)
        drawLayerCanvas(canvas, layer, affine, od, backingW, backingH, photos, assetBitmaps, relFrame, tracks)
        canvas.restore()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.tex)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        return target
    }

    private fun contentBitmap(width: Int, height: Int): Bitmap {
        val key = sizeKey(width, height)
        contentBitmaps[key]?.let { if (!it.isRecycled) return it }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        contentBitmaps[key] = bmp
        return bmp
    }

    private fun drawLayerCanvas(
        canvas: Canvas,
        layer: AmLayer,
        affine: Affine,
        od: Float,
        backingW: Int,
        backingH: Int,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>,
        relFrame: Int = 0,
        tracks: FloatArray? = null
    ) {
        val sx = backingW / (1f + 2f * od)
        val sy = backingH / (1f + 2f * od)
        val ox = od * sx
        val oy = od * sy
        paint.reset()
        paint.flags = Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
        paint.alpha = 255

        if (layer.kind == LayerKind.TEXT) {
            val spec = layer.textSpec ?: return
            canvasMatrix.setValues(
                floatArrayOf(
                    affine.a * sx, affine.b * sx, affine.tx * sx + ox,
                    affine.c * sy, affine.d * sy, affine.ty * sy + oy,
                    0f, 0f, 1f
                )
            )
            canvas.save()
            canvas.concat(canvasMatrix)
            // Jalur utama: glyph asli template dari liveText. Dua kelas:
            // program blok digambar pas ke box layer; program strip
            // per-huruf (parts) dipotong per tile lalu ditaruh ke rect
            // masing-masing di layer (template 295/357/59).
            val glyphBitmap = liveText?.programBitmap(spec.programKey, spec.fillColor)
            if (glyphBitmap != null && spec.parts.isNotEmpty()) {
                paint.style = Paint.Style.FILL
                for (part in spec.parts) {
                    // Animasi per potong dari parts.mb: alpha reveal
                    // bergiliran, rotasi + offsetY (template 59).
                    val anim = partAnimAt(part.mb, relFrame, tracks)
                    if (anim.alpha <= 0.001f) continue
                    val src = Rect(
                        (part.tile[0] * glyphBitmap.width).roundToInt()
                            .coerceIn(0, glyphBitmap.width - 1),
                        (part.tile[1] * glyphBitmap.height).roundToInt()
                            .coerceIn(0, glyphBitmap.height - 1),
                        ((part.tile[0] + part.tile[2]) * glyphBitmap.width)
                            .roundToInt().coerceIn(1, glyphBitmap.width),
                        ((part.tile[1] + part.tile[3]) * glyphBitmap.height)
                            .roundToInt().coerceIn(1, glyphBitmap.height)
                    )
                    if (src.width() <= 0 || src.height() <= 0) continue
                    paint.alpha = (anim.alpha * 255).toInt().coerceIn(0, 255)
                    // fc per potong: tint hanya bila bukan putih
                    // (bitmap glyph sudah ditint fill layer).
                    val fc = part.fc?.at(relFrame, tracks)
                    paint.colorFilter = if (fc != null && fc.size >= 3 &&
                        (fc[0] < 0.99f || fc[1] < 0.99f || fc[2] < 0.99f)
                    ) {
                        android.graphics.PorterDuffColorFilter(
                            android.graphics.Color.argb(
                                255,
                                (fc[0] * 255).toInt().coerceIn(0, 255),
                                (fc[1] * 255).toInt().coerceIn(0, 255),
                                (fc[2] * 255).toInt().coerceIn(0, 255)
                            ),
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    } else null
                    val cx = part.rect[0] + part.rect[2] / 2f
                    val cy = part.rect[1] + part.rect[3] / 2f
                    canvas.save()
                    if (anim.offsetY != 0f) {
                        canvas.translate(0f, anim.offsetY * part.rect[3])
                    }
                    if (anim.rotationDeg != 0f) {
                        canvas.rotate(anim.rotationDeg, cx, cy)
                    }
                    // parts.ma: affine potong [a,b,c,d] di sekitar pusat.
                    val ma = part.ma?.at(relFrame, tracks)
                    if (ma != null && ma.size >= 4 &&
                        (ma[0] != 1f || ma[1] != 0f || ma[2] != 0f || ma[3] != 1f)
                    ) {
                        canvas.translate(cx, cy)
                        canvas.concat(
                            Matrix().apply {
                                setValues(
                                    floatArrayOf(
                                        ma[0], ma[1], 0f,
                                        ma[2], ma[3], 0f,
                                        0f, 0f, 1f
                                    )
                                )
                            }
                        )
                        canvas.translate(-cx, -cy)
                    }
                    canvas.drawBitmap(
                        glyphBitmap, src,
                        RectF(
                            part.rect[0], part.rect[1],
                            part.rect[0] + part.rect[2],
                            part.rect[1] + part.rect[3]
                        ),
                        paint
                    )
                    canvas.restore()
                }
                paint.alpha = 255
                paint.colorFilter = null
            } else if (glyphBitmap != null) {
                paint.style = Paint.Style.FILL
                paint.alpha = 255
                canvas.drawBitmap(
                    glyphBitmap, null,
                    RectF(
                        spec.box[0], spec.box[1],
                        spec.box[0] + spec.box[2], spec.box[1] + spec.box[3]
                    ),
                    paint
                )
            } else {
                drawTextLayer(canvas, spec)
            }
            canvas.restore()
            return
        }

        when (layer.fill) {
            FillKind.MEDIA_SLOT, FillKind.MEDIA_ASSET -> {
                val bitmap = bitmapForLayer(layer, photos, assetBitmaps, relFrame)
                    ?: return
                val bw = bitmap.width.toFloat()
                val bh = bitmap.height.toFloat()
                canvasMatrix.setValues(
                    floatArrayOf(
                        affine.a * sx / bw, affine.b * sx / bh, affine.tx * sx + ox,
                        affine.c * sy / bw, affine.d * sy / bh, affine.ty * sy + oy,
                        0f, 0f, 1f
                    )
                )
                canvas.save()
                canvas.concat(canvasMatrix)
                shapePath(layer, bw, bh)
                canvas.clipPath(path)
                canvas.drawBitmap(bitmap, 0f, 0f, paint)
                drawStrokeIfAny(canvas, layer, bw)
                canvas.restore()
            }
            FillKind.COLOR, FillKind.GRADIENT, FillKind.NONE -> {
                canvasMatrix.setValues(
                    floatArrayOf(
                        affine.a * sx, affine.b * sx, affine.tx * sx + ox,
                        affine.c * sy, affine.d * sy, affine.ty * sy + oy,
                        0f, 0f, 1f
                    )
                )
                canvas.save()
                canvas.concat(canvasMatrix)
                shapePath(layer, 1f, 1f)
                if (layer.fill != FillKind.NONE) {
                    paint.style = Paint.Style.FILL
                    val gradient = layer.gradient
                    if (layer.fill == FillKind.GRADIENT && gradient != null) {
                        paint.shader = if (gradient.type == "radial") {
                            val cx = (gradient.startX + gradient.endX) / 2f
                            val cy = (gradient.startY + gradient.endY) / 2f
                            val radius = max(
                                0.01f,
                                kotlin.math.hypot(
                                    gradient.endX - gradient.startX,
                                    gradient.endY - gradient.startY
                                ) / 2f
                            )
                            RadialGradient(
                                cx, cy, radius,
                                gradient.startColor, gradient.endColor,
                                Shader.TileMode.CLAMP
                            )
                        } else {
                            LinearGradient(
                                gradient.startX, gradient.startY,
                                gradient.endX, gradient.endY,
                                gradient.startColor, gradient.endColor,
                                Shader.TileMode.CLAMP
                            )
                        }
                    } else {
                        paint.shader = null
                        paint.color = layer.fillColor
                    }
                    canvas.drawPath(path, paint)
                    paint.shader = null
                    if (layer.shape == "sdf") {
                        drawSdfMask(canvas, layer, assetBitmaps)
                    }
                }
                drawStrokeIfAny(canvas, layer, 1f)
                canvas.restore()
            }
        }
    }

    private fun drawTextLayer(canvas: Canvas, spec: TextSpec) {
        val lines = spec.text.split("\n")
        if (lines.isEmpty() || spec.text.isBlank()) return
        // Box anisotropik: x fraksi lebar layer, y fraksi tinggi layer.
        // Gambar dalam ruang piksel layer supaya glyph tidak gepeng
        // sebesar rasio aspek layer (median 6,5x di sampel nyata).
        val layerW = if (spec.layerWidthPx > 0f) spec.layerWidthPx else 1000f
        val layerH = if (spec.layerHeightPx > 0f) spec.layerHeightPx else 1000f
        canvas.save()
        canvas.scale(1f / layerW, 1f / layerH)
        try {
            drawTextLayerPx(canvas, spec, layerW, layerH, lines)
        } finally {
            canvas.restore()
        }
    }

    private fun drawTextLayerPx(
        canvas: Canvas, spec: TextSpec,
        layerW: Float, layerH: Float, lines: List<String>
    ) {
        val boxX = spec.box[0] * layerW
        val boxY = spec.box[1] * layerH
        val boxW = max(1f, spec.box[2] * layerW)
        val boxH = max(1f, spec.box[3] * layerH)
        val lower = spec.fontName.lowercase()
        paint.typeface = when {
            lower.contains("bold") || lower.contains("black") ||
                lower.contains("expanded") || lower.contains("akira") ->
                Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            lower.contains("serif") || lower.contains("alegreya") ->
                Typeface.SERIF
            lower.contains("mono") -> Typeface.MONOSPACE
            lower.contains("script") || lower.contains("cursive") ->
                Typeface.create("cursive", Typeface.NORMAL)
            lower.contains("italic") ->
                Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            else -> Typeface.DEFAULT
        }
        var textSize = boxH / lines.size * 0.92f
        paint.textSize = textSize
        var widest = 0f
        for (line in lines) widest = max(widest, paint.measureText(line))
        if (widest > boxW && widest > 0f) {
            textSize *= boxW / widest
            paint.textSize = textSize
        }
        val lineHeight = boxH / lines.size
        paint.textAlign = when (spec.align) {
            "left" -> Paint.Align.LEFT
            "right" -> Paint.Align.RIGHT
            else -> Paint.Align.CENTER
        }
        val x = when (spec.align) {
            "left" -> boxX
            "right" -> boxX + boxW
            else -> boxX + boxW / 2f
        }
        val metrics = paint.fontMetrics
        for ((i, line) in lines.withIndex()) {
            val top = boxY + i * lineHeight
            val baseline = top + lineHeight / 2f -
                (metrics.ascent + metrics.descent) / 2f
            if (android.graphics.Color.alpha(spec.strokeColor) > 0) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = textSize * 0.06f
                paint.color = spec.strokeColor
                canvas.drawText(line, x, baseline, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = spec.fillColor
            canvas.drawText(line, x, baseline, paint)
        }
        paint.typeface = Typeface.DEFAULT
        paint.textAlign = Paint.Align.LEFT
    }

    private fun bitmapForLayer(
        layer: AmLayer,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>,
        relFrame: Int = 0
    ): Bitmap? {
        if (layer.fill == FillKind.MEDIA_ASSET) {
            val file = layer.assetFile ?: return null
            val times = layer.videoTimesMs
            if (times != null && times.isNotEmpty() && videoFrameProvider != null) {
                val ms = times[relFrame.coerceIn(0, times.lastIndex)]
                videoFrameProvider.invoke(file, ms)?.let { return it }
            }
            return assetBitmaps[file]
        }
        val photo = photos.getOrNull(layer.slotIndex) ?: photos.lastOrNull() ?: return null
        if (layer.mediaFill == "stretch" || layer.mediaWidth <= 0 || layer.mediaHeight <= 0) {
            return photo
        }
        val aspect = layer.mediaWidth.toFloat() / layer.mediaHeight.toFloat()
        val key = "${layer.slotIndex}:$aspect:${photo.width}x${photo.height}"
        croppedCache[key]?.let { if (!it.isRecycled) return it }
        val crop = coverCropRect(photo.width, photo.height, aspect)
        val cropped = if (crop.width == photo.width && crop.height == photo.height) {
            photo
        } else {
            Bitmap.createBitmap(photo, crop.left, crop.top, crop.width, crop.height)
        }
        croppedCache[key] = cropped
        return cropped
    }

    private fun shapePath(layer: AmLayer, w: Float, h: Float) {
        path.reset()
        when (layer.shape) {
            "poly" -> {
                // Titik piksel layer berpusat di 0, y ke atas ->
                // fraksi layer top-origin.
                val pts = layer.polyPoints
                val lw = if (layer.layerWidth > 0f) layer.layerWidth else 1f
                val lh = if (layer.layerHeight > 0f) layer.layerHeight else lw
                if (pts != null && pts.size >= 6) {
                    var i = 0
                    while (i + 1 < pts.size) {
                        val x = (pts[i] / lw + 0.5f) * w
                        val y = (0.5f - pts[i + 1] / lh) * h
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        i += 2
                    }
                    path.close()
                } else {
                    path.addRect(RectF(0f, 0f, w, h), Path.Direction.CW)
                }
            }
            ".circle" -> path.addOval(RectF(0f, 0f, w, h), Path.Direction.CW)
            ".roundrect" -> {
                val radiusUnit = if (layer.layerWidth > 0f) {
                    (layer.radius / layer.layerWidth).coerceIn(0f, 0.5f)
                } else {
                    0.05f
                }
                path.addRoundRect(
                    RectF(0f, 0f, w, h), radiusUnit * w, radiusUnit * h, Path.Direction.CW
                )
            }
            else -> path.addRect(RectF(0f, 0f, w, h), Path.Direction.CW)
        }
    }

    /**
     * Shape SDF: isi yang baru digambar dipotong alpha outline bawaan
     * template (box = rect outline dalam piksel layer berpusat).
     */
    private fun drawSdfMask(
        canvas: Canvas,
        layer: AmLayer,
        assetBitmaps: Map<String, Bitmap>
    ) {
        val outline = layer.sdfFile?.let { assetBitmaps[it] } ?: return
        val box = layer.sdfBox ?: return
        val lw = if (layer.layerWidth > 0f) layer.layerWidth else 1f
        val lh = if (layer.layerHeight > 0f) layer.layerHeight else lw
        val left = box[0] / lw + 0.5f
        val right = (box[0] + box[2]) / lw + 0.5f
        val top = 0.5f - (box[1] + box[3]) / lh
        val bottom = 0.5f - box[1] / lh
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = android.graphics.Color.WHITE
        paint.xfermode = android.graphics.PorterDuffXfermode(
            android.graphics.PorterDuff.Mode.DST_IN
        )
        canvas.drawBitmap(
            outline, null, RectF(left, top, right, bottom), paint
        )
        paint.xfermode = null
    }

    private fun drawStrokeIfAny(canvas: Canvas, layer: AmLayer, localWidth: Float) {
        if (layer.strokeSize <= 0f || layer.strokeColor == 0) return
        val widthUnit = if (layer.layerWidth > 0f) {
            layer.strokeSize / layer.layerWidth
        } else {
            0.01f
        }
        paint.style = Paint.Style.STROKE
        paint.shader = null
        paint.color = layer.strokeColor
        paint.strokeWidth = max(0.001f, widthUnit * localWidth)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }

    private fun copyTarget(source: RenderTarget): RenderTarget {
        val out = acquire(source.width, source.height)
        bindTarget(out)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawBlit(blitProgram, source, IDENTITY_UV, 1f)
        return out
    }

    // ------------------------------------------------------------ effects

    private fun applyEffect(
        effect: AmEffect,
        input: RenderTarget,
        comp: RenderTarget,
        layer: AmLayer,
        relFrame: Int,
        tracks: FloatArray?,
        od: Float,
        backingW: Int,
        backingH: Int,
        pixelScale: Float,
        outWidth: Int,
        outHeight: Int
    ): RenderTarget {
        var current = input
        for (group in effect.groups) {
            if (!group.isOn(relFrame, tracks)) continue
            val program = programFor(group.shaderKey) ?: continue
            val iterations = group.iterCount(relFrame, tracks)
            for (iter in 0 until iterations) {
                val buffers = mutableMapOf<String, RenderTarget>()
                var passIndex = 0
                for (pass in group.passes) {
                    val sub = pass.subEffect
                    if (sub != null) {
                        // applyEffect mengonsumsi inputnya, jadi sub-efek
                        // diberi salinan supaya current/buffer asal utuh.
                        val subSource = buffers[pass.src] ?: current
                        val subInput = copyTarget(subSource)
                        val result = applyEffect(
                            sub, subInput, comp, layer, relFrame, tracks,
                            od, backingW, backingH, pixelScale, outWidth, outHeight
                        )
                        if (pass.target == "-") {
                            if (result !== current) {
                                releaseTarget(current)
                                current = result
                            }
                        } else {
                            buffers.remove(pass.target)?.let {
                                if (it !== result) releaseTarget(it)
                            }
                            buffers[pass.target] = result
                        }
                        passIndex++
                        continue
                    }
                    val downsample = pass.textures
                        .firstOrNull { it.id == pass.target }?.downsample ?: 1
                    val targetW = if (pass.target == "-") backingW
                    else max(2, backingW / downsample)
                    val targetH = if (pass.target == "-") backingH
                    else max(2, backingH / downsample)
                    val out = acquire(targetW, targetH)
                    bindTarget(out)
                    if (pass.blend == "add") {
                        GLES20.glEnable(GLES20.GL_BLEND)
                        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
                        GLES20.glClearColor(0f, 0f, 0f, 0f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                    } else {
                        GLES20.glDisable(GLES20.GL_BLEND)
                    }
                    GLES20.glUseProgram(program)
                    setCommonUniforms(
                        program, layer, relFrame, tracks, od,
                        backingW, backingH, pixelScale, outWidth, outHeight,
                        passIndex, iter
                    )
                    setParamUniforms(program, effect.params, relFrame, tracks, pixelScale)
                    bindEffectTextures(program, pass, current, comp, buffers)
                    drawFullscreenQuad(program)
                    GLES20.glDisable(GLES20.GL_BLEND)
                    if (pass.target == "-") {
                        releaseTarget(current)
                        current = out
                    } else {
                        buffers.remove(pass.target)?.let { releaseTarget(it) }
                        buffers[pass.target] = out
                    }
                    passIndex++
                }
                for ((_, buf) in buffers) {
                    if (buf !== current) releaseTarget(buf)
                }
            }
        }
        return current
    }

    private fun bindEffectTextures(
        program: Int,
        pass: EffectPass,
        current: RenderTarget,
        comp: RenderTarget,
        buffers: Map<String, RenderTarget>
    ) {
        val textures = if (pass.textures.isEmpty()) {
            listOf(EffectTexture("inputImg", "content", 1))
        } else {
            pass.textures
        }
        var unit = 0
        for (tex in textures) {
            val target = when (tex.srcType) {
                "comp" -> comp
                "buffer" -> buffers[tex.id] ?: current
                else -> if (pass.src != "-" && tex.id == "inputImg") {
                    buffers[pass.src] ?: current
                } else {
                    current
                }
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.tex)
            val samplerLoc = GLES20.glGetUniformLocation(program, "${tex.id}.texture")
            if (samplerLoc >= 0) GLES20.glUniform1i(samplerLoc, unit)
            val sizeLoc = GLES20.glGetUniformLocation(program, "${tex.id}.size")
            if (sizeLoc >= 0) {
                GLES20.glUniform2f(
                    sizeLoc, target.width.toFloat(), target.height.toFloat()
                )
            }
            unit++
        }
    }

    private fun setCommonUniforms(
        program: Int,
        layer: AmLayer,
        relFrame: Int,
        tracks: FloatArray?,
        od: Float,
        backingW: Int,
        backingH: Int,
        pixelScale: Float,
        outWidth: Int,
        outHeight: Int,
        passIndex: Int,
        iter: Int
    ) {
        fun loc(name: String) = GLES20.glGetUniformLocation(program, name)
        loc("u_amOd").takeIf { it >= 0 }?.let { GLES20.glUniform1f(it, od) }
        loc("u_amBackingSize").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(it, backingW.toFloat(), backingH.toFloat())
        }
        loc("acPass").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, passIndex) }
        loc("acIter").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, iter) }
        loc("acShowGuides").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
        for ((name, value) in layer.prelude) {
            val location = loc(name)
            if (location < 0) continue
            val values = value.at(relFrame, tracks)
            when (name) {
                "acScreenSize", "acProjectSize", "acPreviewSize" ->
                    GLES20.glUniform2f(location, outWidth.toFloat(), outHeight.toFloat())
                // Prelude piksel TIDAK diskalakan: shader memakainya
                // relatif acPreviewSize/rasio, dan harness membuktikan
                // nilai scene apa adanya lebih setia di output kecil.
                "acLayerCenter", "acLayerSize", "acLayerPivot", "acVelocity" ->
                    GLES20.glUniform2f(location, values[0], values[1])
                "acScaleVelocity" ->
                    GLES20.glUniform1f(location, values[0])
                else -> setUniform(location, value.type, values)
            }
        }
    }

    private fun setParamUniforms(
        program: Int,
        params: Map<String, ParamValue>,
        relFrame: Int,
        tracks: FloatArray?,
        pixelScale: Float
    ) {
        for ((name, value) in params) {
            val location = GLES20.glGetUniformLocation(program, name)
            if (location < 0) continue
            var values = value.at(relFrame, tracks)
            if (name in PIXEL_PARAMS) {
                values = FloatArray(values.size) { values[it] * pixelScale }
            }
            setUniform(location, value.type, values)
        }
    }

    private fun setUniform(location: Int, type: String, values: FloatArray) {
        when (type.lowercase()) {
            "bool", "int" -> GLES20.glUniform1i(location, values[0].roundToInt())
            "vec2" -> GLES20.glUniform2f(location, values[0], values[1])
            "vec3" -> GLES20.glUniform3f(location, values[0], values[1], values[2])
            "vec4", "color" -> GLES20.glUniform4f(
                location, values[0], values[1], values[2], values[3]
            )
            "mat4" -> GLES20.glUniformMatrix4fv(location, 1, false, values, 0)
            else -> GLES20.glUniform1f(location, values[0])
        }
    }

    // ------------------------------------------------------------ composite

    private fun compositeLayer(
        content: RenderTarget,
        comp: RenderTarget,
        layer: AmLayer,
        relFrame: Int,
        tracks: FloatArray?,
        od: Float,
        backingW: Int,
        backingH: Int,
        pixelScale: Float,
        outWidth: Int,
        outHeight: Int,
        opacity: Float
    ): RenderTarget {
        val blendKey = layer.blendShaderKey
        if (blendKey != null) {
            val program = programFor(blendKey)
            if (program != null) {
                val out = acquire(backingW, backingH)
                bindTarget(out)
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glUseProgram(program)
                setCommonUniforms(
                    program, layer, relFrame, tracks, od,
                    backingW, backingH, pixelScale, outWidth, outHeight, 0, 0
                )
                val pass = EffectPass(
                    src = "-", target = "-", blend = "",
                    textures = listOf(
                        EffectTexture("inputImg", "content", 1),
                        EffectTexture("comp", "comp", 1)
                    ),
                    subEffect = null
                )
                bindEffectTextures(program, pass, content, comp, emptyMap())
                drawFullscreenQuad(program)
                if (opacity < 0.999f) {
                    // Shader blend tidak mengenal opacity layer: campur
                    // hasil blend dengan comp lama sebesar opacity.
                    bindTarget(comp)
                    GLES20.glEnable(GLES20.GL_BLEND)
                    GLES20.glBlendFunc(
                        GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_CONSTANT_ALPHA
                    )
                    GLES20.glBlendColor(0f, 0f, 0f, opacity)
                    drawBlit(blitProgram, out, IDENTITY_UV, 1f)
                    GLES20.glDisable(GLES20.GL_BLEND)
                    releaseTarget(out)
                    return comp
                }
                releaseTarget(comp)
                return out
            }
        }

        bindTarget(comp)
        GLES20.glEnable(GLES20.GL_BLEND)
        when (layer.blending) {
            "mask" -> GLES20.glBlendFunc(GLES20.GL_ZERO, GLES20.GL_SRC_ALPHA)
            "exclude" -> GLES20.glBlendFunc(
                GLES20.GL_ZERO, GLES20.GL_ONE_MINUS_SRC_ALPHA
            )
            "screen" -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR)
            "multiply" -> GLES20.glBlendFunc(
                GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA
            )
            "linear-dodge", "add" -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
            "subtract" -> {
                GLES20.glBlendEquation(GLES20.GL_FUNC_REVERSE_SUBTRACT)
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
            }
            else -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        }
        drawBlit(blitProgram, content, IDENTITY_UV, opacity)
        GLES20.glBlendEquation(GLES20.GL_FUNC_ADD)
        GLES20.glDisable(GLES20.GL_BLEND)
        return comp
    }

    // ------------------------------------------------------------ readback

    /** Baca target comp (crop overdraw) menjadi bitmap output. */
    fun readBitmap(comp: RenderTarget, outWidth: Int, outHeight: Int, od: Float): Bitmap {
        val cropped = acquire(outWidth, outHeight)
        bindTarget(cropped)
        GLES20.glDisable(GLES20.GL_BLEND)
        // Tekstur bottom-origin; readPixels baris pertama = bawah FBO.
        // Balik UV supaya baris pertama = atas gambar untuk bitmap.
        val crop = cropRect(od)
        drawBlit(
            blitProgram, comp,
            floatArrayOf(crop[0], crop[3], crop[2], crop[1]), 1f
        )
        val buffer = ByteBuffer.allocateDirect(outWidth * outHeight * 4)
            .order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(
            0, 0, outWidth, outHeight,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
        )
        releaseTarget(cropped)
        buffer.rewind()
        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    /** Unggah bitmap (mode sederhana) menjadi target untuk blit ke encoder. */
    fun uploadBitmap(bitmap: Bitmap): RenderTarget {
        val target = acquire(bitmap.width, bitmap.height)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.tex)
        // Tekstur bottom-origin: unggah bitmap terbalik vertikal.
        val flipped = Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { postScale(1f, -1f) }, false
        )
        try {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, flipped)
        } finally {
            if (flipped !== bitmap) flipped.recycle()
        }
        return target
    }

    // ------------------------------------------------------------ quad helpers

    private fun cropRect(od: Float): FloatArray {
        val lo = od / (1f + 2f * od)
        val hi = (1f + od) / (1f + 2f * od)
        return floatArrayOf(lo, lo, hi, hi)
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer {
        val buf = ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(values).position(0)
        return buf
    }

    private fun drawFullscreenQuad(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        if (posLoc < 0) return
        val buf = floatBuffer(FULLSCREEN_POSITIONS)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, buf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
    }

    private fun drawBlit(
        program: Int,
        source: RenderTarget,
        uvRect: FloatArray,
        opacity: Float
    ) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.tex)
        GLES20.glGetUniformLocation(program, "uTexture").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(it, 0)
        }
        GLES20.glGetUniformLocation(program, "uUvRect").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(it, uvRect[0], uvRect[1], uvRect[2], uvRect[3])
        }
        GLES20.glGetUniformLocation(program, "uOpacity").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, opacity)
        }
        drawFullscreenQuad(program)
    }

    private fun drawQuad(
        program: Int,
        source: RenderTarget,
        positions: FloatArray,
        uvs: FloatArray,
        opacity: Float
    ) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.tex)
        GLES20.glGetUniformLocation(program, "uTexture").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(it, 0)
        }
        GLES20.glGetUniformLocation(program, "uUvRect").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(it, 0f, 0f, 1f, 1f)
        }
        GLES20.glGetUniformLocation(program, "uOpacity").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, opacity)
        }
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val uvLoc = GLES20.glGetAttribLocation(program, "aUv")
        val posBuf = floatBuffer(positions)
        val uvBuf = floatBuffer(uvs)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        if (uvLoc >= 0) {
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        if (uvLoc >= 0) GLES20.glDisableVertexAttribArray(uvLoc)
    }

    // ------------------------------------------------------------ programs

    private fun programFor(shaderKey: String): Int? {
        programs[shaderKey]?.let { return it }
        if (shaderKey in failedShaders) return null
        val source = shaderSources[shaderKey]
        if (source == null) {
            failedShaders += shaderKey
            return null
        }
        return try {
            val prog = buildProgram(VS_FULL, source)
            programs[shaderKey] = prog
            prog
        } catch (e: Exception) {
            // Sebagian driver menolak overload helper int max/abs/min/
            // clamp di prelude shader; built-in GLSL menutup panggilan
            // itu dengan semantik sama. Coba sekali tanpa helper itu
            // sebelum menyerah (efek hilang diam-diam itu bug user).
            try {
                val prog = buildProgram(VS_FULL, sanitizeShader(source))
                programs[shaderKey] = prog
                prog
            } catch (e2: Exception) {
                failedShaders += shaderKey
                null
            }
        }
    }

    /** Hapus definisi helper int yang bentrok dengan built-in GLSL. */
    private fun sanitizeShader(source: String): String {
        var out = source
        for (name in listOf("max", "min", "abs", "clamp")) {
            out = out.replace(
                Regex(
                    "(?m)^\\s*int\\s+$name\\s*\\([^)]*\\)\\s*\\{[^}]*\\}\\s*$"
                ),
                ""
            )
        }
        return out
    }

    private fun buildProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vertex)
        GLES20.glAttachShader(prog, fragment)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("Link shader gagal: $log")
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return prog
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Compile shader gagal: $log")
        }
        return shader
    }

    companion object {
        private val FULLSCREEN_POSITIONS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )
        private val IDENTITY_UV = floatArrayOf(0f, 0f, 1f, 1f)

        /**
         * Parameter efek yang benar-benar piksel scene (blur shadow),
         * diskalakan ke output. Yang lain ternormalisasi di shader:
         * offset1-4 dibagi 500, offs/1000, thickness/10, lightDir/2,
         * offset exposure adalah brightness. Menskalakan yang
         * ternormalisasi menggeser geometri gradien/wipe di 540p.
         */
        private val PIXEL_PARAMS = setOf("sigma", "sdx", "sdy")

        // v_uv bottom-origin: (0,0) kiri-bawah, (1,1) kanan-atas,
        // sama seperti acScreenNorm yang diasumsikan shader efek.
        private const val VS_FULL = """
            attribute vec2 aPosition;
            varying vec2 v_uv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                v_uv = vec2(aPosition.x * 0.5 + 0.5, aPosition.y * 0.5 + 0.5);
            }
        """
        private const val VS_QUAD = """
            attribute vec2 aPosition;
            attribute vec2 aUv;
            varying vec2 v_uv;
            void main() {
                gl_Position = vec4(aPosition.x, -aPosition.y, 0.0, 1.0);
                v_uv = aUv;
            }
        """
        // Untuk surface encoder: atas layar gl_Position.y = +1 dan
        // tekstur comp menyimpan baris atas di v = 1 (bottom-origin).
        private const val VS_SCREEN = """
            attribute vec2 aPosition;
            varying vec2 v_uv;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                v_uv = vec2(aPosition.x * 0.5 + 0.5, aPosition.y * 0.5 + 0.5);
            }
        """
        private const val FS_BLIT = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uTexture;
            uniform vec4 uUvRect;
            uniform float uOpacity;
            void main() {
                vec2 uv = mix(uUvRect.xy, uUvRect.zw, v_uv);
                gl_FragColor = texture2D(uTexture, uv) * uOpacity;
            }
        """
    }
}
