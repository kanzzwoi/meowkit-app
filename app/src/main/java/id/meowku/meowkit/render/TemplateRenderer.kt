package id.meowku.meowkit.render

import android.content.Context
import android.net.Uri
import id.meowku.meowkit.data.TemplateItem

/**
 * Modul render template di HP (v0.3.0).
 *
 * - Alight Motion: scene dirender native termasuk efek shader aslinya
 *   (.frag diunduh runtime), grup bersarang, dan teks gambar ulang.
 * - CapCut: [CapCutPlan] renderer pendekatan native dari draft
 *   (keyframe/layer/overlay/efek dominan/musik segmen), bukan mesin
 *   CapCut; yang tidak ditiru dilabeli di plan.
 * - Fallback: mode sederhana mengikuti timing slot.
 * Preview editor dan export MP4 memakai [RenderSession] yang sama.
 */
interface TemplateRenderer {
    /** Baca rencana render (mode, efek didukung/belum, musik) untuk UI. */
    suspend fun loadPlan(template: TemplateItem): RenderPlan

    /** Siapkan sesi preview+export untuk foto per slot (null = kosong). */
    suspend fun prepareSession(
        context: Context,
        template: TemplateItem,
        plan: RenderPlan,
        photos: List<Uri?>
    ): RenderSession

    /** Export video ke galeri. [onProgress] persen 0..100 + label tahap. */
    suspend fun export(
        context: Context,
        session: RenderSession,
        settings: ExportSettings,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult
}

object NativeRenderer : TemplateRenderer {
    override suspend fun loadPlan(template: TemplateItem): RenderPlan =
        TemplateJob.loadPlan(template)

    override suspend fun prepareSession(
        context: Context,
        template: TemplateItem,
        plan: RenderPlan,
        photos: List<Uri?>
    ): RenderSession = RenderSession.prepare(context, template, plan, photos)

    override suspend fun export(
        context: Context,
        session: RenderSession,
        settings: ExportSettings,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult = VideoExporter.export(context, session, settings, onProgress)
}

object TemplateRendererProvider {
    val current: TemplateRenderer = NativeRenderer
}
