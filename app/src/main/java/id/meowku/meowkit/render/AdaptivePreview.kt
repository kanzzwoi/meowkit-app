package id.meowku.meowkit.render

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Logika murni v0.6.5 (tanpa Android) supaya bisa diuji unit test JVM:
 * resolusi preview adaptif, frame-skip jam dinding, gestur katalog,
 * antrean render maks 1, dan kedaluwarsa Storage 24 jam.
 *
 * Diagnosis preview patah-patah (realme C25 / PowerVR, dari kode v0.6.4):
 * - Preview dirender 640 sisi panjang; tiap layer AM digambar Canvas ke
 *   bitmap seukuran backing penuh lalu di-upload texSubImage2D, tiap efek
 *   adalah pass full-screen, dan readback glReadPixels + bitmap baru +
 *   ByteBuffer baru tiap frame. Template banyak layer/efek = puluhan
 *   pass full-screen + upload per frame di GPU kelas PowerVR GE8320.
 * - Loop preview tidak punya pacing: frame yang sama di grid 30 fps
 *   dirender ulang secepat mungkin, membakar CPU/GPU; sebaliknya frame
 *   berat (beberapa detik) membuat posisi berikutnya melompat sejauh
 *   waktu render itu (laporan user 0:06 -> 0:11).
 * Perbaikan v0.6.5: sisi panjang adaptif + pacing grid + frame-skip.
 *
 * v0.6.6 (riset templateviral 20 Des 2026): mereka lebih mulus bukan
 * karena resolusi lebih kecil, tapi biaya per frame lebih rendah:
 * scissor demand-rect, skip efek identitas, shader dikompilasi saat
 * loading, cache FBO/tekstur, frame pause tajam. Meowkit meniru
 * perilakunya dengan implementasi sendiri + render preview langsung
 * ke TextureView (tanpa readback bitmap tiap frame).
 *
 * v0.6.7: atas permintaan user resolusi preview editor dikembalikan
 * ke setelan v0.6.5 (sisi panjang 540 -> 360 -> 270, ambang adaptif
 * v0.6.5) karena di HP-nya terasa sedikit lebih HD daripada setelan
 * v0.6.6 (720 -> 540 -> 432 yang cepat jatuh ke level terendah).
 * Optimasi hemat per frame v0.6.6 tetap jalan.
 * Export tidak berubah: jalur render sama, hanya resolusi preview beda.
 */

/** Tingkat sisi panjang preview, dari tajam ke ringan. */
val PREVIEW_LONG_SIDES = listOf(540, 360, 270)

/** Ukuran preview untuk sisi panjang tertentu; aspek sama, genap, tanpa upscale. */
fun previewSizeForLongSide(
    sceneWidth: Int,
    sceneHeight: Int,
    longSide: Int
): Pair<Int, Int> {
    val w = max(2, sceneWidth)
    val h = max(2, sceneHeight)
    val target = longSide.coerceIn(96, 1920)
    var scale = target.toFloat() / max(w, h).toFloat()
    if (scale > 1f) scale = 1f
    fun even(v: Float): Int {
        val r = (v * scale).roundToInt()
        val e = if (r % 2 == 0) r else r - 1
        return max(64, e)
    }
    return even(w.toFloat()) to even(h.toFloat())
}

/**
 * Pengatur resolusi preview adaptif dengan hysteresis anti-flapping.
 *
 * Turun tingkat bila EMA frame time > [heavyMs] selama beberapa sampel
 * beruntun; naik lagi hanya bila EMA < [lightMs] bertahan [upHoldMs]
 * dan sudah lewat masa tenang sejak perubahan terakhir. Sampel awal
 * (compile shader / upload pertama) diabaikan supaya tidak langsung
 * menjatuhkan resolusi karena frame pemanasan.
 */
