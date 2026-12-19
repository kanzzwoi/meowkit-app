package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika v0.6.5: preview adaptif, frame-skip, gestur, antrean, Storage. */
class V065LogicTest {

    @Test
    fun previewSizesPerLevel() {
        assertEquals(304 to 540, previewSizeForLongSide(1080, 1920, 540))
        assertEquals(202 to 360, previewSizeForLongSide(1080, 1920, 360))
        assertEquals(152 to 270, previewSizeForLongSide(1080, 1920, 270))
        assertEquals(540 to 304, previewSizeForLongSide(1920, 1080, 540))
        // Tidak upscale scene kecil.
        assertEquals(270 to 480, previewSizeForLongSide(270, 480, 540))
    }

    @Test
    fun adaptiveDropsWhenHeavyAndRecoversWhenLight() {
        val c = AdaptivePreviewController()
        var now = 0L
        // Pemanasan diabaikan walau frame pertama sangat berat.
        repeat(3) { now += 33; assertEquals(540, c.onFrame(500.0, now)) }
        // Frame berat beruntun: turun 540 -> 360.
        repeat(8) { now += 100; c.onFrame(120.0, now) }
        assertEquals(360, c.longSide)
        // Masih berat: turun lagi ke 270 (setelah cooldown).
        repeat(10) { now += 200; c.onFrame(120.0, now) }
        assertEquals(270, c.longSide)
        // Tidak turun melewati tingkat terbawah.
        repeat(10) { now += 200; c.onFrame(200.0, now) }
        assertEquals(270, c.longSide)
        // Ringan sebentar belum naik (hysteresis).
        repeat(5) { now += 33; c.onFrame(8.0, now) }
        assertEquals(270, c.longSide)
        // Ringan bertahan >3 detik: naik satu tingkat saja.
        repeat(120) { now += 33; c.onFrame(8.0, now) }
        assertEquals(360, c.longSide)
        // Ringan terus: kembali ke 540.
        repeat(160) { now += 33; c.onFrame(8.0, now) }
        assertEquals(540, c.longSide)
    }

    @Test
    fun adaptiveDoesNotFlapOnMixedFrames() {
        val c = AdaptivePreviewController()
        var now = 0L
        repeat(3) { now += 33; c.onFrame(16.0, now) }
        // Selang-seling berat/ringan di sekitar ambang: tidak berubah.
        repeat(60) { i ->
            now += 50
            c.onFrame(if (i % 2 == 0) 90.0 else 10.0, now)
        }
        assertEquals(540, c.longSide)
    }

    @Test
    fun frameSkipFollowsWallClockAndSkipsBacklog() {
        val dur = 19_000_000L
        // Normal: 1 detik berlalu -> frame grid 30.
        val t1 = frameSkipTarget(0L, 1_000_000L, dur, fps = 30, lastRenderedFrame = 29)
        assertEquals(30L, t1.frameIndex)
        assertEquals(1_000_000L, t1.positionUs)
        assertEquals(0L, t1.skippedFrames)
        assertFalse(t1.ended)
        // Render berat 5 detik: target langsung frame terbaru,
        // backlog dilewati (bukan dirender satu-satu), tetap sinkron.
        val t2 = frameSkipTarget(0L, 6_000_000L, dur, fps = 30, lastRenderedFrame = 30)
        assertEquals(180L, t2.frameIndex)
        assertEquals(6_000_000L, t2.positionUs)
        assertEquals(149L, t2.skippedFrames)
        // Frame grid sama terdeteksi untuk pacing (tidak render ulang).
        val t3 = frameSkipTarget(0L, 1_010_000L, dur, fps = 30, lastRenderedFrame = 30)
        assertEquals(30L, t3.frameIndex)
        // Akhir durasi berhenti, tidak loop.
        val t4 = frameSkipTarget(18_000_000L, 2_000_000L, dur, fps = 30)
        assertTrue(t4.ended)
        assertEquals(dur, t4.positionUs)
    }

    @Test
    fun catalogTapGestureClassification() {
        // Ketuk dua kali cepat = buka detail.
        assertEquals(CatalogTapKind.DOUBLE, classifyCatalogTap(1_000, 1_200))
        assertEquals(CatalogTapKind.DOUBLE, classifyCatalogTap(1_000, 1_300))
        // Ketuk lambat = dua ketuk tunggal (play lalu pause).
        assertEquals(CatalogTapKind.SINGLE, classifyCatalogTap(1_000, 1_301))
        assertEquals(CatalogTapKind.SINGLE, classifyCatalogTap(1_000, 2_500))
    }

