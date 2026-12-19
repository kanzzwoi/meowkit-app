package id.meowku.meowkit.render

import android.content.Context
import android.net.Uri
import id.meowku.meowkit.data.TemplateItem

/**
 * Modul render template di HP (v0.2.0).
 *
 * - Alight Motion: subset layer dirender native dari data job template
 *   (timing, urutan, opacity, transform, fill media/warna/gradien);
 *   efek shader yang belum didukung didaftar jujur di UI.
 * - CapCut / fallback: mode sederhana mengikuti timing slot.
 * Export MP4 nyata lewat MediaCodec, musik template ikut di-mux.
 */
interface TemplateRenderer {
    /** Baca rencana render (mode, efek belum didukung, musik) untuk UI. */
    suspend fun loadPlan(template: TemplateItem): RenderPlan

    /** Export video ke galeri. [onProgress] persen 0..100 + label tahap. */
    suspend fun export(
        context: Context,
        template: TemplateItem,
        plan: RenderPlan,
        photos: List<Uri>,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult
}

object NativeRenderer : TemplateRenderer {
    override suspend fun loadPlan(template: TemplateItem): RenderPlan =
        TemplateJob.loadPlan(template)

    override suspend fun export(
        context: Context,
        template: TemplateItem,
        plan: RenderPlan,
        photos: List<Uri>,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult = VideoExporter.export(context, template, plan, photos, onProgress)
}

object TemplateRendererProvider {
    val current: TemplateRenderer = NativeRenderer
}
