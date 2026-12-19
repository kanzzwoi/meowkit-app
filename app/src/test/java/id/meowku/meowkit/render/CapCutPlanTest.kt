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

    private fun effect(
        name: String,
        params: Map<String, Float> = emptyMap(),
        tracks: Map<String, CcTrack> = emptyMap()
    ): CcEffect = CcEffect(
        name = name,
        kind = capCutEffectKind(name),
        startUs = 0L,
        durationUs = 2_000_000L,
        renderIndex = 0,
        params = params.mapKeys { "effects_adjust_${it.key}" },
        paramTracks = tracks.mapKeys { "effects_adjust_${it.key}" }
    )

    @Test
    fun englishAliasesMapToSameEffects() {
        // Sensus 21 template: nama Inggris tidak boleh jatuh unsupported.
        assertEquals(CcEffectKind.RADIAL, capCutEffectKind("Magnifying Glass"))
        assertEquals(CcEffectKind.PULSE, capCutEffectKind("Screen Pulse"))
        assertEquals(CcEffectKind.RIPPLE, capCutEffectKind("Ripple"))
        assertEquals(CcEffectKind.BLUR_DIR, capCutEffectKind("Oblique Blur"))
        assertEquals(CcEffectKind.SWIRL, capCutEffectKind("Spinning Space"))
        assertEquals(CcEffectKind.SHARPEN, capCutEffectKind("Smart Sharpen"))
        assertEquals(CcEffectKind.CHROMATIC, capCutEffectKind("Kabur Krom"))
        // Kelas tak tertiru tetap null supaya dilabeli per template.
        assertNull(capCutEffectKind("Electro Border"))
        assertNull(capCutEffectKind("Astral 2"))
        assertNull(capCutEffectKind("Kilauan"))
        assertNull(capCutEffectKind("Gempa Matahari"))
    }

    @Test
    fun effectParamsFollowDraftKeyframes() {
        // Ritme: zoom dari waveform keyframe, bukan sinus bebas.
        val ritme = effect(
            "Ritme Layar",
            mapOf("intensity" to -0.2f, "size" to 0.104f),
            mapOf(
                "intensity" to CcTrack(
                    listOf(
                        CcKeyframe(0L, -0.2f, "Line"),
                        CcKeyframe(1_000_000L, 0.8f, "Line")
                    )
                )
            )
        )
        val zoom0 = capCutEffectParams(ritme, 0L)[0]
        val zoom1 = capCutEffectParams(ritme, 1_000_000L)[0]
        assertTrue(zoom0 < 1f)
        assertTrue(zoom1 > 1.03f)

        // Ruang Berputar: rotate statis raksasa (template 254) di-clamp,
        // tidak menghancurkan frame.
        val ruang = effect(
            "Ruang berputar",
            mapOf("rotate" to 17.453f, "distortion" to 1f, "size" to 1f)
        )
        assertEquals(0.35f, capCutEffectParams(ruang, 0L)[0], 0.001f)
        val ruangNeg = effect(
            "Ruang berputar",
            mapOf("rotate" to -20.912f, "distortion" to 1f, "size" to 1f)
        )
        assertEquals(-0.35f, capCutEffectParams(ruangNeg, 0L)[0], 0.001f)

        // Peregangan: distortion negatif besar (template 267) = bersih
        // di referensi, jadi kekuatan 0; distortion normal 0,16 jalan.
        val stretchNeg = effect(
            "Peregangan Piksel", mapOf("distortion" to -6.136f)
        )
        assertEquals(0f, capCutEffectParams(stretchNeg, 0L)[2], 0.001f)
        val stretch = effect(
            "Peregangan Piksel", mapOf("distortion" to 0.16f)
        )
        assertEquals(0.352f, capCutEffectParams(stretch, 0L)[2], 0.001f)

        // Pantulan: kekuatan dari range, sumbu dari shift.
        val pantulan = effect(
            "Pantulan Segala Arah",
            mapOf(
                "horizontal_shift" to 0.56f, "vertical_shift" to 0.5f,
                "range" to 1f, "rotate" to 1f
            )
        )
        val pp = capCutEffectParams(pantulan, 0L)
        assertEquals(0.56f, pp[0], 0.001f)
        assertEquals(0.3f, pp[2], 0.001f)

        // Guncang: amplitudo sebanding intensity.
        val guncangKecil = effect(
            "Guncang", mapOf("intensity" to 0.05f, "speed" to 1f)
        )
        val guncangBesar = effect(
            "Guncang", mapOf("intensity" to 0.1f, "speed" to 1f)
        )
        assertTrue(
            capCutEffectParams(guncangBesar, 0L)[0] >
                capCutEffectParams(guncangKecil, 0L)[0] * 1.9f
        )

        // Kabur Miring: arah dari rotate, blur 0 = identitas.
        val kabur = effect(
            "Kabur Miring", mapOf("blur" to 0.5f, "rotate" to 0.25f)
        )
        val kp = capCutEffectParams(kabur, 0L)
        assertEquals(0.5f, kp[0], 0.001f)
        assertEquals(0.25f, kp[1], 0.001f)

        // Lensa Pembesar memakai range, bukan intensity yang kosong.
        val lensa = effect("Lensa Pembesar", mapOf("range" to 0.17f))
        assertTrue(capCutEffectParams(lensa, 0L)[2] > 0.3f)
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
