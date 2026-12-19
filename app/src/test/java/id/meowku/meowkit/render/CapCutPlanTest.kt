package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapCutPlanTest {

    @Test
    fun easingCurves() {
        assertEquals(0.5f, capCutEase("Line", 0.5f), 0.001f)
        assertEquals(0.25f, capCutEase("CurveIn", 0.5f), 0.001f)
        assertEquals(0.75f, capCutEase("CurveOut", 0.5f), 0.001f)
        assertEquals(0.5f, capCutEase("CurveInOut", 0.5f), 0.001f)
        assertEquals(0f, capCutEase("CurveInOut", 0f), 0.001f)
        assertEquals(1f, capCutEase("CurveInOut", 1f), 0.001f)
        // Bounce: mulai 0, selesai 1, tidak keluar rentang.
        assertEquals(0f, capCutEase("Bounce", 0f), 0.001f)
        assertEquals(1f, capCutEase("Bounce", 1f), 0.001f)
        for (i in 0..20) {
            val v = capCutEase("Bounce", i / 20f)
            assertTrue(v in 0f..1.01f)
        }
    }

    @Test
    fun keyframeTrackInterpolatesAndClamps() {
        // Template 267: PositionX 2 -> 0 dalam 1,5 dtk (slide-in).
        val track = CcTrack(
            listOf(
                CcKeyframe(0L, 2f, "Line"),
                CcKeyframe(1_500_000L, 0f, "Line"),
                CcKeyframe(2_000_000L, 0f, "Line")
            )
        )
        assertEquals(2f, track.at(-100L, 9f), 0.001f)
        assertEquals(1f, track.at(750_000L, 9f), 0.001f)
        assertEquals(0f, track.at(9_000_000L, 9f), 0.001f)
        assertTrue(track.varies)
        assertEquals(9f, CcTrack(emptyList()).at(0L, 9f), 0.001f)
    }

    @Test
    fun quadGeometryHalfCanvasTransformAndCoverUv() {
        // Segmen penuh canvas scale 1 pos 0: quad = layar penuh.
        val full = CcTransform(1f, 0f, 0f, 1f, 1f, 0f, 0f)
        val (pos, uv) = capCutQuad(
            full, 9f / 16f, 9f / 16f,
            floatArrayOf(0f, 0f, 1f, 1f), flipH = false, flipV = false
        )
        assertEquals(-1f, pos[0], 0.001f)
        assertEquals(1f, pos[1], 0.001f)
        assertEquals(1f, pos[2], 0.001f)
        assertEquals(-1f, pos[7], 0.001f)
        assertEquals(0f, uv[0], 0.001f)
        assertEquals(1f, uv[1], 0.001f)

        // posX=2 menggeser selebar canvas: tepi kiri quad di x=+1.
        val shifted = CcTransform(1f, 2f, 0f, 1f, 1f, 0f, 0f)
        val (pos2, _) = capCutQuad(
            shifted, 9f / 16f, 9f / 16f,
            floatArrayOf(0f, 0f, 1f, 1f), flipH = false, flipV = false
        )
        assertEquals(1f, pos2[0], 0.001f)

        // Foto persegi di canvas 16:9: cover memotong atas-bawah (UV v).
        val (_, uv3) = capCutQuad(
            full, 16f / 9f, 1f,
            floatArrayOf(0f, 0f, 1f, 1f), flipH = false, flipV = false
        )
        // keep = (16/9)^-1 = 0,5625 dari tinggi; v atas = 1-(0,5-0,28125)
        assertEquals(0.78125f, uv3[1], 0.001f)
        assertEquals(0.21875f, uv3[5], 0.001f)
        assertEquals(0f, uv3[0], 0.001f)
        assertEquals(1f, uv3[2], 0.001f)
    }

    @Test
    fun effectClassificationLabelsHonestly() {
        assertEquals(
            CcEffectKind.MIRROR_GHOST, capCutEffectKind("Pantulan Segala Arah")
        )
        assertEquals(CcEffectKind.RADIAL, capCutEffectKind("Kaca pembesar"))
        assertEquals(CcEffectKind.FLIP, capCutEffectKind("Cermin"))
        assertEquals(CcEffectKind.RIPPLE, capCutEffectKind("Riak"))
        // Yang tidak ditiru persis harus null supaya dilabeli unsupported.
        assertNull(capCutEffectKind("Border Elektrik"))
        assertNull(capCutEffectKind("Astral"))
    }

    @Test
    fun blendNames() {
        assertEquals(CcBlend.SCREEN, capCutBlend("Filter"))
        assertEquals(CcBlend.LIGHTEN, capCutBlend("Percerah"))
        assertEquals(CcBlend.MULTIPLY, capCutBlend("Geser"))
        assertEquals(CcBlend.NORMAL, capCutBlend("Normal"))
    }

    @Test
    fun audioMergeDropsMutedAndJoinsContiguousBeats() {
        val specs = listOf(
            // Musik utama + duplikat mute per beat (pola template 166/22).
            AudioTrackSpec("u", 0.0, 25.0, 0.0, 1f),
            AudioTrackSpec("u", 15.0, 2.0, 15.0, 0f),
            AudioTrackSpec("u", 17.0, 2.0, 15.0, 0f)
        )
        val merged = mergeCapCutAudio(specs)
        assertEquals(1, merged.size)
        assertEquals(25.0, merged[0].durS, 0.001)

        // 117 segmen per-beat berurutan -> satu spec.
        val beats = (0 until 117).map { i ->
            AudioTrackSpec("u", i * 0.25, 0.25, i * 0.25, 1f)
        }
        val mergedBeats = mergeCapCutAudio(beats)
        assertEquals(1, mergedBeats.size)
        assertEquals(117 * 0.25, mergedBeats[0].durS, 0.001)

        // Speed beda tidak digabung; sumber lompat tidak digabung.
        val mixed = mergeCapCutAudio(
            listOf(
                AudioTrackSpec("u", 0.0, 4.0, 3.74, 1f, speed = 0.8),
                AudioTrackSpec("u", 4.0, 4.0, 0.0, 1f)
            )
        )
        assertEquals(2, mixed.size)
        assertEquals(0.8, mixed[0].speed, 0.001)
    }

    @Test
    fun hexColorParsing() {
        assertEquals(0xFF000000.toInt(), CapCutParser.parseHexColor("#000000FF"))
        assertEquals(0xFFFFFFFF.toInt(), CapCutParser.parseHexColor("#FFFFFF"))
        assertEquals(0x80FF0000.toInt(), CapCutParser.parseHexColor("#FF000080"))
    }
}
