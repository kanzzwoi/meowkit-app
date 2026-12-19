package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderPlanTest {

    @Test
    fun affineFromMatrix16MapsLayerCenterToCenterNorm() {
        // Template 208 layer 0 frame 0: acLayerToScreen + acLayerCenterNorm [0.5, 0.5]
        val m = floatArrayOf(
            1.6526f, 0f, 0f, -0.3263f,
            0f, 1.6526f, 0f, -0.3263f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val affine = Affine.fromMatrix16(m)
        assertEquals(0.5f, affine.mapX(0.5f, 0.5f), 0.001f)
        assertEquals(0.5f, affine.mapY(0.5f, 0.5f), 0.001f)
    }

    @Test
    fun affineHandlesRotation() {
        // Template 208 layer 30 di tengah: pusat tetap [0.5, 0.5] walau berputar.
        val m = floatArrayOf(
            -0.166f, -1.8152f, 0f, 1.4906f,
            0.2133f, -0.4469f, 0f, 0.6168f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val affine = Affine.fromMatrix16(m)
        assertEquals(0.5f, affine.mapX(0.5f, 0.5f), 0.001f)
        assertEquals(0.5f, affine.mapY(0.5f, 0.5f), 0.001f)
    }

    @Test
    fun affineConvertsBottomOriginEmbedToTopOrigin() {
        // Embed teks template 295: diag [0.889397, 1.562345],
        // translasi [0.008433, -0.317814] (GL bottom-origin).
        // Hasil top-origin: y = 1.562345*v + (1+0.317814-1.562345),
        // jadi sudut atas embed (v=0) di y=-0.2445 (di atas layar,
        // scene 9:16 di root 1:1) dan v=0.915 (held bawah) ~1.185.
        val m = FloatArray(16)
        m[0] = 0.889397f; m[3] = 0.008433f
        m[5] = 1.562345f; m[7] = -0.317814f
        val affine = Affine.fromMatrix16(m)
        assertEquals(0.008433f, affine.mapX(0f, 0f), 0.001f)
        assertEquals(-0.2445f, affine.mapY(0f, 0f), 0.001f)
        assertEquals(1.3178f, affine.mapY(0f, 1f), 0.001f)
        // Pusat layer tetap di centerNorm terbalik-y yang benar.
        assertEquals(0.4531f, affine.mapX(0.5f, 0.5f), 0.001f)
        assertEquals(0.5367f, affine.mapY(0.5f, 0.5f), 0.001f)
    }

    @Test
    fun partAnimReadsMbTrackPerPiece() {
        // parts.mb stride-4 [rotasi, offsetY, alpha, 0] baked/frame.
        val tracks = floatArrayOf(
            -15f, 1.0f, 0f, 0f,
            -7f, 0.5f, 0.5f, 0f,
            0f, 0f, 1f, 0f
        )
        val mb = ParamValue("vec4", 4, null, TrackRef(0, 4))
        assertEquals(0f, partAnimAt(mb, 0, tracks).alpha, 0.001f)
        assertEquals(0.5f, partAnimAt(mb, 1, tracks).alpha, 0.001f)
        assertEquals(-7f, partAnimAt(mb, 1, tracks).rotationDeg, 0.001f)
        assertEquals(1f, partAnimAt(mb, 99, tracks).alpha, 0.001f)
        // Tanpa mb: statis penuh seperti perilaku lama.
        assertEquals(1f, partAnimAt(null, 0, null).alpha, 0.001f)
    }

    @Test
    fun trackRefIndexClampsToBuffer() {
        val ref = TrackRef(offset = 100, stride = 16)
        assertEquals(100, ref.indexAt(0, 1000))
        assertEquals(100 + 5 * 16, ref.indexAt(5, 1000))
        assertEquals(1000 - 16, ref.indexAt(10_000, 1000))
        assertEquals(100, ref.indexAt(-3, 1000))
    }

    @Test
    fun layerOrderIsBackToFront() {
        // Array belakang-ke-depan: indeks kecil digambar duluan (di belakang),
        // z negatif paling belakang, pinnedLast paling depan.
        // Bukti template 295: foto slot 0-58, embed teks 69, watermark 71-74.
        val keys = listOf(
            LayerOrderKey(false, 0f, 0),
            LayerOrderKey(false, 0f, 5),
            LayerOrderKey(false, -900.5f, 3),
            LayerOrderKey(true, 0f, 1)
        )
        val sorted = keys.sorted()
        assertEquals(listOf(3, 0, 5, 1), sorted.map { it.index })
    }

    @Test
    fun sceneFrameAtClamps() {
        assertEquals(0, sceneFrameAt(0, 60, 903))
        assertEquals(60, sceneFrameAt(1_000_000, 60, 903))
        assertEquals(902, sceneFrameAt(999_000_000, 60, 903))
        assertEquals(0, sceneFrameAt(-5, 60, 903))
    }

    @Test
    fun outputSizeCapsAt720x1280Equivalent() {
        assertEquals(720 to 1280, outputSize(1080, 1920))
        assertEquals(720 to 1280, outputSize(720, 1280))
        assertEquals(720 to 720, outputSize(1080, 1080))
        assertEquals(1280 to 720, outputSize(1920, 1080))
        // Tidak upscale.
        assertEquals(480 to 854, outputSize(480, 854))
    }

    @Test
    fun slotSegmentsFollowStartUs() {
        // Template 208: slot mulai 0 / 4,016667 / 9,833333 dtk, durasi 15,05 dtk.
        val segments = buildSlotSegments(
            listOf(0L, 4_016_667L, 9_833_333L), 15_050_000L, 3
        )
        assertEquals(3, segments.size)
        assertEquals(0L, segments[0].startUs)
        assertEquals(4_016_667L, segments[0].endUs)
        assertEquals(9_833_333L, segments[2].startUs)
        assertEquals(15_050_000L, segments[2].endUs)
        assertEquals(1, segmentIndexAt(segments, 5_000_000L))
        assertEquals(2, segmentIndexAt(segments, 14_000_000L))
    }

    @Test
    fun slotSegmentsHandleDuplicateStartsAndLateFirst() {
        // Kolase: beberapa slot mulai di waktu yang sama; foto pertama
        // tetap tampil dari 0 supaya tidak ada layar hitam.
        val segments = buildSlotSegments(
            listOf(2_300_000L, 4_116_667L, 4_116_667L, 8_350_000L),
            18_600_000L, 4
        )
        assertEquals(4, segments.size)
        assertEquals(0L, segments.first().startUs)
        assertEquals(18_600_000L, segments.last().endUs)
        // Semua foto kebagian tampil, segmen tidak tumpang tindih.
        assertEquals(setOf(0, 1, 2, 3), segments.map { it.photoIndex }.toSet())
        for (i in 1 until segments.size) {
            assertTrue(segments[i].startUs >= segments[i - 1].endUs - 1)
            assertTrue(segments[i].durationUs > 0)
        }
    }

    @Test
    fun slotSegmentsFallbackEqualSplit() {
        val segments = buildSlotSegments(emptyList(), 12_000_000L, 3)
        assertEquals(3, segments.size)
        assertEquals(0L, segments[0].startUs)
        assertEquals(4_000_000L, segments[1].startUs)
        assertEquals(12_000_000L, segments[2].endUs)
    }

    @Test
    fun crossfadeAndKenBurns() {
        val segment = SlotSegment(1, 4_000_000L, 8_000_000L)
        assertEquals(0f, crossfadeAlpha(segment, 4_000_000L), 0.001f)
        assertEquals(0.5f, crossfadeAlpha(segment, 4_175_000L), 0.001f)
        assertEquals(1f, crossfadeAlpha(segment, 5_000_000L), 0.001f)
        assertEquals(1f, kenBurnsScale(0, 0f), 0.001f)
        assertEquals(1.07f, kenBurnsScale(0, 1f), 0.001f)
        assertEquals(1.07f, kenBurnsScale(1, 0f), 0.001f)
        assertEquals(1f, kenBurnsScale(1, 1f), 0.001f)
    }

    @Test
    fun coverCropRectCenters() {
        // Foto landscape ke slot portrait 9:16 -> crop kiri-kanan.
        val crop = coverCropRect(1920, 1080, 9f / 16f)
        assertEquals(1080, crop.height)
        assertEquals(608, crop.width)
        assertEquals((1920 - 608) / 2, crop.left)
        // Aspek sama -> utuh.
        val full = coverCropRect(720, 1280, 9f / 16f)
        assertEquals(720, full.width)
        assertEquals(1280, full.height)
    }

    @Test
    fun prettyEffectNames() {
        assertEquals(
            "Motion Blur",
            prettyEffectName("com.alightcreative.effects.motionblur4")
        )
        assertEquals("Tile (pola berulang)", prettyEffectName("com.alightcreative.effects.tile"))
        assertEquals("Shadow", prettyEffectName("com.alightcreative.internal.shadow"))
        assertTrue(prettyEffectName("com.alightcreative.effects.sesuatu9").isNotBlank())
    }

    @Test
    fun previewSizeIsSmallerThanExportButSameAspect() {
        assertEquals(360 to 640, previewSize(1080, 1920))
        assertEquals(360 to 360, previewSize(1080, 1080))
        assertEquals(640 to 360, previewSize(1920, 1080))
        // Tidak upscale template kecil.
        assertEquals(360 to 640, previewSize(360, 640))
    }

    @Test
    fun formatTimeLabels() {
        assertEquals("0:00", formatTimeLabel(0.0))
        assertEquals("0:07", formatTimeLabel(7.9))
        assertEquals("1:05", formatTimeLabel(65.0))
        assertEquals("0:00", formatTimeLabel(-3.0))
    }

    @Test
    fun paramValueConstAndTrack() {
        val const = ParamValue("vec2", 2, floatArrayOf(3f, 4f), null)
        assertEquals(3f, const.at(10, null)[0], 0.001f)
        assertEquals(4f, const.at(10, null)[1], 0.001f)

        val tracks = floatArrayOf(0f, 0f, 1f, 2f, 3f, 4f, 5f, 6f)
        val tracked = ParamValue("float", 1, null, TrackRef(offset = 2, stride = 1))
        assertEquals(1f, tracked.scalarAt(0, tracks), 0.001f)
        assertEquals(4f, tracked.scalarAt(3, tracks), 0.001f)
        // Frame di luar buffer di-clamp, bukan crash.
        assertEquals(6f, tracked.scalarAt(999, tracks), 0.001f)

        val boolTrack = ParamValue("bool", 1, null, TrackRef(offset = 0, stride = 1))
        assertEquals(false, boolTrack.boolAt(0, floatArrayOf(0f, 1f)))
        assertEquals(true, boolTrack.boolAt(1, floatArrayOf(0f, 1f)))
    }

    @Test
    fun paramComponentsByType() {
        assertEquals(1, paramComponents("float"))
        assertEquals(1, paramComponents("bool"))
        assertEquals(1, paramComponents("int"))
        assertEquals(2, paramComponents("vec2"))
        assertEquals(4, paramComponents("vec4"))
        assertEquals(16, paramComponents("mat4"))
    }

    @Test
    fun audioWindowAndPts() {
        // Musik mulai di detik 30 file, video 19 detik:
        // sample 29,9 dtk dibuang, 30 dtk jadi PTS 0, 49 dtk di luar jendela.
        val start = 30_000_000L
        val dur = 19_000_000L
        assertEquals(false, audioWindowContains(29_900_000L, start, dur))
        assertEquals(true, audioWindowContains(30_000_000L, start, dur))
        assertEquals(true, audioWindowContains(48_900_000L, start, dur))
        assertEquals(false, audioWindowContains(49_000_000L, start, dur))
        assertEquals(0L, audioOutputPtsUs(30_000_000L, start))
        assertEquals(5_000_000L, audioOutputPtsUs(35_000_000L, start))
    }

    @Test
    fun exportSettingsSizes() {
        assertEquals(720 to 1280, outputSizeFor(1080, 1920, ExportSettings.HD))
        assertEquals(1080 to 1080, outputSizeFor(1080, 1080, ExportSettings.FULL_HD))
        assertEquals(540 to 540, outputSizeFor(1080, 1080, ExportSettings.HEMAT))
        // Tidak upscale melewati scene.
        assertEquals(720 to 720, outputSizeFor(720, 720, ExportSettings.FULL_HD))
        assertEquals(true, estimatedExportMb(720, 1280, ExportSettings.HD, 19.0) > 1.0)
    }

    @Test
    fun catalogAutoplayOnlyAfterIdle() {
        val visible = listOf("a", "b", "c", "d", "e")
        // Baru berhenti / masih scroll: cover diam, tidak ada pemutar.
        assertTrue(catalogAutoplayKeys(visible, false, 1_000, true).isEmpty())
        assertTrue(catalogAutoplayKeys(visible, true, 10_000, true).isEmpty())
        assertTrue(catalogAutoplayKeys(visible, false, 10_000, false).isEmpty())
        // Berdiam >2 detik: maks 2 kartu di TENGAH area terlihat,
        // bukan yang paling atas.
        assertEquals(setOf("b", "c"), catalogAutoplayKeys(visible, false, 2_001, true))
        assertEquals(
            setOf("b", "c", "d"),
            catalogAutoplayKeys(visible, false, 5_000, true, maxPlayers = 3)
        )
        // Daftar terlihat pendek: semua yang ada, tanpa keluar batas.
        assertEquals(
            setOf("a"),
            catalogAutoplayKeys(listOf("a"), false, 5_000, true)
        )
    }

    @Test
    fun catalogHeaderCollapsesOnScroll() {
        assertEquals(false, catalogHeaderCollapsed(0, 0))
        assertEquals(false, catalogHeaderCollapsed(0, 10))
        assertEquals(true, catalogHeaderCollapsed(0, 100))
        assertEquals(true, catalogHeaderCollapsed(2, 0))
    }

    @Test
    fun previewStopsAtEndNoLoop() {
        val dur = 19_000_000L
        assertEquals(PreviewEndState(5_000_000L, false), previewPositionAt(0L, 5_000_000L, dur))
        assertEquals(PreviewEndState(dur, true), previewPositionAt(18_000_000L, 2_000_000L, dur))
        assertEquals(PreviewEndState(dur, true), previewPositionAt(dur, 1_000_000L, dur))
    }

    @Test
    fun exportFpsOptions() {
        assertEquals(60, ExportSettings.HD.withFps(60).fps)
        assertEquals(30, ExportSettings.HD.withFps(24).fps)
        assertEquals(570, exportFrameCount(19_000_000L, 30))
        assertEquals(1140, exportFrameCount(19_000_000L, 60))
        assertTrue(
            estimatedExportMb(720, 1280, ExportSettings.HD.withFps(60), 19.0) >
                estimatedExportMb(720, 1280, ExportSettings.HD.withFps(30), 19.0)
        )
    }

    @Test
    fun cropTransformRect() {
        // Tengah tanpa zoom = cover crop biasa.
        assertEquals(
            coverCropRect(1000, 500, 1f),
            cropRectForTransform(1000, 500, 1f, CropTransform())
        )
        // Zoom 2x: rect separuh, tetap di dalam gambar dan rasio terjaga.
        val zoomed = cropRectForTransform(1000, 500, 1f, CropTransform(scale = 2f))
        assertEquals(250, zoomed.width)
        assertEquals(250, zoomed.height)
        // Pan ekstrem tetap ter-clamp di dalam gambar.
        val panned = cropRectForTransform(1000, 500, 1f, CropTransform(2f, 0.5f, -0.5f))
        assertTrue(panned.left >= 0 && panned.right <= 1000)
        assertTrue(panned.top >= 0 && panned.bottom <= 500)
        // Rasio 9:16 dari foto landscape.
        val tall = cropRectForTransform(1920, 1080, 9f / 16f, CropTransform())
        assertEquals(9f / 16f, tall.width.toFloat() / tall.height, 0.01f)
    }

    @Test
    fun fittedCanvasHasNoBlackBars() {
        // Ruang 332x520 (editor 360px), template 1:1 -> persegi 332x332.
        assertEquals(332f to 332f, fittedCanvasSize(332f, 520f, 1f))
        // 9:16 -> tinggi penuh.
        val (w, h) = fittedCanvasSize(332f, 520f, 9f / 16f)
        assertEquals(520f, h, 0.1f)
        assertEquals(9f / 16f, w / h, 0.001f)
        // 16:9 -> lebar penuh.
        assertEquals(332f to 186.75f, fittedCanvasSize(332f, 520f, 16f / 9f))
    }

    @Test
    fun pinnedLastDrawsInFrontOfHigherZ() {
        // pinnedLast (697 layer di sensus) selalu paling depan,
        // lalu z menaik, lalu indeks array.
        val pinned = LayerOrderKey(pinnedLast = true, z = -100f, index = 0)
        val highZ = LayerOrderKey(pinnedLast = false, z = 100f, index = 9)
        assertTrue(pinned > highZ)
        assertTrue(
            LayerOrderKey(false, 1f, 0) < LayerOrderKey(false, 2f, 0)
        )
        assertTrue(
            LayerOrderKey(false, 1f, 0) < LayerOrderKey(false, 1f, 1)
        )
    }

    @Test
    fun blendModesMapToShaderFallback() {
        // Semua mode sensus dikenal; yang tidak tepat lewat glBlendFunc
        // memakai shader composite, bukan diam-diam normal.
        assertEquals(BlendMode.OVERLAY, blendModeOf("overlay"))
        assertEquals(BlendMode.HUE, blendModeOf("hue"))
        assertEquals(BlendMode.LUMINANCE, blendModeOf("luminance"))
        assertEquals(BlendMode.LINEAR_DODGE, blendModeOf("linear-dodge"))
        assertEquals(BlendMode.NORMAL, blendModeOf("tidak-ada"))
        assertTrue(BlendMode.MASK.usesGlBlendFunc())
        assertTrue(BlendMode.SCREEN.usesGlBlendFunc())
        assertTrue(!BlendMode.OVERLAY.usesGlBlendFunc())
        assertTrue(!BlendMode.DIFF.usesGlBlendFunc())
    }

    @Test
    fun copyAffineMapsUnitLayerToCopyRect() {
        // Copy template 100: mat4 sx=161, sy=286, tx=14.8, ty=-175,
        // alpha 0.034, warna putih; layer 200x200.
        val v = FloatArray(24)
        v[0] = 161f; v[3] = 14.8f; v[5] = 286f; v[7] = -175f
        v[10] = 1f; v[15] = 1f; v[16] = 0.034f; v[17] = 0.034f
        v[18] = 1f; v[20] = 1f; v[21] = 1f; v[22] = 1f; v[23] = 1f
        val affine = copyAffine(200f, 200f, v, 0)
        // Pusat copy di pusat layer + offset piksel (y ke atas dibalik).
        assertEquals(0.5f + 14.8f / 200f, affine.mapX(0.5f, 0.5f), 0.001f)
        assertEquals(0.5f + 175f / 200f, affine.mapY(0.5f, 0.5f), 0.001f)
        // Lebar copy 161 piksel dari layer 200.
        assertEquals(
            161f / 200f,
            affine.mapX(1f, 0.5f) - affine.mapX(0f, 0.5f), 0.001f
        )
        assertEquals(0.034f, copyAlpha(v, 0), 0.0001f)
    }

    @Test
    fun sdfAlphaFromSignedDistance() {
        // 128 = tepi, 0 = dalam jauh, 255 = luar jauh (reach 15.74).
        assertEquals(0f, sdfDist(128, 15.74f), 0.01f)
        assertTrue(sdfDist(0, 15.74f) > 15f)
        assertTrue(sdfDist(255, 15.74f) < -15f)
        // Fill penuh di dalam, kosong di luar, setengah di tepi.
        assertEquals(1f, sdfFillAlpha(10f, 3f), 0.001f)
        assertEquals(0f, sdfFillAlpha(-10f, 3f), 0.001f)
        assertEquals(0.5f, sdfFillAlpha(0f, 3f), 0.001f)
        // Stroke size 4: penuh di tepi, hilang 4 piksel dari tepi.
        assertEquals(1f, sdfStrokeAlpha(0f, 4f, 1f), 0.001f)
        assertEquals(0f, sdfStrokeAlpha(4f, 4f, 1f), 0.001f)
        assertEquals(0f, sdfStrokeAlpha(-4f, 4f, 1f), 0.001f)
    }

    @Test
    fun polyPointsTrackPerFrame() {
        // Titik poly animasi: stride 20 float (5 vec4), frame bergeser.
        val tracks = FloatArray(60) { it.toFloat() }
        val track = TrackRef(offset = 0, stride = 20)
        val frame1 = polyPointsAt(null, track, 1, tracks)
        assertEquals(20f, frame1[0], 0.001f)
        assertEquals(20, frame1.size)
        // Statis apa adanya (padding ditangani kontur).
        val static = floatArrayOf(1f, 2f, 3f, 4f, 0f, 0f)
        assertEquals(6, polyPointsAt(static, null, 0, null).size)
    }

    @Test
    fun composeAffineAppliesInnerFirst() {
        val outer = Affine(2f, 0f, 0.1f, 0f, 2f, 0.2f)
        val inner = Affine(1f, 0f, 0.5f, 0f, 1f, -0.5f)
        val composed = composeAffine(outer, inner)
        assertEquals(2f * 0.5f + 0.1f, composed.mapX(0f, 0f), 0.001f)
        assertEquals(2f * -0.5f + 0.2f, composed.mapY(0f, 0f), 0.001f)
    }
}
