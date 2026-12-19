package id.meowku.meowkit.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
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
 * 1. Frame digambar Canvas 2D (layer AM subset / mode sederhana) ke Bitmap,
 *    lalu diunggah ke input surface MediaCodec AVC (hardware) via [GlQuad]
 *    dengan presentation time persis, 30 fps, maks setara 720x1280.
 * 2. Musik template diunduh lalu di-mux: AAC disalin apa adanya, format
 *    lain (mis. MP3) di-transcode ke AAC. Gagal audio tidak menggagalkan
 *    video; hasilnya diberi catatan jujur.
 * 3. Hasil disimpan ke galeri Movies/Meowkit (MediaStore).
 */
object VideoExporter {

    private const val FPS = 30

    suspend fun export(
        context: Context,
        item: TemplateItem,
        plan: RenderPlan,
        photos: List<Uri>,
        onProgress: (percent: Int, stage: String) -> Unit
    ): ExportResult = withContext(Dispatchers.Default) {
        val notes = mutableListOf<String>()
        val cacheDir = File(context.cacheDir, "export").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val videoTemp = File(cacheDir, "video-$stamp.mp4")
        val audioTemp = File(cacheDir, "audio-$stamp.bin")
        val finalTemp = File(cacheDir, "final-$stamp.mp4")
        var photoBitmaps: List<Bitmap> = emptyList()
        var drawer: FrameDrawer? = null
        try {
            onProgress(2, "Menyiapkan foto…")
            photoBitmaps = photos.map { decodePhoto(context, it) }
            if (photoBitmaps.isEmpty()) {
                throw IllegalStateException("Belum ada foto yang dipilih.")
            }

            var effectivePlan = plan
            var tracks: FloatArray? = null
            val assetBitmaps = mutableMapOf<String, Bitmap>()
            if (plan is AmPlan) {
                onProgress(5, "Mengunduh data gerakan template…")
                try {
                    val needsTracks = plan.layers.any {
                        it.matrixTrack != null || it.opacityTrack != null
                    }
                    if (needsTracks && plan.tracksFile != null) {
                        tracks = TemplateJob.downloadTracks(item.id, plan.tracksFile)
                    }
                    val assetFiles = plan.layers.mapNotNull { it.assetFile }.distinct()
                    for (file in assetFiles) {
                        try {
                            val bytes = TemplateJob.downloadBytes(
                                TemplateJob.amAssetUrl(item.id, file)
                            )
                            decodeBytes(bytes)?.let { assetBitmaps[file] = it }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            notes += "Satu gambar bawaan template gagal diunduh dan dilewati."
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notes += "Data gerakan template gagal diunduh, dipakai mode sederhana."
                    effectivePlan = SimplePlan(
                        durationS = plan.durationS, width = plan.width, height = plan.height,
                        slotCount = plan.slotCount, audioUrl = plan.audioUrl,
                        audioStartS = plan.audioStartS, unsupported = plan.unsupported,
                        slotStartsUs = plan.slotStartsUs,
                        reason = "Data gerakan template gagal diunduh."
                    )
                }
            }

            var audioFile: File? = null
            val audioUrl = effectivePlan.audioUrl
            if (audioUrl != null) {
                onProgress(8, "Mengunduh musik template…")
                try {
                    val bytes = TemplateJob.downloadBytes(audioUrl)
                    audioTemp.writeBytes(bytes)
                    audioFile = audioTemp
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notes += "Musik template gagal diunduh, video diexport tanpa suara."
                }
            } else {
                notes += "Template ini tidak punya musik yang bisa diambil, video tanpa suara."
            }

            val (outW, outH) = outputSize(effectivePlan.width, effectivePlan.height)
            val durationUs = (effectivePlan.durationS * 1_000_000).toLong()
                .coerceIn(1_000_000L, 180_000_000L)
            drawer = FrameDrawer(effectivePlan, photoBitmaps, tracks, assetBitmaps)
            encodeVideo(drawer, outW, outH, durationUs, videoTemp) { percent ->
                onProgress(10 + percent * 75 / 100, "Merender video… $percent%")
            }

            onProgress(88, "Menggabungkan musik…")
            val audioIncluded = muxFinal(
                videoTemp, audioFile, finalTemp, durationUs,
                (effectivePlan.audioStartS * 1_000_000).toLong()
            ) { notes += it }
            if (audioFile != null && !audioIncluded) {
                notes += "Musik tidak bisa digabungkan di HP ini, video diexport tanpa suara."
            }

            onProgress(97, "Menyimpan ke galeri…")
            val displayName = "meowkit-${item.id}-$stamp.mp4"
            val uri = saveToGallery(context, finalTemp, displayName)
            onProgress(100, "Selesai")
            ExportResult(uri, displayName, audioIncluded, notes)
        } finally {
            drawer?.release()
            photoBitmaps.forEach { if (!it.isRecycled) it.recycle() }
            videoTemp.delete()
            audioTemp.delete()
            finalTemp.delete()
        }
    }

    // ------------------------------------------------------------------ video

    private suspend fun encodeVideo(
        drawer: FrameDrawer,
        width: Int,
        height: Int,
        durationUs: Long,
        outFile: File,
        onPercent: (Int) -> Unit
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        format.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate(width, height, FPS))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var gl: GlQuad? = null
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            val glLocal = GlQuad(surface, width, height)
            gl = glLocal
            val muxerLocal = MediaMuxer(
                outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            muxer = muxerLocal
            var trackIndex = -1
            var muxerStarted = false
            val info = MediaCodec.BufferInfo()

            suspend fun drain(endOfStream: Boolean) {
                while (true) {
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
                            if (buffer != null && info.size > 0 &&
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                if (!muxerStarted) throw IllegalStateException("Muxer belum mulai")
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxerLocal.writeSampleData(trackIndex, buffer, info)
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(index, false)
                            if (eos) return
                        }
                    }
                }
            }

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val totalFrames = max(1, ceil(durationUs.toDouble() * FPS / 1_000_000.0).toInt())
            var lastPercent = -1
            try {
                for (frame in 0 until totalFrames) {
                    currentCoroutineContext().ensureActive()
                    val timeUs = frame.toLong() * 1_000_000L / FPS
                    drawer.draw(canvas, width, height, timeUs)
                    drain(false)
                    glLocal.draw(bitmap, timeUs * 1000L)
                    val percent = (frame + 1) * 100 / totalFrames
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onPercent(percent)
                    }
                }
                codec.signalEndOfInputStream()
                drain(true)
            } finally {
                bitmap.recycle()
            }
            if (muxerStarted) muxerLocal.stop()
        } finally {
            gl?.release()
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

    // ------------------------------------------------------------------ audio

    /**
     * Gabungkan video temp + audio ke file final.
     * Urutan usaha: salin AAC apa adanya -> transcode ke AAC -> tanpa audio.
     * Return true bila audio ikut.
     */
    private suspend fun muxFinal(
        videoFile: File,
        audioFile: File?,
        outFile: File,
        durationUs: Long,
        audioOffsetUs: Long,
        onNote: (String) -> Unit
    ): Boolean {
        if (audioFile == null) {
            copyInterleaved(videoFile, null, outFile, durationUs, 0L)
            return false
        }
        val mime = audioMimeOf(audioFile)
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            try {
                copyInterleaved(videoFile, audioFile, outFile, durationUs, audioOffsetUs)
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outFile.delete()
                onNote("Salin musik langsung gagal, dicoba ubah format musiknya…")
            }
        }
        // Transcode (MP3 dan kawan-kawan, atau AAC yang ditolak muxer).
        val transcoded = File(outFile.parentFile, "audio-aac-${System.currentTimeMillis()}.m4a")
        try {
            transcodeAudioToAac(audioFile, transcoded, durationUs)
            copyInterleaved(videoFile, transcoded, outFile, durationUs, audioOffsetUs)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            outFile.delete()
        } finally {
            transcoded.delete()
        }
        copyInterleaved(videoFile, null, outFile, durationUs, 0L)
        return false
    }

