package id.meowku.meowkit.storage

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import id.meowku.meowkit.MainActivity
import id.meowku.meowkit.R
import id.meowku.meowkit.render.RenderStatus
import id.meowku.meowkit.render.TemplateJob
import id.meowku.meowkit.render.RenderSession
import id.meowku.meowkit.render.VideoExporter
import id.meowku.meowkit.render.nextQueuedIndex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Render latar belakang v0.6.5: foreground service sticky, maks 1
 * render berjalan, sisanya antre FIFO di Storage.
 *
 * - Menghapus aplikasi dari recent apps TIDAK menghentikan render
 *   ([onTaskRemoved] sengaja tidak stop service).
 * - Batas jujur Android: force stop dari Pengaturan, atau proses
 *   dibunuh sistem/hemat baterai (mis. Realme), tetap bisa
 *   menghentikan render. Keadaan persisten di [RenderStore] membuat
 *   render itu tercatat Terhenti + bisa Coba lagi saat aplikasi
 *   dibuka lagi, bukan hilang diam-diam.
 * - Hasil masuk Storage internal, tidak otomatis ke galeri.
 */
class RenderService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var processingJob: Job? = null
    private var currentRenderJob: Job? = null
    @Volatile private var cancelRequestedFor: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RenderStore.init(this)
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_JOB_ID)
                if (id != null) cancelJob(id)
                if (processingJob?.isActive != true) {
                    // Dibangunkan hanya untuk membatalkan antrean:
                    // penuhi kewajiban foreground lalu berhenti bila
                    // tidak ada render lain yang menunggu.
                    startForegroundCompat(
                        progressNotification(null, 0, "Membatalkan render…")
                    )
                    if (RenderStore.jobs.value.any {
                            it.status == RenderStatus.QUEUED
                        }
                    ) {
                        startProcessing()
                    } else {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
            else -> startProcessing()
        }
        // Sticky: bila proses dibunuh, sistem boleh menghidupkan lagi
        // service; antrean QUEUED dilanjutkan, RUNNING lama tercatat
        // Terhenti lewat rekonsiliasi (tidak diulang diam-diam).
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Sengaja kosong: swipe dari recent apps tidak boleh
        // menghentikan render yang sedang berjalan/antre.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun cancelJob(id: String) {
        val job = RenderStore.job(id) ?: return
        when (job.status) {
            RenderStatus.QUEUED -> {
                RenderStore.delete(this, id)
                refreshForegroundNotification()
            }
            RenderStatus.RUNNING -> {
                cancelRequestedFor = id
                currentRenderJob?.cancel()
            }
            else -> Unit
        }
    }

    private fun startProcessing() {
        if (processingJob?.isActive == true) {
            refreshForegroundNotification()
            return
        }
        // Foreground segera supaya render aman di latar belakang,
        // bahkan sebelum item pertama diambil dari antrean.
        startForegroundCompat(progressNotification(null, 0, "Menyiapkan render…"))
        processingJob = scope.launch {
            try {
                RenderStore.reconcileAndCleanup(this@RenderService)
                while (true) {
                    val jobs = RenderStore.jobs.value
                    val index = nextQueuedIndex(
                        jobs.map { it.status },
                        jobs.map { it.createdAtMs }
                    )
                    if (index < 0) break
                    val record = jobs[index]
                    currentRenderJob = launch { runOne(record) }
                    currentRenderJob?.join()
                    currentRenderJob = null
                }
            } finally {
                processingJob = null
                if (RenderStore.jobs.value.any { it.status == RenderStatus.QUEUED }) {
                    // Antrean baru masuk tepat saat loop selesai.
                    startProcessing()
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun runOne(record: RenderJobRecord) {
        val id = record.id
        RenderStore.markRunning(id)
        startForegroundCompat(progressNotification(record, 0, "Memulai render…"))
        val outFile = File(RenderStore.videosDir(this), "$id.mp4")
        var session: RenderSession? = null
        try {
            val item = record.toTemplateItem()
            val missing = record.photoPaths.withIndex().firstOrNull { (_, path) ->
                !File(path).exists() || File(path).length() == 0L
            }
            check(missing == null) {
                "Foto sumber slot ${(missing?.index ?: 0) + 1} sudah tidak tersedia " +
                    "di penyimpanan aplikasi. Buka templatenya dan export lagi ya."
            }
            val plan = TemplateJob.loadPlan(item)
            val photos = record.photoPaths.map { Uri.fromFile(File(it)) }
            val prepared = RenderSession.prepare(this, item, plan, photos)
            session = prepared
            var lastNotified = -1
            val result = VideoExporter.exportToFile(
                this, prepared, record.toSettings(), outFile
            ) { percent, stage ->
                RenderStore.updateProgress(id, percent, stage)
                if (percent != lastNotified) {
                    lastNotified = percent
                    notifyProgress(record, percent, stage)
                }
            }
            val thumbPath = makeThumbnail(outFile, id)
            RenderStore.markDone(
                id = id,
                outputPath = outFile.absolutePath,
                thumbPath = thumbPath,
                sizeBytes = outFile.length(),
                audioIncluded = result.audioIncluded,
                notes = result.notes
            )
            notifyDone(record)
            scheduleCleanupAlarm(this)
        } catch (e: CancellationException) {
            outFile.delete()
            RenderStore.markFailed(
                id,
                if (cancelRequestedFor == id) "Render dibatalkan. Video belum tersimpan."
                else "Render terhenti sebelum selesai. Ketuk Coba lagi untuk mengulang.",
                interrupted = cancelRequestedFor != id
            )
            if (cancelRequestedFor == id) cancelRequestedFor = null
        } catch (e: Exception) {
            outFile.delete()
            RenderStore.markFailed(
                id,
                "Export gagal: ${e.message ?: "kesalahan tidak dikenal"}. " +
                    "Ketuk Coba lagi, atau buka templatenya dan pilih foto lain " +
                    "kalau fotonya bermasalah."
            )
            notifyFailed(record)
        } finally {
            try {
                session?.release()
            } catch (e: Exception) {
                // Cleanup sesi gagal tidak mengubah hasil render.
            }
        }
    }

    private fun makeThumbnail(video: File, id: String): String {
        return try {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(video.absolutePath)
                val frame: Bitmap? = retriever.getFrameAtTime(
                    500_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                ) ?: retriever.frameAtTime
                if (frame == null) return ""
                val thumb = File(RenderStore.thumbsDir(this), "$id.jpg")
                thumb.outputStream().use { out ->
                    frame.compress(Bitmap.CompressFormat.JPEG, 80, out)
                }
                frame.recycle()
                thumb.absolutePath
            } finally {
                retriever.release()
            }
        } catch (e: Exception) {
            ""
        }
    }

    // ------------------------------------------------------------ notifikasi

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_PROGRESS, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_PROGRESS, notification)
        }
    }

    private fun refreshForegroundNotification() {
        val jobs = RenderStore.jobs.value
        val running = jobs.firstOrNull { it.status == RenderStatus.RUNNING }
        val queued = jobs.count { it.status == RenderStatus.QUEUED }
        val text = when {
            running != null -> "${running.progress}% · ${running.stage}" +
                if (queued > 0) " · $queued antre" else ""
            queued > 0 -> "$queued render antre"
            else -> "Render selesai"
        }
        startForegroundCompat(progressNotification(running, running?.progress ?: 0, text))
    }

    private fun notifyProgress(record: RenderJobRecord, percent: Int, stage: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(
                NOTIF_PROGRESS,
                progressNotification(record, percent, "$percent% · $stage")
            )
        } catch (e: SecurityException) {
            // Izin notifikasi ditolak: render tetap jalan, progres
            // terlihat di Storage.
        }
    }

    private fun progressNotification(
        record: RenderJobRecord?,
        percent: Int,
        text: String
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(
                if (record != null) "Merender: ${record.title}" else "Meowkit merender video"
            )
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openStorageIntent(record?.id))
            .setProgress(100, percent.coerceIn(0, 100), record == null)
        if (record != null) {
            val cancelIntent = Intent(this, RenderService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_JOB_ID, record.id)
            }
            val cancelPending = PendingIntent.getService(
                this, record.id.hashCode(), cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Batalkan", cancelPending
            )
        }
        return builder.build()
    }

    private fun notifyDone(record: RenderJobRecord) {
        notifyResult(
            record,
            "Video selesai: ${record.title}",
            "Tersimpan di Storage 24 jam. Ketuk untuk putar, simpan ke galeri, atau bagikan."
        )
    }

    private fun notifyFailed(record: RenderJobRecord) {
        notifyResult(
            record,
            "Render gagal: ${record.title}",
            "Ketuk untuk lihat di Storage dan coba lagi."
        )
    }

    private fun notifyResult(record: RenderJobRecord, title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openStorageIntent(record.id))
            .build()
        try {
            manager.notify(NOTIF_RESULT_BASE + (record.id.hashCode() and 0x3FF), notification)
        } catch (e: SecurityException) {
            // Izin notifikasi ditolak: hasil tetap terlihat di Storage.
        }
    }

    private fun openStorageIntent(jobId: String?): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_STORAGE, true)
            if (jobId != null) putExtra(EXTRA_JOB_ID, jobId)
        }
        return PendingIntent.getActivity(
            this, (jobId ?: "storage").hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val ACTION_START = "id.meowku.meowkit.action.START_RENDER"
        const val ACTION_CANCEL = "id.meowku.meowkit.action.CANCEL_RENDER"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_OPEN_STORAGE = "open_storage"
        private const val CHANNEL_ID = "meowkit_render"
        private const val NOTIF_PROGRESS = 6101
        private const val NOTIF_RESULT_BASE = 6200

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java)
                ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Render video",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Progres, selesai, dan gagal render template Meowkit"
                }
            )
        }

        /** Mulai/lanjutkan antrean render latar belakang. */
        fun start(context: Context) {
            ensureChannel(context)
            val intent = Intent(context, RenderService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context, jobId: String) {
            val intent = Intent(context, RenderService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_JOB_ID, jobId)
            }
            // Service mungkin belum jalan (antrean dari sesi lama):
            // startForegroundService mewajibkan startForeground cepat,
            // yang dilakukan startProcessing/refresh di service.
            ContextCompat.startForegroundService(context, intent)
        }

        /**
         * Alarm inexact untuk menghapus video Storage yang lewat 24 jam
         * walau aplikasi tidak dibuka. Tanpa izin alarm eksak; cek saat
         * aplikasi dibuka tetap jadi pengaman utama.
         */
        fun scheduleCleanupAlarm(context: Context) {
            RenderStore.init(context)
            val next = RenderStore.nextExpiryMs() ?: return
            val alarm = context.getSystemService(AlarmManager::class.java) ?: return
            val intent = Intent(context, StorageCleanupReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context, 6102, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
            } catch (e: Exception) {
                // Alarm gagal bukan fatal: pembersihan jalan saat
                // aplikasi/Storage dibuka berikutnya.
            }
        }
    }
}

/** Penerima alarm pembersihan Storage 24 jam. */
class StorageCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        RenderStore.init(context)
        RenderStore.reconcileAndCleanup(context)
        RenderService.scheduleCleanupAlarm(context)
    }
}
