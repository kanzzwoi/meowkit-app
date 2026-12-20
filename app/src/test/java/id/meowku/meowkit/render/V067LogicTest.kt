package id.meowku.meowkit.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Logika v0.6.7: teks tidak kena demand-rect, preview v0.6.5. */
class V067LogicTest {

    @Test
    fun demandRectOnlyForShapeLayers() {
        // Kelas bug teks hilang sebagian (template 59, 20 Des 2026):
        // teks dan embed berisi teks tidak boleh dipotong rect
        // perkiraan, shape tetap hemat.
        assertTrue(demandRectAllowedForKind(LayerKind.SHAPE))
        assertFalse(demandRectAllowedForKind(LayerKind.TEXT))
        assertFalse(demandRectAllowedForKind(LayerKind.EMBED))
    }

    @Test
    fun previewResolutionBackToV065() {
        assertEquals(listOf(540, 360, 270), PREVIEW_LONG_SIDES)
        assertEquals(304 to 540, previewSize(1080, 1920))
    }
}
