package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** Logika v0.6.10: jalur frame ke encoder tidak mengulang kegagalan sama. */
class V0610LogicTest {

    @Test
    fun attemptsSwitchEncoderInputMode() {
        val attempts = exportAttempts(ExportSettings.HD.withFps(60))
        assertEquals(3, attempts.size)
        assertEquals(EncoderInputMode.SURFACE, attempts[0].mode)
        assertEquals(60, attempts[0].settings.fps)
        // v0.6.11: byte-buffer 0 sampel di HP user, dibuang dari
        // tangga; percobaan berikutnya surface lebih ringan.
        assertEquals(EncoderInputMode.SURFACE, attempts[1].mode)
        assertEquals(EncoderInputMode.SURFACE, attempts[2].mode)
        assertTrue(attempts[1].settings.maxLongSide < attempts[0].settings.maxLongSide)
        assertEquals(24, attempts[2].settings.fps)
    }

    @Test
    fun presentationTimeStartsAtZeroAndRises() {
        assertEquals(0L, exportPresentationTimeNs(0, 60))
        assertEquals(16_666_666L, exportPresentationTimeNs(1, 60))
        assertTrue(
            exportPresentationTimeNs(1500, 60) >
                exportPresentationTimeNs(1499, 60)
        )
    }

    @Test
    fun codecConfigSampleIsNotCountedAsFrame() {
        assertFalse(isCountableEncoderSample(2, 100)) // codec-config
        assertFalse(isCountableEncoderSample(0, 0))
        assertTrue(isCountableEncoderSample(0, 100))
        assertTrue(isCountableEncoderSample(1, 100)) // key frame
    }

    @Test
    fun argbToYuv420RespectsStrides() {
        // 2x2 merah penuh, plane NV12-like pixelStride 2.
        val pixels = IntArray(4) { 0xFFFF0000.toInt() }
        val y = ByteBuffer.allocate(8)
        val u = ByteBuffer.allocate(4)
        val v = ByteBuffer.allocate(4)
        argbToYuv420Planes(
            pixels, 2, 2,
            y, 4,
            u, 4, 2,
            v, 4, 2
        )
        // Merah BT.601 limited: Y~81, U~90, V~240.
        assertEquals(81, y.get(0).toInt() and 0xFF)
        assertEquals(81, y.get(4).toInt() and 0xFF)
        assertEquals(90, u.get(0).toInt() and 0xFF)
        assertEquals(240, v.get(0).toInt() and 0xFF)
        // Putih dan hitam di sudut range limited.
        val bw = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        val y2 = ByteBuffer.allocate(2)
        val u2 = ByteBuffer.allocate(1)
        val v2 = ByteBuffer.allocate(1)
        argbToYuv420Planes(bw, 2, 1, y2, 2, u2, 1, 1, v2, 1, 1)
        assertEquals(235, y2.get(0).toInt() and 0xFF)
        assertEquals(16, y2.get(1).toInt() and 0xFF)
    }
}
