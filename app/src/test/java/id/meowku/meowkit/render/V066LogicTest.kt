package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika v0.6.6: katalog 509, autoplay kartu, Storage, hemat preview. */
class V066LogicTest {

    @Test
    fun catalogPaginationFollowsNextUntilNull() {
        // 509 template limit 60: 9 halaman, next sampai null.
        var offset: Int? = 0
        var pages = 0
        val seen = mutableListOf<Int>()
        while (offset != null) {
            seen += offset
            pages++
            val next = if (offset + 60 >= 509) null else offset + 60
            offset = nextCatalogOffset(offset, next, pages)
        }
        assertEquals(listOf(0, 60, 120, 180, 240, 300, 360, 420, 480), seen)
        assertEquals(9, pages)
        // Tidak berhenti di 300 (5 halaman) seperti kesan v0.6.5.
        assertEquals(360, nextCatalogOffset(300, 360, pagesLoaded = 5))
        // Pengaman: next tidak maju / halaman berlebihan berhenti.
        assertNull(nextCatalogOffset(300, 300, pagesLoaded = 5))
        assertNull(nextCatalogOffset(300, 240, pagesLoaded = 5))
        assertNull(nextCatalogOffset(0, 60, pagesLoaded = CATALOG_MAX_PAGES))
        assertNull(nextCatalogOffset(480, null, pagesLoaded = 9))
    }

    @Test
    fun catalogAutoplayVisibleCardsMaxFour() {
        val visible = listOf("a", "b", "c", "d", "e", "f")
        // Kartu terlihat otomatis muter, maks 4, prioritas tengah.
        assertEquals(
            listOf("b", "c", "d", "e"),
            selectCatalogAutoplay(visible, isActive = true)
        )
        assertEquals(
            listOf("a", "b"),
            selectCatalogAutoplay(listOf("a", "b"), isActive = true)
        )
        // Duplikat key grid tidak menggandakan pemutar.
        assertEquals(
            listOf("a", "b"),
            selectCatalogAutoplay(listOf("a", "a", "b"), isActive = true)
        )
        // Pindah tab / buka detail: semua berhenti.
        assertEquals(
            emptyList<String>(),
            selectCatalogAutoplay(visible, isActive = false)
        )
        assertEquals(
            emptyList<String>(),
            selectCatalogAutoplay(emptyList(), isActive = true)
        )
    }

    @Test
    fun storageVideoHeightCappedSoButtonsVisible() {
        // Layar 360x740, kontainer detail penuh: video 1:1 tidak
        // lagi setinggi lebar penuh tanpa batas.
        val square = storageVideoHeightDp(328f, 740f, 1080, 1080)
        assertEquals(328f, square, 0.01f)
        // Kontainer pendek: cap 52% menang atas rasio.
        val capped = storageVideoHeightDp(328f, 500f, 1080, 1080)
        assertEquals(260f, capped, 0.01f)
        // 9:16 di kontainer 500: dibatasi cap, bukan 583 dari lebar.
        val portrait = storageVideoHeightDp(328f, 500f, 1080, 1920)
        assertEquals(260f, portrait, 0.01f)
        // Rasio tidak dikenal jatuh ke 9:16.
        val unknown = storageVideoHeightDp(180f, 1000f, 0, 0)
        assertEquals(320f, unknown, 0.01f)
    }

    @Test
    fun identityEffectsSkippedOnlyWhenProvenCopy() {
        // Exposure netral = copy.
        assertTrue(
            isIdentityEffect(
                "com.alightcreative.effects.exposure",
                mapOf("exposure" to 0f, "gamma" to 1f, "offset" to 0f)
            )
        )
        // Exposure berubah = bukan identitas.
        assertFalse(
            isIdentityEffect(
                "com.alightcreative.effects.exposure",
                mapOf("exposure" to 0.2f, "gamma" to 1f, "offset" to 0f)
            )
        )
        // Motion blur kecepatan ~0 = copy; bergerak = bukan.
        assertTrue(
            isIdentityEffect(
                "com.alightcreative.effects.motionblur4",
                mapOf("tune" to 1f), velocityX = 0.1f, velocityY = 0f
            )
        )
        assertFalse(
            isIdentityEffect(
                "com.alightcreative.effects.motionblur4",
                mapOf("tune" to 1f), velocityX = 12f, velocityY = 0f
            )
        )
        // Blur strength 0 = copy.
        assertTrue(
            isIdentityEffect(
                "com.alightcreative.effects.gaussianblur",
                mapOf("strength" to 0f)
            )
        )
        // Tile TIDAK pernah identitas walau scale=1: ia mengulang
        // isi layer memenuhi layar.
        assertFalse(
            isIdentityEffect(
                "com.alightcreative.effects.tile",
                mapOf("scale" to 1f, "phase" to 0f, "angle" to 0f)
            )
        )
        // Efek/parameter tidak dikenal = aman, tidak dilewati.
        assertFalse(
            isIdentityEffect(
                "com.alightcreative.effects.exposure", emptyMap()
            )
        )
        assertFalse(
            isIdentityEffect("com.alightcreative.effects.wipe2", emptyMap())
        )
    }

    @Test
    fun demandRectSmallLayerAndFullLayer() {
        // Layer kecil di tengah: rect jauh lebih kecil dari backing.
        val small = layerDemandRect(
            listOf(0.4f to 0.4f, 0.6f to 0.4f, 0.4f to 0.6f, 0.6f to 0.6f),
            overdraw = 0f, backingW = 404, backingH = 720, marginPx = 8
        )
        assertTrue(demandRectWorthwhile(small, 404, 720))
        assertTrue(small.w in 80..110)
        assertTrue(small.h in 140..170)
        // Layer memenuhi layar: rect penuh, scissor tidak untung.
        val full = layerDemandRect(
            listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f),
            overdraw = 0f, backingW = 404, backingH = 720, marginPx = 8
        )
        assertEquals(PixelRect(0, 0, 404, 720), full)
        assertFalse(demandRectWorthwhile(full, 404, 720))
        // Layer di luar layar: rect kosong.
        val outside = layerDemandRect(
            listOf(2f to 2f, 3f to 2f, 2f to 3f, 3f to 3f),
            overdraw = 0f, backingW = 404, backingH = 720, marginPx = 8
        )
        assertTrue(outside.isEmpty)
        // Overdraw menggeser pemetaan: sudut 0..1 di tengah backing.
        val od = layerDemandRect(
            listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f),
            overdraw = 0.25f, backingW = 600, backingH = 600, marginPx = 0
        )
        // +1 piksel konservatif di tepi kanan/bawah.
        assertEquals(PixelRect(100, 100, 401, 401), od)
    }
}
