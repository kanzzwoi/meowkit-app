package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika v0.6.9: autoplay idle 3 detik + export jadi, bukan gagal jujur. */
class V069LogicTest {

    @Test
    fun catalogAutoplayWaitsThreeSecondsIdle() {
        val since = 10_000L
        assertFalse(catalogAutoplayReady(since, since + 2_999, false, true, false))
        assertTrue(catalogAutoplayReady(since, since + 3_000, false, true, false))
        // Scroll lanjut / tab tidak aktif / render berjalan membatalkan.
        assertFalse(catalogAutoplayReady(since, since + 5_000, true, true, false))
        assertFalse(catalogAutoplayReady(since, since + 5_000, false, false, false))
        assertFalse(catalogAutoplayReady(since, since + 5_000, false, true, true))
    }

    @Test
    fun exportVerificationRejects3KbButAcceptsWeakDeviceResult() {
        // Fatal v0.6.7: 3 KB, tanpa sampel.
        assertNotNull(exportProbeRejection(3_000, 25.017, 0, 751, -1, 0, true, false))
        // Hasil sah perangkat lemah: sebagian frame dibuang encoder,
        // PTS terakhir meleset, musik terbukti di tahap gabung.
        assertNull(exportProbeRejection(
            4_000_000, 25.017, 400, 751, 22_000_000, 1_079, true, true
        ))
        // Musik tidak terbukti tetap ditolak.
        assertNotNull(exportProbeRejection(
            4_000_000, 25.017, 751, 751, 25_000_000, 0, true, false
        ))
        // Template tanpa musik tidak dipaksa punya audio.
        assertNull(exportProbeRejection(
            4_000_000, 25.017, 751, 751, 25_000_000, 0, false, false
        ))
    }

    @Test
    fun exportAttemptsGetGenuinelyLighter() {
        val attempts = exportAttemptSettings(ExportSettings.HD)
        assertEquals(3, attempts.size)
        assertTrue(attempts[1].maxLongSide < attempts[0].maxLongSide)
        assertTrue(attempts[2].maxLongSide < attempts[1].maxLongSide)
        assertEquals(24, attempts[2].fps)
    }
}
