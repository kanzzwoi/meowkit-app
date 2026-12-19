package id.meowku.meowkit.render

import android.net.Uri
import id.meowku.meowkit.data.TemplateItem

/**
 * Modul render template di HP.
 *
 * Riset format template (scene CapCut / Alight Motion) masih berjalan terpisah.
 * Begitu formatnya terbukti, implementasi nyata masuk ke package ini tanpa
 * mengubah UI: cukup ganti [TemplateRendererProvider.current].
 */
interface TemplateRenderer {
    /** true kalau renderer scene sudah tersedia di build ini. */
    val isAvailable: Boolean

    /** Pesan jujur untuk user kalau belum tersedia. */
    val unavailableMessage: String

    suspend fun render(template: TemplateItem, photos: List<Uri>): Result<Uri>
}

object UnavailableRenderer : TemplateRenderer {
    override val isAvailable: Boolean = false
    override val unavailableMessage: String =
        "Render template langsung di HP masih dalam pengerjaan dan belum " +
            "tersedia di versi ini. Kamu sudah bisa pilih foto dan lihat " +
            "urutannya di sini; tombol export akan aktif begitu renderernya jadi."

    override suspend fun render(template: TemplateItem, photos: List<Uri>): Result<Uri> =
        Result.failure(IllegalStateException(unavailableMessage))
}

object TemplateRendererProvider {
    val current: TemplateRenderer = UnavailableRenderer
}
