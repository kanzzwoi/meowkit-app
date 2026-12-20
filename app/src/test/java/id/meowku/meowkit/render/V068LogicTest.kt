package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika v0.6.8: katalog semua, preview stabil, export terverifikasi. */
class V068LogicTest {

    @Test
    fun catalogPaginationFollowsNextUntilNull() {
        // 509 template, limit 60: 9 halaman, tidak berhenti di 180/300.
        var offset = 0
        var pages = 0
        while (true) {
            pages++
            val next = if (offset + 60 >= 509) null else offset + 60
            offset = nextCatalogOffset(offset, next, pages) ?: break
        }
        assertEquals(9, pages)
        assertEquals(480, offset)
    }

    @Test
    fun autoplaySelectionStableAcrossVisibleReorder() {
        // Kartu yang sudah muter tidak diganti hanya karena urutan
        // terlihat berubah; player tidak dibuat ulang tiap ±1 detik.
        val first = selectCatalogAutoplay(
            listOf("a", "b", "c", "d", "e", "f"), isActive = true
        )
        val reordered = selectCatalogAutoplay(
            listOf("f", "e", "d", "c", "b", "a"),
            isActive = true, current = first
        )
        assertEquals(first.toSet(), reordered.toSet())
        // Kartu yang hilang dari layar diganti, sisanya dipertahankan.
        val replaced = selectCatalogAutoplay(
            listOf("x", "y", "z", "w", "v", "u"),
            isActive = true, current = first
        )
        assertEquals(4, replaced.size)
        assertTrue(replaced.none { it in first })
    }

    @Test
    fun exportFileVerificationRejects3Kb() {
        // Kasus fatal user: template 59 durasi 25 detik selesai 3 KB.
        assertFalse(exportFileLooksValid(3_000L, 25.017))
        assertFalse(exportFileLooksValid(0L, 25.017))
        assertTrue(exportFileLooksValid(5_000_000L, 25.017))
        assertTrue(exportFileLooksValid(200_000L, 3.0))
    }
}
