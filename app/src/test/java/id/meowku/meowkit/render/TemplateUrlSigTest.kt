package id.meowku.meowkit.render

import id.meowku.meowkit.data.TemplateItem
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Protokol v2 templateviral: semua unduhan aset
 * (/am/..., /media/..., /font/...) wajib membawa `?s={assetSig}`
 * dari job; tanpa itu server balas 403.
 */
class TemplateUrlSigTest {

    private val sig = "LKYhUi4d_f5EzagAlU2fTg"

    @Test
    fun capcutMediaUrlCarriesAssetSig() {
        assertEquals(
            "https://templateviral.web.id/api/t/34/media/" +
                "SFASMR4Q-SFVL-X6DF-MVUU-274CACKWW5FR?s=$sig",
            CapCutParser.mediaUrl(
                "34", "SFASMR4Q-SFVL-X6DF-MVUU-274CACKWW5FR", sig
            )
        )
    }

    @Test
    fun mediaUrlWithoutSigHasNoQuery() {
        assertEquals(
            "https://templateviral.web.id/api/t/34/media/abc",
            CapCutParser.mediaUrl("34", "abc")
        )
        assertEquals("https://templateviral.web.id/api/t/34/media/abc",
            CapCutParser.mediaUrl("34", "abc", ""))
    }

    @Test
    fun templateItemMediaUrlCarriesAssetSig() {
        val item = TemplateItem(
            id = "34",
            title = "HDR Mam",
            app = "alight-motion",
            ratio = "9:16",
            width = 1080,
            height = 1920,
            durationS = 20.5,
            slots = 6,
            tier = "free"
        )
        assertEquals(
            "https://templateviral.web.id/api/t/34/media/abc?s=$sig",
            item.mediaUrl("abc", sig)
        )
        assertEquals(
            "https://templateviral.web.id/api/t/34/media/abc",
            item.mediaUrl("abc")
        )
    }
}
