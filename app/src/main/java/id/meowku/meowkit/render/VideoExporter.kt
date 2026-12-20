package id.meowku.meowkit.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import id.meowku.meowkit.data.TemplateItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class ExportResult(
    val uri: Uri,
    val displayName: String,
    val audioIncluded: Boolean,
    val notes: List<String>
)

/**
 * Export MP4 nyata di HP:
 * 1. Frame dirender sesi render yang sama dengan preview editor
 *    (layer + efek AM via OpenGL / mode sederhana Canvas), lalu digambar
 *    ke input surface MediaCodec AVC (hardware)
 *    dengan presentation time persis, 30 fps, maks setara 720x1280.
 * 2. Musik template diunduh lalu di-mux: AAC disalin apa adanya, format
 *    lain (mis. MP3) di-transcode ke AAC. Gagal audio tidak menggagalkan
 *    video; hasilnya diberi catatan jujur.
 * 3. Hasil ditulis ke file tujuan pemanggil. Sejak v0.6.5 export masuk
 *    Storage internal dulu (tidak otomatis ke galeri); simpan ke galeri
 *    adalah aksi eksplisit user dari Storage lewat [saveToGallery].
 */
object VideoExporter {

    private const val FPS = 30

    /** Export lama ke galeri; UI v0.6.5 memakai [exportToFile] + Storage. */
    suspend fun export(
        context: Context,
        session: RenderSession,
        settings: ExportSettings = ExportSettings.HD,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult {
        val stamp = System.currentTimeMillis()
        val outFile = File(
            File(context.cacheDir, "export").apply { mkdirs() },
            "final-export-$stamp.mp4"
        )
        try {
            val result = exportToFile(context, session, settings, outFile, onProgress)
            onProgress(97, "Menyimpan ke galeri…")
            val displayName = "meowkit-${session.item.id}-$stamp.mp4"
            val uri = saveToGallery(context, outFile, displayName)
            onProgress(100, "Selesai")
            return ExportResult(uri, displayName, result.audioIncluded, result.notes)
        } finally {
            outFile.delete()
        }
    }

    data class FileExportResult(val audioIncluded: Boolean, val notes: List<String>)

    /**
     * Export ke [outFile] persis (Storage internal). Kualitas/semantik
     * sama dengan export lama: sesi + jalur render yang sama, encoder
     * hardware, musik di-mux + diverifikasi tidak bisu.
     */
    suspend fun exportToFile(
        context: Context,
        session: RenderSession,
        settings: ExportSettings = ExportSettings.HD,
        outFile: File,
        onProgress: (percent: Int, stage: String) -> Unit
    ): FileExportResult = withContext(Dispatchers.Default) {
        val item = session.item
        val plan = session.plan
        val notes = session.notes.toMutableList()
        val cacheDir = File(context.cacheDir, "export").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val videoTemp = File(cacheDir, "video-$stamp.mp4")
        val audioTemp = File(cacheDir, "audio-$stamp.bin")
        val finalTemp = File(cacheDir, "final-$stamp.mp4")
        try {
            val audioTrackFiles = mutableListOf<Pair<AudioTrackSpec, File>>()
            val specs = plan.audioTracks.ifEmpty {
                plan.audioUrl?.let { url ->
                    listOf(
                        AudioTrackSpec(
                            url, plan.audioTimelineStartS, plan.durationS,
                            plan.audioStartS, 1f
                        )
                    )
                } ?: emptyList()
            }
            if (specs.isNotEmpty()) {
                onProgress(5, "Mengunduh musik template…")
                // Banyak segmen audio berbagi file yang sama (beat):
                // unduh sekali per URL, bukan per segmen.
                val downloadedByUrl = mutableMapOf<String, File>()
                for ((index, spec) in specs.withIndex()) {
                    try {
                        val existing = downloadedByUrl[spec.url]
                        if (existing != null) {
                            audioTrackFiles += spec to existing
                            continue
                        }
                        val bytes = TemplateJob.downloadBytes(spec.url)
                        val file = File(cacheDir, "audio-$stamp-$index.bin")
                        file.writeBytes(bytes)
                        downloadedByUrl[spec.url] = file
                        audioTrackFiles += spec to file
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notes += "Satu track musik template gagal diunduh dan dilewati."
                    }
                }
                if (audioTrackFiles.isEmpty()) {
                    notes += "Musik template gagal diunduh, video diexport tanpa suara."
                }
            } else {
                notes += "Template ini tidak punya musik yang bisa diambil, video tanpa suara."
            }

            val durationUs = (plan.durationS * 1_000_000).toLong()
                .coerceIn(1_000_000L, 180_000_000L)
            // Tangga percobaan v0.6.9: v0.6.8 export user selalu
            // gagal di akhir. Akarnya verifikasi yang decode ulang
            // musik file final (codec baru selesai dipakai encoder,
            // decode peak gagal -> hasil sah ditolak) + retry yang
            // mengulang jalur persis sama. Sekarang: musik terbukti
            // di tahap gabung saja, verifikasi menerima hasil sah
            // perangkat lemah, dan percobaan berikutnya benar-benar
            // beda jalur (resolusi/fps/bitrate lebih ringan).
            val attempts = exportAttempts(settings)
            var verifiedAudio = false
            var stage = "menyiapkan render"
            val failures = mutableListOf<String>()
            var done = false
            for ((attemptIndex, exportAttempt) in attempts.withIndex()) {
                val attempt = attemptIndex + 1
                val attemptSettings = exportAttempt.settings
                try {
                    val (outW, outH) = outputSizeFor(
                        plan.width, plan.height, attemptSettings
                    )
                    videoTemp.delete(); finalTemp.delete()
                    stage = "merender video ${outW}x$outH jalur ${exportAttempt.mode.label}"
                    withContext(session.dispatcher) {
                        encodeVideo(session, outW, outH, durationUs, attemptSettings, exportAttempt.mode, videoTemp) { percent ->
                            onProgress(8 + percent * 77 / 100, "Merender video…")
                        }
                    }
                    stage = "menggabungkan musik"
                    onProgress(88, "Menggabungkan musik…")
                    val muxOutcome = muxFinal(
                        videoTemp, audioTrackFiles, finalTemp, durationUs
                    )
                    notes += muxOutcome.diagnostics
                    val audioProven = muxOutcome.proven
                    stage = "memverifikasi file hasil"
                    val probe = probeMp4(finalTemp)
                    val rejection = exportProbeRejection(
                        sizeBytes = finalTemp.length(),
                        durationS = plan.durationS,
                        videoSamples = probe.videoSamples,
                        expectedFrames = exportFrameCount(
                            durationUs, attemptSettings.fps
                        ),
                        lastVideoPtsUs = probe.lastVideoPtsUs,
                        audioSamples = probe.audioSamples,
                        audioExpected = audioTrackFiles.isNotEmpty(),
                        audioProvenInMux = audioProven
                    )
                    check(rejection == null) { rejection ?: "hasil tidak utuh" }
                    verifiedAudio = audioProven && probe.audioSamples > 10
                    if (attempt > 1) {
                        notes += "Export berhasil dengan setelan lebih " +
                            "ringan (${attemptSettings.label}) supaya " +
                            "encoder HP ini sanggup."
                    }
                    done = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += "percobaan $attempt " +
                        "(${attemptSettings.label}) gagal di tahap " +
                        "$stage: ${e.message ?: e.javaClass.simpleName}"
                    if (attempt < attempts.size) {
                        onProgress(8, "Mengulang render lebih ringan…")
                        kotlinx.coroutines.delay(1_500L)
                    }
                }
            }
            check(done) {
                "Export gagal. " + failures.joinToString(" · ")
            }
            notes += session.runtimeNotes()

            onProgress(97, "Menyimpan ke Storage…")
            outFile.parentFile?.mkdirs()
            finalTemp.inputStream().use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            check(exportFileLooksValid(outFile.length(), plan.durationS)) {
                "File hasil export kosong/rusak"
            }
            onProgress(100, "Selesai")
            FileExportResult(verifiedAudio, notes)
        } finally {
            videoTemp.delete()
            audioTemp.delete()
            cacheDir.listFiles()?.forEach {
                if (it.name.startsWith("audio-$stamp-")) it.delete()
            }
            finalTemp.delete()
        }
    }

    // ------------------------------------------------------------------ video

    private suspend fun encodeVideo(
        session: RenderSession,
        width: Int,
        height: Int,
        durationUs: Long,
        settings: ExportSettings,
        mode: EncoderInputMode,
        outFile: File,
        onPercent: (Int) -> Unit
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            if (mode == EncoderInputMode.SURFACE) {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            } else {
                // Jalur byte-buffer: frame YUV di-queue eksplisit,
                // tanpa EGL window surface encoder sama sekali.
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            }
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, (videoBitrate(width, height, settings.fps) * settings.bitrateScale).toInt())
        format.setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // VBR lebih ramah encoder perangkat lemah daripada bitrate
        // kaku; sebagian encoder MediaTek menolak/membuang frame
        // pada CBR tinggi.
        try {
            format.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        } catch (e: Exception) {
            // Encoder lama tanpa mode bitrate: lanjut bawaan.
        }
        // Tanpa B-frame: output tidak menunggu frame masa depan,
        // drain berkala langsung menghasilkan sampel.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            } catch (e: Exception) {
                // Encoder tanpa dukungan key ini: lanjut bawaan.
            }
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = if (mode == EncoderInputMode.SURFACE) {
                codec.createInputSurface()
            } else {
                null
            }
            codec.start()
            val muxerLocal = MediaMuxer(
                outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = muxerLocal
            var trackIndex = -1
            var muxerStarted = false
            var writtenSamples = 0
            val info = MediaCodec.BufferInfo()

            suspend fun drain(endOfStream: Boolean) {
                val deadlineMs = System.currentTimeMillis() + 20_000L
                while (true) {
                    if (endOfStream &&
                        System.currentTimeMillis() > deadlineMs
                    ) {
                        // EOS tidak kunjung datang dari encoder lemah:
                        // berhenti menunggu, putusan dari sampel yang
                        // sudah tertulis di bawah.
                        return
                    }
                    currentCoroutineContext().ensureActive()
                    val index = codec.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                        }
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) throw IllegalStateException("Format encoder berubah dua kali")
                            trackIndex = muxerLocal.addTrack(codec.outputFormat)
                            muxerLocal.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null &&
                                isCountableEncoderSample(info.flags, info.size)
                            ) {
                                if (!muxerStarted) throw IllegalStateException("Muxer belum mulai")
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxerLocal.writeSampleData(trackIndex, buffer, info)
                                writtenSamples++
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(index, false)
                            if (eos) return
                        }
                    }
                }
            }

            val totalFrames = max(1, ceil(durationUs.toDouble() * settings.fps / 1_000_000.0).toInt())
            var lastPercent = -1
            for (frame in 0 until totalFrames) {
                currentCoroutineContext().ensureActive()
                val timeUs = frame.toLong() * 1_000_000L / settings.fps
                drain(false)
                if (mode == EncoderInputMode.SURFACE) {
                    session.renderFrameToSurface(
                        timeUs, surface!!, width, height,
                        exportPresentationTimeNs(frame, settings.fps)
                    )
                } else {
                    queueYuvFrame(codec, session, timeUs, width, height)
                }
                // Drain sesudah tiap frame juga: output encoder tidak
                // menumpuk sampai akhir, sampel terhitung berkala.
                drain(false)
                val percent = (frame + 1) * 100 / totalFrames
                if (percent != lastPercent) {
                    lastPercent = percent
                    onPercent(percent)
                }
            }
            if (mode == EncoderInputMode.SURFACE) {
                codec.signalEndOfInputStream()
            } else {
                queueYuvEndOfStream(codec)
            }
            drain(true)
            check(muxerStarted && writtenSamples >= maxOf(10, totalFrames / 3)) {
                "Encoder video tidak menghasilkan sampel utuh " +
                    "($writtenSamples dari $totalFrames frame)"
            }
            muxerLocal.stop()
        } finally {
            session.releaseEncoderSurface()
            try {
                codec.stop()
            } catch (e: Exception) {
                // Encoder mungkin belum start / sudah error; abaikan saat cleanup.
            }
            codec.release()
            try {
                muxer?.release()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
        }
    }

    /** Queue satu frame bitmap sesi sebagai YUV420 ke encoder. */
    private suspend fun queueYuvFrame(
        codec: MediaCodec,
        session: RenderSession,
        timeUs: Long,
        width: Int,
        height: Int
    ) {
        val index = dequeueInputIndex(codec)
        val image = codec.getInputImage(index)
            ?: throw IllegalStateException("Encoder tidak memberi input image YUV")
        val bitmap = session.renderFrameBitmap(timeUs, width, height)
        try {
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            val planes = image.planes
            check(planes.size >= 3) { "Plane YUV encoder tidak lengkap" }
            argbToYuv420Planes(
                pixels, width, height,
                planes[0].buffer, planes[0].rowStride,
                planes[1].buffer, planes[1].rowStride, planes[1].pixelStride,
                planes[2].buffer, planes[2].rowStride, planes[2].pixelStride
            )
        } finally {
            bitmap.recycle()
        }
        codec.queueInputBuffer(index, 0, 0, timeUs, 0)
    }

    private suspend fun queueYuvEndOfStream(codec: MediaCodec) {
        val index = dequeueInputIndex(codec)
        codec.queueInputBuffer(
            index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
        )
    }

    private suspend fun dequeueInputIndex(codec: MediaCodec): Int {
        val deadlineMs = System.currentTimeMillis() + 20_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) return index
            check(System.currentTimeMillis() <= deadlineMs) {
                "Encoder tidak memberi input buffer YUV"
            }
        }
    }

    // ------------------------------------------------------------------ audio

    data class MuxOutcome(val proven: Boolean, val diagnostics: List<String>)

    /**
     * Gabungkan video temp + audio ke file final.
     *
     * v0.6.11: akar 0 sampel audio adalah PTS negatif priming AAC
     * (-46ms/-23ms musik template 59) yang dianggap akhir file di
     * semua jalur. Sekarang sampel sebelum titik mulai dilewati.
     * Urutan jalur dari [audioMuxPathOrder]: satu trek AAC-LC
     * disalin apa adanya dulu (tanpa decode/encode), multi-track
     * dicampur. Bukti musik = sampel audio tertulis di file final
     * (+ peak campuran sebelum encode), tanpa decode ulang final.
     * Diagnosis per jalur dicatat untuk Storage.
     */
    private suspend fun muxFinal(
        videoFile: File,
        audioTracks: List<Pair<AudioTrackSpec, File>>,
        outFile: File,
        durationUs: Long
    ): MuxOutcome {
        if (audioTracks.isEmpty()) {
            copyInterleaved(videoFile, null, outFile, durationUs, 0L, 0L)
            return MuxOutcome(false, emptyList())
        }
        val diagnostics = mutableListOf<String>()
        val (firstSpec, firstFile) = audioTracks.first()
        val order = audioMuxPathOrder(
            trackCount = audioTracks.size,
            singleTrackIsAacLc = audioTracks.size == 1 && isAacLc(firstFile),
            hasVolumeKeyframes = audioTracks.any {
                it.first.volumeKeyframes.isNotEmpty()
            },
            hasSpeedChange = audioTracks.any {
                it.first.speed > 0 && it.first.speed != 1.0
            }
        )
        for (path in order) {
            var stage = "menyiapkan"
            val temp = File(
                outFile.parentFile,
                "audio-aac-${System.currentTimeMillis()}.m4a"
            )
            try {
                val counts = when (path) {
                    AudioMuxPath.DIRECT_AAC_COPY -> {
                        stage = "mux salin trek AAC asli"
                        copyInterleaved(
                            videoFile, firstFile, outFile, durationUs,
                            (firstSpec.srcS * 1_000_000).toLong()
                                .coerceAtLeast(0L),
                            (firstSpec.startS * 1_000_000).toLong()
                                .coerceAtLeast(0L)
                        )
                    }
                    AudioMuxPath.MIX_TRANSCODE -> {
                        stage = "decode+campur musik"
                        val mixed = mixAudioTracks(audioTracks, durationUs)
                        val peak = pcmPeak(mixed)
                        check(peak > 0.001f) {
                            "campuran bisu (peak $peak, " +
                                "${mixed.size / 2} frame PCM)"
                        }
                        stage = "encode AAC campuran"
                        val encoded = encodePcmToAac(mixed, temp)
                        check(encoded > 10) {
                            "encoder AAC hanya $encoded sampel"
                        }
                        stage = "mux hasil campuran"
                        copyInterleaved(
                            videoFile, temp, outFile, durationUs, 0L, 0L
                        )
                    }
                    AudioMuxPath.FIRST_TRACK_TRANSCODE -> {
                        stage = "transcode trek pertama ke AAC"
                        val encoded = transcodeAudioToAac(
                            firstFile, temp, durationUs,
                            (firstSpec.srcS * 1_000_000).toLong()
                                .coerceAtLeast(0L)
                        )
                        check(encoded > 10) {
                            "transcode hanya $encoded sampel"
                        }
                        stage = "mux hasil transcode"
                        copyInterleaved(
                            videoFile, temp, outFile, durationUs, 0L,
                            (firstSpec.startS * 1_000_000).toLong()
                                .coerceAtLeast(0L)
                        )
                    }
                }
                check(counts.audioSamples > 10) {
                    "mux menulis ${counts.audioSamples} sampel audio " +
                        "(${counts.videoSamples} sampel video)"
                }
                diagnostics += "Musik masuk lewat jalur ${path.label} " +
                    "(${counts.audioSamples} sampel audio)."
                return MuxOutcome(true, diagnostics)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outFile.delete()
                diagnostics += "Jalur ${path.label} gagal di tahap " +
                    "$stage: ${e.message ?: e.javaClass.simpleName}."
            } finally {
                temp.delete()
            }
        }
        copyInterleaved(videoFile, null, outFile, durationUs, 0L, 0L)
        diagnostics += "Musik template tidak bisa digabungkan di HP " +
            "ini, video diexport tanpa suara."
        return MuxOutcome(false, diagnostics)
    }

    /** Trek audio file ini AAC-LC dengan csd-0, aman disalin ke muxer. */
    private fun isAacLc(file: File): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var result = false
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    val profile = if (format.containsKey(
                            MediaFormat.KEY_AAC_PROFILE
                        )
                    ) {
                        format.getInteger(MediaFormat.KEY_AAC_PROFILE)
                    } else {
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    }
                    result = profile ==
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC &&
                        format.containsKey("csd-0")
                    break
                }
            }
            result
        } catch (e: Exception) {
            false
        } finally {
            extractor.release()
        }
    }

    private val mixSampleRate = 44100

    /**
     * Campur semua track jadi PCM stereo float [-1,1] seukuran durasi.
     * Volume keyframe diinterpolasi linear pada waktu timeline.
     */
    private suspend fun mixAudioTracks(
        audioTracks: List<Pair<AudioTrackSpec, File>>,
        durationUs: Long
    ): FloatArray {
        val totalFrames = (durationUs * mixSampleRate / 1_000_000L)
            .toInt().coerceAtLeast(1)
        val mix = FloatArray(totalFrames * 2)
        for ((spec, file) in audioTracks) {
            currentCoroutineContext().ensureActive()
            val startFrame = (spec.startS * mixSampleRate).toInt()
            val durS = if (spec.durS > 0) spec.durS
            else durationUs / 1_000_000.0 - spec.startS
            // Speed segmen CapCut: sumber yang dibaca durS*speed,
            // lalu di-resample linear ke durasi timeline (pitch ikut
            // berubah, seperti speed clip biasa).
            val speed = if (spec.speed > 0) spec.speed else 1.0
            val pcm = decodeAudioSegment(
                file,
                srcUs = (spec.srcS * 1_000_000).toLong().coerceAtLeast(0L),
                durUs = (durS * speed * 1_000_000).toLong().coerceAtLeast(0L)
            ) ?: continue
            val frames = pcm.size / 2
            val outFrames = (durS * mixSampleRate).toInt().coerceAtLeast(0)
            for (i in 0 until outFrames) {
                val outFrame = startFrame + i
                if (outFrame < 0) continue
                if (outFrame >= totalFrames) break
                val tS = outFrame.toDouble() / mixSampleRate
                val volume = volumeAt(spec, tS)
                if (volume == 0f) continue
                val srcPos = i * speed
                val srcIndex = srcPos.toInt()
                if (srcIndex >= frames) break
                val frac = (srcPos - srcIndex).toFloat()
                val nextIndex = minOf(srcIndex + 1, frames - 1)
                val left = pcm[srcIndex * 2] * (1f - frac) +
                    pcm[nextIndex * 2] * frac
                val right = pcm[srcIndex * 2 + 1] * (1f - frac) +
                    pcm[nextIndex * 2 + 1] * frac
                mix[outFrame * 2] += left * volume
                mix[outFrame * 2 + 1] += right * volume
            }
        }
        for (i in mix.indices) {
            mix[i] = mix[i].coerceIn(-1f, 1f)
        }
        return mix
    }

    private fun volumeAt(spec: AudioTrackSpec, timeS: Double): Float {
        val kf = spec.volumeKeyframes
        if (kf.isEmpty()) return spec.volume
        if (timeS <= kf.first()[0]) return kf.first()[1]
        if (timeS >= kf.last()[0]) return kf.last()[1]
        for (i in 1 until kf.size) {
            if (timeS <= kf[i][0]) {
                val t0 = kf[i - 1][0]
                val t1 = kf[i][0]
                val f = if (t1 > t0) ((timeS - t0) / (t1 - t0)).toFloat() else 0f
                return kf[i - 1][1] + (kf[i][1] - kf[i - 1][1]) * f
            }
        }
        return spec.volume
    }

    /**
     * Decode segmen audio [srcUs, srcUs+durUs) jadi PCM stereo float
     * pada [mixSampleRate] (resample linear bila perlu).
     */
    private suspend fun decodeAudioSegment(
        input: File,
        srcUs: Long,
        durUs: Long
    ): FloatArray? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(input.absolutePath)
            var trackIn = -1
            var formatIn: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    trackIn = i
                    formatIn = format
                    break
                }
            }
            if (trackIn < 0 || formatIn == null) return null
            extractor.selectTrack(trackIn)
            if (srcUs > 0) {
                extractor.seekTo(srcUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            // Sampel priming ber-PTS negatif / sebelum titik mulai
            // dilewati, bukan dianggap akhir file.
            while (audioSampleDecision(
                    extractor.sampleTime, srcUs, durUs
                ) == AudioSampleDecision.SKIP_BEFORE
            ) {
                if (!extractor.advance()) break
            }
            val mime = formatIn.getString(MediaFormat.KEY_MIME) ?: return null
            var inRate = if (formatIn.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                formatIn.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                mixSampleRate
            }
            var inChannels = if (formatIn.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                formatIn.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else {
                2
            }
            // Sebagian decoder HP mengeluarkan PCM float, bukan 16-bit.
            var pcmFloat = formatIn.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                formatIn.getInteger(MediaFormat.KEY_PCM_ENCODING) ==
                android.media.AudioFormat.ENCODING_PCM_FLOAT
            val decoderLocal = MediaCodec.createDecoderByType(mime)
            decoder = decoderLocal
            decoderLocal.configure(formatIn, null, null, 0)
            decoderLocal.start()

            val outFrames = (durUs * mixSampleRate / 1_000_000L).toInt()
                .coerceAtLeast(0)
            val out = FloatArray(outFrames * 2)
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var decoderEos = false
            var writtenFrames = 0L
            while (!decoderEos) {
                currentCoroutineContext().ensureActive()
                if (!inputEos) {
                    val inIndex = decoderLocal.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = decoderLocal.getInputBuffer(inIndex)
                        var pts = extractor.sampleTime
                        while (audioSampleDecision(
                                pts, srcUs, durUs
                            ) == AudioSampleDecision.SKIP_BEFORE
                        ) {
                            if (!extractor.advance()) break
                            pts = extractor.sampleTime
                        }
                        val size = if (inBuffer != null &&
                            audioSampleDecision(pts, srcUs, durUs) ==
                            AudioSampleDecision.WRITE
                        ) {
                            extractor.readSampleData(inBuffer, 0)
                        } else {
                            -1
                        }
                        if (size < 0) {
                            decoderLocal.queueInputBuffer(
                                inIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            decoderLocal.queueInputBuffer(
                                inIndex, 0, size, pts - srcUs, 0
                            )
                            extractor.advance()
                        }
                    }
                }
                val outIndex = decoderLocal.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFormat = decoderLocal.outputFormat
                    if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        inRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        inChannels = outFormat.getInteger(
                            MediaFormat.KEY_CHANNEL_COUNT
                        ).coerceIn(1, 2)
                    }
                    if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmFloat = outFormat.getInteger(
                            MediaFormat.KEY_PCM_ENCODING
                        ) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    }
                } else if (outIndex >= 0) {
                    val pcm = decoderLocal.getOutputBuffer(outIndex)
                    val isEos = info.flags and
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (pcm != null && info.size > 0) {
                        pcm.position(info.offset)
                        pcm.limit(info.offset + info.size)
                        val bytesPerSample = if (pcmFloat) 4 else 2
                        val bytesPerFrame = bytesPerSample * inChannels
                        val framesIn = info.size / bytesPerFrame
                        val startOut = (info.presentationTimeUs *
                            mixSampleRate / 1_000_000L)
                        for (f in 0 until framesIn) {
                            val pos = f.toDouble() * mixSampleRate / inRate
                            val outFrame = startOut + pos.toLong()
                            if (outFrame < 0 || outFrame >= outFrames) continue
                            val base = info.offset + f * bytesPerFrame
                            val left = if (pcmFloat) {
                                pcm.getFloat(base)
                            } else {
                                pcm.getShort(base) / 32768f
                            }
                            val right = if (inChannels > 1) {
                                if (pcmFloat) {
                                    pcm.getFloat(base + bytesPerSample)
                                } else {
                                    pcm.getShort(base + bytesPerSample) / 32768f
                                }
                            } else {
                                left
                            }
                            val idx = (outFrame * 2).toInt()
                            out[idx] = left
                            out[idx + 1] = right
                            if (outFrame > writtenFrames) {
                                writtenFrames = outFrame
                            }
                        }
                    }
                    decoderLocal.releaseOutputBuffer(outIndex, false)
                    if (isEos) decoderEos = true
                }
            }
            // Tidak ada frame tertulis = decode gagal, bukan musik bisu
            // yang sah. Null memicu jalur fallback pemanggil.
            return if (writtenFrames > 0) out else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        } finally {
            try {
                decoder?.stop()
            } catch (e: Exception) {
            }
            decoder?.release()
            extractor.release()
        }
    }

    /** Encode PCM stereo float jadi AAC-LC .m4a; return sampel tertulis. */
    private suspend fun encodePcmToAac(pcm: FloatArray, output: File): Int {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, mixSampleRate, 2
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        format.setInteger(
            MediaFormat.KEY_AAC_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AACObjectLC
        )
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val muxerLocal = MediaMuxer(
                output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = muxerLocal
            var muxerStarted = false
            var trackOut = -1
            var writtenSamples = 0
            val info = MediaCodec.BufferInfo()
            var framePos = 0
            val totalFrames = pcm.size / 2
            var inputEos = false
            var encoderEos = false
            while (!encoderEos) {
                currentCoroutineContext().ensureActive()
                if (!inputEos) {
                    val inIndex = encoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = encoder.getInputBuffer(inIndex)
                        if (inBuffer == null || framePos >= totalFrames) {
                            encoder.queueInputBuffer(
                                inIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            val chunkFrames = min(
                                totalFrames - framePos,
                                inBuffer.capacity() / 4
                            )
                            inBuffer.clear()
                            for (f in 0 until chunkFrames) {
                                val idx = (framePos + f) * 2
                                inBuffer.putShort(
                                    (pcm[idx].coerceIn(-1f, 1f) * 32767)
                                        .toInt().toShort()
                                )
                                inBuffer.putShort(
                                    (pcm[idx + 1].coerceIn(-1f, 1f) * 32767)
                                        .toInt().toShort()
                                )
                            }
                            val ptsUs = framePos.toLong() * 1_000_000L /
                                mixSampleRate
                            encoder.queueInputBuffer(
                                inIndex, 0, chunkFrames * 4, ptsUs, 0
                            )
                            framePos += chunkFrames
                        }
                    }
                }
                var draining = true
                while (draining) {
                    val encOut = encoder.dequeueOutputBuffer(info, 0)
                    when {
                        encOut == MediaCodec.INFO_TRY_AGAIN_LATER ->
                            draining = false
                        encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackOut = muxerLocal.addTrack(
                                    encoder.outputFormat
                                )
                                muxerLocal.start()
                                muxerStarted = true
                            }
                        }
                        encOut >= 0 -> {
                            val buffer = encoder.getOutputBuffer(encOut)
                            if (buffer != null && info.size > 0 &&
                                muxerStarted &&
                                info.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxerLocal.writeSampleData(trackOut, buffer, info)
                                writtenSamples++
                            }
                            if (info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            ) {
                                encoderEos = true
                            }
                            encoder.releaseOutputBuffer(encOut, false)
                        }
                        else -> draining = false
                    }
                }
            }
            if (muxerStarted) muxerLocal.stop()
            check(muxerStarted) { "Encoder audio tidak menghasilkan data" }
            return writtenSamples
        } finally {
            try {
                encoder.stop()
            } catch (e: Exception) {
            }
            encoder.release()
            try {
                muxer?.release()
            } catch (e: Exception) {
            }
        }
    }

    data class CopyCounts(val videoSamples: Int, val audioSamples: Int)

    /** Salin sample video (+audio AAC bila ada) ke MP4 final, interleaved by pts. */
    private suspend fun copyInterleaved(
        videoFile: File,
        audioFile: File?,
        outFile: File,
        durationUs: Long,
        audioStartUs: Long,
        audioTimelineUs: Long = 0L
    ): CopyCounts {
        val videoExtractor = MediaExtractor()
        val audioExtractor = if (audioFile != null) MediaExtractor() else null
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            var videoTrackIn = -1
            for (i in 0 until videoExtractor.trackCount) {
                val mime = videoExtractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    videoTrackIn = i
                    break
                }
            }
            check(videoTrackIn >= 0) { "Track video hasil render tidak ditemukan" }
            videoExtractor.selectTrack(videoTrackIn)

            var audioTrackIn = -1
            if (audioExtractor != null && audioFile != null) {
                audioExtractor.setDataSource(audioFile.absolutePath)
                for (i in 0 until audioExtractor.trackCount) {
                    val mime = audioExtractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    if (mime != null && mime.startsWith("audio/")) {
                        audioTrackIn = i
                        break
                    }
                }
                check(audioTrackIn >= 0) { "Track audio tidak ditemukan" }
                audioExtractor.selectTrack(audioTrackIn)
                // audioStartUs = posisi mulai di FILE MUSIK. Seek ke sana;
                // PTS output dihitung dari titik itu (mulai 0 di timeline).
                if (audioStartUs > 0) {
                    audioExtractor.seekTo(
                        audioStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC
                    )
                }
                // Lewati priming PTS negatif / sampel sebelum titik
                // mulai. Inilah akar 0 sampel audio v0.6.10: PTS
                // negatif dianggap EOS sehingga audio langsung selesai.
                while (audioSampleDecision(
                        audioExtractor.sampleTime, audioStartUs,
                        (durationUs - audioTimelineUs).coerceAtLeast(0L)
                    ) == AudioSampleDecision.SKIP_BEFORE
                ) {
                    if (!audioExtractor.advance()) break
                }
            }

            val muxerLocal = MediaMuxer(
                outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = muxerLocal
            val videoTrackOut = muxerLocal.addTrack(videoExtractor.getTrackFormat(videoTrackIn))
            val audioTrackOut = if (audioExtractor != null && audioTrackIn >= 0) {
                muxerLocal.addTrack(audioExtractor.getTrackFormat(audioTrackIn))
            } else {
                -1
            }
            muxerLocal.start()

            val buffer = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var videoDone = false
            var audioDone = audioExtractor == null
            var videoWritten = 0
            var audioWritten = 0
            while (!videoDone || !audioDone) {
                currentCoroutineContext().ensureActive()
                val videoPts = if (videoDone) Long.MAX_VALUE else videoExtractor.sampleTime
                val audioPts = if (audioDone) Long.MAX_VALUE
                else audioOutputPtsUs(audioExtractor!!.sampleTime, audioStartUs) + audioTimelineUs
                if (videoPts < 0 && audioPts < 0) break
                if (!videoDone && (audioDone || videoPts <= audioPts)) {
                    if (videoExtractor.sampleTime < 0) {
                        videoDone = true
                        continue
                    }
                    buffer.clear()
                    val size = videoExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        videoDone = true
                        continue
                    }
                    info.set(0, size, videoExtractor.sampleTime, videoExtractor.sampleFlags)
                    muxerLocal.writeSampleData(videoTrackOut, buffer, info)
                    videoWritten++
                    videoExtractor.advance()
                } else if (audioExtractor != null) {
                    val pts = audioExtractor.sampleTime
                    when (audioSampleDecision(
                        pts, audioStartUs,
                        (durationUs - audioTimelineUs).coerceAtLeast(0L)
                    )) {
                        AudioSampleDecision.DONE -> {
                            audioDone = true
                            continue
                        }
                        AudioSampleDecision.SKIP_BEFORE -> {
                            if (!audioExtractor.advance()) audioDone = true
                            continue
                        }
                        AudioSampleDecision.WRITE -> Unit
                    }
                    buffer.clear()
                    val size = audioExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        audioDone = true
                        continue
                    }
                    info.set(0, size, audioOutputPtsUs(pts, audioStartUs) + audioTimelineUs, audioExtractor.sampleFlags)
                    muxerLocal.writeSampleData(audioTrackOut, buffer, info)
                    audioWritten++
                    audioExtractor.advance()
                }
            }
            muxerLocal.stop()
            return CopyCounts(videoWritten, audioWritten)
        } finally {
            try {
                muxer?.release()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
            videoExtractor.release()
            audioExtractor?.release()
        }
    }

    /** Decode audio -> encode AAC-LC -> .m4a; return sampel tertulis. */
    private suspend fun transcodeAudioToAac(input: File, output: File, durationUs: Long, audioStartUs: Long): Int {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.absolutePath)
            var trackIn = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    trackIn = i
                    inputFormat = format
                    break
                }
            }
            val formatIn = inputFormat
            check(trackIn >= 0 && formatIn != null) { "Track audio tidak ditemukan" }
            extractor.selectTrack(trackIn)
            if (audioStartUs > 0) {
                extractor.seekTo(audioStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            while (audioSampleDecision(
                    extractor.sampleTime, audioStartUs, durationUs
                ) == AudioSampleDecision.SKIP_BEFORE
            ) {
                if (!extractor.advance()) break
            }
            val mime = formatIn.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = if (formatIn.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                formatIn.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44100
            }
            val channels = if (formatIn.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                formatIn.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
            } else {
                2
            }

            val decoderLocal = MediaCodec.createDecoderByType(mime)
            decoder = decoderLocal
            decoderLocal.configure(formatIn, null, null, 0)
            decoderLocal.start()

            val encodeFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
            )
            encodeFormat.setInteger(
                MediaFormat.KEY_BIT_RATE, if (channels == 1) 64_000 else 128_000
            )
            encodeFormat.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            encodeFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            val encoderLocal = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = encoderLocal
            encoderLocal.configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderLocal.start()

            val muxerLocal = MediaMuxer(
                output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = muxerLocal
            var muxerStarted = false
            var trackOut = -1
            var writtenSamples = 0

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var inputEos = false
            var decoderEos = false
            var encoderEos = false
            while (!encoderEos) {
                currentCoroutineContext().ensureActive()
                // Beri makan decoder dari file.
                if (!inputEos) {
                    val inIndex = decoderLocal.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = decoderLocal.getInputBuffer(inIndex)
                        var pts = extractor.sampleTime
                        while (audioSampleDecision(
                                pts, audioStartUs, durationUs
                            ) == AudioSampleDecision.SKIP_BEFORE
                        ) {
                            if (!extractor.advance()) break
                            pts = extractor.sampleTime
                        }
                        val size = if (inBuffer != null &&
                            audioSampleDecision(pts, audioStartUs, durationUs) ==
                            AudioSampleDecision.WRITE
                        ) {
                            extractor.readSampleData(inBuffer, 0)
                        } else {
                            -1
                        }
                        if (size < 0) {
                            decoderLocal.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            decoderLocal.queueInputBuffer(inIndex, 0, size, audioOutputPtsUs(pts, audioStartUs), 0)
                            extractor.advance()
                        }
                    }
                }
                // Pindahkan PCM decoder -> encoder.
                if (!decoderEos) {
                    val outIndex = decoderLocal.dequeueOutputBuffer(decoderInfo, 10_000)
                    if (outIndex >= 0) {
                        val pcm = decoderLocal.getOutputBuffer(outIndex)
                        val isEos = decoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (pcm != null && decoderInfo.size > 0) {
                            var remaining = decoderInfo.size
                            var offset = decoderInfo.offset
                            while (remaining > 0) {
                                val encIn = encoderLocal.dequeueInputBuffer(10_000)
                                if (encIn < 0) continue
                                val encBuffer = encoderLocal.getInputBuffer(encIn)
                                if (encBuffer == null) {
                                    encoderLocal.queueInputBuffer(encIn, 0, 0, 0, 0)
                                    continue
                                }
                                val chunk = min(remaining, encBuffer.capacity())
                                pcm.position(offset)
                                pcm.limit(offset + chunk)
                                encBuffer.clear()
                                encBuffer.put(pcm)
                                encoderLocal.queueInputBuffer(
                                    encIn, 0, chunk, decoderInfo.presentationTimeUs, 0
                                )
                                offset += chunk
                                remaining -= chunk
                            }
                        }
                        decoderLocal.releaseOutputBuffer(outIndex, false)
                        if (isEos) {
                            decoderEos = true
                            var sent = false
                            while (!sent) {
                                val encIn = encoderLocal.dequeueInputBuffer(10_000)
                                if (encIn >= 0) {
                                    encoderLocal.queueInputBuffer(
                                        encIn, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    sent = true
                                }
                            }
                        }
                    }
                }
                // Keluarkan AAC encoder -> muxer.
                var draining = true
                while (draining) {
                    val encOut = encoderLocal.dequeueOutputBuffer(encoderInfo, 0)
                    when {
                        encOut == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                        encOut == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackOut = muxerLocal.addTrack(encoderLocal.outputFormat)
                                muxerLocal.start()
                                muxerStarted = true
                            }
                        }
                        encOut >= 0 -> {
                            val buffer = encoderLocal.getOutputBuffer(encOut)
                            if (buffer != null && encoderInfo.size > 0 && muxerStarted &&
                                encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                buffer.position(encoderInfo.offset)
                                buffer.limit(encoderInfo.offset + encoderInfo.size)
                                muxerLocal.writeSampleData(trackOut, buffer, encoderInfo)
                                writtenSamples++
                            }
                            if (encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            ) {
                                encoderEos = true
                            }
                            encoderLocal.releaseOutputBuffer(encOut, false)
                        }
                        else -> draining = false
                    }
                }
            }
            if (muxerStarted) muxerLocal.stop()
            check(muxerStarted) { "Encoder audio tidak menghasilkan data" }
            return writtenSamples
        } finally {
            try {
                decoder?.stop()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
            decoder?.release()
            try {
                encoder?.stop()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
            encoder?.release()
            try {
                muxer?.release()
            } catch (e: Exception) {
                // Abaikan saat cleanup.
            }
            extractor.release()
        }
    }

    data class Mp4Probe(
        val videoSamples: Int,
        val audioSamples: Int,
        val lastVideoPtsUs: Long
    )

    /** Hitung sampel per trek + PTS video terakhir tanpa decoder. */
    private fun probeMp4(file: File): Mp4Probe {
        var videoSamples = 0
        var audioSamples = 0
        var lastVideoPtsUs = -1L
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val kinds = mutableMapOf<Int, String>()
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> kinds[i] = "video"
                    mime.startsWith("audio/") -> kinds[i] = "audio"
                }
                if (kinds.containsKey(i)) extractor.selectTrack(i)
            }
            while (true) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                when (kinds[track]) {
                    "video" -> {
                        videoSamples++
                        if (extractor.sampleTime > lastVideoPtsUs) {
                            lastVideoPtsUs = extractor.sampleTime
                        }
                    }
                    "audio" -> audioSamples++
                }
                if (!extractor.advance()) break
            }
        } catch (e: Exception) {
            // Probe gagal = hasil tidak terbukti utuh (0 sampel).
        } finally {
            extractor.release()
        }
        return Mp4Probe(videoSamples, audioSamples, lastVideoPtsUs)
    }

    /** Periksa file MP4 hasil benar-benar mengandung trek audio. */
    private fun hasAudioTrack(file: File): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) return true
            }
        } catch (e: Exception) {
            return false
        } finally {
            extractor.release()
        }
        return false
    }

    /** Level puncak PCM float [-1,1]; 0 = bisu total. */
    private fun pcmPeak(pcm: FloatArray): Float {
        var peak = 0f
        for (v in pcm) {
            val a = kotlin.math.abs(v)
            if (a > peak) peak = a
        }
        return peak
    }

    // ------------------------------------------------------------------ simpan

    fun saveToGallery(context: Context, file: File, displayName: String): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Meowkit")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Gagal membuat file di galeri")
            try {
                val out = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Gagal membuka file galeri untuk ditulis")
                out.use { output -> file.inputStream().use { it.copyTo(output) } }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri
        }
        // Android lama: simpan di folder aplikasi, bagikan lewat FileProvider.
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Meowkit"
        ).apply { mkdirs() }
        val dest = File(dir, displayName)
        file.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
        return FileProvider.getUriForFile(
            context, context.packageName + ".fileprovider", dest
        )
    }

    // ------------------------------------------------------------------ bitmap

    fun decodePhoto(context: Context, uri: Uri): Bitmap {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, 1440)
        }
        var bitmap = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: throw IllegalStateException("Foto tidak bisa dibaca, coba pilih foto lain.")
        // Terapkan orientasi EXIF supaya foto tidak miring/terbalik.
        try {
            val orientation = resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                else -> Unit
            }
            if (!matrix.isIdentity) {
                val rotated = Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                )
                if (rotated !== bitmap) {
                    bitmap.recycle()
                    bitmap = rotated
                }
            }
        } catch (e: Exception) {
            // EXIF rusak bukan alasan gagal export; pakai bitmap apa adanya.
        }
        return bitmap
    }

    fun decodeBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, 1440)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun sampleSizeFor(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w / 2 >= maxDim || h / 2 >= maxDim) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }
}

