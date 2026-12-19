package id.meowku.meowkit.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import id.meowku.meowkit.data.TemplateItem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Sesi render satu template + foto user yang sudah terisi.
 * Preview editor dan export memakai sesi (dan jalur render) yang sama,
 * jadi yang dilihat di preview adalah yang diexport.
 *
 * Semua kerja GL berjalan di satu thread khusus sesi ini.
 * Slot yang belum terisi memakai gambar penanda "Foto n" supaya preview
 * tetap bisa jalan; export tetap mewajibkan semua slot terisi.
 */
class RenderSession private constructor(
    val item: TemplateItem,
    val plan: RenderPlan,
    val photoUris: List<Uri?>,
    private val photos: List<Bitmap>,
    private val assetBitmaps: Map<String, Bitmap>,
    private val tracks: FloatArray?,
    shaderSources: Map<String, String>,
    liveText: LiveTextData? = null,
    val notes: List<String>
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "meowkit-render").apply { isDaemon = true }
    }
    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val engine = GlEngine(shaderSources, liveText)
    private val simpleDrawer: SimpleFrameDrawer? =
        if (plan is SimplePlan) SimpleFrameDrawer(plan, photos) else null

    val missingSlots: List<Int> =
        photoUris.indices.filter { photoUris[it] == null }
    val allSlotsFilled: Boolean get() = missingSlots.isEmpty()

    /** Catatan shader yang gagal jalan di HP ini (diisi saat render). */
    fun runtimeNotes(): List<String> {
        if (engine.failedShaders.isEmpty()) return emptyList()
        val names = engine.failedShaders
            .map { prettyEffectName(it.substringBefore("__")) }
            .distinct()
        return listOf(
            "Efek berikut tidak bisa jalan di HP ini dan dilewati: " +
                names.joinToString(", ") + "."
        )
    }

    /** Render satu frame preview (resolusi lebih rendah, komposisi sama). */
    suspend fun renderPreviewFrame(timeUs: Long): Bitmap = withContext(dispatcher) {
        val (w, h) = previewSize(plan.width, plan.height)
        renderFrameBitmap(timeUs, w, h)
    }

    /** Render satu frame ke bitmap pada ukuran tertentu. Thread GL sesi. */
    fun renderFrameBitmap(timeUs: Long, width: Int, height: Int): Bitmap {
        return when (val p = plan) {
            is SimplePlan -> {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                simpleDrawer!!.draw(Canvas(bitmap), width, height, timeUs)
                bitmap
            }
            is AmPlan -> {
                engine.init()
                engine.makeCurrentPbuffer()
                val frame = sceneFrameAt(timeUs, p.fps, p.frames)
                val od = p.root.overdrawAt(frame, tracks)
                val comp = engine.renderScene(
                    p.root, frame, width, height, photos, assetBitmaps, tracks
                )
                try {
                    engine.readBitmap(comp, width, height, od)
                } finally {
                    engine.releaseTarget(comp)
                }
            }
        }
    }

    /**
     * Render satu frame AM dan gambar langsung ke surface encoder.
     * Harus dipanggil dari [dispatcher] (thread GL sesi).
     */
    fun renderFrameToSurface(
        timeUs: Long,
        surface: android.view.Surface,
        width: Int,
        height: Int,
        presentationTimeNs: Long
    ) {
        when (val p = plan) {
            is AmPlan -> {
                engine.init()
                engine.makeCurrentPbuffer()
                val frame = sceneFrameAt(timeUs, p.fps, p.frames)
                val od = p.root.overdrawAt(frame, tracks)
                val comp = engine.renderScene(
                    p.root, frame, width, height, photos, assetBitmaps, tracks
                )
                try {
                    engine.blitToSurface(comp, surface, width, height, od, presentationTimeNs)
                } finally {
                    engine.releaseTarget(comp)
                }
            }
            is SimplePlan -> {
                engine.init()
                engine.makeCurrentPbuffer()
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    simpleDrawer!!.draw(Canvas(bitmap), width, height, timeUs)
                    val target = engine.uploadBitmap(bitmap)
                    try {
                        engine.blitToSurface(
                            target, surface, width, height, 0f, presentationTimeNs
                        )
                    } finally {
                        engine.releaseTarget(target)
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    fun releaseEncoderSurface() {
        try {
            engine.releaseSurface()
        } catch (e: Exception) {
            // Abaikan saat cleanup.
        }
    }

    suspend fun release() {
        withContext(dispatcher) {
            try {
                engine.release()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
            simpleDrawer?.release()
            for (bmp in photos) if (!bmp.isRecycled) bmp.recycle()
            for ((_, bmp) in assetBitmaps) if (!bmp.isRecycled) bmp.recycle()
        }
        executor.shutdown()
    }

    companion object {
        // Cache data template per id: ganti foto tidak perlu unduh ulang
        // tracks/shader/aset. Bitmap aset tetap di-decode per sesi karena
        // bitmap sesi lama di-recycle saat sesi ditutup.
        private class TemplateData(
            val tracks: FloatArray?,
            val shaderSources: Map<String, String>,
            val assetBytes: Map<String, ByteArray>,
            val liveText: LiveTextData?,
            val notes: List<String>
        )

        private val dataCache = mutableMapOf<String, TemplateData>()

        /**
         * Siapkan sesi: unduh tracks + shader efek + aset gambar template,
         * decode foto user (slot kosong -> penanda). Kegagalan unduh data
         * gerakan menurunkan mode ke sederhana dengan catatan jujur.
         */
        suspend fun prepare(
            context: Context,
            item: TemplateItem,
            plan: RenderPlan,
            photoUris: List<Uri?>
        ): RenderSession = withContext(Dispatchers.Default) {
            val notes = mutableListOf<String>()
            val photos = photoUris.mapIndexed { index, uri ->
                if (uri == null) {
                    placeholderBitmap(index)
                } else {
                    try {
                        VideoExporter.decodePhoto(context, uri)
                    } catch (e: Exception) {
                        notes += "Foto ${index + 1} tidak bisa dibaca, " +
                            "ditampilkan sebagai penanda."
                        placeholderBitmap(index)
                    }
                }
            }

            var effectivePlan = plan
            var tracks: FloatArray? = null
            var shaderSources: Map<String, String> = emptyMap()
            var liveText: LiveTextData? = null
            val assetBitmaps = mutableMapOf<String, Bitmap>()
            if (plan is AmPlan) {
                try {
                    val cached = synchronized(dataCache) { dataCache[item.id] }
                    val data = if (cached != null) {
                        cached
                    } else {
                        val dataNotes = mutableListOf<String>()
                        var downloadedTracks: FloatArray? = null
                        val needsTracks = plan.root.layers.any { it.needsTracks } ||
                            plan.root.overdraw?.needsTracks == true
                        if (needsTracks && plan.tracksFile != null) {
                            downloadedTracks =
                                TemplateJob.downloadTracks(item.id, plan.tracksFile)
                        }
                        val downloadedShaders =
                            TemplateJob.downloadShaders(item.id, plan.shaderFiles)
                        if ((plan.shaderFiles.keys - downloadedShaders.keys).isNotEmpty()) {
                            dataNotes += "Sebagian file efek gagal diunduh, " +
                                "efek itu dilewati saat render."
                        }
                        val assetBytes = mutableMapOf<String, ByteArray>()
                        for (file in TemplateJob.collectAssetFiles(plan.root)) {
                            try {
                                assetBytes[file] = TemplateJob.downloadBytes(
                                    TemplateJob.amAssetUrl(item.id, file)
                                )
                            } catch (e: Exception) {
                                dataNotes +=
                                    "Satu gambar bawaan template gagal diunduh dan dilewati."
                            }
                        }
                        // Glyph teks asli template (liveText). Gagal unduh
                        // bukan fatal: teks digambar ulang sebagai fallback.
                        var downloadedLiveText: LiveTextData? = null
                        if (plan.liveTextFile != null) {
                            try {
                                downloadedLiveText = LiveTextData.parse(
                                    TemplateJob.downloadBytes(
                                        TemplateJob.amAssetUrl(item.id, plan.liveTextFile)
                                    )
                                )
                            } catch (e: Exception) {
                                dataNotes += "Data teks asli template gagal " +
                                    "diunduh, teks digambar ulang."
                            }
                        }
                        TemplateData(
                            downloadedTracks, downloadedShaders, assetBytes,
                            downloadedLiveText, dataNotes
                        ).also { synchronized(dataCache) { dataCache[item.id] = it } }
                    }
                    tracks = data.tracks
                    shaderSources = data.shaderSources
                    liveText = data.liveText
                    notes += data.notes
                    for ((file, bytes) in data.assetBytes) {
                        VideoExporter.decodeBytes(bytes)?.let { assetBitmaps[file] = it }
                    }
                } catch (e: Exception) {
                    notes += "Data gerakan template gagal diunduh, dipakai mode sederhana."
                    effectivePlan = SimplePlan(
                        durationS = plan.durationS, width = plan.width, height = plan.height,
                        slotCount = plan.slotCount, audioUrl = plan.audioUrl,
                        audioStartS = plan.audioStartS, audioTimelineStartS = plan.audioTimelineStartS,
                        unsupported = plan.unsupported,
                        slotStartsUs = plan.slotStartsUs,
                        reason = "Data gerakan template gagal diunduh."
                    )
                }
            }
            RenderSession(
                item = item,
                plan = effectivePlan,
                photoUris = photoUris,
                photos = photos,
                assetBitmaps = assetBitmaps,
                tracks = tracks,
                shaderSources = shaderSources,
                liveText = liveText,
                notes = notes
            )
        }

        private fun placeholderBitmap(index: Int): Bitmap {
            val bitmap = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(38, 38, 46))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = 64f
                isFakeBoldText = true
            }
            canvas.drawText("Foto ${index + 1}", 270f, 470f, paint)
            paint.textSize = 34f
            paint.isFakeBoldText = false
            paint.color = Color.rgb(180, 180, 190)
            canvas.drawText("belum dipilih", 270f, 530f, paint)
            return bitmap
        }
    }
}