class AdaptivePreviewController(
    private val heavyMs: Double = 55.0,
    private val lightMs: Double = 22.0,
    private val downSamples: Int = 5,
    private val upHoldMs: Long = 3_000L,
    private val cooldownMs: Long = 900L,
    private val warmupSamples: Int = 3
) {
    var levelIndex: Int = 0
        private set
    val longSide: Int get() = PREVIEW_LONG_SIDES[levelIndex]

    private var emaMs: Double = -1.0
    private var samples = 0
    private var heavyStreak = 0
    private var lightSinceMs: Long = -1L
    private var lastChangeMs: Long = Long.MIN_VALUE / 2
    /** Catat satu frame terukur; return sisi panjang yang dipakai berikutnya. */
    fun onFrame(frameMs: Double, nowMs: Long): Int {
        if (frameMs <= 0.0 || frameMs.isNaN()) return longSide
        samples++
        if (samples <= warmupSamples) return longSide
        emaMs = if (emaMs < 0) frameMs else emaMs * 0.7 + frameMs * 0.3

        if (emaMs > heavyMs && frameMs > heavyMs) {
            heavyStreak++
            lightSinceMs = -1L
            if (heavyStreak >= downSamples &&
                levelIndex < PREVIEW_LONG_SIDES.lastIndex &&
                nowMs - lastChangeMs >= cooldownMs
            ) {
                levelIndex++
                heavyStreak = 0
                lastChangeMs = nowMs
                // EMA lama dari resolusi lebih besar tidak adil untuk
                // tingkat baru; mulai ukur lagi dari frame berikutnya.
                emaMs = -1.0
            }
        } else if (emaMs < lightMs && frameMs < lightMs) {
            heavyStreak = 0
            if (lightSinceMs < 0L) lightSinceMs = nowMs
            if (levelIndex > 0 &&
                nowMs - lightSinceMs >= upHoldMs &&
                nowMs - lastChangeMs >= upHoldMs
            ) {
                levelIndex--
                lightSinceMs = -1L
                lastChangeMs = nowMs
                emaMs = -1.0
            }
        } else {
            heavyStreak = 0
            lightSinceMs = -1L
        }
        return longSide
    }
}

/** Hasil hitung target frame-skip mengikuti jam dinding. */
data class FrameSkipTarget(
    val positionUs: Long,
    val frameIndex: Long,
    val skippedFrames: Long,
    val ended: Boolean
)

/**
 * Target preview dari jam dinding, terkuantisasi ke grid [fps].
 * Frame yang terlewat karena render berat DILEWATI (tidak dirender
 * backlog satu-satu), jadi visual tetap sinkron musik; yang dirender
 * selalu frame grid terbaru. [lastRenderedFrame] untuk menghitung
 * berapa frame terlewat dan mendeteksi frame sama (tidak perlu render
 * ulang, cukup tunggu grid berikutnya).
 */
fun frameSkipTarget(
    startPosUs: Long,
    elapsedUs: Long,
    durationUs: Long,
    fps: Int = 30,
    lastRenderedFrame: Long = -1L
): FrameSkipTarget {
    val duration = max(1L, durationUs)
    val safeFps = fps.coerceIn(1, 120)
    val rawPos = startPosUs + max(0L, elapsedUs)
    if (rawPos >= duration) {
        val endFrame = duration * safeFps / 1_000_000L
        return FrameSkipTarget(
            positionUs = duration,
            frameIndex = endFrame,
            skippedFrames = max(0L, endFrame - lastRenderedFrame - 1),
            ended = true
        )
    }
    val frameIndex = rawPos * safeFps / 1_000_000L
    val positionUs = frameIndex * 1_000_000L / safeFps
    return FrameSkipTarget(
        positionUs = positionUs,
        frameIndex = frameIndex,
        skippedFrames = if (lastRenderedFrame < 0) 0
        else max(0L, frameIndex - lastRenderedFrame - 1),
        ended = false
    )
}

// ------------------------------------------------------------ antrean + Storage

enum class RenderStatus { QUEUED, RUNNING, DONE, FAILED, INTERRUPTED }

/** Status yang masih menunggu/berjalan (belum hasil akhir). */
fun RenderStatus.isPending(): Boolean =
    this == RenderStatus.QUEUED || this == RenderStatus.RUNNING

/** Boleh mulai render baru hanya bila tidak ada yang berjalan (maks 1). */
fun canStartNextRender(statuses: List<RenderStatus>): Boolean =
    statuses.none { it == RenderStatus.RUNNING }

/** Indeks antrean FIFO berikutnya (paling lama dibuat), -1 bila tidak ada. */
fun nextQueuedIndex(statuses: List<RenderStatus>, createdAtMs: List<Long>): Int {
    if (!canStartNextRender(statuses)) return -1
    var best = -1
    for (i in statuses.indices) {
        if (statuses[i] != RenderStatus.QUEUED) continue
        if (best < 0 || createdAtMs[i] < createdAtMs[best]) best = i
    }
    return best
}

