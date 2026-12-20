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
import kotlin.math.abs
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
    // Font asli template per font_key (fallback bila glyph tidak ada).
    private val typefaces: Map<String, Typeface> = emptyMap(),
    // Frame video bawaan template: (file, waktuMs) -> bitmap.
    private val videoFrameProvider: ((String, Int) -> Bitmap?)? = null
) {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurfaceSource: Surface? = null

    private val programs = mutableMapOf<String, Int>()
    // Cache lokasi uniform/atribut: glGetUniformLocation per draw adalah
    // panggilan driver mahal di PowerVR dan dulu dilakukan puluhan kali
    // per frame. Program yang sama selalu punya lokasi yang sama.
    private val uniformLocCache = mutableMapOf<String, Int>()
    private val attribLocCache = mutableMapOf<String, Int>()
    // Buffer readback + quad dipakai ulang, bukan alokasi direct baru
    // tiap frame (alokasi direct memicu GC + zeroing di HP kentang).
    private var readbackBuffer: ByteBuffer? = null
    private val quadBuffers = mutableListOf<FloatBuffer>()
    private var quadBufferIndex = 0

    private fun uniformLoc(program: Int, name: String): Int =
        uniformLocCache.getOrPut("$program:$name") {
            GLES20.glGetUniformLocation(program, name)
        }

    private fun attribLoc(program: Int, name: String): Int =
        attribLocCache.getOrPut("$program:$name") {
            GLES20.glGetAttribLocation(program, name)
        }
    val failedShaders = linkedSetOf<String>()
    private var blitProgram = 0
    private var quadProgram = 0
    private var screenProgram = 0
    private var tintProgram = 0
    private var clipProgram = 0
    private var blendProgram = 0
    // Cache bitmap alpha SDF: kunci file|mode|stroke|aa.
    private val sdfAlphaCache = mutableMapOf<String, Bitmap>()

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
        tintProgram = buildProgram(VS_FULL, FS_TINT)
        clipProgram = buildProgram(VS_FULL, FS_CLIP)
        blendProgram = buildProgram(VS_FULL, FS_BLEND)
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
        // Surface bisa berganti (TextureView preview dibuat ulang,
        // atau pindah preview -> encoder): EGL surface lama untuk
        // Surface Android lain harus dibuang dulu.
        if (windowSurface !== EGL14.EGL_NO_SURFACE &&
            windowSurfaceSource !== surface
        ) {
            makeCurrentPbuffer()
            EGL14.eglDestroySurface(display, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
            windowSurfaceSource = null
        }
        if (windowSurface === EGL14.EGL_NO_SURFACE) {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            windowSurface = EGL14.eglCreateWindowSurface(display, config, surface, attribs, 0)
            check(windowSurface !== EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface gagal" }
            windowSurfaceSource = surface
        }
        check(EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)) {
            "eglMakeCurrent (encoder) gagal"
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawBlit(screenProgram, target, cropRect(overdraw), 1f)
        // PTS eksplisit termasuk frame 0 (0 ns): tanpa ini sebagian
        // encoder surface memakai waktu dinding swap pertama lalu
        // membuang frame berikutnya yang PTS-nya jauh lebih kecil.
        EGLExt.eglPresentationTimeANDROID(display, windowSurface, presentationTimeNs)
        check(EGL14.eglSwapBuffers(display, windowSurface)) { "eglSwapBuffers gagal" }
        makeCurrentPbuffer()
    }

    fun releaseSurface() {
        if (windowSurface !== EGL14.EGL_NO_SURFACE) {
            makeCurrentPbuffer()
            EGL14.eglDestroySurface(display, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
            windowSurfaceSource = null
        }
    }

    /**
     * Kompilasi semua shader efek saat loading (sebelum preview
     * jalan), supaya compile tidak menyentak di tengah play.
     * Shader yang gagal tercatat di [failedShaders] seperti biasa.
     */
    fun warmUpPrograms() {
        init()
        makeCurrentPbuffer()
        for (key in shaderSources.keys) programFor(key)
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
            uniformLocCache.clear()
            attribLocCache.clear()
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
        for ((_, tex) in ccTextures) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
        ccTextures.clear()
        for ((_, bmp) in ccTextBitmaps) if (!bmp.isRecycled) bmp.recycle()
        ccTextBitmaps.clear()
        for ((_, bmp) in contentBitmaps) if (!bmp.isRecycled) bmp.recycle()
        contentBitmaps.clear()
        for ((_, bmp) in croppedCache) if (!bmp.isRecycled) bmp.recycle()
        croppedCache.clear()
        for ((_, bmp) in sdfAlphaCache) if (!bmp.isRecycled) bmp.recycle()
        sdfAlphaCache.clear()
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

    /** Rect kebutuhan isi layer dari matriksnya (sudut 0..1). */
    private fun demandRectFor(
        affine: Affine,
        od: Float,
        backingW: Int,
        backingH: Int
    ): PixelRect {
        val corners = listOf(
            affine.mapX(0f, 0f) to affine.mapY(0f, 0f),
            affine.mapX(1f, 0f) to affine.mapY(1f, 0f),
            affine.mapX(0f, 1f) to affine.mapY(0f, 1f),
            affine.mapX(1f, 1f) to affine.mapY(1f, 1f)
        )
        // Margin longgar untuk stroke/AA/offset teks per potong.
        val margin = max(8, (max(backingW, backingH) * 0.12f).roundToInt())
        return layerDemandRect(corners, od, backingW, backingH, margin)
    }

    /**
     * Efek yang hasilnya tidak bisa menyebar keluar rect isi layer
     * (pointwise) atau yang dilewati karena identitas. Efek lain
     * (tile/blur/glow/warp/dll) membuat demand jadi layar penuh.
     */
    private fun effectsKeepDemand(
        layer: AmLayer,
        relFrame: Int,
        tracks: FloatArray?
    ): Boolean {
        val pointwise = setOf(
            "exposure", "lift", "satvib", "hueshift", "invert",
            "posterize", "threshold", "colorkey", "lumakey3"
        )
        return layer.effects.all { effect ->
            effectShortName(effect.id) in pointwise ||
                isIdentityEffectAt(effect, layer, relFrame, tracks)
        }
    }

    /** Deteksi efek identitas dari parameter frame ini. */
    private fun isIdentityEffectAt(
        effect: AmEffect,
        layer: AmLayer,
        relFrame: Int,
        tracks: FloatArray?
    ): Boolean {
        val params = effect.params.mapValues { (_, value) ->
            value.scalarAt(relFrame, tracks)
        }
        val velocity = layer.prelude["acVelocity"]?.at(relFrame, tracks)
        val scaleVelocity =
            layer.prelude["acScaleVelocity"]?.scalarAt(relFrame, tracks) ?: 0f
        return isIdentityEffect(
            effect.id, params,
            velocity?.getOrElse(0) { 0f } ?: 0f,
            velocity?.getOrElse(1) { 0f } ?: 0f,
            scaleVelocity
        )
    }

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

        val sorted = scene.layers.sortedBy { it.orderKeyAt(frame, tracks) }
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

            // Mask clips = alpha bentuk induk sebelum efek (efek glass
            // fill=0 mengganti isi dengan refraksi comp; teks clips di
            // template 1811 harus tetap tampil di atasnya).
            val clipMask = if (layer.clips.isNotEmpty()) copyTarget(content) else null
            for (effect in layer.effects) {
                content = applyEffect(
                    effect, content, comp, layer, relFrame, tracks,
                    od, backingW, backingH, pixelScale, outWidth, outHeight
                )
            }
            if (clipMask != null) {
                content = applyClips(
                    layer, content, clipMask, relFrame, scene, od,
                    backingW, backingH, outWidth, outHeight, photos,
                    assetBitmaps, tracks, pixelScale
                )
                releaseTarget(clipMask)
            }

            // Scissor demand-rect: composite hanya men-shade rect
            // yang bisa berubah. Hanya aman bila efek tidak menyebar
            // keluar rect isi dan blending tidak mengubah comp di
            // luar isi (mask/exclude mengubah, jadi tanpa scissor).
            // v0.6.7: layer teks dan embed (yang bisa berisi teks)
            // tidak pernah kena scissor demand-rect. Isi teks bisa
            // menjalar keluar kotak unit layer (parts offset/rotasi,
            // stroke, glow), dan keluhan user 20 Des 2026 teks
            // hilang sebagian di template 59 menunjukkan kelas ini
            // tidak aman dipotong rect perkiraan. Hemat demand-rect
            // tetap berlaku untuk shape, mayoritas layer.
            val demand = if (demandRectAllowedForKind(layer.kind) &&
                layer.blendShaderKey == null &&
                layer.blending !in setOf("mask", "exclude") &&
                layer.copies == null && layer.clips.isEmpty() &&
                effectsKeepDemand(layer, relFrame, tracks)
            ) {
                demandRectFor(
                    layer.matrixAt(relFrame, tracks), od, backingW, backingH
                )
            } else {
                null
            }
            comp = compositeLayer(
                content, comp, layer, relFrame, tracks,
                od, backingW, backingH, pixelScale, outWidth, outHeight, opacity,
                demand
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
        if (layer.copies != null) {
            return renderCopies(
                layer, relFrame, scene, od, backingW, backingH,
                outWidth, outHeight, photos, assetBitmaps, tracks
            )
        }
        return renderContentAffine(
            layer, relFrame, scene, od, backingW, backingH,
            outWidth, outHeight, photos, assetBitmaps, tracks,
            layer.matrixAt(relFrame, tracks)
        )
    }

    /**
     * Copies: isi layer digambar count kali dengan matriks+alpha+warna
     * per copy, digabung, lalu efek layer sekali (di renderScene).
     */
    private fun renderCopies(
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
        val copies = layer.copies ?: return null
        val data = copies.dataAt(relFrame, tracks)
        val merged = acquire(backingW, backingH)
        clearTarget(merged, android.graphics.Color.TRANSPARENT)
        if (data == null) return merged
        val baseAffine = layer.matrixAt(relFrame, tracks)
        // Layer yang sama tanpa copies untuk isi per copy.
        val subLayer = layer.withoutCopies()
        for (i in 0 until copies.count) {
            val offset = i * 24
            if (offset + 24 > data.size) break
            val alpha = copyAlpha(data, offset)
            if (alpha <= 0.001f) continue
            val affine = composeAffine(
                baseAffine,
                copyAffine(
                    layer.layerWidthAt(relFrame, tracks),
                    layer.layerHeightAt(relFrame, tracks), data, offset
                )
            )
            val sub = renderContentAffine(
                subLayer, relFrame, scene, od, backingW, backingH,
                outWidth, outHeight, photos, assetBitmaps, tracks, affine
            ) ?: continue
            bindTarget(merged)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            drawTint(
                sub, alpha,
                data[offset + 20], data[offset + 21], data[offset + 22]
            )
            GLES20.glDisable(GLES20.GL_BLEND)
            releaseTarget(sub)
        }
        return merged
    }

    /** Blit dengan tint RGB + alpha (warna copy). */
    private fun drawTint(source: RenderTarget, alpha: Float, r: Float, g: Float, b: Float) {
        GLES20.glUseProgram(tintProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.tex)
        uniformLoc(tintProgram, "uTexture")
            .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
        uniformLoc(tintProgram, "uTint")
            .takeIf { it >= 0 }?.let {
                GLES20.glUniform4f(
                    it,
                    r.coerceIn(0f, 1f), g.coerceIn(0f, 1f),
                    b.coerceIn(0f, 1f), alpha.coerceIn(0f, 1f)
                )
            }
        drawFullscreenQuad(tintProgram)
    }

    /**
     * Clips: layer anak digambar di dalam bentuk induk (alpha induk =
     * mask), di atas hasil efek induk, sebelum composite ke comp.
     */
    private fun applyClips(
        layer: AmLayer,
        content: RenderTarget,
        mask: RenderTarget,
        relFrame: Int,
        scene: AmScene,
        od: Float,
        backingW: Int,
        backingH: Int,
        outWidth: Int,
        outHeight: Int,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>,
        tracks: FloatArray?,
        pixelScale: Float
    ): RenderTarget {
        var result = content
        for (clip in layer.clips) {
            val active = relFrame >= clip.start &&
                (clip.stop <= clip.start || relFrame < clip.stop)
            if (!active) continue
            val clipRel = relFrame - clip.start
            val opacity = clip.opacityAt(clipRel, tracks)
            if (opacity <= 0.001f) continue
            var sub = renderLayerContent(
                clip, clipRel, scene, od, backingW, backingH,
                outWidth, outHeight, photos, assetBitmaps, tracks
            ) ?: continue
            for (effect in clip.effects) {
                sub = applyEffect(
                    effect, sub, result, clip, clipRel, tracks,
                    od, backingW, backingH, pixelScale, outWidth, outHeight
                )
            }
            // Potong isi anak dengan alpha bentuk induk.
            val clipped = acquire(backingW, backingH)
            bindTarget(clipped)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(clipProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, sub.tex)
            uniformLoc(clipProgram, "uSrc")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mask.tex)
            uniformLoc(clipProgram, "uMask")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 1) }
            drawFullscreenQuad(clipProgram)
            releaseTarget(sub)
            result = compositeLayer(
                clipped, result, clip, clipRel, tracks,
                od, backingW, backingH, pixelScale, outWidth, outHeight, opacity
            )
            releaseTarget(clipped)
        }
        return result
    }

    private fun renderContentAffine(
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
        tracks: FloatArray?,
        affine: Affine
    ): RenderTarget? {
        val target = acquire(backingW, backingH)
        clearTarget(target, android.graphics.Color.TRANSPARENT)

        if (layer.kind == LayerKind.EMBED) {
            val embed = layer.embedScene ?: run {
                releaseTarget(target)
                return null
            }
            var scale = outWidth.toFloat() / max(1, scene.width).toFloat()
            // Embed raksasa (mis. 1080x27593 mask template 59) tidak
            // boleh melebihi batas tekstur GL: perkecil proporsional,
            // geometri quad tidak berubah.
            // Embed berat (>15 layer anak) dibatasi seukuran canvas
            // output x2: geometri quad tidak berubah, hanya resolusi
            // isi embed yang tidak melebihi kebutuhan layar.
            val maxChild = if (embed.layers.size > 15) {
                max(outWidth, outHeight) * 2f
            } else {
                4096f
            }
            if (embed.width * scale > maxChild || embed.height * scale > maxChild) {
                scale = minOf(
                    scale,
                    maxChild / max(1, embed.width),
                    maxChild / max(1, embed.height)
                )
            }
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

        // Shape / teks: gambar lewat Canvas. Demand-rect membatasi
        // raster + upload hanya ke rect isi layer (layer kecil tidak
        // lagi meng-upload bitmap seukuran backing penuh tiap frame);
        // target sudah di-clear transparan, di luar rect tetap kosong.
        val demand = demandRectFor(affine, od, backingW, backingH)
        if (demand.isEmpty && layer.kind != LayerKind.TEXT) return target
        // Teks selalu diraster + di-upload penuh (v0.6.7, lihat
        // catatan scissor di renderScene): clip demand bisa
        // memotong huruf yang keluar kotak unit layer.
        val useDemand = demandRectAllowedForKind(layer.kind) &&
            demandRectWorthwhile(demand, backingW, backingH)
        val bitmap = contentBitmap(backingW, backingH)
        val canvas = Canvas(bitmap)
        // Bitmap terbalik vertikal terhadap scene: rect scene
        // top-origin (x, y) ada di bitmap y = backingH - y - h.
        val bitmapY = backingH - demand.y - demand.h
        canvas.save()
        if (useDemand) {
            canvas.clipRect(
                demand.x, bitmapY, demand.x + demand.w, bitmapY + demand.h
            )
        }
        canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        // Gambar terbalik vertikal: tekstur bottom-origin (baris atas
        // gambar di v=1), canvas tetap top-origin.
        canvas.translate(0f, backingH.toFloat())
        canvas.scale(1f, -1f)
        drawLayerCanvas(canvas, layer, affine, od, backingW, backingH, photos, assetBitmaps, relFrame, tracks)
        canvas.restore()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.tex)
        if (useDemand) {
            val cropped = Bitmap.createBitmap(
                bitmap, demand.x, bitmapY, demand.w, demand.h
            )
            try {
                GLUtils.texSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, demand.x, bitmapY, cropped
                )
            } finally {
                if (cropped !== bitmap) cropped.recycle()
            }
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        }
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
            val animatedFill = spec.fillColorPv?.track != null &&
                spec.gradient == null
            // Mask teranimasi per frame: program frame ini, bukan
            // selalu file pertama (48 layer/20 template).
            val programKey = spec.programKeyAt(relFrame)
            val glyphBitmap = if (spec.gradient != null) {
                liveText?.programBitmapGradient(
                    programKey,
                    spec.gradient.startColor, spec.gradient.endColor,
                    spec.gradient.startX, spec.gradient.startY,
                    spec.gradient.endX, spec.gradient.endY
                )
            } else {
                liveText?.programBitmap(
                    programKey,
                    if (animatedFill) android.graphics.Color.WHITE
                    else spec.fillColorAt(relFrame, tracks)
                )
            }
            if (animatedFill && glyphBitmap != null) {
                paint.colorFilter = android.graphics.PorterDuffColorFilter(
                    spec.fillColorAt(relFrame, tracks),
                    android.graphics.PorterDuff.Mode.SRC_IN
                )
            }
            // Stroke teks (84 layer/17 template): gambar glyph
            // sekali lagi di belakang dengan warna stroke dan
            // offset 8 arah, supaya outline-nya muncul. Efek
            // border-outside shader tetap jalan terpisah.
            var strokeDx = 0f
            var strokeDy = 0f
            fun drawGlyphPass(strokePass: Boolean) {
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
                    paint.colorFilter = if (strokePass) {
                        android.graphics.PorterDuffColorFilter(
                            spec.strokeColor,
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    } else if (fc != null && fc.size >= 3 &&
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
                    } else if (animatedFill) {
                        android.graphics.PorterDuffColorFilter(
                            spec.fillColorAt(relFrame, tracks),
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                    } else null
                    val cx = part.rect[0] + part.rect[2] / 2f
                    val cy = part.rect[1] + part.rect[3] / 2f
                    canvas.save()
                    if (strokePass) {
                        // Offset outline di ruang unit layer.
                        canvas.translate(strokeDx, strokeDy)
                    }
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
                if (strokePass) {
                    paint.colorFilter =
                        android.graphics.PorterDuffColorFilter(
                            spec.strokeColor,
                            android.graphics.PorterDuff.Mode.SRC_IN
                        )
                }
                canvas.save()
                if (strokePass) canvas.translate(strokeDx, strokeDy)
                canvas.drawBitmap(
                    glyphBitmap, null,
                    RectF(
                        spec.box[0], spec.box[1],
                        spec.box[0] + spec.box[2], spec.box[1] + spec.box[3]
                    ),
                    paint
                )
                canvas.restore()
            } else if (!strokePass) {
                drawTextLayer(canvas, spec)
            }
            }
            if (glyphBitmap != null &&
                android.graphics.Color.alpha(spec.strokeColor) > 0
            ) {
                val o = 0.006f
                for ((dx, dy) in listOf(
                    -o to 0f, o to 0f, 0f to -o, 0f to o,
                    -o to -o, o to -o, -o to o, o to o
                )) {
                    strokeDx = dx
                    strokeDy = dy
                    drawGlyphPass(strokePass = true)
                }
                strokeDx = 0f
                strokeDy = 0f
                paint.colorFilter = if (animatedFill) {
                    android.graphics.PorterDuffColorFilter(
                        spec.fillColorAt(relFrame, tracks),
                        android.graphics.PorterDuff.Mode.SRC_IN
                    )
                } else {
                    null
                }
            }
            drawGlyphPass(strokePass = false)
            paint.colorFilter = null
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
                shapePath(layer, bw, bh, relFrame, tracks)
                canvas.clipPath(path)
                canvas.drawBitmap(bitmap, 0f, 0f, paint)
                if (layer.shape == "sdf") {
                    drawSdfMask(canvas, layer, assetBitmaps, relFrame, tracks, bw, bh)
                }
                drawStrokeIfAny(canvas, layer, bw, relFrame, tracks)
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
                if (layer.shape == "sdf") {
                    drawSdfLayer(canvas, layer, assetBitmaps, relFrame, tracks)
                    canvas.restore()
                    return
                }
                shapePath(layer, 1f, 1f, relFrame, tracks)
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
                        paint.color = layer.fillColorAt(relFrame, tracks)
                    }
                    canvas.drawPath(path, paint)
                    paint.shader = null
                }
                drawStrokeIfAny(canvas, layer, 1f, relFrame, tracks)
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
        // Fallback font bawaan (hanya bila glyph asli tidak ada;
        // kelas itu dilabeli di Detail). Petakan keluarga/berat
        // dari nama font template sedekat mungkin supaya tidak
        // terasa font acak: condensed, light, black, serif, mono,
        // script, italic, bold.
        val lower = spec.fontName.lowercase()
        val italic = lower.contains("italic") || lower.contains("oblique")
        val bold = lower.contains("bold") || lower.contains("black") ||
            lower.contains("heavy") || lower.contains("expanded") ||
            lower.contains("akira")
        paint.typeface = when {
            lower.contains("mono") -> Typeface.MONOSPACE
            lower.contains("script") || lower.contains("cursive") ||
                lower.contains("hand") ->
                Typeface.create("cursive", Typeface.NORMAL)
            lower.contains("serif") || lower.contains("alegreya") ->
                Typeface.create(
                    Typeface.SERIF,
                    when {
                        bold && italic -> Typeface.BOLD_ITALIC
                        bold -> Typeface.BOLD
                        italic -> Typeface.ITALIC
                        else -> Typeface.NORMAL
                    }
                )
            lower.contains("condensed") || lower.contains("narrow") ->
                Typeface.create(
                    "sans-serif-condensed",
                    if (bold) Typeface.BOLD else Typeface.NORMAL
                )
            lower.contains("light") || lower.contains("thin") ->
                Typeface.create("sans-serif-light", Typeface.NORMAL)
            bold && italic ->
                Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
            bold -> Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            italic -> Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            else -> Typeface.DEFAULT
        }
        // Font asli template (diunduh per font_key, cache disk)
        // menang atas tebakan keluarga dari nama font di atas.
        spec.fontKey?.let { key -> typefaces[key]?.let { paint.typeface = it } }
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

    private fun shapePath(
        layer: AmLayer,
        w: Float,
        h: Float,
        relFrame: Int = 0,
        tracks: FloatArray? = null
    ) {
        path.reset()
        path.fillType = Path.FillType.WINDING
        when (layer.shape) {
            "poly" -> {
                // Titik piksel layer berpusat di 0, y ke atas ->
                // fraksi layer top-origin. Kontur menentukan titik sah
                // (points bisa ber-padding (0,0)) dan tertutup/terbuka;
                // titik bisa animasi per frame lewat track.
                val pts = polyPointsAt(
                    layer.polyPoints, layer.polyPointsTrack, relFrame, tracks
                )
                val lw = layer.layerWidthAt(relFrame, tracks)
                    .takeIf { it > 0f } ?: 1f
                val lh = layer.layerHeightAt(relFrame, tracks)
                    .takeIf { it > 0f } ?: lw
                val contours = layer.polyContours.ifEmpty {
                    listOf(PolyContour(0, pts.size / 2, true, 0))
                }
                var drew = false
                path.fillType = Path.FillType.EVEN_ODD
                for (contour in contours) {
                    for (i in 0 until contour.count) {
                        val idx = (contour.base + i) * 2
                        if (idx + 1 >= pts.size) break
                        val x = (pts[idx] / lw + 0.5f) * w
                        val y = (0.5f - pts[idx + 1] / lh) * h
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        drew = true
                    }
                    if (contour.closed) path.close()
                }
                if (!drew) {
                    path.addRect(RectF(0f, 0f, w, h), Path.Direction.CW)
                }
            }
            ".circle" -> path.addOval(RectF(0f, 0f, w, h), Path.Direction.CW)
            ".roundrect" -> {
                val layerW = layer.layerWidthAt(relFrame, tracks)
                val radiusUnit = if (layerW > 0f) {
                    (layer.radiusAt(relFrame, tracks) / layerW)
                        .coerceIn(0f, 0.5f)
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
     * Shape SDF: outline grayscale = signed distance (128 di tepi,
     * <128 di dalam, jangkauan reach piksel layer). Fill = alpha di
     * dalam tepi, stroke = pita selebar strokeSize di sekitar tepi —
     * garis diagonal template 59 adalah stroke outline ini, bukan
     * tepi kotak layer. File/box bisa per frame (frameFile + box track).
     * Koordinat canvas = fraksi layer (0..1).
     */
    private fun drawSdfLayer(
        canvas: Canvas,
        layer: AmLayer,
        assetBitmaps: Map<String, Bitmap>,
        relFrame: Int,
        tracks: FloatArray?
    ) {
        val file = layer.sdfFileAt(relFrame) ?: return
        val outline = assetBitmaps[file] ?: return
        val box = layer.sdfBoxAt(relFrame, tracks) ?: return
        if (box.size < 4 || box[2] <= 0f || box[3] <= 0f) return
        if (kotlin.math.abs(box[0]) > 1e6f) return // frame outline kosong
        val lw = layer.layerWidthAt(relFrame, tracks).takeIf { it > 0f } ?: 1f
        val lh = layer.layerHeightAt(relFrame, tracks).takeIf { it > 0f } ?: lw
        val dest = RectF(
            box[0] / lw + 0.5f,
            0.5f - (box[1] + box[3]) / lh,
            (box[0] + box[2]) / lw + 0.5f,
            0.5f - box[1] / lh
        )
        val aa = max(
            max(box[2] / max(1, outline.width), box[3] / max(1, outline.height)),
            0.5f
        )
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        if (layer.fill == FillKind.GRADIENT && layer.gradient != null) {
            val gradient = layer.gradient
            paint.shader = LinearGradient(
                gradient.startX, gradient.startY, gradient.endX, gradient.endY,
                gradient.startColor, gradient.endColor, Shader.TileMode.CLAMP
            )
            paint.colorFilter = null
            canvas.drawRect(dest, paint)
            paint.shader = null
            drawSdfAlphaMask(canvas, file, outline, layer, dest, aa, 0f)
        } else if (layer.fill == FillKind.COLOR) {
            val alphaBmp = sdfAlphaBitmap(file, outline, layer.sdfReach, aa, 0f)
            paint.colorFilter = android.graphics.PorterDuffColorFilter(
                layer.fillColorAt(relFrame, tracks),
                android.graphics.PorterDuff.Mode.SRC_IN
            )
            canvas.drawBitmap(alphaBmp, null, dest, paint)
            paint.colorFilter = null
        }
        val strokeSize = layer.strokeSizeAt(relFrame, tracks)
        if (strokeSize > 0f) {
            val alphaBmp = sdfAlphaBitmap(
                file, outline, layer.sdfReach, aa, strokeSize
            )
            paint.colorFilter = android.graphics.PorterDuffColorFilter(
                layer.strokeColorAt(relFrame, tracks),
                android.graphics.PorterDuff.Mode.SRC_IN
            )
            canvas.drawBitmap(alphaBmp, null, dest, paint)
            paint.colorFilter = null
        }
    }

    /** Potong isi yang baru digambar dengan alpha fill SDF (media). */
    private fun drawSdfMask(
        canvas: Canvas,
        layer: AmLayer,
        assetBitmaps: Map<String, Bitmap>,
        relFrame: Int,
        tracks: FloatArray?,
        localW: Float,
        localH: Float
    ) {
        val file = layer.sdfFileAt(relFrame) ?: return
        val outline = assetBitmaps[file] ?: return
        val box = layer.sdfBoxAt(relFrame, tracks) ?: return
        if (box.size < 4 || box[2] <= 0f || box[3] <= 0f) return
        val lw = layer.layerWidthAt(relFrame, tracks).takeIf { it > 0f } ?: 1f
        val lh = layer.layerHeightAt(relFrame, tracks).takeIf { it > 0f } ?: lw
        val dest = RectF(
            (box[0] / lw + 0.5f) * localW,
            (0.5f - (box[1] + box[3]) / lh) * localH,
            ((box[0] + box[2]) / lw + 0.5f) * localW,
            (0.5f - box[1] / lh) * localH
        )
        val aa = max(
            max(box[2] / max(1, outline.width), box[3] / max(1, outline.height)),
            0.5f
        )
        drawSdfAlphaMask(canvas, file, outline, layer, dest, aa, 0f)
    }

    private fun drawSdfAlphaMask(
        canvas: Canvas,
        file: String,
        outline: Bitmap,
        layer: AmLayer,
        dest: RectF,
        aa: Float,
        strokeSize: Float
    ) {
        val alphaBmp = sdfAlphaBitmap(file, outline, layer.sdfReach, aa, strokeSize)
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.colorFilter = null
        paint.color = android.graphics.Color.WHITE
        paint.xfermode = android.graphics.PorterDuffXfermode(
            android.graphics.PorterDuff.Mode.DST_IN
        )
        canvas.drawBitmap(alphaBmp, null, dest, paint)
        paint.xfermode = null
    }

    /**
     * Bitmap putih ber-alpha hasil konversi grayscale SDF.
     * [strokeSize] 0 = alpha fill, >0 = alpha pita stroke.
     */
    private fun sdfAlphaBitmap(
        file: String,
        outline: Bitmap,
        reach: Float,
        aa: Float,
        strokeSize: Float
    ): Bitmap {
        val key = "$file|$reach|${(aa * 4).roundToInt()}|$strokeSize"
        sdfAlphaCache[key]?.let { if (!it.isRecycled) return it }
        val w = outline.width
        val h = outline.height
        val src = IntArray(w * h)
        outline.getPixels(src, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (i in src.indices) {
            val gray = android.graphics.Color.red(src[i])
            val dist = sdfDist(gray, reach)
            val alpha = if (strokeSize > 0f) {
                sdfStrokeAlpha(dist, strokeSize, aa)
            } else {
                sdfFillAlpha(dist, aa)
            }
            out[i] = android.graphics.Color.argb(
                (alpha * 255).roundToInt().coerceIn(0, 255), 255, 255, 255
            )
        }
        val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        if (sdfAlphaCache.size > 256) {
            for ((_, old) in sdfAlphaCache) if (!old.isRecycled) old.recycle()
            sdfAlphaCache.clear()
        }
        sdfAlphaCache[key] = bmp
        return bmp
    }

    private fun drawStrokeIfAny(
        canvas: Canvas,
        layer: AmLayer,
        localWidth: Float,
        relFrame: Int = 0,
        tracks: FloatArray? = null
    ) {
        val strokeSize = layer.strokeSizeAt(relFrame, tracks)
        val strokeColor = layer.strokeColorAt(relFrame, tracks)
        if (strokeSize <= 0f || strokeColor == 0) return
        val layerW = layer.layerWidthAt(relFrame, tracks)
        val widthUnit = if (layerW > 0f) {
            strokeSize / layerW
        } else {
            0.01f
        }
        paint.style = Paint.Style.STROKE
        paint.shader = null
        paint.color = strokeColor
        paint.strokeWidth = max(0.001f, widthUnit * localWidth)
        paint.strokeCap = when (layer.strokeCap.lowercase()) {
            "square" -> Paint.Cap.SQUARE
            "butt" -> Paint.Cap.BUTT
            else -> Paint.Cap.ROUND
        }
        paint.strokeJoin = when (layer.strokeJoin.lowercase()) {
            "bevel" -> Paint.Join.BEVEL
            "miter" -> Paint.Join.MITER
            else -> Paint.Join.ROUND
        }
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
        // Efek identitas frame ini = copy persis, lewati semua pass
        // (mis. exposure netral, motion blur kecepatan ~0). Tile
        // tidak pernah identitas: scale=1 pun mengulang isi layer.
        if (isIdentityEffectAt(effect, layer, relFrame, tracks)) return input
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
            val samplerLoc = uniformLoc(program, "${tex.id}.texture")
            if (samplerLoc >= 0) GLES20.glUniform1i(samplerLoc, unit)
            val sizeLoc = uniformLoc(program, "${tex.id}.size")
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
        fun loc(name: String) = uniformLoc(program, name)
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
            val location = uniformLoc(program, name)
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
        opacity: Float,
        demand: PixelRect? = null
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

        // Mode blend tanpa blendShader asli (atau shadernya gagal):
        // shader composite kita, bukan diam-diam normal.
        val blendMode = blendModeOf(layer.blending)
        if (!blendMode.usesGlBlendFunc()) {
            val out = acquire(backingW, backingH)
            // Hasil di luar demand = comp lama; salin dulu, lalu
            // shader blend hanya di dalam rect.
            if (demand != null && demandRectWorthwhile(demand, backingW, backingH)) {
                bindTarget(out)
                GLES20.glDisable(GLES20.GL_BLEND)
                drawBlit(blitProgram, comp, IDENTITY_UV, 1f)
            }
            bindTarget(out)
            enableScissor(demand, backingW, backingH)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(blendProgram)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, content.tex)
            uniformLoc(blendProgram, "uSrc")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comp.tex)
            uniformLoc(blendProgram, "uDst")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 1) }
            uniformLoc(blendProgram, "uMode")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, blendMode.ordinal) }
            uniformLoc(blendProgram, "uOpacity")
                .takeIf { it >= 0 }?.let { GLES20.glUniform1f(it, opacity) }
            drawFullscreenQuad(blendProgram)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            releaseTarget(comp)
            return out
        }

        bindTarget(comp)
        enableScissor(demand, backingW, backingH)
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
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glBlendEquation(GLES20.GL_FUNC_ADD)
        GLES20.glDisable(GLES20.GL_BLEND)
        return comp
    }

    /**
     * Scissor ke demand rect (top-origin) dalam backing bottom-origin:
     * y GL dihitung dari bawah. Rect penuh/kosong = tanpa scissor.
     */
    private fun enableScissor(demand: PixelRect?, backingW: Int, backingH: Int) {
        if (demand == null || !demandRectWorthwhile(demand, backingW, backingH)) {
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            return
        }
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(
            demand.x, backingH - demand.y - demand.h, demand.w, demand.h
        )
    }

    // ------------------------------------------------------------ CapCut

    // Cache tekstur bitmap CapCut (foto slot/aset/frame video/teks).
    // Identitas bitmap sebagai kunci; dibersihkan bila membengkak.
    private val ccTextures = java.util.IdentityHashMap<Bitmap, Int>()
    private val ccTextBitmaps = mutableMapOf<String, Bitmap>()

    /**
     * Render satu frame CapCut pendekatan ke target comp seukuran
     * output. Preview dan export memakai jalur ini yang sama.
     * Pemanggil wajib [releaseTarget] hasilnya.
     */
    fun renderCapCut(
        plan: CapCutPlan,
        timeUs: Long,
        outWidth: Int,
        outHeight: Int,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>
    ): RenderTarget {
        var comp = acquire(outWidth, outHeight)
        clearTarget(comp, android.graphics.Color.BLACK)
        val canvasAspect = outWidth.toFloat() / max(1, outHeight).toFloat()
        val timeS = timeUs / 1_000_000f

        for (segment in plan.segments) {
            if (!segment.activeAt(timeUs)) continue
            val transform = segment.transformAt(timeUs)
            if (transform.alpha <= 0.003f) continue
            val bitmap = ccSegmentBitmap(segment, timeUs, photos, assetBitmaps)
                ?: continue
            var layer = acquire(outWidth, outHeight)
            clearTarget(layer, android.graphics.Color.TRANSPARENT)
            bindTarget(layer)
            GLES20.glDisable(GLES20.GL_BLEND)
            val mediaAspect = if (bitmap.height > 0) {
                bitmap.width.toFloat() / bitmap.height.toFloat()
            } else {
                canvasAspect
            }
            val (positions, uvs) = if (segment.text != null) {
                // Bitmap teks sudah seukuran canvas; quad penuh.
                floatArrayOf(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f) to
                    floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
            } else {
                capCutQuad(
                    transform, canvasAspect, mediaAspect, segment.crop,
                    segment.flipH, segment.flipV
                )
            }
            ccDrawSegmentQuad(segment, bitmap, positions, uvs, canvasAspect)
            // Efek terikat klip + blur transisi + color-adjust klip.
            for (effect in segment.boundEffects) {
                if (effect.kind != null && effect.activeAt(timeUs)) {
                    layer = ccApplyEffect(layer, effect, timeUs, timeS)
                }
            }
            if (transform.blur > 0.01f) {
                layer = ccApplyFx(
                    layer, CcEffectKind.BLUR_DIR,
                    floatArrayOf(transform.blur, 0f, 0f, 0f), timeS
                )
            }
            if (!segment.adjust.isIdentity) {
                layer = ccApplyAdjust(layer, segment.adjust)
            }
            comp = ccComposite(comp, layer, segment.blend, transform.alpha)
            releaseTarget(layer)
        }

        for (effect in plan.globalEffects) {
            if (effect.kind != null && effect.activeAt(timeUs)) {
                comp = ccApplyEffect(comp, effect, timeUs, timeS)
            }
        }
        if (!plan.filterAdjust.isIdentity &&
            timeUs >= plan.filterStartUs &&
            timeUs < plan.filterStartUs + plan.filterDurationUs
        ) {
            comp = ccApplyAdjust(comp, plan.filterAdjust)
        }
        return comp
    }

    private fun ccSegmentBitmap(
        segment: CcSegment,
        timeUs: Long,
        photos: List<Bitmap>,
        assetBitmaps: Map<String, Bitmap>
    ): Bitmap? {
        val text = segment.text
        if (text != null) return ccTextBitmap(segment, text)
        if (segment.slotIndex >= 0) return photos.getOrNull(segment.slotIndex)
        val assetId = segment.assetId ?: return null
        if (segment.isVideoAsset) {
            val relUs = timeUs - segment.startUs
            val srcMs = ((segment.sourceStartUs + relUs * segment.speed) / 1000L)
                .toInt().coerceAtLeast(0)
            return videoFrameProvider?.invoke(assetId, srcMs)
                ?: assetBitmaps[assetId]
        }
        return assetBitmaps[assetId]
    }

    private fun ccTextBitmap(segment: CcSegment, text: CcText): Bitmap {
        val key = "${segment.renderIndex}:${segment.startUs}:${text.text}"
        ccTextBitmaps[key]?.let { if (!it.isRecycled) return it }
        // Bitmap teks digambar pada resolusi acuan 720x1280 lalu
        // diskalakan quad; posisi mengikuti transform segmen.
        val w = 720
        val h = 1280
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val transform = segment.transformAt(segment.startUs)
        val cx = (0.5f + transform.posX / 2f) * w
        val cy = (0.5f + transform.posY / 2f) * h
        paint.reset()
        paint.flags = Paint.ANTI_ALIAS_FLAG
        paint.color = text.colorArgb
        paint.textAlign = Paint.Align.CENTER
        // Montserrat dkk adalah sans geometris; sans bawaan +
        // bold bila draft memintanya adalah pendekatan terdekat
        // yang tersedia (font asli CapCut tidak bisa diunduh).
        paint.typeface = if (text.bold ||
            text.fontName.lowercase().contains("bold")
        ) {
            Typeface.DEFAULT_BOLD
        } else {
            Typeface.DEFAULT
        }
        paint.textSize = (h * text.fontSize / 220f).coerceIn(18f, 220f)
        paint.setShadowLayer(6f, 0f, 2f, android.graphics.Color.argb(160, 0, 0, 0))
        val lines = text.text.split("\n")
        val lineHeight = paint.textSize * 1.25f
        var y = cy - lineHeight * (lines.size - 1) / 2f + paint.textSize / 3f
        for (line in lines) {
            canvas.drawText(line, cx, y, paint)
            y += lineHeight
        }
        paint.clearShadowLayer()
        if (ccTextBitmaps.size > 16) {
            for ((_, bmp) in ccTextBitmaps) if (!bmp.isRecycled) bmp.recycle()
            ccTextBitmaps.clear()
        }
        ccTextBitmaps[key] = bitmap
        return bitmap
    }

    private fun ccTextureFor(bitmap: Bitmap): Int {
        ccTextures[bitmap]?.let { return it }
        if (ccTextures.size > 28) {
            for ((_, tex) in ccTextures) {
                GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
            }
            ccTextures.clear()
        }
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val tex = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        // Tekstur bottom-origin: unggah bitmap terbalik vertikal.
        val flipped = Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { postScale(1f, -1f) }, false
        )
        try {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, flipped, 0)
        } finally {
            if (flipped !== bitmap) flipped.recycle()
        }
        ccTextures[bitmap] = tex
        return tex
    }

    private fun ccProgram(key: String, vertex: String, fragment: String): Int? {
        programs[key]?.let { return it }
        if (key in failedShaders) return null
        return try {
            val prog = buildProgram(vertex, fragment)
            programs[key] = prog
            prog
        } catch (e: Exception) {
            failedShaders += key
            null
        }
    }

    private fun ccDrawSegmentQuad(
        segment: CcSegment,
        bitmap: Bitmap,
        positions: FloatArray,
        uvs: FloatArray,
        canvasAspect: Float
    ) {
        val program = ccProgram("cc:seg", VS_CC, FS_CC_SEG) ?: return
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ccTextureFor(bitmap))
        fun loc(name: String) = uniformLoc(program, name)
        loc("uTexture").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
        val chroma = segment.chroma
        loc("uChromaOn").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(it, if (chroma != null) 1 else 0)
        }
        if (chroma != null) {
            loc("uChromaColor").takeIf { it >= 0 }?.let {
                GLES20.glUniform3f(
                    it,
                    android.graphics.Color.red(chroma.colorArgb) / 255f,
                    android.graphics.Color.green(chroma.colorArgb) / 255f,
                    android.graphics.Color.blue(chroma.colorArgb) / 255f
                )
            }
            loc("uChromaIntensity").takeIf { it >= 0 }?.let {
                GLES20.glUniform1f(it, chroma.intensity)
            }
        }
        val mask = segment.mask
        loc("uMaskKind").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(
                it,
                when (mask?.shape) {
                    "line" -> 1
                    "circle" -> 2
                    "rect" -> 3
                    else -> 0
                }
            )
        }
        if (mask != null) {
            loc("uMaskCenter").takeIf { it >= 0 }?.let {
                GLES20.glUniform2f(
                    it, 0.5f + mask.centerX / 2f, 0.5f + mask.centerY / 2f
                )
            }
            loc("uMaskSize").takeIf { it >= 0 }?.let {
                GLES20.glUniform2f(it, mask.width, mask.height)
            }
            loc("uMaskRot").takeIf { it >= 0 }?.let {
                GLES20.glUniform1f(
                    it, Math.toRadians(mask.rotationDeg.toDouble()).toFloat()
                )
            }
            loc("uMaskFeather").takeIf { it >= 0 }?.let {
                GLES20.glUniform1f(it, mask.feather)
            }
            loc("uMaskInvert").takeIf { it >= 0 }?.let {
                GLES20.glUniform1i(it, if (mask.invert) 1 else 0)
            }
        }
        loc("uAspect").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, canvasAspect)
        }
        val canvasPos = FloatArray(8)
        for (i in 0 until 4) {
            canvasPos[i * 2] = positions[i * 2] * 0.5f + 0.5f
            canvasPos[i * 2 + 1] = 0.5f - positions[i * 2 + 1] * 0.5f
        }
        val posLoc = attribLoc(program, "aPosition")
        val uvLoc = attribLoc(program, "aUv")
        val canvasLoc = attribLoc(program, "aCanvas")
        fun attrib(location: Int, values: FloatArray) {
            if (location < 0) return
            GLES20.glEnableVertexAttribArray(location)
            GLES20.glVertexAttribPointer(
                location, 2, GLES20.GL_FLOAT, false, 0, floatBuffer(values)
            )
        }
        attrib(posLoc, positions)
        attrib(uvLoc, uvs)
        attrib(canvasLoc, canvasPos)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (posLoc >= 0) GLES20.glDisableVertexAttribArray(posLoc)
        if (uvLoc >= 0) GLES20.glDisableVertexAttribArray(uvLoc)
        if (canvasLoc >= 0) GLES20.glDisableVertexAttribArray(canvasLoc)
    }

    /**
     * Parameter shader pendekatan: pemetaan tunggal di
     * [capCutEffectParams] supaya preview, export, harness, dan unit
     * test memakai rumus yang sama.
     */
    private fun ccApplyEffect(
        input: RenderTarget,
        effect: CcEffect,
        timeUs: Long,
        timeS: Float
    ): RenderTarget {
        val kind = effect.kind ?: return input
        val params = capCutEffectParams(effect, timeUs)
        // Efek yang parameternya nol adalah identitas: lewati pass
        // supaya tidak menambah blur/ghost yang tidak ada di draft.
        val identity = when (kind) {
            CcEffectKind.SWIRL, CcEffectKind.RIPPLE,
            CcEffectKind.PIXEL_STRETCH -> abs(params[2]) < 0.001f &&
                (kind != CcEffectKind.SWIRL || abs(params[0]) < 0.001f) &&
                (kind != CcEffectKind.RIPPLE || abs(params[0]) < 0.0001f)
            CcEffectKind.BLUR_DIR -> params[0] < 0.01f && params[2] < 0.0001f
            CcEffectKind.RADIAL -> abs(params[2]) < 0.002f
            CcEffectKind.PULSE -> abs(params[0] - 1f) < 0.001f
            CcEffectKind.MIRROR_GHOST -> params[2] < 0.01f
            else -> false
        }
        if (identity) return input
        if (kind == CcEffectKind.COLOR) {
            // Vignette pendekatan lewat jalur color-adjust.
            return ccApplyAdjust(input, CcAdjust(vignette = params[0]))
        }
        return ccApplyFx(input, kind, params, timeS)
    }

    private fun ccApplyFx(
        input: RenderTarget,
        kind: CcEffectKind,
        params: FloatArray,
        timeS: Float,
        adjust: CcAdjust? = null
    ): RenderTarget {
        val program = ccProgram("cc:fx", VS_FULL, FS_CC_FX) ?: return input
        val out = acquire(input.width, input.height)
        bindTarget(out)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, input.tex)
        fun loc(name: String) = uniformLoc(program, name)
        loc("uTexture").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
        loc("uKind").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, kind.ordinal) }
        loc("uTime").takeIf { it >= 0 }?.let { GLES20.glUniform1f(it, timeS) }
        loc("uTexel").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(it, 1f / input.width, 1f / input.height)
        }
        loc("uParams").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(it, params[0], params[1], params[2], params[3])
        }
        val adj = adjust ?: CcAdjust()
        loc("uAdjust").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(
                it, adj.brightness, adj.contrast, adj.saturation, adj.temperature
            )
        }
        loc("uAdjust2").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(
                it, adj.fade, adj.vignette, adj.sharpen,
                adj.highlight - adj.shadow
            )
        }
        drawFullscreenQuad(program)
        releaseTarget(input)
        return out
    }

    private fun ccApplyAdjust(input: RenderTarget, adjust: CcAdjust): RenderTarget {
        val timeS = 0f
        return ccApplyFx(
            input, CcEffectKind.COLOR, floatArrayOf(0f, 0f, 0f, 0f), timeS, adjust
        )
    }

    private fun ccComposite(
        comp: RenderTarget,
        layer: RenderTarget,
        blend: CcBlend,
        alpha: Float
    ): RenderTarget {
        if (blend == CcBlend.NORMAL) {
            bindTarget(comp)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            drawBlit(blitProgram, layer, IDENTITY_UV, alpha)
            GLES20.glDisable(GLES20.GL_BLEND)
            return comp
        }
        val program = ccProgram("cc:blend", VS_FULL, FS_CC_BLEND) ?: run {
            bindTarget(comp)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            drawBlit(blitProgram, layer, IDENTITY_UV, alpha)
            GLES20.glDisable(GLES20.GL_BLEND)
            return comp
        }
        val out = acquire(comp.width, comp.height)
        bindTarget(out)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, comp.tex)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, layer.tex)
        fun loc(name: String) = uniformLoc(program, name)
        loc("uBase").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 0) }
        loc("uTop").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, 1) }
        loc("uMode").takeIf { it >= 0 }?.let { GLES20.glUniform1i(it, blend.ordinal) }
        loc("uAlpha").takeIf { it >= 0 }?.let { GLES20.glUniform1f(it, alpha) }
        drawFullscreenQuad(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        releaseTarget(comp)
        return out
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
        val needed = outWidth * outHeight * 4
        val cached = readbackBuffer
        val buffer = if (cached != null && cached.capacity() >= needed) {
            cached
        } else {
            ByteBuffer.allocateDirect(needed)
                .order(ByteOrder.nativeOrder())
                .also { readbackBuffer = it }
        }
        buffer.clear()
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
        // Pool 4 buffer bergilir: satu draw memakai maks 2 buffer
        // (posisi + uv) bersamaan, jadi tidak saling menimpa.
        while (quadBuffers.size < 4) {
            quadBuffers += ByteBuffer.allocateDirect(64 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
        var buf = quadBuffers[quadBufferIndex % quadBuffers.size]
        quadBufferIndex++
        if (buf.capacity() < values.size) {
            buf = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            quadBuffers[(quadBufferIndex - 1) % quadBuffers.size] = buf
        }
        buf.clear()
        buf.put(values).position(0)
        return buf
    }

    private fun drawFullscreenQuad(program: Int) {
        val posLoc = attribLoc(program, "aPosition")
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
        uniformLoc(program, "uTexture").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(it, 0)
        }
        uniformLoc(program, "uUvRect").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(it, uvRect[0], uvRect[1], uvRect[2], uvRect[3])
        }
        uniformLoc(program, "uOpacity").takeIf { it >= 0 }?.let {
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
        uniformLoc(program, "uTexture").takeIf { it >= 0 }?.let {
            GLES20.glUniform1i(it, 0)
        }
        uniformLoc(program, "uUvRect").takeIf { it >= 0 }?.let {
            GLES20.glUniform4f(it, 0f, 0f, 1f, 1f)
        }
        uniformLoc(program, "uOpacity").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, opacity)
        }
        val posLoc = attribLoc(program, "aPosition")
        val uvLoc = attribLoc(program, "aUv")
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

        private const val FS_TINT = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uTexture;
            uniform vec4 uTint;
            void main() {
                vec4 c = texture2D(uTexture, v_uv);
                gl_FragColor = vec4(c.rgb * uTint.rgb, c.a) * uTint.a;
            }
        """
        private const val FS_CLIP = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uSrc;
            uniform sampler2D uMask;
            void main() {
                gl_FragColor = texture2D(uSrc, v_uv)
                    * texture2D(uMask, v_uv).a;
            }
        """
        // Composite mode blend tanpa blendShader asli (premultiplied,
        // rumus W3C). uMode = ordinal BlendMode. Terbukti harness:
        // darken fallback MAE sama dengan blendShader asli (template 1).
        private const val FS_BLEND = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uSrc;
            uniform sampler2D uDst;
            uniform int uMode;
            uniform float uOpacity;
            vec3 blendRgb(vec3 b, vec3 s) {
                if (uMode == 1) return 1.0 - (1.0 - b) * (1.0 - s);
                if (uMode == 2) return b * s;
                if (uMode == 3) return mix(2.0*b*s,
                    1.0-2.0*(1.0-b)*(1.0-s), step(vec3(0.5), b));
                if (uMode == 4) return min(b, s);
                if (uMode == 5) return max(b, s);
                if (uMode == 6) return abs(b - s);
                if (uMode == 7) return b + s - 2.0*b*s;
                if (uMode == 8) return clamp(b + s, 0.0, 1.0);
                if (uMode == 9) return clamp(b + s - 1.0, 0.0, 1.0);
                if (uMode == 10) return mix(1.0-2.0*(1.0-b)*(1.0-s),
                    2.0*b*s, step(s, vec3(0.5)));
                if (uMode == 11) {
                    vec3 d = mix(((16.0*b-12.0)*b+4.0)*b, sqrt(b),
                        step(vec3(0.25), b));
                    return mix(b-(1.0-2.0*s)*b*(1.0-b),
                        b+(2.0*s-1.0)*(d-b), step(vec3(0.5), s));
                }
                if (uMode == 12) return clamp(b / max(1.0 - s, 0.001),
                    0.0, 1.0);
                if (uMode == 13) return mix(2.0*b*s,
                    1.0-2.0*(1.0-b)*(1.0-s), step(vec3(0.5), s));
                return s;
            }
            float lum(vec3 c) { return dot(c, vec3(0.3, 0.59, 0.11)); }
            vec3 clipColor(vec3 c) {
                float l = lum(c);
                float n = min(min(c.r, c.g), c.b);
                float x = max(max(c.r, c.g), c.b);
                if (n < 0.0) c = l + (c - l) * l / max(l - n, 0.001);
                if (x > 1.0) c = l + (c - l) * (1.0 - l)
                    / max(x - l, 0.001);
                return c;
            }
            vec3 setLum(vec3 c, float l) {
                return clipColor(c + (l - lum(c)));
            }
            float sat(vec3 c) {
                return max(max(c.r, c.g), c.b)
                    - min(min(c.r, c.g), c.b);
            }
            vec3 setSat(vec3 c, float s) {
                float mn = min(min(c.r, c.g), c.b);
                float mx = max(max(c.r, c.g), c.b);
                if (mx <= mn) return vec3(0.0);
                return (c - mn) * s / (mx - mn);
            }
            void main() {
                vec4 src = texture2D(uSrc, v_uv) * uOpacity;
                vec4 dst = texture2D(uDst, v_uv);
                vec3 cs = src.a > 0.001 ? src.rgb / src.a : vec3(0.0);
                vec3 cb = dst.a > 0.001 ? dst.rgb / dst.a : vec3(0.0);
                vec3 blended;
                if (uMode == 14) blended = setLum(setSat(cs, sat(cb)), lum(cb));
                else if (uMode == 15) blended = setLum(setSat(cb, sat(cs)), lum(cb));
                else if (uMode == 16) blended = setLum(cs, lum(cb));
                else if (uMode == 17) blended = setLum(cb, lum(cs));
                else if (uMode == 18) blended = mix(cb, cs,
                    step(lum(cb), lum(cs)));
                else if (uMode == 19) blended = mix(cs, cb,
                    step(lum(cb), lum(cs)));
                else blended = blendRgb(cb, cs);
                vec3 co = src.a * (1.0 - dst.a) * cs
                    + src.a * dst.a * blended
                    + (1.0 - src.a) * dst.rgb;
                gl_FragColor = vec4(co,
                    src.a + dst.a * (1.0 - src.a));
            }
        """

        // ---- Shader pendekatan CapCut (tulisan sendiri) ----
        private const val VS_CC = """
            attribute vec2 aPosition;
            attribute vec2 aUv;
            attribute vec2 aCanvas;
            varying vec2 v_uv;
            varying vec2 v_canvas;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                v_uv = aUv;
                v_canvas = aCanvas;
            }
        """
        private const val FS_CC_SEG = """
            precision mediump float;
            varying vec2 v_uv;
            varying vec2 v_canvas;
            uniform sampler2D uTexture;
            uniform int uChromaOn;
            uniform vec3 uChromaColor;
            uniform float uChromaIntensity;
            uniform int uMaskKind;
            uniform vec2 uMaskCenter;
            uniform vec2 uMaskSize;
            uniform float uMaskRot;
            uniform float uMaskFeather;
            uniform int uMaskInvert;
            uniform float uAspect;
            void main() {
                vec4 c = texture2D(uTexture, v_uv);
                float a = c.a;
                if (uChromaOn == 1 && a > 0.001) {
                    vec3 rgb = c.rgb / a;
                    float dist = length(rgb - uChromaColor) / 1.732;
                    float thresh = 0.08 + uChromaIntensity * 0.55;
                    float keep = clamp((dist - thresh * 0.4) / max(0.01, thresh), 0.0, 1.0);
                    a *= keep;
                    c = vec4(rgb * a, a);
                }
                if (uMaskKind != 0) {
                    vec2 p = (v_canvas - uMaskCenter) * vec2(uAspect, 1.0);
                    float feather = max(0.002, uMaskFeather);
                    float m = 1.0;
                    if (uMaskKind == 1) {
                        vec2 n = vec2(sin(uMaskRot), -cos(uMaskRot));
                        float dist = abs(dot(p, n));
                        m = 1.0 - smoothstep(uMaskSize.y * 0.5 - feather,
                                             uMaskSize.y * 0.5 + feather, dist);
                    } else if (uMaskKind == 2) {
                        vec2 r = max(uMaskSize * vec2(uAspect, 1.0) * 0.5, vec2(0.001));
                        float dist = length(p / r);
                        m = 1.0 - smoothstep(1.0 - feather * 4.0, 1.0 + feather * 4.0, dist);
                    } else {
                        vec2 halfSize = uMaskSize * vec2(uAspect, 1.0) * 0.5;
                        vec2 d = abs(p) - halfSize;
                        float dist = length(max(d, vec2(0.0))) + min(max(d.x, d.y), 0.0);
                        m = 1.0 - smoothstep(-feather, feather, dist);
                    }
                    if (uMaskInvert == 1) m = 1.0 - m;
                    c *= m;
                }
                gl_FragColor = c;
            }
        """
        private const val FS_CC_FX = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uTexture;
            uniform int uKind;
            uniform float uTime;
            uniform vec2 uTexel;
            uniform vec4 uParams;
            uniform vec4 uAdjust;
            uniform vec4 uAdjust2;
            vec4 sampleAt(vec2 uv) {
                return texture2D(uTexture, clamp(uv, vec2(0.0), vec2(1.0)));
            }
            float hash(float n) {
                return fract(sin(n) * 43758.5453);
            }
            void main() {
                vec2 uv = v_uv;
                vec4 c = sampleAt(uv);
                if (uKind == 0) {
                    // Pantulan Segala Arah: lipat cermin di sumbu shift
                    // (yang bergetar lewat keyframe), dicampur sebesar
                    // range; blur melembutkan lipatan.
                    vec2 axis = vec2(uParams.x, 1.0 - uParams.y);
                    vec2 folded = axis - abs(uv - axis);
                    vec4 f = sampleAt(folded);
                    if (uParams.w > 0.01) {
                        vec2 b = uTexel * (2.0 + 10.0 * uParams.w);
                        f = (f + sampleAt(folded + b) + sampleAt(folded - b) +
                             sampleAt(folded + vec2(b.x, -b.y)) +
                             sampleAt(folded - vec2(b.x, -b.y))) * 0.2;
                    }
                    c = mix(c, f, clamp(uParams.z, 0.0, 0.85));
                } else if (uKind == 1) {
                    // Cermin: balik horizontal penuh.
                    c = sampleAt(vec2(1.0 - uv.x, uv.y));
                } else if (uKind == 2) {
                    // Kaca/Lensa Pembesar: tonjolan radial di pusat
                    // shift; intensity keyframe kecil = denyut zoom,
                    // size = radius tonjolan.
                    vec2 center = vec2(uParams.x, 1.0 - uParams.y);
                    vec2 d = uv - center;
                    float r = length(d) / (0.35 * max(uParams.w, 0.4));
                    float zoom = 1.0 + uParams.z * 0.9 * exp(-r * r * 1.5);
                    c = sampleAt(center + d / max(zoom, 0.2));
                } else if (uKind == 3) {
                    // Ritme Layar/Screen Pulse: skala zoom sudah dari
                    // waveform keyframe intensity+size (selaras beat).
                    c = sampleAt(vec2(0.5) + (uv - vec2(0.5)) / max(uParams.x, 0.5));
                } else if (uKind == 4) {
                    // Peregangan Piksel: regang sepanjang arah rotate
                    // (putaran) menjauhi jangkar shift, sebesar
                    // distortion yang sudah di-clamp.
                    vec2 anchor = vec2(uParams.x, 1.0 - uParams.y);
                    float ang = uParams.w * 6.28318;
                    vec2 dir = vec2(cos(ang), sin(ang));
                    vec2 d = uv - anchor;
                    float along = dot(d, dir);
                    vec2 stretched = uv - dir * (uParams.z * along * abs(along));
                    c = sampleAt(stretched);
                } else if (uKind == 5) {
                    // Kabur Miring/Oblique/Jitter Blur: blur searah
                    // rotate (putaran), panjang dari blur keyframe;
                    // Jitter Blur menambah goyangan per frame.
                    float b = clamp(uParams.x, 0.0, 1.2);
                    float ang = uParams.y * 6.28318;
                    vec2 dir = vec2(cos(ang), sin(ang)) *
                        uTexel * (1.0 + 14.0 * b);
                    vec2 base = uv;
                    if (uParams.z > 0.0001) {
                        float frame = floor(uTime * 30.0);
                        base += vec2(hash(frame) - 0.5,
                                     hash(frame + 57.0) - 0.5) *
                            2.0 * uParams.z;
                    }
                    vec4 sum = sampleAt(base) * 0.30;
                    sum += sampleAt(base + dir) * 0.20;
                    sum += sampleAt(base - dir) * 0.20;
                    sum += sampleAt(base + dir * 2.0) * 0.10;
                    sum += sampleAt(base - dir * 2.0) * 0.10;
                    sum += sampleAt(base + dir * 0.5) * 0.05;
                    sum += sampleAt(base - dir * 0.5) * 0.05;
                    c = mix(c, sum, clamp(b * 1.1, 0.0, 0.92));
                } else if (uKind == 6) {
                    // Ruang Berputar: pusaran halus; sudut sudah
                    // di-clamp dari rotate keyframe, radius dari size.
                    vec2 d = uv - vec2(0.5);
                    float sigma = 0.30 * max(uParams.y, 0.4);
                    float ang = uParams.x * exp(-dot(d, d) / (2.0 * sigma * sigma));
                    float ca = cos(ang);
                    float sa = sin(ang);
                    c = sampleAt(vec2(0.5) + vec2(d.x * ca - d.y * sa,
                                                  d.x * sa + d.y * ca));
                } else if (uKind == 7) {
                    // Guncang: offset acak per frame, amplitudo dari
                    // intensity, laju dari speed.
                    float frame = floor(uTime * max(uParams.y, 1.0));
                    vec2 off = vec2(hash(frame) - 0.5,
                                    hash(frame + 131.0) - 0.5) *
                        2.0 * uParams.x;
                    c = sampleAt(uv + off);
                } else if (uKind == 8) {
                    // Riak: gelombang radial; amplitudo distortion
                    // keyframe, fase/tanda dari speed.
                    vec2 d = uv - vec2(0.5);
                    float r = length(d);
                    float off = sin(r * 44.0 - uTime * uParams.y) *
                        uParams.x * exp(-r * 1.6);
                    c = sampleAt(uv + (r > 0.001 ? d / r * off : vec2(0.0)));
                } else if (uKind == 9) {
                    // Pertajam: unsharp 4-tap.
                    float k = clamp(uParams.x, 0.0, 1.0) * 0.8;
                    vec4 blur = (sampleAt(uv + vec2(uTexel.x, 0.0)) +
                                 sampleAt(uv - vec2(uTexel.x, 0.0)) +
                                 sampleAt(uv + vec2(0.0, uTexel.y)) +
                                 sampleAt(uv - vec2(0.0, uTexel.y))) * 0.25;
                    c = c + (c - blur) * k;
                } else if (uKind == 11) {
                    // Kabur Krom/Color Glitch: pisah kanal RGB +
                    // blur ringan sebesar blur keyframe.
                    vec2 shift = vec2(uParams.y, uParams.z) * 0.03 +
                        vec2(0.004 + 0.010 * uParams.x, 0.0);
                    float frame = floor(uTime * (6.0 + 24.0 * uParams.w));
                    shift.x += (hash(frame) - 0.5) * 0.008 * uParams.w;
                    vec4 cr = sampleAt(uv + shift);
                    vec4 cb = sampleAt(uv - shift);
                    c = vec4(cr.r, c.g, cb.b, c.a);
                    if (uParams.x > 0.01) {
                        vec2 dir = vec2(uTexel.x, 0.0) * (1.0 + 10.0 * uParams.x);
                        vec4 sum = c * 0.5 + sampleAt(uv + dir) * 0.25 +
                            sampleAt(uv - dir) * 0.25;
                        c = mix(c, sum, clamp(uParams.x, 0.0, 0.8));
                    }
                } else if (uKind == 10) {
                    // Color-adjust dasar (premultiplied: kerja di rgb/a).
                    float a = max(c.a, 0.001);
                    vec3 rgb = c.rgb / a;
                    rgb += uAdjust.x * 0.5;
                    rgb = (rgb - 0.5) * (1.0 + uAdjust.y) + 0.5;
                    float lum = dot(rgb, vec3(0.299, 0.587, 0.114));
                    rgb = mix(vec3(lum), rgb, 1.0 + uAdjust.z);
                    rgb.r += uAdjust.w * 0.08;
                    rgb.b -= uAdjust.w * 0.08;
                    rgb = mix(rgb, rgb * 0.85 + 0.08, clamp(uAdjust2.x, 0.0, 1.0));
                    rgb += uAdjust2.w * 0.12 * (lum - 0.5);
                    if (uAdjust2.z > 0.01) {
                        vec4 blur = (sampleAt(uv + vec2(uTexel.x, 0.0)) +
                                     sampleAt(uv - vec2(uTexel.x, 0.0)) +
                                     sampleAt(uv + vec2(0.0, uTexel.y)) +
                                     sampleAt(uv - vec2(0.0, uTexel.y))) * 0.25;
                        rgb += (rgb - blur.rgb / max(blur.a, 0.001)) *
                            clamp(uAdjust2.z, 0.0, 1.0) * 0.6;
                    }
                    float vig = clamp(uAdjust2.y, 0.0, 1.0);
                    if (vig > 0.01) {
                        float d = length(uv - vec2(0.5));
                        rgb *= 1.0 - vig * smoothstep(0.45, 0.95, d) * 0.7;
                    }
                    c = vec4(clamp(rgb, 0.0, 1.0) * a, c.a);
                }
                gl_FragColor = c;
            }
        """
        private const val FS_CC_BLEND = """
            precision mediump float;
            varying vec2 v_uv;
            uniform sampler2D uBase;
            uniform sampler2D uTop;
            uniform int uMode;
            uniform float uAlpha;
            void main() {
                vec4 base = texture2D(uBase, v_uv);
                vec4 top = texture2D(uTop, v_uv);
                float ta = clamp(top.a * uAlpha, 0.0, 1.0);
                vec3 topRgb = top.a > 0.001 ? top.rgb / top.a : vec3(0.0);
                vec3 baseRgb = base.a > 0.001 ? base.rgb / base.a : vec3(0.0);
                vec3 blended = topRgb;
                if (uMode == 1) {
                    blended = 1.0 - (1.0 - baseRgb) * (1.0 - topRgb);
                } else if (uMode == 2) {
                    blended = max(baseRgb, topRgb);
                } else if (uMode == 3) {
                    blended = baseRgb * topRgb;
                } else if (uMode == 4) {
                    blended = mix(2.0 * baseRgb * topRgb,
                                  1.0 - 2.0 * (1.0 - baseRgb) * (1.0 - topRgb),
                                  step(0.5, baseRgb));
                } else if (uMode == 5) {
                    blended = min(baseRgb, topRgb);
                }
                vec3 outRgb = mix(baseRgb, blended, ta);
                float outA = max(base.a, ta);
                gl_FragColor = vec4(outRgb * outA, outA);
            }
        """
    }
}
