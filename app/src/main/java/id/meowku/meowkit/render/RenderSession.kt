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
import android.media.MediaMetadataRetriever
import java.io.File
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
    typefaces: Map<String, android.graphics.Typeface> = emptyMap(),
    val notes: List<String>,
    private val videoFiles: Map<String, File> = emptyMap()
) {
    // Frame video bawaan template, di-cache per file+waktu.
    private val retrievers = mutableMapOf<String, MediaMetadataRetriever>()
    private val videoFrameCache = mutableMapOf<String, Bitmap>()

    private fun videoFrame(file: String, ms: Int): Bitmap? {
        val key = "$file@$ms"
        videoFrameCache[key]?.let { if (!it.isRecycled) return it }
        val local = videoFiles[file] ?: return null
        return try {
            val retriever = retrievers.getOrPut(file) {
                MediaMetadataRetriever().apply {
                    setDataSource(local.absolutePath)
                }
            }
            val frame = retriever.getFrameAtTime(
                ms * 1000L, MediaMetadataRetriever.OPTION_CLOSEST
            ) ?: return null
            if (videoFrameCache.size > 48) {
                for ((_, bmp) in videoFrameCache) {
                    if (!bmp.isRecycled) bmp.recycle()
                }
                videoFrameCache.clear()
            }
            videoFrameCache[key] = frame
            frame
        } catch (e: Exception) {
            null
        }
    }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "meowkit-render").apply { isDaemon = true }
    }
    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()
    private val engine = GlEngine(shaderSources, liveText, typefaces) { file, ms ->
        videoFrame(file, ms)
    }
    private val simpleDrawer: SimpleFrameDrawer? =
        if (plan is SimplePlan) SimpleFrameDrawer(plan, photos) else null

    val missingSlots: List<Int> =
        photoUris.indices.filter { photoUris[it] == null }
    val allSlotsFilled: Boolean get() = missingSlots.isEmpty()

    /** Catatan shader yang gagal jalan di HP ini (diisi saat render). */
    fun runtimeNotes(): List<String> {
        if (engine.failedShaders.isEmpty()) return emptyList()
        val notes = mutableListOf<String>()
        val names = engine.failedShaders
            .filter { !it.startsWith("cc:") }
            .map { prettyEffectName(it.substringBefore("__")) }
            .distinct()
        if (names.isNotEmpty()) {
            notes += "Efek berikut tidak bisa jalan di HP ini dan dilewati: " +
                names.joinToString(", ") + "."
        }
        if (engine.failedShaders.any { it.startsWith("cc:") }) {
            notes += "Sebagian shader pendekatan CapCut tidak bisa jalan " +
                "di HP ini dan dilewati."
        }
        return notes
    }

    /** Kompilasi shader saat loading, di thread GL sesi. */
    suspend fun warmUp() {
        withContext(dispatcher) {
            try {
                engine.warmUpPrograms()
            } catch (e: Exception) {
                // Warm-up gagal tidak menggagalkan sesi; shader yang
                // gagal tercatat dan efeknya dilewati saat render.
            }
        }
    }

    /**
     * Render frame preview LANGSUNG ke surface TextureView editor:
     * tanpa glReadPixels, bitmap baru, dan upload ulang ke Compose
     * tiap frame (biaya besar v0.6.5 di PowerVR). Jalur scene sama
     * persis dengan export, hanya tujuan blit-nya beda.
     */
    suspend fun renderPreviewToSurface(
        timeUs: Long,
        surface: android.view.Surface,
        longSide: Int = PREVIEW_LONG_SIDES.first()
    ) {
        withContext(dispatcher) {
            val (w, h) = previewSizeForLongSide(plan.width, plan.height, longSide)
            renderFrameToSurface(timeUs, surface, w, h, 0L)
        }
    }

    /**
     * Render satu frame preview ke bitmap (fallback bila surface
     * editor belum siap) pada sisi panjang adaptif 540/360/270 (v0.6.5).
     */
    suspend fun renderPreviewFrame(
        timeUs: Long,
        longSide: Int = PREVIEW_LONG_SIDES.first()
    ): Bitmap = withContext(dispatcher) {
        val (w, h) = previewSizeForLongSide(plan.width, plan.height, longSide)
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
            is CapCutPlan -> {
                engine.init()
                engine.makeCurrentPbuffer()
                val comp = engine.renderCapCut(
                    p, timeUs, width, height, photos, assetBitmaps
                )
                try {
                    engine.readBitmap(comp, width, height, 0f)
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
            is CapCutPlan -> {
                engine.init()
                engine.makeCurrentPbuffer()
                val comp = engine.renderCapCut(
                    p, timeUs, width, height, photos, assetBitmaps
                )
                try {
                    engine.blitToSurface(
                        comp, surface, width, height, 0f, presentationTimeNs
                    )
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
            for ((_, bmp) in videoFrameCache) if (!bmp.isRecycled) bmp.recycle()
            videoFrameCache.clear()
            for ((_, r) in retrievers) try { r.release() } catch (e: Exception) {}
            retrievers.clear()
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
            val typefaces: Map<String, android.graphics.Typeface>,
            val notes: List<String>
        )

        private val dataCache = mutableMapOf<String, TemplateData>()

        // Cache byte overlay CapCut per template id.
        private val capCutCache = mutableMapOf<String, Map<String, ByteArray>>()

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
            var typefaces: Map<String, android.graphics.Typeface> = emptyMap()
            val assetBitmaps = mutableMapOf<String, Bitmap>()
            val videoFiles = mutableMapOf<String, File>()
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
                            // Retry: tracks gagal = mode sederhana
                            // tanpa teks/efek, jangan menyerah sekali.
                            var lastError: Exception? = null
                            var attempt = 0
                            while (downloadedTracks == null && attempt < 3) {
                                attempt++
                                try {
                                    downloadedTracks = TemplateJob
                                        .downloadTracks(
                                            item.id, plan.tracksFile, plan.assetSig
                                        )
                                } catch (e: Exception) {
                                    lastError = e
                                }
                            }
                            if (downloadedTracks == null) {
                                throw lastError
                                    ?: IllegalStateException("tracks gagal")
                            }
                        }
                        // Glyph teks asli template (liveText) diunduh
                        // DULUAN dan dicoba ulang sampai 3x (v0.6.7).
                        // Dulu ia unduhan terakhir tanpa retry dan
                        // kegagalannya ikut ter-cache selamanya dalam
                        // proses: layer teks per-huruf (parts) tidak
                        // punya teks fallback, jadi teks hilang total
                        // dan teks lain jatuh ke font bawaan yang
                        // terasa aneh (keluhan user 20 Des 2026,
                        // template 59). Sekarang kegagalan dilabeli
                        // jelas dan tidak di-cache, membuka lagi
                        // template ini mencoba unduh ulang.
                        var downloadedLiveText: LiveTextData? = null
                        val textProgramKeys =
                            TemplateJob.collectTextProgramKeys(plan.root)
                        if (plan.liveTextFile != null) {
                            var attempt = 0
                            while (downloadedLiveText == null && attempt < 3) {
                                attempt++
                                try {
                                    downloadedLiveText = LiveTextData.parse(
                                        TemplateJob.downloadBytes(
                                            TemplateJob.amAssetUrl(
                                                item.id, plan.liveTextFile,
                                                plan.assetSig
                                            )
                                        )
                                    )
                                } catch (e: Exception) {
                                    downloadedLiveText = null
                                }
                            }
                            if (downloadedLiveText == null &&
                                TemplateJob.hasTextLayers(plan.root)
                            ) {
                                dataNotes += "Data font/glyph teks asli " +
                                    "gagal diunduh (3x coba): teks " +
                                    "per-huruf bisa hilang dan teks lain " +
                                    "digambar font bawaan. Tutup lalu " +
                                    "buka lagi template ini untuk mencoba " +
                                    "unduh ulang."
                            }
                        } else if (textProgramKeys.isNotEmpty()) {
                            dataNotes += "Template ini tidak membawa " +
                                "data glyph teks asli: teks digambar " +
                                "font bawaan, bisa terasa beda dari " +
                                "preview-nya."
                        }
                        val missingPrograms = textProgramKeys.filter {
                            downloadedLiveText?.hasProgram(it) != true
                        }
                        if (downloadedLiveText != null &&
                            missingPrograms.isNotEmpty()
                        ) {
                            dataNotes += "Sebagian glyph teks template " +
                                "tidak ada di data teksnya " +
                                "(${missingPrograms.size} dari " +
                                "${textProgramKeys.size} program): teks " +
                                "itu digambar font bawaan atau hilang."
                        }
                        // Font asli per font_key (riset loading
                        // 20 Des 2026: /api/t/{id}/font/{key},
                        // immutable 1 tahun). Hanya diunduh bila
                        // glyph tidak lengkap, karena glyph asli
                        // sudah font yang benar; font jadi fallback
                        // yang benar, bukan font bawaan aneh.
                        // Cache disk per font_key, LRU ~100 MB.
                        val downloadedTypefaces =
                            mutableMapOf<String, android.graphics.Typeface>()
                        val fontKeys = TemplateJob.collectFontKeys(plan.root)
                        if (fontKeys.isNotEmpty() &&
                            (downloadedLiveText == null ||
                                missingPrograms.isNotEmpty())
                        ) {
                            for (key in fontKeys) {
                                val face = loadTemplateFont(
                                    context, item.id, key, plan.assetSig
                                )
                                if (face != null) {
                                    downloadedTypefaces[key] = face
                                }
                            }
                            if (downloadedTypefaces.size < fontKeys.size) {
                                dataNotes += "Sebagian font asli teks " +
                                    "gagal diunduh, teks itu digambar " +
                                    "font bawaan."
                            }
                        }
                        val downloadedShaders =
                            TemplateJob.downloadShaders(
                                item.id, plan.shaderFiles, plan.assetSig
                            )
                        if ((plan.shaderFiles.keys - downloadedShaders.keys).isNotEmpty()) {
                            dataNotes += "Sebagian file efek gagal diunduh, " +
                                "efek itu dilewati saat render."
                        }
                        val assetBytes = mutableMapOf<String, ByteArray>()
                        for (file in TemplateJob.collectAssetFiles(plan.root)) {
                            try {
                                assetBytes[file] = TemplateJob.downloadBytes(
                                    TemplateJob.amAssetUrl(
                                        item.id, file, plan.assetSig
                                    )
                                )
                            } catch (e: Exception) {
                                dataNotes +=
                                    "Satu gambar bawaan template gagal diunduh dan dilewati."
                            }
                        }
                        // Hanya data LENGKAP yang di-cache. Data yang
                        // kurang (glyph/shader/aset gagal unduh) tidak
                        // disimpan, supaya sesi berikutnya mencoba
                        // lagi alih-alih memakai kegagalan lama
                        // selamanya dalam proses yang sama.
                        val complete = dataNotes.isEmpty()
                        TemplateData(
                            downloadedTracks, downloadedShaders, assetBytes,
                            downloadedLiveText, downloadedTypefaces, dataNotes
                        ).also {
                            if (complete) {
                                synchronized(dataCache) { dataCache[item.id] = it }
                            }
                        }
                    }
                    tracks = data.tracks
                    shaderSources = data.shaderSources
                    liveText = data.liveText
                    typefaces = data.typefaces
                    notes += data.notes
                    for ((file, bytes) in data.assetBytes) {
                        val decoded = VideoExporter.decodeBytes(bytes)
                        if (decoded != null) {
                            assetBitmaps[file] = decoded
                        } else {
                            // Bukan gambar: video bawaan template. Simpan
                            // ke cache supaya frame-nya bisa diambil
                            // per waktu render (timesMs dari job).
                            try {
                                val dir = File(context.cacheDir, "template-video")
                                    .apply { mkdirs() }
                                val local = File(
                                    dir,
                                    item.id + "-" +
                                        file.replace(Regex("[^A-Za-z0-9._-]"), "_")
                                )
                                if (!local.exists() || local.length() != bytes.size.toLong()) {
                                    local.writeBytes(bytes)
                                }
                                videoFiles[file] = local
                            } catch (e: Exception) {
                                notes += "Video bawaan template tidak bisa " +
                                    "disiapkan dan dilewati."
                            }
                        }
                    }
                } catch (e: Exception) {
                    notes += "Data gerakan template gagal diunduh, dipakai mode sederhana."
                    effectivePlan = SimplePlan(
                        durationS = plan.durationS, width = plan.width, height = plan.height,
                        slotCount = plan.slotCount, audioUrl = plan.audioUrl,
                        audioStartS = plan.audioStartS, audioTimelineStartS = plan.audioTimelineStartS,
                        unsupported = plan.unsupported,
                        slotStartsUs = plan.slotStartsUs,
                        reason = "Data gerakan template gagal diunduh.",
                        assetSig = plan.assetSig
                    )
                }
            }
            if (plan is CapCutPlan) {
                // Overlay foto/video bawaan CapCut: unduh sekali per
                // template (cache byte), decode per sesi. Gagal unduh
                // hanya menghilangkan overlay itu, bukan seluruh mode.
                try {
                    val cached = synchronized(capCutCache) { capCutCache[item.id] }
                    val assetBytes = cached ?: run {
                        val downloaded = mutableMapOf<String, ByteArray>()
                        for ((materialId, url) in plan.assetUrls) {
                            try {
                                downloaded[materialId] =
                                    TemplateJob.downloadBytes(url)
                            } catch (e: Exception) {
                                notes += "Satu overlay bawaan template " +
                                    "gagal diunduh dan dilewati."
                            }
                        }
                        downloaded.also {
                            synchronized(capCutCache) { capCutCache[item.id] = it }
                        }
                    }
                    for ((materialId, bytes) in assetBytes) {
                        if (materialId in plan.videoAssetIds) {
                            try {
                                val dir = File(context.cacheDir, "template-video")
                                    .apply { mkdirs() }
                                val local = File(
                                    dir,
                                    item.id + "-cc-" + materialId.replace(
                                        Regex("[^A-Za-z0-9._-]"), "_"
                                    )
                                )
                                if (!local.exists() ||
                                    local.length() != bytes.size.toLong()
                                ) {
                                    local.writeBytes(bytes)
                                }
                                videoFiles[materialId] = local
                            } catch (e: Exception) {
                                notes += "Video overlay template tidak " +
                                    "bisa disiapkan dan dilewati."
                            }
                        } else {
                            val decoded = VideoExporter.decodeBytes(bytes)
                            if (decoded != null) {
                                assetBitmaps[materialId] = decoded
                            } else {
                                notes += "Satu gambar overlay template " +
                                    "tidak bisa dibaca dan dilewati."
                            }
                        }
                    }
                } catch (e: Exception) {
                    notes += "Overlay bawaan template gagal diunduh, " +
                        "foto tetap mengikuti gerakan template."
                }
            }
            val session = RenderSession(
                item = item,
                plan = effectivePlan,
                photoUris = photoUris,
                photos = photos,
                assetBitmaps = assetBitmaps,
                tracks = tracks,
                shaderSources = shaderSources,
                liveText = liveText,
                typefaces = typefaces,
                notes = notes,
                videoFiles = videoFiles
            )
            // Shader dikompilasi sekarang (loading), bukan menyentak
            // di tengah preview jalan.
            session.warmUp()
            session
        }

        /**
         * Font asli template dari cache disk per font_key; unduh
         * sekali (immutable), pakai ulang antar template/sesi.
         * Cache dibatasi ~100 MB, file terlama dibuang dulu (LRU
         * kasar dari waktu modifikasi/akses terakhir).
         */
        private suspend fun loadTemplateFont(
            context: Context,
            templateId: String,
            fontKey: String,
            assetSig: String = ""
        ): android.graphics.Typeface? = withContext(Dispatchers.IO) {
            try {
                val dir = File(context.cacheDir, "template-fonts")
                    .apply { mkdirs() }
                val safe = fontKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val file = File(dir, "$safe.font")
                if (!file.exists() || file.length() == 0L) {
                    val sig = if (assetSig.isNotBlank()) {
                        "?s=${android.net.Uri.encode(assetSig)}"
                    } else {
                        ""
                    }
                    val bytes = TemplateJob.downloadBytes(
                        "${id.meowku.meowkit.data.TemplateItem.BASE}" +
                            "/api/t/$templateId/font/$fontKey$sig"
                    )
                    if (bytes.isEmpty()) return@withContext null
                    val tmp = File(dir, "$safe.tmp")
                    tmp.writeBytes(bytes)
                    tmp.renameTo(file)
                }
                file.setLastModified(System.currentTimeMillis())
                pruneFontCache(dir)
                android.graphics.Typeface.createFromFile(file)
            } catch (e: Exception) {
                null
            }
        }

        private fun pruneFontCache(dir: File) {
            try {
                val files = dir.listFiles()?.filter { it.isFile }
                    ?.sortedBy { it.lastModified() } ?: return
                var total = files.sumOf { it.length() }
                val cap = 100L * 1024 * 1024
                for (file in files) {
                    if (total <= cap) break
                    total -= file.length()
                    file.delete()
                }
            } catch (e: Exception) {
                // Prune gagal bukan alasan sesi gagal.
            }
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