/**
 * Menggambar satu frame mode sederhana (CapCut / fallback):
 * foto full-frame mengikuti timing slot, crossfade + zoom pelan.
 * Mode layer + efek Alight Motion digambar [GlEngine].
 */
class SimpleFrameDrawer(
    private val plan: SimplePlan,
    private val photos: List<Bitmap>
) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val segments: List<SlotSegment> = buildSlotSegments(
        plan.slotStartsUs,
        (plan.durationS * 1_000_000).toLong(),
        photos.size
    )

    fun draw(canvas: Canvas, width: Int, height: Int, timeUs: Long) {
        canvas.drawColor(android.graphics.Color.BLACK)
        if (segments.isEmpty() || photos.isEmpty()) return
        val index = segmentIndexAt(segments, timeUs)
        val segment = segments[index]
        val alpha = if (index == 0) 1f else crossfadeAlpha(segment, timeUs)
        if (alpha < 1f && index > 0) {
            val prev = segments[index - 1]
            drawCoverPhoto(canvas, width, height, prev.photoIndex, 1f, 255)
        }
        val progress = (timeUs - segment.startUs).toFloat() / segment.durationUs.toFloat()
        val scale = kenBurnsScale(segment.photoIndex, progress)
        drawCoverPhoto(
            canvas, width, height, segment.photoIndex, scale, (alpha * 255).toInt()
        )
    }

    private fun drawCoverPhoto(
        canvas: Canvas, width: Int, height: Int,
        photoIndex: Int, scale: Float, alpha: Int
    ) {
        val photo = photos.getOrNull(photoIndex) ?: photos.lastOrNull() ?: return
        val crop = coverCropRect(
            photo.width, photo.height, width.toFloat() / height.toFloat()
        )
        val dstW = width * scale
        val dstH = height * scale
        val left = (width - dstW) / 2f
        val top = (height - dstH) / 2f
        paint.reset()
        paint.flags = Paint.FILTER_BITMAP_FLAG
        paint.alpha = alpha.coerceIn(0, 255)
        canvas.drawBitmap(
            photo,
            Rect(crop.left, crop.top, crop.right, crop.bottom),
            RectF(left, top, left + dstW, top + dstH),
            paint
        )
    }

    fun release() {
        // Bitmap foto dimiliki sesi render, bukan drawer ini.
    }
}