    @Test
    fun catalogPlayingToggleMaxTwoAndPrune() {
        var playing = emptyList<String>()
        playing = toggleCatalogPlaying(playing, "a")
        playing = toggleCatalogPlaying(playing, "b")
        assertEquals(listOf("a", "b"), playing)
        // Ketiga: yang paling lama berhenti, maks 2 pemutar.
        playing = toggleCatalogPlaying(playing, "c")
        assertEquals(listOf("b", "c"), playing)
        // Ketuk lagi yang jalan = pause.
        playing = toggleCatalogPlaying(playing, "c")
        assertEquals(listOf("b"), playing)
        // Scroll jauh: yang tidak terlihat berhenti.
        assertEquals(
            emptyList<String>(),
            pruneCatalogPlaying(playing, listOf("x", "y"), isActive = true)
        )
        // Pindah tab / buka detail: semua berhenti.
        assertEquals(
            emptyList<String>(),
            pruneCatalogPlaying(listOf("b"), listOf("b"), isActive = false)
        )
        assertEquals(
            listOf("b"),
            pruneCatalogPlaying(listOf("b"), listOf("b", "c"), isActive = true)
        )
    }

    @Test
    fun renderQueueMaxOneFifo() {
        val created = listOf(300L, 100L, 200L)
        // Tidak ada yang jalan: antrean tertua (indeks 1) duluan.
        val queued = listOf(
            RenderStatus.QUEUED, RenderStatus.QUEUED, RenderStatus.QUEUED
        )
        assertTrue(canStartNextRender(queued))
        assertEquals(1, nextQueuedIndex(queued, created))
        assertEquals(1, queuePosition(queued, created, 1))
        assertEquals(2, queuePosition(queued, created, 2))
        assertEquals(3, queuePosition(queued, created, 0))
        // Satu berjalan: tidak boleh mulai yang lain (maks 1).
        val running = listOf(
            RenderStatus.QUEUED, RenderStatus.RUNNING, RenderStatus.QUEUED
        )
        assertFalse(canStartNextRender(running))
        assertEquals(-1, nextQueuedIndex(running, created))
        assertEquals(0, queuePosition(running, created, 1))
        // Selesai/gagal tidak menghalangi antrean berikutnya.
        val done = listOf(
            RenderStatus.DONE, RenderStatus.FAILED, RenderStatus.QUEUED
        )
        assertEquals(2, nextQueuedIndex(done, created))
    }

    @Test
    fun interruptedReconciliation() {
        // RUNNING tidak dipegang proses ini = terhenti tercatat.
        assertEquals(
            RenderStatus.INTERRUPTED,
            reconciledStatus(RenderStatus.RUNNING, heldByThisProcess = false)
        )
        // RUNNING dipegang service proses ini = tetap berjalan.
        assertEquals(
            RenderStatus.RUNNING,
            reconciledStatus(RenderStatus.RUNNING, heldByThisProcess = true)
        )
        assertEquals(
            RenderStatus.QUEUED,
            reconciledStatus(RenderStatus.QUEUED, heldByThisProcess = false)
        )
        assertEquals(
            RenderStatus.DONE,
            reconciledStatus(RenderStatus.DONE, heldByThisProcess = false)
        )
    }

    @Test
    fun storageExpiry24Hours() {
        val finished = 1_000_000_000L
        assertEquals(finished + STORAGE_RETENTION_MS, storageExpiresAtMs(finished))
        assertFalse(isStorageExpired(finished, finished + STORAGE_RETENTION_MS - 1))
        assertTrue(isStorageExpired(finished, finished + STORAGE_RETENTION_MS))
        assertTrue(isStorageExpired(finished, finished + STORAGE_RETENTION_MS + 60_000))
        // Belum selesai tidak kedaluwarsa.
        assertFalse(isStorageExpired(0L, finished + STORAGE_RETENTION_MS * 2))
        assertEquals(
            "23 jam lagi",
            storageRemainingLabel(finished, finished + 60 * 60 * 1000L)
        )
        assertEquals(
            "45 menit lagi",
            storageRemainingLabel(
                finished, finished + STORAGE_RETENTION_MS - 45 * 60 * 1000L
            )
        )
        assertEquals(
            "segera terhapus",
            storageRemainingLabel(finished, finished + STORAGE_RETENTION_MS)
        )
    }
}
