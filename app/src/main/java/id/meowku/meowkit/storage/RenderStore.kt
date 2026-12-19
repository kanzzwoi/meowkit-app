package id.meowku.meowkit.storage

import android.content.Context
import android.net.Uri
import id.meowku.meowkit.data.TemplateItem
import id.meowku.meowkit.render.ExportSettings
import id.meowku.meowkit.render.RenderStatus
import id.meowku.meowkit.render.isStorageExpired
import id.meowku.meowkit.render.reconciledStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Satu pekerjaan render yang persisten di Storage.
 * Foto sumber disalin ke penyimpanan internal saat masuk antrean,
 * jadi render latar belakang + coba lagi tidak bergantung pada izin
 * URI foto galeri yang bisa hilang saat proses dibunuh.
 */
data class RenderJobRecord(
    val id: String,
    val templateId: String,
    val title: String,
    val app: String,
    val ratio: String,
    val width: Int,
    val height: Int,
    val durationS: Double,
    val slots: Int,
    val tier: String,
    val photoPaths: List<String>,
    val settingsLabel: String,
    val maxLongSide: Int,
    val maxShortSide: Int,
    val fps: Int,
    val bitrateScale: Double,
    val status: RenderStatus,
    val progress: Int = 0,
    val stage: String = "",
    val createdAtMs: Long,
    val finishedAtMs: Long = 0L,
    val outputPath: String = "",
    val thumbPath: String = "",
    val sizeBytes: Long = 0L,
    val audioIncluded: Boolean = false,
    val notes: List<String> = emptyList(),
    val error: String = ""
) {
    fun toTemplateItem(): TemplateItem = TemplateItem(
        id = templateId, title = title, app = app, ratio = ratio,
        width = width, height = height, durationS = durationS,
        slots = slots, tier = tier
    )

    fun toSettings(): ExportSettings = ExportSettings(
        label = settingsLabel, maxLongSide = maxLongSide,
        maxShortSide = maxShortSide, fps = fps, bitrateScale = bitrateScale
    )
}

/**
 * Penyimpanan persisten antrean + hasil render (file JSON atomik di
 * filesDir/storage). Satu sumber kebenaran untuk UI Storage, service
 * latar belakang, dan rekonsiliasi setelah proses dibunuh.
 */
object RenderStore {
    private var appContext: Context? = null
    private val lock = Any()
    private val _jobs = MutableStateFlow<List<RenderJobRecord>>(emptyList())
    val jobs: StateFlow<List<RenderJobRecord>> = _jobs

    /** Id render yang sedang dipegang proses ini (maks 1). */
    @Volatile
    var activeJobId: String? = null
        private set

    fun setActiveJobId(id: String?) {
        activeJobId = id
    }

    private fun dir(context: Context): File =
        File(context.filesDir, "storage").apply { mkdirs() }

    fun videosDir(context: Context): File =
        File(dir(context), "videos").apply { mkdirs() }

    fun thumbsDir(context: Context): File =
        File(dir(context), "thumbs").apply { mkdirs() }

    fun inputsDir(context: Context, jobId: String): File =
        File(File(dir(context), "inputs"), jobId).apply { mkdirs() }

    private fun storeFile(context: Context): File = File(dir(context), "jobs.json")