/** Posisi antrean 1-based di antara yang QUEUED; 0 bila bukan antrean. */
fun queuePosition(
    statuses: List<RenderStatus>,
    createdAtMs: List<Long>,
    index: Int
): Int {
    if (index !in statuses.indices || statuses[index] != RenderStatus.QUEUED) return 0
    val queued = statuses.indices
        .filter { statuses[it] == RenderStatus.QUEUED }
        .sortedBy { createdAtMs[it] }
    return queued.indexOf(index) + 1
}

/**
 * Rekonsiliasi saat aplikasi dibuka: render berstatus RUNNING yang
 * tidak lagi dipegang proses ini berarti prosesnya dibunuh sistem /
 * baterai / force stop di tengah jalan -> INTERRUPTED (tercatat,
 * bisa coba lagi), bukan hilang diam-diam.
 */
fun reconciledStatus(status: RenderStatus, heldByThisProcess: Boolean): RenderStatus =
    if (status == RenderStatus.RUNNING && !heldByThisProcess) {
        RenderStatus.INTERRUPTED
    } else {
        status
    }

/** Video selesai disimpan di Storage 24 jam dari waktu selesai. */
const val STORAGE_RETENTION_MS = 24L * 60 * 60 * 1000

fun storageExpiresAtMs(finishedAtMs: Long): Long = finishedAtMs + STORAGE_RETENTION_MS

fun isStorageExpired(finishedAtMs: Long, nowMs: Long): Boolean =
    finishedAtMs > 0 && nowMs >= storageExpiresAtMs(finishedAtMs)

fun storageRemainingMs(finishedAtMs: Long, nowMs: Long): Long =
    max(0L, storageExpiresAtMs(finishedAtMs) - nowMs)

/** Label sisa waktu Storage, mis. "23 jam lagi" / "45 menit lagi". */
fun storageRemainingLabel(finishedAtMs: Long, nowMs: Long): String {
    val remaining = storageRemainingMs(finishedAtMs, nowMs)
    if (remaining <= 0L) return "segera terhapus"
    val minutes = remaining / 60_000L
    return when {
        minutes >= 120 -> "${minutes / 60} jam lagi"
        minutes >= 60 -> "1 jam ${minutes % 60} menit lagi"
        minutes >= 1 -> "$minutes menit lagi"
        else -> "kurang dari 1 menit lagi"
    }
}


// ------------------------------------------------------------ v0.6.6 katalog

/** Maks pemutar preview katalog bersamaan di HP kelas realme C25. */
const val CATALOG_MAX_AUTOPLAY = 4

/**
 * Autoplay kartu ala templateviral: kartu yang terlihat otomatis
 * muter (muted, loop), dibatasi [maxPlayers] supaya decoder tidak
 * berebut. Prioritas kartu paling dekat tengah daftar terlihat:
 * urutan [visibleIds] dari atas ke bawah, dipilih jendela tengah.
 * Katalog tidak aktif (pindah tab/detail) = tidak ada yang muter.
 */
fun selectCatalogAutoplay(
    visibleIds: List<String>,
    isActive: Boolean,
    maxPlayers: Int = CATALOG_MAX_AUTOPLAY,
    current: List<String> = emptyList()
): List<String> {
    if (!isActive || visibleIds.isEmpty()) return emptyList()
    val cap = max(1, maxPlayers)
    val unique = visibleIds.distinct()
    // Stabil (v0.6.8): pertahankan kartu yang sudah muter dan masih
    // terlihat, isi sisa slot dari tengah area terlihat. Tanpa ini
    // perubahan urutan terlihat membuat player dibuat ulang dan
    // preview mengulang dari awal tiap ±1 detik (terasa kecepetan,
    // keluhan user: harusnya 3-4 detikan, ini 1 detik).
    val kept = current.filter { it in unique }.take(cap)
    if (kept.size >= cap) return kept
    val start = (unique.size - cap).coerceAtLeast(0) / 2
    val preferred = unique.drop(start) + unique.take(start)
    return kept + preferred.filter { it !in kept }.take(cap - kept.size)
}

/** Idle katalog sebelum autoplay kartu mulai (permintaan user v0.6.9). */
const val CATALOG_AUTOPLAY_IDLE_MS = 3_000L

/**
 * Autoplay katalog hanya setelah kartu berhenti terlihat 3 detik:
 * scroll lanjut / pindah tab / render export membatalkan hitungan,
 * jadi preview tidak langsung keplay saat kartu baru muncul.
 */