    private fun audioMimeOf(file: File): String? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) return mime
            }
        } catch (e: Exception) {
            return null
        } finally {
            extractor.release()
        }
        return null
    }

    /** Salin sample video (+audio AAC bila ada) ke MP4 final, interleaved by pts. */
    private suspend fun copyInterleaved(
        videoFile: File,
        audioFile: File?,
        outFile: File,
        durationUs: Long,
        audioOffsetUs: Long
    ) {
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
            while (!videoDone || !audioDone) {
                currentCoroutineContext().ensureActive()
                val videoPts = if (videoDone) Long.MAX_VALUE else videoExtractor.sampleTime
                val audioPts = if (audioDone) Long.MAX_VALUE
                else audioExtractor!!.sampleTime + audioOffsetUs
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
                    videoExtractor.advance()
                } else if (audioExtractor != null) {
                    val pts = audioExtractor.sampleTime
                    if (pts < 0 || pts >= durationUs) {
                        audioDone = true
                        continue
                    }
                    buffer.clear()
                    val size = audioExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        audioDone = true
                        continue
                    }
                    info.set(0, size, pts + audioOffsetUs, audioExtractor.sampleFlags)
                    muxerLocal.writeSampleData(audioTrackOut, buffer, info)
                    audioExtractor.advance()
                }
            }
            muxerLocal.stop()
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

    /** Decode audio apa pun yang didukung HP -> encode AAC-LC -> file .m4a. */
    private suspend fun transcodeAudioToAac(input: File, output: File, durationUs: Long) {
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
                        val pts = extractor.sampleTime
                        val size = if (inBuffer != null && pts in 0 until durationUs) {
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
                            decoderLocal.queueInputBuffer(inIndex, 0, size, pts, 0)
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

    // ------------------------------------------------------------------ simpan

    private fun saveToGallery(context: Context, file: File, displayName: String): Uri {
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

    private fun decodePhoto(context: Context, uri: Uri): Bitmap {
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

    private fun decodeBytes(bytes: ByteArray): Bitmap? {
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

/** Menggambar satu frame sesuai rencana render. */
private class FrameDrawer(
    private val plan: RenderPlan,
    private val photos: List<Bitmap>,
    private val tracks: FloatArray?,
    private val assetBitmaps: Map<String, Bitmap>
) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val path = Path()
    private val sortedLayers: List<AmLayer> =
        (plan as? AmPlan)?.layers?.sortedBy { it.orderKey } ?: emptyList()
    private val segments: List<SlotSegment> = if (plan is SimplePlan) {
        buildSlotSegments(
            plan.slotStartsUs,
            (plan.durationS * 1_000_000).toLong(),
            photos.size
        )
    } else {
        emptyList()
    }
    private val croppedCache = mutableMapOf<String, Bitmap>()
    private val gradientCache = mutableMapOf<Int, LinearGradient>()

    fun draw(canvas: Canvas, width: Int, height: Int, timeUs: Long) {
        when (val p = plan) {
            is AmPlan -> drawAm(canvas, width, height, timeUs, p)
            is SimplePlan -> drawSimple(canvas, width, height, timeUs)
        }
    }

    private fun drawAm(canvas: Canvas, width: Int, height: Int, timeUs: Long, plan: AmPlan) {
        canvas.drawColor(plan.bgColor)
        val sceneFrame = sceneFrameAt(timeUs, plan.fps, plan.frames)
        for (layer in sortedLayers) {
            if (sceneFrame < layer.start || sceneFrame >= layer.stop) continue
            val relFrame = sceneFrame - layer.start
            val affine = layer.matrixAt(relFrame, tracks)
            val alpha = (layer.opacityAt(relFrame, tracks) * 255).toInt().coerceIn(0, 255)
            if (alpha <= 0) continue
            paint.reset()
            paint.flags = Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
            paint.alpha = alpha
            paint.xfermode = when (layer.blending) {
                "screen" -> PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                "multiply" -> PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                "overlay" -> PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
                "linear-dodge" -> PorterDuffXfermode(PorterDuff.Mode.ADD)
                else -> null
            }
            when (layer.fill) {
                FillKind.MEDIA_SLOT, FillKind.MEDIA_ASSET -> {
                    val bitmap = bitmapForLayer(layer) ?: continue
                    drawMediaLayer(canvas, width, height, layer, affine, bitmap)
                }
                FillKind.COLOR, FillKind.GRADIENT, FillKind.NONE -> {
                    drawShapeLayer(canvas, width, height, layer, affine)
                }
            }
        }
        paint.xfermode = null
        paint.shader = null
    }

    private fun bitmapForLayer(layer: AmLayer): Bitmap? {
        if (layer.fill == FillKind.MEDIA_ASSET) {
            return layer.assetFile?.let { assetBitmaps[it] }
        }
        val photo = photos.getOrNull(layer.slotIndex) ?: photos.lastOrNull() ?: return null
        if (layer.mediaFill == "stretch" || layer.mediaWidth <= 0 || layer.mediaHeight <= 0) {
            return photo
        }
        // mediaFill "fill": foto di-crop cover ke aspek slot aslinya.
        val aspect = layer.mediaWidth.toFloat() / layer.mediaHeight.toFloat()
        val key = "${layer.slotIndex}:$aspect"
        croppedCache[key]?.let { return it }
        val crop = coverCropRect(photo.width, photo.height, aspect)
        val cropped = if (crop.width == photo.width && crop.height == photo.height) {
            photo
        } else {
            Bitmap.createBitmap(photo, crop.left, crop.top, crop.width, crop.height)
        }
        croppedCache[key] = cropped
        return cropped
    }

    private fun drawMediaLayer(
        canvas: Canvas, width: Int, height: Int,
        layer: AmLayer, affine: Affine, bitmap: Bitmap
    ) {
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        matrix.setValues(
            floatArrayOf(
                affine.a * width / bw, affine.b * width / bh, affine.tx * width,
                affine.c * height / bw, affine.d * height / bh, affine.ty * height,
                0f, 0f, 1f
            )
        )
        canvas.save()
        canvas.concat(matrix)
        shapePath(layer, bw, bh)
        canvas.clipPath(path)
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        drawStrokeIfAny(canvas, layer, bw)
        canvas.restore()
    }

    private fun drawShapeLayer(
        canvas: Canvas, width: Int, height: Int, layer: AmLayer, affine: Affine
    ) {
        matrix.setValues(
            floatArrayOf(
                affine.a * width, affine.b * width, affine.tx * width,
                affine.c * height, affine.d * height, affine.ty * height,
                0f, 0f, 1f
            )
        )
        canvas.save()
        canvas.concat(matrix)
        shapePath(layer, 1f, 1f)
        if (layer.fill != FillKind.NONE) {
            paint.style = Paint.Style.FILL
            val gradient = layer.gradient
            if (layer.fill == FillKind.GRADIENT && gradient != null) {
                paint.shader = gradientCache.getOrPut(layer.index) {
                    LinearGradient(
                        gradient.startX, gradient.startY, gradient.endX, gradient.endY,
                        gradient.startColor, gradient.endColor, Shader.TileMode.CLAMP
                    )
                }
            } else {
                paint.shader = null
                // Alpha fillColor digabung dengan alpha layer.
                val layerAlpha = paint.alpha
                paint.color = layer.fillColor
                paint.alpha = layerAlpha *
                    android.graphics.Color.alpha(layer.fillColor) / 255
            }
            canvas.drawPath(path, paint)
            paint.shader = null
        }
        drawStrokeIfAny(canvas, layer, 1f)
        canvas.restore()
    }

    /** Path bentuk layer dalam koordinat lokal selebar [w] x setinggi [h]. */
    private fun shapePath(layer: AmLayer, w: Float, h: Float) {
        path.reset()
        when (layer.shape) {
            ".circle" -> path.addOval(RectF(0f, 0f, w, h), Path.Direction.CW)
            ".roundrect" -> {
                val radiusUnit = if (layer.layerWidth > 0f) {
                    (layer.radius / layer.layerWidth).coerceIn(0f, 0.5f)
                } else {
                    0.05f
                }
                path.addRoundRect(
                    RectF(0f, 0f, w, h), radiusUnit * w, radiusUnit * h, Path.Direction.CW
                )
            }
            else -> path.addRect(RectF(0f, 0f, w, h), Path.Direction.CW)
        }
    }

    private fun drawStrokeIfAny(canvas: Canvas, layer: AmLayer, localWidth: Float) {
        if (layer.strokeSize <= 0f || layer.strokeColor == 0) return
        val widthUnit = if (layer.layerWidth > 0f) {
            layer.strokeSize / layer.layerWidth
        } else {
            0.01f
        }
        val layerAlpha = paint.alpha
        paint.style = Paint.Style.STROKE
        paint.shader = null
        paint.color = layer.strokeColor
        paint.alpha = layerAlpha * android.graphics.Color.alpha(layer.strokeColor) / 255
        paint.strokeWidth = max(0.001f, widthUnit * localWidth)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawSimple(canvas: Canvas, width: Int, height: Int, timeUs: Long) {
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
        for ((_, bitmap) in croppedCache) {
            if (!bitmap.isRecycled && photos.none { it === bitmap }) bitmap.recycle()
        }
        croppedCache.clear()
        for ((_, bitmap) in assetBitmaps) {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}