    /** Muat dari disk (sekali per proses) + rekonsiliasi + hapus kedaluwarsa. */
    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext
            _jobs.value = readFromDisk(context)
        }
        reconcileAndCleanup(context)
    }

    private fun readFromDisk(context: Context): List<RenderJobRecord> {
        val file = storeFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { parse(it) }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun persistLocked() {
        val context = appContext ?: return
        val arr = JSONArray()
        for (job in _jobs.value) arr.put(serialize(job))
        val file = storeFile(context)
        val tmp = File(file.parentFile, "jobs.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }

    private fun update(transform: (List<RenderJobRecord>) -> List<RenderJobRecord>) {
        synchronized(lock) {
            _jobs.value = transform(_jobs.value)
            persistLocked()
        }
    }

    /**
     * Masukkan export ke antrean Storage. Foto disalin ke internal;
     * gagal salin = gagal jujur, tidak ada antrean setengah jadi.
     */
    fun enqueue(
        context: Context,
        item: TemplateItem,
        photos: List<Uri?>,
        settings: ExportSettings
    ): RenderJobRecord {
        init(context)
        val id = UUID.randomUUID().toString()
        val inputDir = inputsDir(context, id)
        val paths = mutableListOf<String>()
        try {
            photos.forEachIndexed { index, uri ->
                require(uri != null) { "Slot foto ${index + 1} masih kosong." }
                val dest = File(inputDir, "photo-$index")
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException(
                        "Foto ${index + 1} tidak bisa dibaca lagi. Pilih ulang fotonya ya."
                    )
                input.use { stream ->
                    dest.outputStream().use { out -> stream.copyTo(out) }
                }
                require(dest.length() > 0L) {
                    "Foto ${index + 1} kosong / tidak bisa dibaca. Pilih ulang fotonya ya."
                }
                paths += dest.absolutePath
            }
        } catch (e: Exception) {
            inputDir.deleteRecursively()
            throw e
        }
        val record = RenderJobRecord(
            id = id,
            templateId = item.id, title = item.title, app = item.app,
            ratio = item.ratio, width = item.width, height = item.height,
            durationS = item.durationS, slots = item.slots, tier = item.tier,
            photoPaths = paths,
            settingsLabel = settings.label,
            maxLongSide = settings.maxLongSide,
            maxShortSide = settings.maxShortSide,
            fps = settings.fps, bitrateScale = settings.bitrateScale,
            status = RenderStatus.QUEUED,
            stage = "Menunggu antrean…",
            createdAtMs = System.currentTimeMillis()
        )
        update { it + record }
        return record
    }

    fun job(id: String): RenderJobRecord? = _jobs.value.firstOrNull { it.id == id }

    fun markRunning(id: String) {
        setActiveJobId(id)
        update { list ->
            list.map {
                if (it.id == id) it.copy(
                    status = RenderStatus.RUNNING, progress = 0,
                    stage = "Memulai render…", error = ""
                ) else it
            }
        }
    }

    fun updateProgress(id: String, progress: Int, stage: String) {
        // Progres tidak ditulis ke disk tiap persen (boros I/O);
        // status RUNNING persisten sudah cukup untuk rekonsiliasi.
        synchronized(lock) {
            _jobs.value = _jobs.value.map {
                if (it.id == id) it.copy(
                    progress = progress.coerceIn(0, 100), stage = stage
                ) else it
            }
        }
    }

    fun markDone(
        id: String,
        outputPath: String,
        thumbPath: String,
        sizeBytes: Long,
        audioIncluded: Boolean,
        notes: List<String>
    ) {
        if (activeJobId == id) setActiveJobId(null)
        update { list ->
            list.map {
                if (it.id == id) it.copy(
                    status = RenderStatus.DONE, progress = 100,
                    stage = "Selesai", finishedAtMs = System.currentTimeMillis(),
                    outputPath = outputPath, thumbPath = thumbPath,
                    sizeBytes = sizeBytes, audioIncluded = audioIncluded,
                    notes = notes, error = ""
                ) else it
            }
        }
    }

    fun markFailed(id: String, message: String, interrupted: Boolean = false) {
        if (activeJobId == id) setActiveJobId(null)
        update { list ->
            list.map {
                if (it.id == id) it.copy(
                    status = if (interrupted) RenderStatus.INTERRUPTED
                    else RenderStatus.FAILED,
                    stage = if (interrupted) "Terhenti" else "Gagal",
                    finishedAtMs = System.currentTimeMillis(),
                    error = message
                ) else it
            }
        }
    }

    /** Coba lagi: kembali ke antrean FIFO dengan parameter tersimpan. */
    fun retry(context: Context, id: String): String? {
        init(context)
        val job = job(id) ?: return "Item tidak ditemukan."
        val missing = job.photoPaths.withIndex()
            .firstOrNull { (_, path) -> !File(path).exists() || File(path).length() == 0L }
        if (missing != null) {
            return "Foto sumber slot ${missing.index + 1} sudah tidak tersedia " +
                "di penyimpanan aplikasi, jadi render tidak bisa diulang otomatis. " +
                "Buka templatenya dan export lagi dengan foto baru ya."
        }
        // Hasil parsial lama dibuang supaya tidak dobel / menyesatkan.
        if (job.outputPath.isNotBlank()) File(job.outputPath).delete()
        update { list ->
            list.map {
                if (it.id == id) it.copy(
                    status = RenderStatus.QUEUED, progress = 0,
                    stage = "Menunggu antrean…", error = "",
                    finishedAtMs = 0L, outputPath = "", sizeBytes = 0L,
                    createdAtMs = System.currentTimeMillis()
                ) else it
            }
        }
        return null
    }

    /** Hapus item + file video/thumbnail/foto sumbernya. */
    fun delete(context: Context, id: String) {
        init(context)
        val job = job(id) ?: return
        if (job.outputPath.isNotBlank()) File(job.outputPath).delete()
        if (job.thumbPath.isNotBlank()) File(job.thumbPath).delete()
        inputsDir(context, id).deleteRecursively()
        update { list -> list.filter { it.id != id } }
    }

    /**
     * Saat aplikasi/service dibuka: RUNNING yang tidak dipegang proses
     * ini = terhenti (dibunuh sistem/baterai/force stop); DONE lewat
     * 24 jam dari selesai dihapus otomatis beserta filenya.
     */
    fun reconcileAndCleanup(context: Context) {
        init(context)
        val now = System.currentTimeMillis()
        val expired = mutableListOf<RenderJobRecord>()
        update { list ->
            list.mapNotNull { job ->
                when {
                    job.status == RenderStatus.DONE &&
                        isStorageExpired(job.finishedAtMs, now) -> {
                        expired += job
                        null
                    }
                    else -> job.copy(
                        status = reconciledStatus(
                            job.status, heldByThisProcess = activeJobId == job.id
                        ),
                        stage = if (job.status == RenderStatus.RUNNING &&
                            activeJobId != job.id
                        ) {
                            "Terhenti"
                        } else {
                            job.stage
                        },
                        error = if (job.status == RenderStatus.RUNNING &&
                            activeJobId != job.id && job.error.isBlank()
                        ) {
                            "Render terhenti sebelum selesai (aplikasi ditutup sistem, " +
                                "hemat baterai, atau force stop). Ketuk Coba lagi untuk mengulang."
                        } else {
                            job.error
                        },
                        finishedAtMs = if (job.status == RenderStatus.RUNNING &&
                            activeJobId != job.id && job.finishedAtMs == 0L
                        ) {
                            now
                        } else {
                            job.finishedAtMs
                        }
                    )
                }
            }
        }
        for (job in expired) {
            if (job.outputPath.isNotBlank()) File(job.outputPath).delete()
            if (job.thumbPath.isNotBlank()) File(job.thumbPath).delete()
            inputsDir(context, job.id).deleteRecursively()
        }
    }

    /** Waktu kedaluwarsa DONE terdekat untuk alarm pembersihan, null bila tidak ada. */
    fun nextExpiryMs(): Long? = _jobs.value
        .filter { it.status == RenderStatus.DONE && it.finishedAtMs > 0 }
        .minOfOrNull { it.finishedAtMs + id.meowku.meowkit.render.STORAGE_RETENTION_MS }

    // ------------------------------------------------------------ JSON

    private fun serialize(job: RenderJobRecord): JSONObject = JSONObject().apply {
        put("id", job.id)
        put("templateId", job.templateId)
        put("title", job.title)
        put("app", job.app)
        put("ratio", job.ratio)
        put("width", job.width)
        put("height", job.height)
        put("durationS", job.durationS)
        put("slots", job.slots)
        put("tier", job.tier)
        put("photoPaths", JSONArray(job.photoPaths))
        put("settingsLabel", job.settingsLabel)
        put("maxLongSide", job.maxLongSide)
        put("maxShortSide", job.maxShortSide)
        put("fps", job.fps)
        put("bitrateScale", job.bitrateScale)
        put("status", job.status.name)
        put("createdAtMs", job.createdAtMs)
        put("finishedAtMs", job.finishedAtMs)
        put("outputPath", job.outputPath)
        put("thumbPath", job.thumbPath)
        put("sizeBytes", job.sizeBytes)
        put("audioIncluded", job.audioIncluded)
        put("notes", JSONArray(job.notes))
        put("error", job.error)
    }

    private fun parse(o: JSONObject): RenderJobRecord? {
        val id = o.optString("id")
        if (id.isBlank()) return null
        fun stringList(key: String): List<String> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it) }
        }
        val status = try {
            RenderStatus.valueOf(o.optString("status", "FAILED"))
        } catch (e: Exception) {
            RenderStatus.FAILED
        }
        return RenderJobRecord(
            id = id,
            templateId = o.optString("templateId"),
            title = o.optString("title", "Tanpa judul"),
            app = o.optString("app"),
            ratio = o.optString("ratio"),
            width = o.optInt("width"),
            height = o.optInt("height"),
            durationS = o.optDouble("durationS", 0.0),
            slots = o.optInt("slots"),
            tier = o.optString("tier"),
            photoPaths = stringList("photoPaths"),
            settingsLabel = o.optString("settingsLabel"),
            maxLongSide = o.optInt("maxLongSide", 1280),
            maxShortSide = o.optInt("maxShortSide", 720),
            fps = o.optInt("fps", 30),
            bitrateScale = o.optDouble("bitrateScale", 1.0),
            status = status,
            createdAtMs = o.optLong("createdAtMs"),
            finishedAtMs = o.optLong("finishedAtMs"),
            outputPath = o.optString("outputPath"),
            thumbPath = o.optString("thumbPath"),
            sizeBytes = o.optLong("sizeBytes"),
            audioIncluded = o.optBoolean("audioIncluded"),
            notes = stringList("notes"),
            error = o.optString("error")
        )
    }
}