fun catalogAutoplayReady(
    visibleSinceMs: Long,
    nowMs: Long,
    scrolling: Boolean,
    isActive: Boolean,
    renderRunning: Boolean,
    idleMs: Long = CATALOG_AUTOPLAY_IDLE_MS
): Boolean = isActive && !scrolling && !renderRunning &&
    visibleSinceMs > 0L && nowMs - visibleSinceMs >= idleMs

/**
 * Putusan verifikasi export v0.6.9: null = diterima, selain itu
 * alasan penolakan. Menolak file rusak 3 KB / trek kosong /
 * terpotong parah, tapi menerima hasil sah perangkat lemah:
 * encoder boleh membuang sebagian frame dan PTS terakhir boleh
 * meleset, musik cukup terbukti di tahap gabung (peak di dalam
 * mux / sampel salinan trek asli) tanpa decode ulang file final
 * yang di HP user gagal karena codec baru selesai dipakai.
 */
fun exportProbeRejection(
    sizeBytes: Long,
    durationS: Double,
    videoSamples: Int,
    expectedFrames: Int,
    lastVideoPtsUs: Long,
    audioSamples: Int,
    audioExpected: Boolean,
    audioProvenInMux: Boolean
): String? {
    if (!exportFileLooksValid(sizeBytes, durationS)) {
        return "file terlalu kecil ($sizeBytes byte)"
    }
    val minSamples = maxOf(10, expectedFrames / 3)
    if (videoSamples < minSamples) {
        return "trek video hanya $videoSamples dari $expectedFrames frame"
    }
    val durationUs = (durationS * 1_000_000).toLong()
    val toleranceUs = maxOf(2_500_000L, durationUs / 5)
    if (lastVideoPtsUs < durationUs - toleranceUs) {
        return "trek video terpotong di ${lastVideoPtsUs / 1_000_000} detik"
    }
    if (audioExpected && !(audioProvenInMux && audioSamples > 10)) {
        return "musik tidak terbukti masuk ($audioSamples sampel audio)"
    }
    return null
}

/**
 * Verifikasi file export final (v0.6.8): file 3 KB tanpa sampel
 * video tidak boleh dinyatakan selesai. Ambang ukuran konservatif
 * per detik durasi; sampel/durasi trek dicek terpisah dari file.
 */
fun exportFileLooksValid(sizeBytes: Long, durationS: Double): Boolean {
    if (sizeBytes <= 0L || durationS <= 0.0) return false
    return sizeBytes >= (durationS * 8_000).toLong().coerceAtLeast(50_000L)
}

/** Batas pengaman halaman katalog (bukan batas katalognya). */
const val CATALOG_MAX_PAGES = 50

/**
 * Offset halaman katalog berikutnya dari field `next` server.
 * Ikuti sampai null; berhenti bila next tidak maju atau pengaman
 * halaman tercapai. Berhenti di 300 pada v0.6.5 bukan batas server
 * (total 509), jadi tidak ada batas 5 halaman di sini.
 */
fun nextCatalogOffset(currentOffset: Int, next: Int?, pagesLoaded: Int): Int? {
    if (next == null) return null
    if (pagesLoaded >= CATALOG_MAX_PAGES) return null
    if (next <= currentOffset) return null
    return next
}

/**
 * Tinggi video detail Storage (dp): muat lebar kontainer menurut
 * rasio, tapi tidak pernah melewati [maxHeightFraction] tinggi
 * kontainer, supaya tombol Simpan/Bagikan/Hapus yang nempel di
 * bawah selalu terlihat tanpa scroll (keluhan user 20 Des 2026:
 * video 1:1 kegedean, tombol simpan tenggelam).
 */
fun storageVideoHeightDp(
    containerWidthDp: Float,
    containerHeightDp: Float,
    aspectWidth: Int,
    aspectHeight: Int,
    maxHeightFraction: Float = 0.52f
): Float {
    val w = max(1f, containerWidthDp)
    val h = max(1f, containerHeightDp)
    val ratio = if (aspectWidth > 0 && aspectHeight > 0) {
        aspectWidth.toFloat() / aspectHeight.toFloat()
    } else {
        9f / 16f
    }
    val byWidth = w / ratio
    val cap = h * maxHeightFraction.coerceIn(0.1f, 0.9f)
    return minOf(byWidth, cap)
}
